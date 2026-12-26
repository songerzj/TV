from __future__ import annotations

from dataclasses import dataclass
import hashlib
import hmac
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import tempfile
import threading
import time
from typing import Any
import urllib.parse
import uuid

PROTOCOL = 1
STATE_SCHEMA = "tv-lan-sync-relay"
STATE_VERSION = 1

TOKEN_ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"
TOKEN_LENGTH = 12

MAX_RECORDS = 20_000
MAX_DOC_BYTES = 8 * 1024 * 1024
MAX_RECORD_BYTES = 64 * 1024
MAX_POST_BYTES = 1024 * 1024
MAX_BATCH = 500
DEFAULT_CHANGES_LIMIT = 200
MAX_CHANGES_LIMIT = 500
TOMBSTONE_PRUNE_AGE_MS = 90 * 24 * 3600 * 1000

_INT64_MIN = -(1 << 63)
_INT64_MAX = (1 << 63) - 1
_INT32_MAX = (1 << 31) - 1

_REQUIRED_INT_FIELDS = frozenset({"createTime", "position", "duration"})
_OPTIONAL_INT_FIELDS = frozenset({"opening", "ending"})
_OPTIONAL_NONNEG_INT_FIELDS = frozenset({"mediaSeason", "mediaEpisode"})
_OPTIONAL_BOOL_FIELDS = frozenset({"episodeLabelGenerated"})
_OPTIONAL_STR_FIELDS = frozenset(
    {"vodName", "vodPic", "vodFlag", "vodRemarks", "openingSource", "endingSource", "mediaRef"}
)
ALLOWED_HISTORY_FIELDS = (
    _REQUIRED_INT_FIELDS
    | _OPTIONAL_INT_FIELDS
    | _OPTIONAL_NONNEG_INT_FIELDS
    | _OPTIONAL_BOOL_FIELDS
    | _OPTIONAL_STR_FIELDS
)

_SCOPE_RE = re.compile(r"[0-9a-f]{64}")
_MEDIA_REF_RE = re.compile(r"tmdb:(movie|tv):[1-9][0-9]*")
_SENSITIVE_QUERY_PARAM_RE = re.compile(
    r"(?:token|password|passwd|secret|auth|key|signature)", re.IGNORECASE
)

_LOCAL_IPV4_NETS = (
    ipaddress.IPv4Network("127.0.0.0/8"),
    ipaddress.IPv4Network("10.0.0.0/8"),
    ipaddress.IPv4Network("172.16.0.0/12"),
    ipaddress.IPv4Network("192.168.0.0/16"),
    ipaddress.IPv4Network("169.254.0.0/16"),
)
_LOCAL_IPV6_NETS = (
    ipaddress.IPv6Network("::1/128"),
    ipaddress.IPv6Network("fe80::/10"),
    ipaddress.IPv6Network("fc00::/7"),
)


def _is_exact_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def group_hash(token: str) -> str:
    if not isinstance(token, str) or not token.strip():
        return ""
    return hashlib.sha256(f"tv-lan-sync-group\n{token}".encode("utf-8")).hexdigest()[:16]


def canonical_json(obj: Any) -> str:
    return json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=False, allow_nan=False)


def entry_id(kind: str, scope: str, key: str) -> str:
    return hashlib.sha256(f"{kind}\n{scope}\n{key}".encode("utf-8")).hexdigest()


def is_local_peer(ip_str: str) -> bool:
    if not isinstance(ip_str, str) or not ip_str:
        return False
    try:
        addr = ipaddress.ip_address(ip_str)
    except ValueError:
        return False
    if isinstance(addr, ipaddress.IPv6Address) and addr.ipv4_mapped is not None:
        addr = addr.ipv4_mapped
    if isinstance(addr, ipaddress.IPv4Address):
        return any(addr in net for net in _LOCAL_IPV4_NETS)
    return any(addr in net for net in _LOCAL_IPV6_NETS)


