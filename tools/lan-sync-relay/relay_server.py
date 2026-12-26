from __future__ import annotations

from collections import deque
from collections.abc import Callable
import errno
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import ipaddress
import json
import math
import os
from pathlib import Path
import socket
import ssl
import threading
import time
from typing import Any
import urllib.parse

from relay_store import (
    DEFAULT_CHANGES_LIMIT,
    MAX_POST_BYTES,
    PROTOCOL,
    RelayStore,
    canonical_json,
    is_local_peer,
)

DISCOVERY_MAGIC = "tv-lan-sync"
DEFAULT_HTTP_PORT = 9979
DEFAULT_DISCOVERY_PORT = 9980
DEFAULT_AUTH_RATE_LIMIT = 12
DEFAULT_AUTH_RATE_WINDOW_SECONDS = 60.0
DEFAULT_AUTH_RATE_MAX_KEYS = 4096
DEFAULT_MAX_CONCURRENT_REQUESTS = 64
DEFAULT_TLS_RELOAD_INTERVAL_SECONDS = 5.0
DEFAULT_SHUTDOWN_JOIN_TIMEOUT_SECONDS = 5.0
HEADER_TOKEN = "X-Lan-Sync-Token"
PROXY_UNKNOWN_PEER = "proxy-unknown"

_PATH_INFO = "/lan-sync/v1/info"
_PATH_CHANGES = "/lan-sync/v1/history/changes"
_PROXY_HEADERS = ("X-Forwarded-For", "X-Real-IP", "Forwarded")
_TRANSIENT_UDP_ERRNOS = frozenset({errno.ECONNRESET, errno.EMSGSIZE, 10040, 10054})
_CLOSED_SOCKET_ERRNOS = frozenset({errno.EBADF, 10038})
_CLIENT_DISCONNECT_ERRORS = (
    BrokenPipeError,
    ConnectionResetError,
    ConnectionAbortedError,
    TimeoutError,
    ssl.SSLError,
)


def _normalize_peer_ip(ip_str: str) -> str:
    if not isinstance(ip_str, str) or not ip_str:
        return ""
    try:
        addr = ipaddress.ip_address(ip_str)
    except ValueError:
        return ip_str
    if isinstance(addr, ipaddress.IPv6Address) and addr.ipv4_mapped is not None:
        return str(addr.ipv4_mapped)
    return str(addr)


def _is_loopback_ip(ip_str: str) -> bool:
    normalized = _normalize_peer_ip(ip_str)
    if not normalized:
        return False
    try:
        return ipaddress.ip_address(normalized).is_loopback
    except ValueError:
        return False


def _parse_ip_token(raw: str) -> str | None:
    if not isinstance(raw, str):
        return None
    token = raw.strip()
    if len(token) >= 2 and token[0] == '"' and token[-1] == '"':
        token = token[1:-1].strip()
    if not token:
        return None
    if token.startswith("["):
        end = token.find("]")
        if end == -1:
            return None
        host_part = token[1:end]
        rest = token[end + 1 :]
        if rest:
            if not rest.startswith(":"):
                return None
            port_str = rest[1:]
            if not (port_str.isascii() and port_str.isdigit() and 1 <= int(port_str) <= 65535):
                return None
        token = host_part
    elif token.count(":") == 1:
        host_part, port_str = token.rsplit(":", 1)
        if port_str.isascii() and port_str.isdigit() and 1 <= int(port_str) <= 65535:
            token = host_part
        else:
            return None
    try:
        addr = ipaddress.ip_address(token)
    except ValueError:
        return None
    if isinstance(addr, ipaddress.IPv6Address) and addr.ipv4_mapped is not None:
        return str(addr.ipv4_mapped)
    return str(addr)


def _split_unquoted(text: str, delimiter: str) -> list[str] | None:
    parts: list[str] = []
    buf: list[str] = []
    in_quotes = False
    escaped = False
    for ch in text:
        if escaped:
            buf.append(ch)
            escaped = False
        elif in_quotes:
            if ch == "\\":
                escaped = True
            elif ch == '"':
                in_quotes = False
                buf.append(ch)
            else:
                buf.append(ch)
        else:
            if ch == '"':
                in_quotes = True
                buf.append(ch)
            elif ch == delimiter:
                parts.append("".join(buf))
                buf = []
            else:
                buf.append(ch)
    if in_quotes or escaped:
        return None
    parts.append("".join(buf))
    return parts


