#!/usr/bin/env python3
from __future__ import annotations

import argparse
from datetime import datetime
import os
from pathlib import Path
import signal
import socket
import sys
import threading

import relay_server
from relay_server import (
    DEFAULT_DISCOVERY_PORT,
    DEFAULT_HTTP_PORT,
    DiscoveryResponder,
    RelayHttpServer,
)
from relay_store import RelayStore


def _configure_utf8_stdio() -> None:
    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if callable(reconfigure):
            try:
                reconfigure(encoding="utf-8", errors="replace")
            except (AttributeError, OSError, ValueError):
                pass


def _env_int(name: str, default: int) -> int:
    raw = os.environ.get(name)
    if raw is None or not raw.strip():
        return default
    try:
        return int(raw.strip())
    except ValueError as exc:
        raise ValueError(f"Invalid integer for {name}: {raw!r}") from exc


def _env_bool(name: str, default: bool) -> bool:
    raw = os.environ.get(name)
    if raw is None or not raw.strip():
        return default
    lowered = raw.strip().lower()
    if lowered in ("1", "true", "yes", "on"):
        return True
    if lowered in ("0", "false", "no", "off"):
        return False
    raise ValueError(f"Invalid boolean for {name}: {raw!r}")


def _log(message: str) -> None:
    timestamp = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    print(f"[{timestamp}] {message}", flush=True)


def _format_host_for_url(host: str) -> str:
    if ":" in host and not (host.startswith("[") and host.endswith("]")):
        return f"[{host}]"
    return host


def build_parser() -> argparse.ArgumentParser:
    default_data_dir = os.environ.get("TV_LAN_SYNC_DATA_DIR") or str(
        Path(__file__).resolve().parent / "data"
    )
    default_host = os.environ.get("TV_LAN_SYNC_HOST") or ""
    default_name = os.environ.get("TV_LAN_SYNC_NAME") or socket.gethostname() or "TV-Relay"
    default_allow_wan = _env_bool("TV_LAN_SYNC_ALLOW_WAN", True)
    default_trust_proxy = _env_bool("TV_LAN_SYNC_TRUST_PROXY", False)
    default_require_auth_all = _env_bool("TV_LAN_SYNC_REQUIRE_AUTH_ALL", False)

    parser = argparse.ArgumentParser(
        description="24/7 LAN & WAN/IPv6 incremental playback history sync relay for TV (Python 3.10+ stdlib only).",
    )
    parser.add_argument(
        "--host",
        default=default_host,
        help="HTTP bind host; omit for dual-stack IPv6+IPv4 '::' with IPv4 fallback (env: TV_LAN_SYNC_HOST)",
    )
    parser.add_argument(
        "--port",
        type=int,
        default=_env_int("TV_LAN_SYNC_PORT", DEFAULT_HTTP_PORT),
        help=f"HTTP listen port (env: TV_LAN_SYNC_PORT, default: {DEFAULT_HTTP_PORT})",
    )
    parser.add_argument(
        "--discover-port",
        type=int,
        default=_env_int("TV_LAN_SYNC_DISCOVER_PORT", DEFAULT_DISCOVERY_PORT),
        help=f"LAN UDP discovery listen port; 0 disables discovery (env: TV_LAN_SYNC_DISCOVER_PORT, default: {DEFAULT_DISCOVERY_PORT})",
    )
    parser.add_argument(
        "--data-dir",
        default=default_data_dir,
        help="Persistent data directory for state.json and token.txt (env: TV_LAN_SYNC_DATA_DIR)",
    )
    parser.add_argument(
        "--name",
        default=default_name,
        help="Display name announced to clients (env: TV_LAN_SYNC_NAME, default: hostname)",
    )
    parser.add_argument(
        "--token",
        default=os.environ.get("TV_LAN_SYNC_TOKEN"),
        help="Optional auth token override (env: TV_LAN_SYNC_TOKEN; defaults to <data-dir>/token.txt)",
    )
    wan_group = parser.add_mutually_exclusive_group()
    wan_group.add_argument(
        "--allow-wan",
        dest="allow_wan",
        action="store_true",
        default=default_allow_wan,
        help="Allow WAN / global IPv6 HTTP clients with mandatory token auth (default; env: TV_LAN_SYNC_ALLOW_WAN=1)",
    )
    wan_group.add_argument(
        "--lan-only",
        dest="allow_wan",
        action="store_false",
        help="Restrict HTTP endpoints strictly to local/private LAN peers (env: TV_LAN_SYNC_ALLOW_WAN=0)",
    )
    parser.add_argument(
        "--trust-proxy",
        action="store_true",
        default=default_trust_proxy,
        help="Trust X-Forwarded-For / X-Real-IP / Forwarded headers from loopback reverse proxies for client IP & rate limiting (env: TV_LAN_SYNC_TRUST_PROXY)",
    )
    parser.add_argument(
        "--require-auth-all",
        action="store_true",
        default=default_require_auth_all,
        help="Require X-Lan-Sync-Token on all endpoints including /lan-sync/v1/info even from local LAN peers (env: TV_LAN_SYNC_REQUIRE_AUTH_ALL)",
    )
    parser.add_argument(
        "--tls-cert",
        default=os.environ.get("TV_LAN_SYNC_TLS_CERT") or "",
        help="Optional PEM certificate chain path to enable native HTTPS (env: TV_LAN_SYNC_TLS_CERT)",
    )
    parser.add_argument(
        "--tls-key",
        default=os.environ.get("TV_LAN_SYNC_TLS_KEY") or "",
        help="Optional PEM private key path to enable native HTTPS (env: TV_LAN_SYNC_TLS_KEY)",
    )
    parser.add_argument(
        "--show-token",
        action="store_true",
        help="Print the active sync token and exit without starting the server",
    )
    return parser