def is_portable_url(value: str) -> bool:
    if not isinstance(value, str) or not value or value != value.strip():
        return False
    if any(ord(ch) < 0x20 or 0x7F <= ord(ch) <= 0x9F for ch in value):
        return False
    scheme_sep = value.find("://")
    if scheme_sep <= 0:
        return False
    authority_start = scheme_sep + 3
    authority_end = len(value)
    for sep in ("/", "?", "#"):
        idx = value.find(sep, authority_start)
        if idx != -1 and idx < authority_end:
            authority_end = idx
    raw_authority = value[authority_start:authority_end]
    if not raw_authority or "@" in raw_authority or "\\" in raw_authority:
        return False
    if any(ch.isspace() for ch in raw_authority):
        return False
    try:
        parsed = urllib.parse.urlsplit(value)
        if parsed.scheme.lower() not in ("http", "https"):
            return False
        if not parsed.netloc or "@" in parsed.netloc:
            return False
        if not parsed.hostname:
            return False
        if parsed.username is not None or parsed.password is not None:
            return False
        port = parsed.port
        if port is not None and not (1 <= port <= 65535):
            return False
    except ValueError:
        return False
    for param_name, _ in urllib.parse.parse_qsl(parsed.query, keep_blank_values=True):
        if _SENSITIVE_QUERY_PARAM_RE.search(param_name):
            return False
    return True


def validate_entry(raw: Any) -> dict[str, Any]:
    if not isinstance(raw, dict):
        raise ValueError("INVALID_SYNC_RECORD")
    kind = raw.get("kind")
    scope = raw.get("scope")
    key = raw.get("key")
    revision = raw.get("revision")
    device = raw.get("device")
    deleted = raw.get("deleted")
    value = raw.get("value")

    if kind != "history":
        raise ValueError("UNSUPPORTED_SYNC_KIND")
    if not isinstance(scope, str) or not _SCOPE_RE.fullmatch(scope):
        raise ValueError("INVALID_HISTORY_SCOPE")
    if not isinstance(key, str) or not (1 <= len(key) <= 8192):
        raise ValueError("INVALID_SYNC_KEY")
    if not _is_exact_int(revision) or not (0 <= revision < _INT64_MAX):
        raise ValueError("INVALID_SYNC_REVISION")
    if not isinstance(device, str) or len(device) > 128:
        raise ValueError("INVALID_SYNC_DEVICE")
    if not isinstance(deleted, bool):
        raise ValueError("INVALID_SYNC_DELETED")
    if not isinstance(value, dict):
        raise ValueError("INVALID_SYNC_VALUE")

    if deleted:
        if value:
            raise ValueError("INVALID_SYNC_TOMBSTONE")
        clean_value: dict[str, Any] = {}
    else:
        for field_name in value:
            if not isinstance(field_name, str) or field_name not in ALLOWED_HISTORY_FIELDS:
                raise ValueError("UNSUPPORTED_SYNC_FIELD")
        for field_name in _REQUIRED_INT_FIELDS:
            if field_name not in value:
                raise ValueError("INVALID_SYNC_NUMBER")
            field_val = value[field_name]
            if not _is_exact_int(field_val) or not (_INT64_MIN <= field_val <= _INT64_MAX):
                raise ValueError("INVALID_SYNC_NUMBER")
        for field_name in _OPTIONAL_INT_FIELDS:
            if field_name in value:
                field_val = value[field_name]
                if not _is_exact_int(field_val) or not (_INT64_MIN <= field_val <= _INT64_MAX):
                    raise ValueError("INVALID_SYNC_NUMBER")
        for field_name in _OPTIONAL_NONNEG_INT_FIELDS:
            if field_name in value:
                field_val = value[field_name]
                if not _is_exact_int(field_val) or not (0 <= field_val <= _INT32_MAX):
                    raise ValueError("INVALID_SYNC_NUMBER")
        for field_name in _OPTIONAL_BOOL_FIELDS:
            if field_name in value and not isinstance(value[field_name], bool):
                raise ValueError("INVALID_SYNC_BOOLEAN")
        for field_name in _OPTIONAL_STR_FIELDS:
            if field_name in value and not isinstance(value[field_name], str):
                raise ValueError("INVALID_SYNC_STRING")
        if "vodPic" in value and not is_portable_url(value["vodPic"]):
            raise ValueError("INVALID_VOD_PIC")
        if "mediaRef" in value:
            media_ref = value["mediaRef"]
            if not _MEDIA_REF_RE.fullmatch(media_ref):
                raise ValueError("INVALID_MEDIA_REF")
            if int(media_ref.rsplit(":", 1)[1]) > _INT64_MAX:
                raise ValueError("INVALID_MEDIA_REF")
        clean_value = dict(value)
        if len(canonical_json(clean_value).encode("utf-8")) > MAX_RECORD_BYTES:
            raise ValueError("SYNC_RECORD_TOO_LARGE")

    return {
        "kind": "history",
        "scope": scope,
        "key": key,
        "revision": revision,
        "device": device,
        "deleted": deleted,
        "value": clean_value,
    }