def _extract_forwarded_for_tokens(header_values: list[str]) -> list[str | None]:
    tokens: list[str | None] = []
    for header_val in header_values:
        elements = _split_unquoted(header_val, ",")
        if elements is None:
            tokens.append(None)
            continue
        for element in elements:
            params = _split_unquoted(element, ";")
            if params is None:
                tokens.append(None)
                continue
            for_vals: list[str] = []
            for param in params:
                name, sep, val = param.partition("=")
                if sep and name.strip().lower() == "for":
                    for_vals.append(val.strip())
            if len(for_vals) != 1:
                tokens.append(None)
            else:
                tokens.append(for_vals[0])
    return tokens


def _pick_forwarded_client_ip(tokens: list[str | None]) -> str:
    if not tokens:
        return PROXY_UNKNOWN_PEER
    leftmost_loopback: str | None = None
    for token in reversed(tokens):
        if token is None:
            return PROXY_UNKNOWN_PEER
        parsed = _parse_ip_token(token)
        if parsed is None:
            return PROXY_UNKNOWN_PEER
        if not _is_loopback_ip(parsed):
            return parsed
        leftmost_loopback = parsed
    return leftmost_loopback if leftmost_loopback is not None else PROXY_UNKNOWN_PEER


def _sanitize_log_text(value: Any, *, max_len: int = 512) -> str:
    text = value if isinstance(value, str) else str(value)
    out: list[str] = []
    length = 0
    truncated = False
    for ch in text:
        code = ord(ch)
        if 0x20 <= code <= 0x7E:
            piece = ch
        elif code <= 0xFF:
            piece = f"\\x{code:02x}"
        elif code <= 0xFFFF:
            piece = f"\\u{code:04x}"
        else:
            piece = f"\\U{code:08x}"
        if length + len(piece) > max_len:
            truncated = True
            break
        out.append(piece)
        length += len(piece)
    result = "".join(out)
    return result + "..." if truncated else result


def _safe_log(log_fn: Callable[[str], None] | None, message: str) -> None:
    if log_fn is None:
        return
    try:
        log_fn(_sanitize_log_text(message))
    except Exception:
        pass


def _rate_limit_key(ip_str: str) -> str:
    normalized = _normalize_peer_ip(ip_str)
    if not normalized:
        return "unknown"
    try:
        addr = ipaddress.ip_address(normalized)
    except ValueError:
        return normalized
    if isinstance(addr, ipaddress.IPv6Address) and not is_local_peer(normalized):
        return str(ipaddress.IPv6Network((addr, 64), strict=False))
    return normalized


class AuthRateLimiter:
    """Bounded sliding-window brute-force limiter keyed by IPv4 /32 or public IPv6 /64."""

    def __init__(
        self,
        max_failures: int = DEFAULT_AUTH_RATE_LIMIT,
        window_seconds: float = DEFAULT_AUTH_RATE_WINDOW_SECONDS,
        max_keys: int = DEFAULT_AUTH_RATE_MAX_KEYS,
    ) -> None:
        self._max_failures = max(1, int(max_failures))
        self._window_seconds = max(1.0, float(window_seconds))
        self._max_keys = max(16, int(max_keys))
        self._lock = threading.Lock()
        self._failures: dict[str, deque[float]] = {}

    def _prune_bucket(self, bucket: deque[float], cutoff: float) -> None:
        while bucket and bucket[0] <= cutoff:
            bucket.popleft()

    def _evict_if_full(self, cutoff: float) -> None:
        if len(self._failures) < self._max_keys:
            return
        expired = [k for k, q in self._failures.items() if not q or q[-1] <= cutoff]
        for k in expired:
            del self._failures[k]
        while len(self._failures) >= self._max_keys:
            oldest_key = min(self._failures.items(), key=lambda item: item[1][-1] if item[1] else -1.0)[0]
            del self._failures[oldest_key]

    def retry_after(self, ip_str: str, *, now: float | None = None) -> int:
        ts = time.monotonic() if now is None else now
        cutoff = ts - self._window_seconds
        key = _rate_limit_key(ip_str)
        with self._lock:
            bucket = self._failures.get(key)
            if bucket is None:
                return 0
            self._prune_bucket(bucket, cutoff)
            if not bucket:
                del self._failures[key]
                return 0
            if len(bucket) < self._max_failures:
                return 0
            remaining = bucket[0] + self._window_seconds - ts
            return max(1, int(math.ceil(remaining)))

    def record_failure(self, ip_str: str, *, now: float | None = None) -> None:
        ts = time.monotonic() if now is None else now
        cutoff = ts - self._window_seconds
        key = _rate_limit_key(ip_str)
        with self._lock:
            bucket = self._failures.get(key)
            if bucket is None:
                self._evict_if_full(cutoff)
                bucket = deque()
                self._failures[key] = bucket
            else:
                self._prune_bucket(bucket, cutoff)
            bucket.append(ts)
            while len(bucket) > self._max_failures:
                bucket.popleft()

    def record_success(self, ip_str: str) -> None:
        key = _rate_limit_key(ip_str)
        with self._lock:
            self._failures.pop(key, None)


