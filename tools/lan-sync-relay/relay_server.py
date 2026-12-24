from __future__ import annotations

from collections.abc import Callable
import errno
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import socket
import struct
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
HEADER_TOKEN = "X-Lan-Sync-Token"

_PATH_INFO = "/lan-sync/v1/info"
_PATH_CHANGES = "/lan-sync/v1/history/changes"
_SIO_UDP_CONNRESET = 0x9800000C
_TRANSIENT_UDP_ERRNOS = frozenset({errno.ECONNRESET, errno.EMSGSIZE, 10040, 10054})
_CLOSED_SOCKET_ERRNOS = frozenset({errno.EBADF, 10038})


def _parse_strict_int(raw: str) -> int:
    text = raw.strip()
    if not text:
        raise ValueError("INVALID_INTEGER")
    if text[0] in ("+", "-"):
        digits = text[1:]
    else:
        digits = text
    if not digits.isdigit():
        raise ValueError("INVALID_INTEGER")
    return int(text)


def _reject_json_constant(token: str) -> Any:
    raise ValueError(f"INVALID_JSON_CONSTANT:{token}")


class RelayRequestHandler(BaseHTTPRequestHandler):
    server: RelayHttpServer
    timeout = 15.0

    def _safe_log_path(self) -> str:
        raw_path = getattr(self, "path", "")
        if not isinstance(raw_path, str) or not raw_path:
            return "-"
        try:
            return urllib.parse.urlsplit(raw_path).path or "-"
        except ValueError:
            return "<invalid-path>"

    def log_request(self, code: int | str = "-", size: int | str = "-") -> None:
        log_fn = getattr(self.server, "log_fn", None)
        if log_fn is not None:
            cmd = getattr(self, "command", "-") or "-"
            peer = self.client_address[0] if getattr(self, "client_address", None) else "-"
            log_fn(f"{cmd} {self._safe_log_path()} {code} peer={peer}")

    def log_error(self, format: str, *args: Any) -> None:
        log_fn = getattr(self.server, "log_fn", None)
        if log_fn is not None:
            peer = self.client_address[0] if getattr(self, "client_address", None) else "-"
            try:
                detail = format % args if args else format
            except (TypeError, ValueError):
                detail = format
            log_fn(f"HTTP error peer={peer}: {detail}")

    def log_message(self, format: str, *args: Any) -> None:
        log_fn = getattr(self.server, "log_fn", None)
        if log_fn is not None:
            peer = self.client_address[0] if getattr(self, "client_address", None) else "-"
            try:
                detail = format % args if args else format
            except (TypeError, ValueError):
                detail = format
            log_fn(f"HTTP peer={peer}: {detail}")

    def _send_json(
        self,
        status: int,
        payload: dict[str, Any],
        extra_headers: dict[str, str] | None = None,
    ) -> None:
        if getattr(self, "request_version", "") == "HTTP/0.9":
            self.request_version = self.protocol_version
        body = json.dumps(payload, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Content-Length", str(len(body)))
        if extra_headers:
            for key, value in extra_headers.items():
                self.send_header(key, value)
        self.end_headers()
        if getattr(self, "command", None) != "HEAD":
            self.wfile.write(body)
        self.wfile.flush()

    def send_error(self, code: int, message: str | None = None, explain: str | None = None) -> None:
        client_ip = self.client_address[0] if getattr(self, "client_address", None) else ""
        if not is_local_peer(client_ip):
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
            501: "NOT_IMPLEMENTED",
            505: "HTTP_VERSION_NOT_SUPPORTED",
        }
        error_code = error_map.get(status_code, f"HTTP_{status_code}")
        if status_code in (400, 414, 505):
            self.close_connection = True
            self._send_json(status_code, {"error": error_code}, {"Connection": "close"})
        else:
            self._send_json(status_code, {"error": error_code})

    def handle_one_request(self) -> None:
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
            if not self._require_local_peer():
                self.close_connection = True
                self.wfile.flush()
                return
            mname = "do_" + self.command
            if not hasattr(self, mname):
                self.send_error(501)
                self.wfile.flush()
                return
            method = getattr(self, mname)
            method()
            self.wfile.flush()
        except TimeoutError as exc:
            self.log_error("Request timed out: %r", exc)
            self.close_connection = True
            return

    def _require_local_peer(self) -> bool:
        client_ip = self.client_address[0] if self.client_address else ""
        if not is_local_peer(client_ip):
            self._send_json(403, {"error": "FORBIDDEN_NON_LAN"})
            return False
        return True

    def _require_auth(self) -> bool:
        token = self.headers.get(HEADER_TOKEN)
        if not self.server.store.verify_token(token):
            self._send_json(401, {"error": "UNAUTHORIZED"})
            return False
        return True

    def _parse_request_url(self) -> urllib.parse.SplitResult | None:
        try:
            return urllib.parse.urlsplit(self.path)
        except ValueError:
            self._send_json(400, {"error": "INVALID_URL"})
            return None

    def _teardown_oversized_request(self, content_length: int) -> None:
        # RFC 9112 section 9.6: half-close write side after sending 413 and drain a strictly
        # bounded amount in small chunks so clients finish sending and read the 413 without RST.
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
        except OSError:
            pass

    def _handle_unsupported_method(self) -> None:
        if not self._require_local_peer():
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
        if not self._require_local_peer():
            return
        parsed = self._parse_request_url()
        if parsed is None:
            return
        if parsed.path == _PATH_INFO:
            self._send_json(200, self.server.store.info(self.server.relay_name))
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
            self._send_json(200, result)
        except ValueError as exc:
            self._send_json(400, {"error": str(exc) or "BAD_REQUEST"})

    def do_POST(self) -> None:
        if not self._require_local_peer():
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
            content_length = _parse_strict_int(length_headers[0])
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
            self._send_json(200, result)
        except (UnicodeDecodeError, json.JSONDecodeError):
            self._send_json(400, {"error": "INVALID_JSON"})
        except ValueError as exc:
            self._send_json(400, {"error": str(exc) or "BAD_REQUEST"})

    do_PUT = _handle_unsupported_method
    do_DELETE = _handle_unsupported_method
    do_PATCH = _handle_unsupported_method
    do_HEAD = _handle_unsupported_method
    do_OPTIONS = _handle_unsupported_method


class RelayHttpServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(
        self,
        server_address: tuple[str, int],
        store: RelayStore,
        name: str | None = None,
        log_fn: Callable[[str], None] | None = None,
    ) -> None:
        self.store = store
        self.relay_name = name or socket.gethostname() or "TV-Relay"
        self.log_fn = log_fn
        if ":" in str(server_address[0]):
            self.address_family = socket.AF_INET6
        super().__init__(server_address, RelayRequestHandler)


class DiscoveryResponder:
    def __init__(
        self,
        discover_port: int | None,
        store: RelayStore,
        name: str,
        http_port: int,
        bind_host: str = "0.0.0.0",
        log_fn: Callable[[str], None] | None = None,
    ) -> None:
        self._requested_port = discover_port
        self._store = store
        self._name = name
        self._http_port = http_port
        self._bind_host = bind_host
        self._log_fn = log_fn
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
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            if family == socket.AF_INET:
                try:
                    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                except OSError:
                    pass
            sock.bind((self._bind_host, self._requested_port))
            if os.name == "nt":
                try:
                    sock.ioctl(_SIO_UDP_CONNRESET, struct.pack("I", 0))
                except (AttributeError, OSError):
                    pass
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
        packet = {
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
                if self._log_fn is not None:
                    self._log_fn(f"UDP discovery responder stopped unexpectedly: {exc}")
                break
            self._handle_datagram(raw, addr, sock)