def compare_entries(left: dict[str, Any], right: dict[str, Any]) -> int:
    key_left = (left["revision"], left["device"], left["deleted"], canonical_json(left["value"]))
    key_right = (right["revision"], right["device"], right["deleted"], canonical_json(right["value"]))
    if key_left < key_right:
        return -1
    if key_left > key_right:
        return 1
    return 0


def _copy_entry(entry: dict[str, Any]) -> dict[str, Any]:
    return {
        "kind": entry["kind"],
        "scope": entry["scope"],
        "key": entry["key"],
        "revision": entry["revision"],
        "device": entry["device"],
        "deleted": entry["deleted"],
        "value": dict(entry["value"]),
    }


_REPLACE_MAX_ATTEMPTS = 8
_REPLACE_BASE_DELAY_SECONDS = 0.02
_REPLACE_MAX_DELAY_SECONDS = 0.2
_REPLACE_RETRY_WINERRORS = frozenset({5, 32})


def _is_retryable_replace_error(exc: OSError) -> bool:
    return isinstance(exc, PermissionError) or getattr(exc, "winerror", None) in _REPLACE_RETRY_WINERRORS


def _atomic_write_text(path: Path, content: str, *, mode: int | None = None) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{path.name}.", suffix=".tmp", dir=str(path.parent))
    tmp_path = Path(tmp_name)
    fd_owned = True
    try:
        if mode is not None and os.name != "nt":
            os.fchmod(fd, mode)
        fd_owned = False
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as fh:
            fh.write(content)
            fh.flush()
            os.fsync(fh.fileno())
        for attempt in range(_REPLACE_MAX_ATTEMPTS):
            try:
                os.replace(tmp_path, path)
                break
            except OSError as exc:
                if not _is_retryable_replace_error(exc) or attempt + 1 >= _REPLACE_MAX_ATTEMPTS:
                    raise
                delay = min(_REPLACE_MAX_DELAY_SECONDS, _REPLACE_BASE_DELAY_SECONDS * (2**attempt))
                time.sleep(delay)
    except BaseException:
        if fd_owned:
            try:
                os.close(fd)
            except OSError:
                pass
        try:
            tmp_path.unlink(missing_ok=True)
        except OSError:
            pass
        raise


@dataclass(frozen=True)
class StoredChange:
    seq: int
    entry: dict[str, Any]
    origin_node_id: str