def _parse_strict_int(raw: str, *, allow_sign: bool = True) -> int:
    text = raw.strip()
    if not text:
        raise ValueError("INVALID_INTEGER")
    if allow_sign and text[0] in ("+", "-"):
        digits = text[1:]
    else:
        digits = text
    if not digits or not (digits.isascii() and digits.isdigit()):
        raise ValueError("INVALID_INTEGER")
    return int(text)


def _reject_json_constant(token: str) -> Any:
    raise ValueError(f"INVALID_JSON_CONSTANT:{token}")


class RelayRequestHandler(BaseHTTPRequestHandler):
    server: RelayHttpServer
    timeout = 15.0

    def _client_ip(self) -> str:
        if getattr(self, "client_address", None):
            return str(self.client_address[0])
        return ""

    def _socket_peer_ip(self) -> str:
        return _normalize_peer_ip(self._client_ip())

    def _has_proxy_headers(self) -> bool:
        headers = getattr(self, "headers", None)
        if headers is None:
            return False
        return any(bool(headers.get_all(name)) for name in _PROXY_HEADERS)

    def _effective_client_ip(self) -> str:
        peer = self._socket_peer_ip()
        if not peer or not _is_loopback_ip(peer):
            return peer
        headers = getattr(self, "headers", None)
        if headers is None or not getattr(self.server, "trust_proxy", False):
            return peer

        candidates: list[str] = []
        xff_values = headers.get_all("X-Forwarded-For")
        if xff_values:
            xff_tokens: list[str | None] = []
            for header_val in xff_values:
                xff_tokens.extend(header_val.split(","))
            candidates.append(_pick_forwarded_client_ip(xff_tokens))
        real_ip_values = headers.get_all("X-Real-IP")
        if real_ip_values:
            candidates.append(_pick_forwarded_client_ip(list(real_ip_values)))
        forwarded_values = headers.get_all("Forwarded")
        if forwarded_values:
            candidates.append(_pick_forwarded_client_ip(_extract_forwarded_for_tokens(forwarded_values)))

        if not candidates:
            return peer
        for cand in candidates:
            if cand != PROXY_UNKNOWN_PEER and not is_local_peer(cand):
                return cand
        if PROXY_UNKNOWN_PEER in candidates:
            return PROXY_UNKNOWN_PEER
        return candidates[0]

    def _is_local(self) -> bool:
        peer = self._socket_peer_ip()
        if _is_loopback_ip(peer) and self._has_proxy_headers() and not getattr(self.server, "trust_proxy", False):
            return False
        return is_local_peer(self._effective_client_ip())

    def _needs_pre_route_auth(self) -> bool:
        return not self._is_local() or bool(getattr(self.server, "require_auth_all", False))

    def _safe_log_path(self) -> str:
        raw_path = getattr(self, "path", "")
        if not isinstance(raw_path, str) or not raw_path:
            return "-"
        try:
            path_part = urllib.parse.urlsplit(raw_path).path or "-"
        except ValueError:
            return "<invalid-path>"
        return _sanitize_log_text(path_part, max_len=256)

    def _safe_log_peer(self) -> str:
        peer = self._effective_client_ip() or "-"
        return _sanitize_log_text(peer, max_len=64)

    def log_request(self, code: int | str = "-", size: int | str = "-") -> None:
        log_fn = getattr(self.server, "log_fn", None)
        if log_fn is not None:
            cmd = _sanitize_log_text(getattr(self, "command", "-") or "-", max_len=32)
            peer = self._safe_log_peer()
            _safe_log(log_fn, f"{cmd} {self._safe_log_path()} {code} peer={peer}")

    def log_error(self, format: str, *args: Any) -> None:
        log_fn = getattr(self.server, "log_fn", None)
        if log_fn is not None:
            peer = self._safe_log_peer()
            try:
                detail = format % args if args else format
            except (TypeError, ValueError):
                detail = format
            _safe_log(log_fn, f"HTTP error peer={peer}: {_sanitize_log_text(detail, max_len=384)}")

    def log_message(self, format: str, *args: Any) -> None:
        log_fn = getattr(self.server, "log_fn", None)
        if log_fn is not None:
            peer = self._safe_log_peer()
            try:
                detail = format % args if args else format
            except (TypeError, ValueError):
                detail = format
            _safe_log(log_fn, f"HTTP peer={peer}: {_sanitize_log_text(detail, max_len=384)}")

    def _send_json(
        self,
        status: int,
        payload: dict[str, Any],
        extra_headers: dict[str, str] | None = None,
    ) -> None:
        self._response_sent = True
        if getattr(self, "request_version", "") == "HTTP/0.9":
            self.request_version = self.protocol_version
        self.close_connection = True
        body = json.dumps(payload, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Content-Length", str(len(body)))
        has_connection_header = bool(
            extra_headers and any(key.lower() == "connection" for key in extra_headers)
        )
        if not has_connection_header:
            self.send_header("Connection", "close")
        if extra_headers:
            for key, value in extra_headers.items():
                self.send_header(key, value)
        self.end_headers()
        if getattr(self, "command", None) != "HEAD":
            self.wfile.write(body)
        self.wfile.flush()

    def send_error(self, code: int, message: str | None = None, explain: str | None = None) -> None:
        if not self._is_local() and not self.server.allow_wan:
            self.close_connection = True
            self._send_json(403, {"error": "FORBIDDEN_NON_LAN"}, {"Connection": "close"})
            return
        status_code = int(code)
        error_map = {
            400: "BAD_REQUEST",
            403: "FORBIDDEN_NON_LAN",
            404: "NOT_FOUND",
            405: "METHOD_NOT_ALLOWED",
            414: "URI_TOO_LONG",
            429: "TOO_MANY_REQUESTS",
            431: "REQUEST_HEADER_FIELDS_TOO_LARGE",
            500: "INTERNAL_ERROR",
            501: "NOT_IMPLEMENTED",
            505: "HTTP_VERSION_NOT_SUPPORTED",
        }
        error_code = error_map.get(status_code, f"HTTP_{status_code}")
        if status_code in (400, 414, 429, 431, 500, 505):
            self.close_connection = True
            self._send_json(status_code, {"error": error_code}, {"Connection": "close"})
        else:
            self._send_json(status_code, {"error": error_code})

    def handle_one_request(self) -> None:
        self._request_authed = False
        self._response_sent = False
        try:
            self.raw_requestline = self.rfile.readline(65537)
            if len(self.raw_requestline) > 65536:
                self.requestline = ""
                self.request_version = ""
                self.command = ""
                self.send_error(414)
                return
            if not self.raw_requestline:
                self.close_connection = True
                return
            if not self.parse_request():
                return
            if not self._require_peer_allowed():
                self.close_connection = True
                self.wfile.flush()
                return
            if self._needs_pre_route_auth():
                # WAN peers (and all peers when --require-auth-all is enabled) must authenticate
                # before any path, method, or /info metadata is exposed.
                if not self._require_auth():
                    self.wfile.flush()
                    return
            mname = "do_" + self.command
            if not hasattr(self, mname):
                self.send_error(501)
                self.wfile.flush()
                return
            method = getattr(self, mname)
            try:
                method()
            except _CLIENT_DISCONNECT_ERRORS:
                self.close_connection = True
                return
            except OSError as exc:
                self.log_error("Unexpected OS error handling request: %r", exc)
                if not self._response_sent:
                    try:
                        self._send_json(500, {"error": "INTERNAL_ERROR"}, {"Connection": "close"})
                    except OSError:
                        self.close_connection = True
                else:
                    self.close_connection = True
                return
            self.wfile.flush()
        except TimeoutError as exc:
            self.log_error("Request timed out: %r", exc)
            self.close_connection = True
            return
        except _CLIENT_DISCONNECT_ERRORS:
            self.close_connection = True
            return

    def _require_peer_allowed(self) -> bool:
        if self._is_local() or self.server.allow_wan:
            return True
        self._send_json(403, {"error": "FORBIDDEN_NON_LAN"}, {"Connection": "close"})
        return False

    def _require_auth(self) -> bool:
        if getattr(self, "_request_authed", False):
            return True
        client_ip = self._effective_client_ip()
        retry_after = self.server.rate_limiter.retry_after(client_ip)
        if retry_after > 0:
            self.close_connection = True
            self._send_json(
                429,
                {"error": "TOO_MANY_REQUESTS", "retryAfter": retry_after},
                {"Retry-After": str(retry_after), "Connection": "close"},
            )
            return False
        token = self.headers.get(HEADER_TOKEN)
        if not self.server.store.verify_token(token):
            self.server.rate_limiter.record_failure(client_ip)
            self._send_json(401, {"error": "UNAUTHORIZED"})
            return False
        self.server.rate_limiter.record_success(client_ip)
        self._request_authed = True
        return True

    def _parse_request_url(self) -> urllib.parse.SplitResult | None:
        try:
            return urllib.parse.urlsplit(self.path)
        except ValueError:
            self._send_json(400, {"error": "INVALID_URL"})
            return None

    def _teardown_oversized_request(self, content_length: int) -> None:
        # RFC 9112 section 9.6: for plain TCP half-close write side after sending 413 and drain
        # a strictly bounded amount so clients finish sending and read the 413 without RST.
        # For TLS sockets, avoid raw SHUT_WR before draining so TLS close_notify is not corrupted.
        is_tls = isinstance(self.connection, ssl.SSLSocket)
        if not is_tls:
            try:
                self.connection.shutdown(socket.SHUT_WR)
            except OSError:
                pass
        deadline = time.monotonic() + 0.5
        drained = 0
        target_drain = min(content_length, MAX_POST_BYTES * 2)
        try:
            self.connection.settimeout(0.2)
            while drained < target_drain and time.monotonic() < deadline:
                to_read = min(65536, target_drain - drained)
                chunk = self.rfile.read1(to_read)
                if not chunk:
                    break
                drained += len(chunk)
        except (ssl.SSLError, TimeoutError, OSError, ValueError):
            pass
        if is_tls:
            try:
                self.connection.settimeout(0.2)
                self.connection.unwrap()
            except (ssl.SSLError, TimeoutError, OSError, ValueError):
                pass

    def _handle_unsupported_method(self) -> None:
        if not self._require_peer_allowed():
            return
        if self._needs_pre_route_auth() and not self._require_auth():
            return
        parsed = self._parse_request_url()
        if parsed is None:
            return
        if parsed.path == _PATH_INFO:
            self._send_json(405, {"error": "METHOD_NOT_ALLOWED"}, {"Allow": "GET"})
        elif parsed.path == _PATH_CHANGES:
            self._send_json(405, {"error": "METHOD_NOT_ALLOWED"}, {"Allow": "GET, POST"})
        else:
            self._send_json(404, {"error": "NOT_FOUND"})

    def do_GET(self) -> None:
        if not self._require_peer_allowed():
            return
        if self._needs_pre_route_auth() and not self._require_auth():
            return
        parsed = self._parse_request_url()
        if parsed is None:
            return
        if parsed.path == _PATH_INFO:
            try:
                info = self.server.store.info(self.server.relay_name)
            except OSError as exc:
                self.log_error("Store info failed: %r", exc)
                self._send_json(500, {"error": "INTERNAL_ERROR"}, {"Connection": "close"})
                return
            self._send_json(200, info)
            return
        if parsed.path != _PATH_CHANGES:
            self._send_json(404, {"error": "NOT_FOUND"})
            return
        if not self._require_auth():
            return
        try:
            params = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)
            since = 0
            limit = DEFAULT_CHANGES_LIMIT
            if "since" in params:
                if len(params["since"]) != 1:
                    raise ValueError("INVALID_SINCE")
                since = _parse_strict_int(params["since"][0])
            if "limit" in params:
                if len(params["limit"]) != 1:
                    raise ValueError("INVALID_LIMIT")
                limit = _parse_strict_int(params["limit"][0])
            result = self.server.store.changes_since(since=since, limit=limit)
        except ValueError as exc:
            self._send_json(400, {"error": str(exc) or "BAD_REQUEST"})
            return
        except OSError as exc:
            self.log_error("Store read failed: %r", exc)
            self._send_json(500, {"error": "INTERNAL_ERROR"}, {"Connection": "close"})
            return
        self._send_json(200, result)

    def do_POST(self) -> None:
        if not self._require_peer_allowed():
            return
        if self._needs_pre_route_auth() and not self._require_auth():
            return
        parsed = self._parse_request_url()
        if parsed is None:
            return
        if parsed.path == _PATH_INFO:
            self._send_json(405, {"error": "METHOD_NOT_ALLOWED"}, {"Allow": "GET"})
            return
        if parsed.path != _PATH_CHANGES:
            self._send_json(404, {"error": "NOT_FOUND"})
            return
        if not self._require_auth():
            return

        content_type = (self.headers.get("Content-Type") or "").split(";", 1)[0].strip().lower()
        if content_type != "application/json":
            self._send_json(415, {"error": "UNSUPPORTED_MEDIA_TYPE"})
            return

        if self.headers.get("Transfer-Encoding") is not None:
            self._send_json(400, {"error": "CONTENT_LENGTH_REQUIRED"})
            return

        length_headers = self.headers.get_all("Content-Length")
        if not length_headers:
            self._send_json(411, {"error": "LENGTH_REQUIRED"})
            return
        if len(length_headers) != 1:
            self._send_json(400, {"error": "INVALID_CONTENT_LENGTH"})
            return
        try:
            content_length = _parse_strict_int(length_headers[0], allow_sign=False)
        except ValueError:
            self._send_json(400, {"error": "INVALID_CONTENT_LENGTH"})
            return
        if content_length < 0:
            self._send_json(400, {"error": "INVALID_CONTENT_LENGTH"})
            return
        if content_length > MAX_POST_BYTES:
            self.close_connection = True
            self._send_json(413, {"error": "PAYLOAD_TOO_LARGE"}, {"Connection": "close"})
            self._teardown_oversized_request(content_length)
            return

        try:
            raw = self.rfile.read(content_length)
        except TimeoutError:
            self.close_connection = True
            return
        if len(raw) != content_length:
            self._send_json(400, {"error": "INCOMPLETE_BODY"})
            return

        try:
            payload = json.loads(raw.decode("utf-8"), parse_constant=_reject_json_constant)
            if not isinstance(payload, dict):
                raise ValueError("INVALID_PAYLOAD")
            protocol = payload.get("protocol")
            if isinstance(protocol, bool) or protocol != PROTOCOL:
                raise ValueError("UNSUPPORTED_PROTOCOL")
            from_node_id = payload.get("fromNodeId")
            entries = payload.get("entries")
            result = self.server.store.merge_entries(entries=entries, from_node_id=from_node_id)
        except (UnicodeDecodeError, json.JSONDecodeError):
            self._send_json(400, {"error": "INVALID_JSON"})
            return
        except ValueError as exc:
            self._send_json(400, {"error": str(exc) or "BAD_REQUEST"})
            return
        except OSError as exc:
            self.log_error("Store write failed: %r", exc)
            self._send_json(500, {"error": "INTERNAL_ERROR"}, {"Connection": "close"})
            return
        self._send_json(200, result)

    do_PUT = _handle_unsupported_method
    do_DELETE = _handle_unsupported_method
    do_PATCH = _handle_unsupported_method
    do_HEAD = _handle_unsupported_method
    do_OPTIONS = _handle_unsupported_method


