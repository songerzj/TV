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

from relay_server import (
    DEFAULT_DISCOVERY_PORT,
    DEFAULT_HTTP_PORT,
    DiscoveryResponder,
    RelayHttpServer,
)
from relay_store import RelayStore


def _env_int(name: str, default: int) -> int:
    raw = os.environ.get(name)
    if raw is None or not raw.strip():
        return default
    try:
        return int(raw.strip())
    except ValueError as exc:
        raise ValueError(f"Invalid integer for {name}: {raw!r}") from exc


def _log(message: str) -> None:
    timestamp = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    print(f"[{timestamp}] {message}", flush=True)


def build_parser() -> argparse.ArgumentParser:
    default_data_dir = os.environ.get("TV_LAN_SYNC_DATA_DIR") or str(
        Path(__file__).resolve().parent / "data"
    )
    default_host = os.environ.get("TV_LAN_SYNC_HOST") or "0.0.0.0"
    default_name = os.environ.get("TV_LAN_SYNC_NAME") or socket.gethostname() or "TV-Relay"

    parser = argparse.ArgumentParser(
        description="24/7 LAN incremental playback history sync relay for TV (Python 3.10+ stdlib only).",
    )
    parser.add_argument(
        "--host",
        default=default_host,
        help="HTTP bind host (env: TV_LAN_SYNC_HOST, default: 0.0.0.0)",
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
        help=f"UDP discovery listen port; 0 disables discovery (env: TV_LAN_SYNC_DISCOVER_PORT, default: {DEFAULT_DISCOVERY_PORT})",
    )
    parser.add_argument(
        "--data-dir",
        default=default_data_dir,
        help="Persistent data directory for state.json and token.txt (env: TV_LAN_SYNC_DATA_DIR)",
    )
    parser.add_argument(
        "--name",
        default=default_name,
        help="Display name announced to LAN clients (env: TV_LAN_SYNC_NAME, default: hostname)",
    )
    parser.add_argument(
        "--token",
        default=os.environ.get("TV_LAN_SYNC_TOKEN"),
        help="Optional auth token override (env: TV_LAN_SYNC_TOKEN; defaults to <data-dir>/token.txt)",
    )
    parser.add_argument(
        "--show-token",
        action="store_true",
        help="Print the active sync token and exit without starting the server",
    )
    return parser


def format_startup_lines(
    store: RelayStore,
    name: str,
    host: str,
    port: int,
    discover_port: int,
    token_from_override: bool,
    requested_discover_port: int | None = None,
) -> list[str]:
    lines = [
        f"TV LAN History Sync Relay starting (name={name}, nodeId={store.node_id}, epoch={store.epoch}, latestSeq={store.latest_seq})",
        f"Data directory: {store.data_dir}",
        f"HTTP listening on http://{host}:{port}/lan-sync/v1",
    ]
    if discover_port > 0:
        lines.append(f"UDP discovery listening on :{discover_port}")
    elif requested_discover_port is not None and requested_discover_port > 0:
        lines.append(f"UDP discovery unavailable (failed to bind :{requested_discover_port}; HTTP-only)")
    else:
        lines.append("UDP discovery disabled (--discover-port 0)")
    if token_from_override:
        lines.append(f"Auth token configured via CLI/env (groupHash={store.group_hash})")
    elif store.token_generated:
        lines.append(f"Generated new auth token at {store.token_path} (groupHash={store.group_hash})")
    else:
        lines.append(f"Loaded auth token from {store.token_path} (groupHash={store.group_hash})")
    return lines


def main(argv: list[str] | None = None) -> int:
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

    server = RelayHttpServer((args.host, args.port), store, name=args.name, log_fn=_log)
    actual_http_port = server.server_address[1]
    effective_name = server.relay_name

    udp: DiscoveryResponder | None = None
    actual_discover_port = 0
    if args.discover_port > 0:
        udp = DiscoveryResponder(
            discover_port=args.discover_port,
            store=store,
            name=effective_name,
            http_port=actual_http_port,
            bind_host=args.host if ":" in args.host else "0.0.0.0",
            log_fn=_log,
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
        host=args.host,
        port=actual_http_port,
        discover_port=actual_discover_port,
        token_from_override=token_override is not None,
        requested_discover_port=args.discover_port,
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
        _log("Shutting down TV LAN History Sync Relay...")
        if udp is not None:
            udp.stop()
        server.shutdown()
        server.server_close()
        http_thread.join(timeout=5.0)
        _log("TV LAN History Sync Relay stopped.")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