class RelayStore:
    def __init__(self, data_dir: Path | str, token_override: str | None = None) -> None:
        self._lock = threading.RLock()
        self.data_dir = Path(data_dir)
        self.data_dir.mkdir(parents=True, exist_ok=True)
        self.token_path = self.data_dir / "token.txt"
        self.state_path = self.data_dir / "state.json"

        self.token_generated = False
        self._token = self._load_or_init_token(token_override)
        self._group_hash = group_hash(self._token)

        self._node_id = ""
        self._epoch = ""
        self._latest_seq = 0
        self._records: dict[str, StoredChange] = {}
        self._load_or_init_state()

    @property
    def token(self) -> str:
        return self._token

    @property
    def group_hash(self) -> str:
        return self._group_hash

    @property
    def node_id(self) -> str:
        with self._lock:
            return self._node_id

    @property
    def epoch(self) -> str:
        with self._lock:
            return self._epoch

    @property
    def latest_seq(self) -> int:
        with self._lock:
            return self._latest_seq

    @staticmethod
    def _is_valid_token(token: str) -> bool:
        return bool(token) and all(0x20 <= ord(ch) <= 0x7E for ch in token)

    def _load_or_init_token(self, token_override: str | None) -> str:
        if token_override is not None:
            token = token_override.strip()
            if not token:
                raise ValueError("TOKEN_REQUIRED")
            if not self._is_valid_token(token):
                raise ValueError("INVALID_TOKEN")
            return token
        if self.token_path.is_file():
            existing = self.token_path.read_text(encoding="utf-8-sig").strip()
            if existing:
                if not self._is_valid_token(existing):
                    raise ValueError("INVALID_TOKEN")
                return existing
        generated = "".join(secrets.choice(TOKEN_ALPHABET) for _ in range(TOKEN_LENGTH))
        _atomic_write_text(self.token_path, generated + "\n", mode=0o600)
        self.token_generated = True
        return generated

    def _load_or_init_state(self) -> None:
        if not self.state_path.is_file():
            self._node_id = str(uuid.uuid4())
            self._epoch = str(uuid.uuid4())
            self._latest_seq = 0
            self._records = {}
            self._persist_locked()
            return

        raw_bytes = self.state_path.read_bytes()
        if len(raw_bytes) > MAX_DOC_BYTES:
            raise ValueError("SYNC_DOCUMENT_TOO_LARGE")
        data = json.loads(raw_bytes.decode("utf-8"))
        if not isinstance(data, dict):
            raise ValueError("UNSUPPORTED_SYNC_STATE")
        if data.get("schema") != STATE_SCHEMA or data.get("version") != STATE_VERSION:
            raise ValueError("UNSUPPORTED_SYNC_STATE")

        node_id = data.get("nodeId")
        epoch = data.get("epoch")
        latest_seq = data.get("latestSeq")
        records = data.get("records")
        if not isinstance(node_id, str) or not node_id:
            raise ValueError("UNSUPPORTED_SYNC_STATE")
        if not isinstance(epoch, str) or not epoch:
            raise ValueError("UNSUPPORTED_SYNC_STATE")
        if not _is_exact_int(latest_seq) or latest_seq < 0:
            raise ValueError("UNSUPPORTED_SYNC_STATE")
        if not isinstance(records, list) or len(records) > MAX_RECORDS:
            raise ValueError("SYNC_DOCUMENT_TOO_LARGE")

        loaded: dict[str, StoredChange] = {}
        max_seq = latest_seq
        for item in records:
            if not isinstance(item, dict):
                raise ValueError("UNSUPPORTED_SYNC_STATE")
            seq = item.get("seq")
            origin = item.get("originNodeId", "")
            if not _is_exact_int(seq) or seq < 1:
                raise ValueError("UNSUPPORTED_SYNC_STATE")
            if not isinstance(origin, str) or len(origin) > 128:
                raise ValueError("UNSUPPORTED_SYNC_STATE")
            entry = validate_entry(item.get("entry"))
            eid = entry_id(entry["kind"], entry["scope"], entry["key"])
            if eid in loaded:
                raise ValueError("DUPLICATE_SYNC_RECORD")
            loaded[eid] = StoredChange(seq=seq, entry=entry, origin_node_id=origin)
            if seq > max_seq:
                max_seq = seq

        self._node_id = node_id
        self._epoch = epoch
        self._latest_seq = max_seq
        self._records = loaded

    def _serialize_state(
        self, node_id: str, epoch: str, latest_seq: int, records: dict[str, StoredChange]
    ) -> str:
        ordered = sorted(records.values(), key=lambda rec: rec.seq)
        payload = {
            "schema": STATE_SCHEMA,
            "version": STATE_VERSION,
            "nodeId": node_id,
            "epoch": epoch,
            "latestSeq": latest_seq,
            "records": [
                {
                    "seq": rec.seq,
                    "originNodeId": rec.origin_node_id,
                    "entry": rec.entry,
                }
                for rec in ordered
            ],
        }
        return json.dumps(payload, separators=(",", ":"), ensure_ascii=False, allow_nan=False)

    def _persist_locked(self, serialized: str | None = None) -> None:
        text = (
            serialized
            if serialized is not None
            else self._serialize_state(self._node_id, self._epoch, self._latest_seq, self._records)
        )
        if len(text.encode("utf-8")) > MAX_DOC_BYTES:
            raise ValueError("SYNC_DOCUMENT_TOO_LARGE")
        _atomic_write_text(self.state_path, text, mode=0o600)

    def verify_token(self, candidate: str | None) -> bool:
        if not self._token or not isinstance(candidate, str) or not candidate:
            return False
        return hmac.compare_digest(self._token.encode("utf-8"), candidate.encode("utf-8"))

    def info(self, name: str) -> dict[str, Any]:
        with self._lock:
            return {
                "protocol": PROTOCOL,
                "nodeId": self._node_id,
                "role": "relay",
                "name": name,
                "deviceType": "relay",
                "epoch": self._epoch,
                "latestSeq": self._latest_seq,
                "authRequired": True,
                "groupHash": self._group_hash,
            }

    def changes_since(self, since: int, limit: int = DEFAULT_CHANGES_LIMIT) -> dict[str, Any]:
        if not _is_exact_int(since) or since < 0:
            raise ValueError("INVALID_SINCE")
        if not _is_exact_int(limit) or not (1 <= limit <= MAX_CHANGES_LIMIT):
            raise ValueError("INVALID_LIMIT")
        with self._lock:
            matching = [rec for rec in self._records.values() if rec.seq > since]
            matching.sort(key=lambda rec: rec.seq)
            page = matching[:limit]
            has_more = len(matching) > limit
            next_seq = page[-1].seq if has_more else self._latest_seq
            return {
                "protocol": PROTOCOL,
                "nodeId": self._node_id,
                "epoch": self._epoch,
                "latestSeq": self._latest_seq,
                "nextSeq": next_seq,
                "hasMore": has_more,
                "changes": [{"seq": rec.seq, "entry": _copy_entry(rec.entry)} for rec in page],
            }

    def merge_entries(
        self,
        entries: list[dict[str, Any]],
        from_node_id: str,
        now_ms: int | None = None,
    ) -> dict[str, Any]:
        if not isinstance(entries, list):
            raise ValueError("INVALID_SYNC_ENTRIES")
        if len(entries) > MAX_BATCH:
            raise ValueError("SYNC_BATCH_TOO_LARGE")
        if not isinstance(from_node_id, str) or not (1 <= len(from_node_id) <= 128):
            raise ValueError("INVALID_FROM_NODE_ID")

        validated = [validate_entry(raw) for raw in entries]

        with self._lock:
            staged = dict(self._records)
            new_seq = self._latest_seq
            new_epoch = self._epoch
            accepted = 0
            ignored = 0

            for entry in validated:
                eid = entry_id(entry["kind"], entry["scope"], entry["key"])
                existing = staged.get(eid)
                if existing is None or compare_entries(entry, existing.entry) > 0:
                    new_seq += 1
                    staged[eid] = StoredChange(seq=new_seq, entry=entry, origin_node_id=from_node_id)
                    accepted += 1
                else:
                    ignored += 1

            if accepted > 0:
                serialized = self._serialize_state(self._node_id, new_epoch, new_seq, staged)
                needs_prune = len(staged) > MAX_RECORDS or len(serialized.encode("utf-8")) > MAX_DOC_BYTES
                if needs_prune:
                    current_ms = now_ms if now_ms is not None else int(time.time() * 1000)
                    cutoff_ms = current_ms - TOMBSTONE_PRUNE_AGE_MS
                    prunable = [
                        eid
                        for eid, rec in staged.items()
                        if rec.entry["deleted"] and rec.entry["revision"] < cutoff_ms
                    ]
                    if prunable:
                        for eid in prunable:
                            del staged[eid]
                        new_epoch = str(uuid.uuid4())
                        serialized = self._serialize_state(self._node_id, new_epoch, new_seq, staged)

                if len(staged) > MAX_RECORDS or len(serialized.encode("utf-8")) > MAX_DOC_BYTES:
                    raise ValueError("SYNC_DOCUMENT_TOO_LARGE")

                self._persist_locked(serialized)
                self._records = staged
                self._latest_seq = new_seq
                self._epoch = new_epoch

            return {
                "protocol": PROTOCOL,
                "nodeId": self._node_id,
                "epoch": self._epoch,
                "accepted": accepted,
                "ignored": ignored,
                "latestSeq": self._latest_seq,
            }