def _create_http_server(
    requested_host: str,
    port: int,
    store: RelayStore,
    name: str,
    allow_wan: bool,
    tls_cert: str | None,
    tls_key: str | None,
    *,
    trust_proxy: bool = False,
    require_auth_all: bool = False,
) -> tuple[RelayHttpServer, str]:
    explicit_host = requested_host.strip()
    if explicit_host:
        bind_host = explicit_host
        server = RelayHttpServer(
            (bind_host, port),
            store,
            name=name,
            log_fn=_log,
            allow_wan=allow_wan,
            trust_proxy=trust_proxy,
            require_auth_all=require_auth_all,
            tls_cert=tls_cert,
            tls_key=tls_key,
        )
        return server, bind_host

    if socket.has_ipv6:
        try:
            server = RelayHttpServer(
                ("::", port),
                store,
                name=name,
                log_fn=_log,
                allow_wan=allow_wan,
                trust_proxy=trust_proxy,
                require_auth_all=require_auth_all,
                tls_cert=tls_cert,
                tls_key=tls_key,
            )
            return server, "::"
        except (FileNotFoundError, PermissionError, ValueError):
            raise
        except OSError as exc:
            import ssl

            if isinstance(exc, ssl.SSLError):
                raise
            _log(f"Warning: IPv6 bind '::' failed ({exc}); falling back to IPv4 '0.0.0.0'")

    server = RelayHttpServer(
        ("0.0.0.0", port),
        store,
        name=name,
        log_fn=_log,
        allow_wan=allow_wan,
        trust_proxy=trust_proxy,
        require_auth_all=require_auth_all,
        tls_cert=tls_cert,
        tls_key=tls_key,
    )
    return server, "0.0.0.0"


def format_startup_lines(
    store: RelayStore,
    name: str,
    host: str,
    port: int,
    discover_port: int,
    token_from_override: bool,
    requested_discover_port: int | None = None,
    *,
    allow_wan: bool = True,
    tls_enabled: bool = False,
    dual_stack: bool = False,
    trust_proxy: bool = False,
    require_auth_all: bool = False,
) -> list[str]:
    scheme = "https" if tls_enabled else "http"
    url_host = _format_host_for_url(host)
    stack_note = " (dual-stack IPv4+IPv6)" if dual_stack else ""
    lines = [
        f"TV History Sync Relay starting (name={name}, nodeId={store.node_id}, epoch={store.epoch}, latestSeq={store.latest_seq})",
        f"Data directory: {store.data_dir}",
        f"{scheme.upper()} listening on {scheme}://{url_host}:{port}/lan-sync/v1{stack_note}",
    ]
    if allow_wan:
        if tls_enabled:
            lines.append("WAN access: enabled (TLS + mandatory token on all WAN endpoints + rate limit)")
        else:
            lines.append(
                "WAN access: enabled (mandatory token on all WAN endpoints + rate limit; use --tls-cert/--tls-key or a HTTPS reverse proxy for encrypted WAN traffic)"
            )
    else:
        lines.append("WAN access: disabled (--lan-only)")
    if trust_proxy:
        lines.append("Reverse proxy headers: trusted from loopback peers (--trust-proxy)")
    if require_auth_all:
        lines.append("Auth policy: mandatory token on all endpoints including local /info (--require-auth-all)")
    if discover_port > 0:
        lines.append(f"LAN UDP discovery listening on :{discover_port}")
    elif requested_discover_port is not None and requested_discover_port > 0:
        lines.append(f"LAN UDP discovery unavailable (failed to bind :{requested_discover_port}; HTTP-only)")
    else:
        lines.append("LAN UDP discovery disabled (--discover-port 0)")
    if token_from_override:
        lines.append(f"Auth token configured via CLI/env (groupHash={store.group_hash})")
    elif store.token_generated:
        lines.append(f"Generated new auth token at {store.token_path} (groupHash={store.group_hash})")
    else:
        lines.append(f"Loaded auth token from {store.token_path} (groupHash={store.group_hash})")
    return lines