def _is_unspecified_ipv6(host: str) -> bool:
    if host == "" or host == "::":
        return True
    try:
        addr = ipaddress.ip_address(host)
    except ValueError:
        return False
    return isinstance(addr, ipaddress.IPv6Address) and addr.is_unspecified


class RelayHttpServer(ThreadingHTTPServer):
    allow_reuse_address = os.name != "nt"
    daemon_threads = True
    block_on_close = False

    def __init__(
        self,
        server_address: tuple[str, int],
        store: RelayStore,
        name: str | None = None,
        log_fn: Callable[[str], None] | None = None,
        *,
        allow_wan: bool = True,
        trust_proxy: bool = False,
        require_auth_all: bool = False,
        tls_cert: str | Path | None = None,
        tls_key: str | Path | None = None,
        auth_rate_limit: int = DEFAULT_AUTH_RATE_LIMIT,
        auth_rate_window: float = DEFAULT_AUTH_RATE_WINDOW_SECONDS,
        max_concurrent_requests: int = DEFAULT_MAX_CONCURRENT_REQUESTS,
        tls_reload_interval: float = DEFAULT_TLS_RELOAD_INTERVAL_SECONDS,
        shutdown_join_timeout: float = DEFAULT_SHUTDOWN_JOIN_TIMEOUT_SECONDS,
    ) -> None:
        self.store = store
        self.relay_name = name or socket.gethostname() or "TV-Relay"
        self.log_fn = log_fn
        self.allow_wan = bool(allow_wan)
        self.trust_proxy = bool(trust_proxy)
        self.require_auth_all = bool(require_auth_all)
        self.dual_stack = False
        self.rate_limiter = AuthRateLimiter(
            max_failures=auth_rate_limit,
            window_seconds=auth_rate_window,
        )
        self._max_concurrent_requests = max(1, int(max_concurrent_requests))
        self._request_semaphore = threading.BoundedSemaphore(self._max_concurrent_requests)
        self._threads_lock = threading.Lock()
        self._active_threads: set[threading.Thread] = set()
        self._shutdown_join_timeout = max(0.1, float(shutdown_join_timeout))

        self.tls_context: ssl.SSLContext | None = None
        self._tls_cert_path: Path | None = None
        self._tls_key_path: Path | None = None
        self._tls_mtimes: tuple[int, int] | None = None
        self._tls_lock = threading.Lock()
        self._tls_reload_interval = max(0.0, float(tls_reload_interval))
        self._tls_last_check: float = 0.0

        if bool(tls_cert) != bool(tls_key):
            raise ValueError("TLS_CERT_AND_KEY_REQUIRED")
        if tls_cert and tls_key:
            cert_path = Path(tls_cert)
            key_path = Path(tls_key)
            cert_mtime_ns = cert_path.stat().st_mtime_ns
            key_mtime_ns = key_path.stat().st_mtime_ns
            self.tls_context = self._build_tls_context(cert_path, key_path)
            self._tls_cert_path = cert_path
            self._tls_key_path = key_path
            self._tls_mtimes = (cert_mtime_ns, key_mtime_ns)
            self._tls_last_check = time.monotonic()

        host_str = str(server_address[0])
        if ":" in host_str:
            self.address_family = socket.AF_INET6
        super().__init__(server_address, RelayRequestHandler)

    @staticmethod
    def _build_tls_context(cert_path: Path, key_path: Path) -> ssl.SSLContext:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.load_cert_chain(certfile=str(cert_path), keyfile=str(key_path))
        return ctx

    def _get_tls_context(self, *, force: bool = False) -> ssl.SSLContext | None:
        if self._tls_cert_path is None or self._tls_key_path is None:
            return self.tls_context
        now = time.monotonic()
        if not force and (now - self._tls_last_check) < self._tls_reload_interval:
            return self.tls_context
        with self._tls_lock:
            now = time.monotonic()
            if not force and (now - self._tls_last_check) < self._tls_reload_interval:
                return self.tls_context
            self._tls_last_check = now
            try:
                current_mtimes = (
                    self._tls_cert_path.stat().st_mtime_ns,
                    self._tls_key_path.stat().st_mtime_ns,
                )
            except OSError as exc:
                _safe_log(self.log_fn, f"TLS certificate stat failed; keeping previous context: {exc}")
                return self.tls_context
            if current_mtimes == self._tls_mtimes:
                return self.tls_context
            try:
                new_ctx = self._build_tls_context(self._tls_cert_path, self._tls_key_path)
            except (ssl.SSLError, OSError) as exc:
                _safe_log(self.log_fn, f"TLS certificate reload failed; keeping previous context: {exc}")
                return self.tls_context
            self.tls_context = new_ctx
            self._tls_mtimes = current_mtimes
            _safe_log(self.log_fn, "Reloaded TLS certificate and key")
            return self.tls_context

    @property
    def tls_enabled(self) -> bool:
        return self.tls_context is not None

    def server_bind(self) -> None:
        self.allow_reuse_address = os.name != "nt"
        if os.name == "nt" and hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
            self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        host_str = str(self.server_address[0])
        if self.address_family == socket.AF_INET6 and _is_unspecified_ipv6(host_str):
            if hasattr(socket, "IPPROTO_IPV6") and hasattr(socket, "IPV6_V6ONLY"):
                try:
                    self.socket.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 0)
                    self.dual_stack = True
                except OSError:
                    self.dual_stack = False
        super().server_bind()

    def process_request(self, request: Any, client_address: Any) -> None:
        if not self._request_semaphore.acquire(blocking=False):
            peer = _normalize_peer_ip(client_address[0] if client_address else "") or "-"
            _safe_log(self.log_fn, f"Connection limit reached; closing excess connection peer={peer}")
            self.shutdown_request(request)
            return
        thread = threading.Thread(
            target=self._run_request_thread,
            args=(request, client_address),
            daemon=self.daemon_threads,
        )
        try:
            with self._threads_lock:
                thread.start()
                self._active_threads.add(thread)
        except BaseException:
            self._request_semaphore.release()
            self.shutdown_request(request)
            raise

    def _run_request_thread(self, request: Any, client_address: Any) -> None:
        try:
            self.process_request_thread(request, client_address)
        finally:
            self._request_semaphore.release()
            with self._threads_lock:
                self._active_threads.discard(threading.current_thread())

    def process_request_thread(self, request: Any, client_address: Any) -> None:
        tls_ctx = self._get_tls_context()
        if tls_ctx is not None:
            try:
                request.settimeout(RelayRequestHandler.timeout)
                request = tls_ctx.wrap_socket(request, server_side=True)
            except (ssl.SSLError, TimeoutError, OSError) as exc:
                peer = _normalize_peer_ip(client_address[0] if client_address else "") or "-"
                _safe_log(self.log_fn, f"TLS handshake failed peer={peer}: {exc}")
                self.shutdown_request(request)
                return
        super().process_request_thread(request, client_address)

    def server_close(self) -> None:
        super().server_close()
        deadline = time.monotonic() + self._shutdown_join_timeout
        while True:
            with self._threads_lock:
                threads = [th for th in self._active_threads if th is not threading.current_thread()]
            if not threads:
                break
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                break
            for thread in threads:
                rem = deadline - time.monotonic()
                if rem <= 0:
                    break
                thread.join(timeout=rem)