def main(argv: list[str] | None = None) -> int:
    _configure_utf8_stdio()
    try:
        parser = build_parser()
        args = parser.parse_args(argv)
    except ValueError as exc:
        print(f"Configuration error: {exc}", file=sys.stderr, flush=True)
        return 2

    if not (1 <= args.port <= 65535):
        print("Configuration error: --port must be between 1 and 65535", file=sys.stderr, flush=True)
        return 2
    if not (0 <= args.discover_port <= 65535):
        print("Configuration error: --discover-port must be between 0 and 65535", file=sys.stderr, flush=True)
        return 2

    tls_cert = args.tls_cert.strip() or None
    tls_key = args.tls_key.strip() or None
    if bool(tls_cert) != bool(tls_key):
        print("Configuration error: --tls-cert and --tls-key must be provided together", file=sys.stderr, flush=True)
        return 2

    token_override = args.token if args.token is not None and args.token != "" else None
    try:
        store = RelayStore(Path(args.data_dir), token_override=token_override)
    except (OSError, ValueError) as exc:
        print(f"Failed to initialize relay store: {exc}", file=sys.stderr, flush=True)
        return 1

    if args.show_token:
        print(f"Token: {store.token}", flush=True)
        print(f"Group hash: {store.group_hash}", flush=True)
        if token_override is None:
            print(f"Token file: {store.token_path}", flush=True)
        return 0

    try:
        server, bound_host = _create_http_server(
            requested_host=args.host,
            port=args.port,
            store=store,
            name=args.name,
            allow_wan=args.allow_wan,
            tls_cert=tls_cert,
            tls_key=tls_key,
            trust_proxy=args.trust_proxy,
            require_auth_all=args.require_auth_all,
        )
    except (OSError, ValueError) as exc:
        print(f"Failed to start relay HTTP server: {exc}", file=sys.stderr, flush=True)
        return 1

    actual_http_port = server.server_address[1]
    effective_name = server.relay_name

    udp: DiscoveryResponder | None = None
    actual_discover_port = 0
    if args.discover_port > 0:
        # Keep LAN IPv4 UDP broadcast discovery working even when HTTP binds dual-stack '::' (or ::0).
        udp_bind_host = (
            "0.0.0.0"
            if (bound_host in ("", "0.0.0.0") or relay_server._is_unspecified_ipv6(bound_host))
            else bound_host
        )
        udp = DiscoveryResponder(
            discover_port=args.discover_port,
            store=store,
            name=effective_name,
            http_port=actual_http_port,
            bind_host=udp_bind_host,
            log_fn=_log,
            scheme="https" if server.tls_enabled else "http",
        )
        try:
            udp.start()
            actual_discover_port = udp.port
        except OSError as exc:
            _log(f"Warning: failed to bind UDP discovery port {args.discover_port}: {exc}; continuing HTTP-only")
            udp = None

    for line in format_startup_lines(
        store=store,
        name=effective_name,
        host=bound_host,
        port=actual_http_port,
        discover_port=actual_discover_port,
        token_from_override=token_override is not None,
        requested_discover_port=args.discover_port,
        allow_wan=server.allow_wan,
        tls_enabled=server.tls_enabled,
        dual_stack=server.dual_stack,
        trust_proxy=server.trust_proxy,
        require_auth_all=server.require_auth_all,
    ):
        _log(line)

    stop_event = threading.Event()

    def _request_stop(signum: int, _frame: object) -> None:
        if not stop_event.is_set():
            stop_event.set()

    signal.signal(signal.SIGINT, _request_stop)
    if hasattr(signal, "SIGTERM"):
        signal.signal(signal.SIGTERM, _request_stop)
    if hasattr(signal, "SIGBREAK"):
        signal.signal(signal.SIGBREAK, _request_stop)

    http_thread = threading.Thread(target=server.serve_forever, name="lan-sync-http", daemon=True)
    http_thread.start()

    try:
        while not stop_event.is_set() and http_thread.is_alive():
            stop_event.wait(timeout=0.5)
    finally:
        _log("Shutting down TV History Sync Relay...")
        if udp is not None:
            udp.stop()
        server.shutdown()
        server.server_close()
        http_thread.join(timeout=5.0)
        _log("TV History Sync Relay stopped.")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