class DiscoveryResponder:
    def __init__(
        self,
        discover_port: int | None,
        store: RelayStore,
        name: str,
        http_port: int,
        bind_host: str = "0.0.0.0",
        log_fn: Callable[[str], None] | None = None,
        scheme: str = "http",
    ) -> None:
        if not isinstance(scheme, str) or scheme not in ("http", "https"):
            raise ValueError("INVALID_SCHEME")
        self._requested_port = discover_port
        self._store = store
        self._name = name
        self._http_port = http_port
        self._bind_host = bind_host
        self._log_fn = log_fn
        self._scheme = scheme
        self._stop_event = threading.Event()
        self._sock: socket.socket | None = None
        self._thread: threading.Thread | None = None
        self.port: int = 0

    def start(self) -> None:
        if self._requested_port is None or self._requested_port < 0:
            self.port = 0
            return
        if self._thread is not None and self._thread.is_alive():
            return
        self._stop_event.clear()
        family = socket.AF_INET6 if ":" in self._bind_host else socket.AF_INET
        sock = socket.socket(family, socket.SOCK_DGRAM)
        try:
            if os.name != "nt":
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            elif hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            if family == socket.AF_INET:
                try:
                    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                except OSError:
                    pass
            sock.bind((self._bind_host, self._requested_port))
            sock.settimeout(0.25)
        except BaseException:
            sock.close()
            raise
        self._sock = sock
        self.port = sock.getsockname()[1]
        self._thread = threading.Thread(target=self._serve_loop, name="lan-sync-discovery", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop_event.set()
        sock = self._sock
        self._sock = None
        if sock is not None:
            try:
                sock.close()
            except OSError:
                pass
        thread = self._thread
        self._thread = None
        if thread is not None and thread.is_alive():
            thread.join(timeout=2.0)

    def _build_announce(self) -> bytes:
        info = self._store.info(self._name)
        packet: dict[str, Any] = {
            "magic": DISCOVERY_MAGIC,
            "protocol": PROTOCOL,
            "type": "announce",
            "nodeId": info["nodeId"],
            "role": info["role"],
            "name": info["name"],
            "deviceType": info["deviceType"],
            "httpPort": self._http_port,
            "authRequired": True,
            "groupHash": info["groupHash"],
        }
        if self._scheme == "https":
            packet["scheme"] = "https"
        return canonical_json(packet).encode("utf-8")

    def _handle_datagram(self, raw: bytes, addr: tuple[Any, ...], sock: socket.socket) -> None:
        peer_ip = str(addr[0]) if addr else ""
        if not is_local_peer(peer_ip):
            return
        try:
            pkt = json.loads(raw.decode("utf-8"), parse_constant=_reject_json_constant)
        except (UnicodeDecodeError, json.JSONDecodeError, ValueError):
            return
        if not isinstance(pkt, dict):
            return
        if pkt.get("magic") != DISCOVERY_MAGIC:
            return
        protocol = pkt.get("protocol")
        if isinstance(protocol, bool) or protocol != PROTOCOL:
            return
        if pkt.get("type") != "discover":
            return
        if pkt.get("fromNodeId") == self._store.node_id:
            return
        try:
            sock.sendto(self._build_announce(), addr)
        except OSError:
            pass

    def _serve_loop(self) -> None:
        while not self._stop_event.is_set():
            sock = self._sock
            if sock is None:
                break
            try:
                raw, addr = sock.recvfrom(4096)
            except socket.timeout:
                continue
            except ConnectionResetError:
                if self._stop_event.is_set():
                    break
                continue
            except OSError as exc:
                if self._stop_event.is_set():
                    break
                err_code = getattr(exc, "winerror", None)
                if err_code in _TRANSIENT_UDP_ERRNOS or exc.errno in _TRANSIENT_UDP_ERRNOS:
                    continue
                if err_code in _CLOSED_SOCKET_ERRNOS or exc.errno in _CLOSED_SOCKET_ERRNOS:
                    break
                _safe_log(self._log_fn, f"UDP discovery responder stopped unexpectedly: {exc}")
                break
            self._handle_datagram(raw, addr, sock)
