# Hybrid LAN Incremental Playback History Sync Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build hybrid LAN incremental playback history synchronization across TV (`leanback`), Mobile (`mobile`), and a 24/7 Windows pure-Python NSSM relay service, with Relay-first + App-to-App P2P fallback, mandatory random-password authentication, and TV Library-mode compatibility.

**Architecture:** Both the Windows Python relay (`tools/lan-sync-relay/`) and each Android app's embedded `Nano` HTTP server expose the exact same `/lan-sync/v1/*` change-log protocol and UDP `9980` discovery responder. Each node maintains a strictly monotonic local `seq` (incremented only when an incoming or observed record strictly wins deterministic LWW comparison) plus per-target cursors (`epoch`, `lastPulledSeq`, `lastPushedLocalSeq`) and `originNodeId` echo suppression so multi-node Relay + P2P sync converges without infinite loops.

**Tech Stack:** Python 3.10+ stdlib (`http.server`, `socket`, `json`, `hashlib`, `hmac`, `secrets`, `ipaddress`, `unittest`) + Windows NSSM PowerShell scripts; Android Kotlin (new files) + Java (minimal hooks in existing files), Room (`AppDatabase` v39 unchanged), OkHttp, Gson, NanoHTTPD, JUnit4 + OkHttp `MockWebServer`.

**Spec:** `docs/superpowers/specs/2026-12-24-lan-history-sync-design.md`

## Global Constraints

- Work exclusively in isolated worktree `/home/antigravity/songerzj/TV-feat-lan-history-sync` (branch `feat/lan-history-sync`); never dirty the primary `ui/apple-tv-redesign` worktree.
- New Android code MUST be written in Kotlin with 4-space indentation; edits to existing Java files stay in Java.
- Do NOT modify `AppDatabase` version (stays 39) or Room table schemas; persist LAN sync journal/cursors in independent `AtomicFile` storage.
- Do NOT modify existing `SyncDocument.FIELDS`, `SyncMerger`, `WebDavSyncStore`, `WebDavSyncManager`, `SyncDialog`, or `/action?do=sync` behavior; all existing WebDAV tests must remain untouched and passing.
- LAN sync record model (`LanHistoryEntry`) only accepts `kind = "history"` with 11 base fields + 4 optional TV Library fields (`mediaRef` ONLY when `DiscoverMediaKey.parse(mediaRef) != null`, `mediaSeason >= 0`, `mediaEpisode >= 0`, `episodeLabelGenerated`), `MAX_RECORDS = 20_000`, `MAX_DOCUMENT_BYTES = 8 MiB`, `MAX_RECORD_BYTES = 64 KiB`, `POST` body max `1 MiB` and max `500` entries per batch.
- Mandatory authentication: non-empty shared password (`X-Lan-Sync-Token`) verified in constant time; `/info` and UDP `announce` always report `authRequired = true` and `groupHash = SHA256("tv-lan-sync-group\n" + token)[0..15]` (never plaintext token); strict symmetric `groupHash` verification before Pull/Push.
- LAN boundary: all inbound and outbound LAN sync traffic MUST pass `isLocalPeer` (loopback, RFC1918 private, link-local, IPv6 ULA; Python also unwraps IPv4-mapped IPv6 `::ffff:x.x.x.x`), and OkHttp MUST disable HTTP redirects.
- Python relay MUST use Python 3.10+ standard library only (zero third-party pip packages); auto-generate a 12-character unambiguous random password from `abcdefghjkmnpqrstuvwxyz23456789` persisted to `<data-dir>/token.txt` on first run and reused across NSSM restarts.
- UI follows `AGENTS.md`: concise labels, no unnecessary secondary descriptions, localized in `values` (English), `values-zh-rCN`, and `values-zh-rTW`; never show error toasts on automatic background/off-LAN sync failures.
- Test runner note: Python tests run locally via `python3 -m unittest discover -s tools/lan-sync-relay -v`. Android JVM tests/lint/builds run via `./tools/dev.py test` when local SDK 37 + Media3 exist, or via `./tools/dev.py gha test --staged ...` / `./tools/dev.py gha <test|lint|tv|mobile> --wait --json` per `AGENTS.md` when local SDK 37 / Media3 is unavailable.

## Review Focus

1. **Cross-platform canonical JSON & `groupHash` parity (Python vs Kotlin)**: If Python `json.dumps` uses spaces or `\uXXXX` escaping for CJK titles while Kotlin/Gson emits compact raw UTF-8, record fingerprints and tie-breakers diverge across relay and app — pinned with identical UTF-8 CJK vectors in Task 1 (`test_relay.py`) and Task 2 (`LanSyncProtocolTest.kt`).
2. **Stale `mediaSeason`/`mediaEpisode` on Mobile → TV episode handoff**: Mobile updates `vodRemarks` (e.g. `第03集` → `第05集`) without setting `mediaSeason`/`mediaEpisode`; importing onto TV MUST preserve local valid `DiscoverMediaKey` `mediaRef` while clearing stale `mediaSeason`/`mediaEpisode` to `null` when `vodRemarks`/`vodFlag` changed, AND preserving them when only `position` changed — pinned in Task 4 (`LanHistoryStoreTest.kt`).
3. **Device-local `source:<cid>:...` `mediaRef` leakage or hostile remote `mediaRef`**: Local export MUST omit non-`DiscoverMediaKey` `mediaRef`, and inbound HTTP/protocol validation MUST reject non-`DiscoverMediaKey` `mediaRef` with `400` — pinned in Task 1 (`test_relay.py`), Task 2 (`LanSyncProtocolTest.kt`), and Task 4 (`LanHistoryStoreTest.kt`).
4. **IPv4-mapped IPv6 dual-stack sockets & redirect token exfiltration**: Python relay MUST allow `::ffff:192.168.1.50` and deny `::ffff:8.8.8.8` with `403`; Android `LanSyncTransport` MUST refuse `302` redirects without leaking `X-Lan-Sync-Token` and reject non-LAN URLs before any socket open — pinned in Task 1 (`test_relay.py`) and Task 5 (`LanSyncTransportAndProcessTest.kt`).
5. **Hybrid Relay + P2P loop termination, relay recovery, and relay `epoch` reset**: A ↔ B P2P sync during relay outage followed by relay return MUST converge without echo loops, back-fill A's change onto Relay, and auto-recover cleanly if Relay's `state.json` is wiped (`epoch` changes, `latestSeq` resets to `0`) — pinned in Task 3 (`LanSyncCoordinatorTest.kt`).

---

## File Map

| Component | Files | Responsibility |
| --- | --- | --- |
| Windows Python Relay | `tools/lan-sync-relay/relay_store.py`, `relay_server.py`, `lan_sync_relay.py`, `test_relay.py`, `install-nssm.ps1`, `uninstall-nssm.ps1`, `README.md` | Pure-stdlib 24/7 relay store, token generation, HTTP `/lan-sync/v1/*`, UDP `9980` discovery, NSSM & firewall scripts |
| Android Protocol & Journal | `app/src/main/java/com/fongmi/android/tv/sync/lan/LanHistoryEntry.kt`, `LanSyncProtocol.kt`, `LanSyncJournal.kt` | 15-field validated history record, canonical JSON, wire DTOs, `groupHash`/token auth, local change log & per-peer cursors (`AtomicFile`) |
| Android Coordinator | `app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncCoordinator.kt` | Pure-JVM Preflight + Pull-Then-Push engine and Relay-first + P2P-fallback scheduler |
| Android Settings & Store | `app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncSettings.kt`, `LanHistoryStore.kt` | `lan-sync` prefs, LAN URL validator, Room transactional snapshot/apply with TV Library field guards |
| Android Transport, Discovery & P2P Server | `app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncTransport.kt`, `LanSyncDiscovery.kt`, `app/src/main/java/com/fongmi/android/tv/server/process/LanSyncProcess.kt`, `Nano.java` | OkHttp LAN client, UDP `9980` scan/responder, `Nano` `/lan-sync/v1/*` P2P endpoint |
| Android Manager & Lifecycle Hooks | `app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncManager.kt`, `App.java`, `VodHistoryPolicy.java`, `VodConfig.java`, `HomeActivity.java`, `WatchHistoryActivity.java`, mobile `HistoryActivity.java`, `HistoryAdapter.java` | Single-threaded debounce/throttle/backoff coordinator and automatic playback/delete/lifecycle/config hooks |
| UI, Localization & Docs | `LanSyncDialog.kt`, `values*/lan_sync.xml`, `JetStreamSettingView.kt`, `SettingActivity.java`, `fragment_setting.xml`, `SettingFragment.java`, `docs/lan-history-sync.md` | Shared TV/Mobile config & scan dialog, settings entries, EN/zh-CN/zh-TW strings, user documentation |

---

### Task 1: Windows Pure-Python 24/7 Relay Service & NSSM Scripts

**Files:**
- Create: `tools/lan-sync-relay/relay_store.py`
- Create: `tools/lan-sync-relay/relay_server.py`
- Create: `tools/lan-sync-relay/lan_sync_relay.py`
- Create: `tools/lan-sync-relay/test_relay.py`
- Create: `tools/lan-sync-relay/install-nssm.ps1`
- Create: `tools/lan-sync-relay/uninstall-nssm.ps1`
- Create: `tools/lan-sync-relay/README.md`

**Interfaces:**
- Consumes: Python 3.10+ stdlib only.
- Produces:
  - Wire contract (shared verbatim with Android Tasks 2 & 5):
    - `group_hash(token: str) -> str`: lowercase 16-hex prefix of `SHA256("tv-lan-sync-group\n" + token)`.
    - `canonical_json(obj) -> str`: compact sorted-key JSON with `separators=(",", ":")`, `ensure_ascii=False`.
    - `entry_id(kind: str, scope: str, key: str) -> str`: 64-hex `SHA256(f"{kind}\n{scope}\n{key}")`.
    - `is_local_peer(ip_str: str) -> bool`: unwraps IPv4-mapped IPv6, allows loopback / RFC1918 private / link-local / IPv6 ULA (`fc00::/7`).
    - `RelayStore(data_dir: Path, token_override: str | None = None)` with `info(name: str) -> dict`, `changes_since(since: int, limit: int = 200) -> dict`, `merge_entries(entries: list[dict], from_node_id: str) -> dict`, `verify_token(candidate: str | None) -> bool`.
    - HTTP endpoints on `RelayHttpServer`: `GET /lan-sync/v1/info`, `GET /lan-sync/v1/history/changes?since=&limit=`, `POST /lan-sync/v1/history/changes`.
    - UDP responder `DiscoveryResponder`: listens on `discover_port` (default `9980`), responds to `{"magic":"tv-lan-sync","protocol":1,"type":"discover",...}` with `{"magic":"tv-lan-sync","protocol":1,"type":"announce",...}` via unicast to sender address.

- [ ] **Step 1: Write failing tests in `tools/lan-sync-relay/test_relay.py`**

```python
import hashlib, json, socket, tempfile, threading, unittest, urllib.error, urllib.request
from pathlib import Path
from relay_store import (
    TOKEN_ALPHABET, RelayStore, canonical_json, entry_id, group_hash, is_local_peer,
)
from relay_server import DiscoveryResponder, RelayHttpServer

class RelayTests(unittest.TestCase):
    def test_cross_platform_vectors(self):
        # Fixed parity vectors mirrored verbatim in Android LanSyncProtocolTest.
        self.assertEqual(group_hash("ab3k9xqp4mtz"), hashlib.sha256(b"tv-lan-sync-group\nab3k9xqp4mtz").hexdigest()[:16])
        self.assertEqual(canonical_json({"vodName": "测试剧集", "position": 1200, "a": True}), '{"a":true,"position":1200,"vodName":"测试剧集"}')
        scope = hashlib.sha256(b"0\nhttps://example.com/sub.json").hexdigest()
        self.assertEqual(entry_id("history", scope, "site@@@100"), hashlib.sha256(f"history\n{scope}\nsite@@@100".encode()).hexdigest())

    def test_auto_token_generation_and_persistence_across_restart(self):
        with tempfile.TemporaryDirectory() as tmp:
            store1 = RelayStore(Path(tmp))
            self.assertEqual(len(store1.token), 12)
            self.assertTrue(all(ch in TOKEN_ALPHABET for ch in store1.token))
            self.assertTrue((Path(tmp) / "token.txt").is_file())
            store2 = RelayStore(Path(tmp))
            self.assertEqual(store1.token, store2.token)
            self.assertEqual(store1.node_id, store2.node_id)
            self.assertEqual(store1.epoch, store2.epoch)

    def test_is_local_peer_and_ipv4_mapped_ipv6(self):
        for ok in ["127.0.0.1", "192.168.1.50", "10.0.0.5", "172.16.0.9", "169.254.1.2", "::1", "fd12:3456::1", "::ffff:192.168.1.50"]:
            self.assertTrue(is_local_peer(ok), ok)
        for bad in ["8.8.8.8", "1.1.1.1", "2606:4700::1", "::ffff:8.8.8.8", "not-an-ip", ""]:
            self.assertFalse(is_local_peer(bad), bad)

    def test_validation_rejects_bad_kind_and_non_portable_media_ref(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            scope = hashlib.sha256(b"0\nhttps://example.com/sub.json").hexdigest()
            base_val = {"vodName": "剧", "createTime": 100, "position": 50, "duration": 1000}
            with self.assertRaises(ValueError):
                store.merge_entries([{"kind": "keep", "scope": scope, "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": base_val}], "d1")
            bad_ref = dict(base_val, mediaRef="source:1:site:100")
            with self.assertRaises(ValueError):
                store.merge_entries([{"kind": "history", "scope": scope, "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": bad_ref}], "d1")
            good_ref = dict(base_val, mediaRef="tmdb:tv:12345", mediaSeason=1, mediaEpisode=5, episodeLabelGenerated=False)
            res = store.merge_entries([{"kind": "history", "scope": scope, "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": good_ref}], "d1")
            self.assertEqual((res["accepted"], res["ignored"], res["latestSeq"]), (1, 0, 1))

    def test_idempotent_merge_pagination_tombstone_and_persistence(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            scope = hashlib.sha256(b"0\nhttps://example.com/sub.json").hexdigest()
            e1 = {"kind": "history", "scope": scope, "key": "s@@@1", "revision": 100, "device": "a", "deleted": False, "value": {"vodName": "A", "createTime": 100, "position": 10, "duration": 100}}
            e2 = {"kind": "history", "scope": scope, "key": "s@@@2", "revision": 101, "device": "a", "deleted": False, "value": {"vodName": "B", "createTime": 101, "position": 20, "duration": 100}}
            self.assertEqual(store.merge_entries([e1, e2], "a")["latestSeq"], 2)
            # Re-submitting identical or older entries must NOT advance seq.
            older = dict(e1, revision=99)
            res_dup = store.merge_entries([e1, older], "b")
            self.assertEqual((res_dup["accepted"], res_dup["ignored"], res_dup["latestSeq"]), (0, 2, 2))
            # Tombstone wins on higher revision and clears value.
            tomb = {"kind": "history", "scope": scope, "key": "s@@@1", "revision": 200, "device": "b", "deleted": True, "value": {}}
            self.assertEqual(store.merge_entries([tomb], "b")["latestSeq"], 3)
            page1 = store.changes_since(0, limit=1)
            self.assertEqual((len(page1["changes"]), page1["nextSeq"], page1["hasMore"]), (1, 2, True))
            page2 = store.changes_since(page1["nextSeq"], limit=10)
            self.assertEqual((len(page2["changes"]), page2["nextSeq"], page2["hasMore"]), (1, 3, False))
            self.assertTrue(page2["changes"][0]["entry"]["deleted"])
            # Reload from disk preserves seq & records.
            reloaded = RelayStore(Path(tmp), token_override="secret123456")
            self.assertEqual(reloaded.changes_since(0, limit=10)["latestSeq"], 3)

    def test_http_endpoints_auth_bounds_and_udp_discovery(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            srv = RelayHttpServer(("127.0.0.1", 0), store, name="Home-PC")
            port = srv.server_address[1]
            t = threading.Thread(target=srv.serve_forever, daemon=True)
            t.start()
            udp = DiscoveryResponder(0, store, name="Home-PC", http_port=port)
            udp.start()
            try:
                with urllib.request.urlopen(f"http://127.0.0.1:{port}/lan-sync/v1/info") as r:
                    info = json.loads(r.read())
                self.assertTrue(info["authRequired"])
                self.assertEqual(info["groupHash"], group_hash("secret123456"))
                self.assertEqual(info["role"], "relay")
                # Missing token -> 401
                with self.assertRaises(urllib.error.HTTPError) as ctx:
                    urllib.request.urlopen(f"http://127.0.0.1:{port}/lan-sync/v1/history/changes?since=0")
                self.assertEqual(ctx.exception.code, 401)
                # Oversized POST -> 413
                req = urllib.request.Request(
                    f"http://127.0.0.1:{port}/lan-sync/v1/history/changes",
                    data=b"x" * (1024 * 1024 + 10),
                    headers={"Content-Type": "application/json", "X-Lan-Sync-Token": "secret123456"},
                    method="POST",
                )
                with self.assertRaises(urllib.error.HTTPError) as ctx2:
                    urllib.request.urlopen(req)
                self.assertEqual(ctx2.exception.code, 413)
                # UDP discover -> announce
                probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                probe.settimeout(2.0)
                probe.sendto(json.dumps({"magic": "tv-lan-sync", "protocol": 1, "type": "discover", "fromNodeId": "peer1", "groupHash": group_hash("secret123456")}).encode(), ("127.0.0.1", udp.port))
                raw, _ = probe.recvfrom(2048)
                probe.close()
                ann = json.loads(raw)
                self.assertEqual((ann["type"], ann["httpPort"], ann["role"], ann["authRequired"]), ("announce", port, "relay", True))
            finally:
                udp.stop()
                srv.shutdown()
                srv.server_close()
```

- [ ] **Step 2: Run test to verify it fails**

Run: `python3 -m unittest discover -s tools/lan-sync-relay -v`
Expected: FAIL with `ModuleNotFoundError: No module named 'relay_store'`

- [ ] **Step 3: Implement `relay_store.py`, `relay_server.py`, `lan_sync_relay.py`, NSSM scripts, and `README.md`**

- `tools/lan-sync-relay/relay_store.py`:
  - Constants: `TOKEN_ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"`, `TOKEN_LENGTH = 12`, `MAX_RECORDS = 20_000`, `MAX_DOC_BYTES = 8 * 1024 * 1024`, `MAX_RECORD_BYTES = 64 * 1024`, `MAX_POST_BYTES = 1024 * 1024`, `MAX_BATCH = 500`, `TOMBSTONE_PRUNE_AGE_MS = 90 * 24 * 3600 * 1000`.
  - Exact 15 allowed history fields and strict validation (`scope` 64-hex, `key` 1..8192, `device` <= 128, `0 <= revision < 2**63 - 1`, `deleted` requires `{}`; non-deleted requires integer `createTime`, `position`, `duration`; optional int `opening`, `ending`, `mediaSeason >= 0`, `mediaEpisode >= 0`; optional bool `episodeLabelGenerated`; optional portable HTTP(S) `vodPic` without credentials/token params; optional `mediaRef` matching `^tmdb:(movie|tv):[1-9][0-9]*$`).
  - Deterministic compare `(revision, device, deleted, canonical_json(value))`.
  - Thread-safe `RelayStore` using `threading.RLock`, atomic temp-file + `flush` + `os.fsync` + `os.replace` for `state.json` and `token.txt`; auto-prunes >90-day tombstones and rotates `epoch` only if `MAX_RECORDS` would be exceeded.
- `tools/lan-sync-relay/relay_server.py`:
  - `RelayHttpServer(ThreadingHTTPServer)` with `is_local_peer(client_address[0])` guard (403 on non-LAN), `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`, `GET /lan-sync/v1/info`, authenticated `GET` & bounded `POST` `/lan-sync/v1/history/changes` (`Content-Length` required, `413` if `> 1 MiB`, `415` if not `application/json`, `400` on validation errors, `401` on bad/missing `X-Lan-Sync-Token`).
  - `DiscoveryResponder`: UDP daemon thread on `discover_port` (no-op if `0`), ignores non-local peers and invalid packets, unicasts `announce` back to sender.
- `tools/lan-sync-relay/lan_sync_relay.py`:
  - CLI (`--host`, `--port`, `--discover-port`, `--data-dir`, `--name`, `--token`, `--show-token`) with `TV_LAN_SYNC_*` env fallbacks, unbuffered logging (never prints plaintext token on normal requests; prints `token.txt` path on startup), graceful `SIGINT`/`SIGTERM` shutdown.
- `tools/lan-sync-relay/install-nssm.ps1`, `uninstall-nssm.ps1`, `README.md`:
  - Register `TVLanSyncRelay` via NSSM with `python.exe -u lan_sync_relay.py --data-dir ...`, stdout/stderr log rotation, auto-start & restart on failure, Windows Firewall Private-profile TCP `9979` + UDP `9980` rules, and prints path to `token.txt`.

- [ ] **Step 4: Run test to verify it passes**

Run: `python3 -m unittest discover -s tools/lan-sync-relay -v`
Expected: PASS (all tests OK)

- [ ] **Step 5: Commit**

```bash
git add tools/lan-sync-relay
git commit -m "Add pure-Python Windows LAN history sync relay and NSSM scripts"
```

---

### Task 2: Android LAN History Entry, Wire Protocol & Atomic Journal

**Files:**
- Create: `app/src/main/java/com/fongmi/android/tv/sync/lan/LanHistoryEntry.kt`
- Create: `app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncProtocol.kt`
- Create: `app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncJournal.kt`
- Test: `app/src/test/java/com/fongmi/android/tv/sync/lan/LanSyncProtocolTest.kt`

**Interfaces:**
- Consumes: `SyncDocument.scope(Int, String)`, `SyncDocument.hash(String)`, `SyncDocument.canonical(JsonElement)`, `SyncDocument.portableSubscription(String)`, `DiscoverMediaKey.parse(String?)`.
- Produces:
  - `LanHistoryEntry(scope: String, key: String, revision: Long, device: String, deleted: Boolean, value: JsonObject)` with `kind = "history"`, `id(): String`, `fingerprint(): String`, `changed(revision: Long, device: String): LanHistoryEntry`, `tombstone(revision: Long, device: String): LanHistoryEntry`, `toJson(): JsonObject`, `companion object { fun fromJson(obj: JsonObject): LanHistoryEntry; fun compare(a: LanHistoryEntry, b: LanHistoryEntry): Int; fun isPortableMediaRef(value: String?): Boolean }`.
  - `LanSyncProtocol`:
    - Constants: `PROTOCOL = 1`, `DEFAULT_RELAY_PORT = 9979`, `DEFAULT_DISCOVERY_PORT = 9980`, `MAX_RECORDS = 20_000`, `MAX_DOCUMENT_BYTES = 8 * 1024 * 1024`, `MAX_POST_BYTES = 1024 * 1024`, `MAX_BATCH = 500`, `HEADER_TOKEN = "X-Lan-Sync-Token"`, `DISCOVERY_MAGIC = "tv-lan-sync"`.
    - `fun groupHash(token: String): String` (empty if token blank; otherwise 16-hex prefix of `SHA256("tv-lan-sync-group\n" + token)`).
    - `fun tokenMatches(expected: String, candidate: String?): Boolean` (constant-time `MessageDigest.isEqual`, false if expected blank).
    - Data classes + `encode`/`decode`: `NodeInfo`, `SequencedChange(seq: Long, entry: LanHistoryEntry)`, `ChangesPage`, `PushRequest`, `PushResponse`, `DiscoveryPacket`.
  - `LanSyncJournal`:
    - `data class StoredChange(val seq: Long, val entry: LanHistoryEntry, val originNodeId: String)`
    - `data class PeerCursor(val epoch: String, val lastPulledSeq: Long, val lastPushedLocalSeq: Long)`
    - `class State(var epoch: String, var latestSeq: Long, var clock: Long, val changes: MutableMap<String, StoredChange>, val observed: MutableMap<String, String>, val peers: MutableMap<String, PeerCursor>)` with `encode(): String`, `companion object { fun decode(text: String): State; fun empty(): State }`, `observeLocal(local: Map<String, LanHistoryEntry>, selfNodeId: String, now: Long): Int`, `applyRemoteWinning(incoming: List<LanHistoryEntry>, fromNodeId: String): List<LanHistoryEntry>`, `acknowledge(after: Map<String, LanHistoryEntry>, settled: Set<String>)`, `changesSince(since: Long, limit: Int): ChangesPage`, `pendingPushFor(targetNodeId: String, cursor: PeerCursor): List<StoredChange>`.
    - `interface Store { fun read(): State; fun write(state: State) }` + `fun atomicFileStore(file: File): Store`.

- [ ] **Step 1: Write failing tests in `app/src/test/java/com/fongmi/android/tv/sync/lan/LanSyncProtocolTest.kt`**

```kotlin
class LanSyncProtocolTest {
    @Test fun matchesCrossPlatformCanonicalAndGroupHashVectors() {
        assertEquals(SyncDocument.hash("tv-lan-sync-group\nab3k9xqp4mtz").substring(0, 16), LanSyncProtocol.groupHash("ab3k9xqp4mtz"))
        val value = JsonObject().apply { addProperty("vodName", "测试剧集"); addProperty("position", 1200); addProperty("a", true) }
        assertEquals("{\"a\":true,\"position\":1200,\"vodName\":\"测试剧集\"}", SyncDocument.canonical(value))
    }

    @Test fun validatesLibraryFieldsAndRejectsNonPortableMediaRefAndNonHistoryKind() {
        val scope = SyncDocument.scope(0, "https://example.com/sub.json")
        val valid = JsonObject().apply {
            addProperty("vodName", "剧"); addProperty("createTime", 100L); addProperty("position", 50L); addProperty("duration", 1000L)
            addProperty("mediaRef", "tmdb:tv:12345"); addProperty("mediaSeason", 1); addProperty("mediaEpisode", 5); addProperty("episodeLabelGenerated", false)
        }
        val entry = LanHistoryEntry(scope, "s@@@1", 10L, "d1", false, valid)
        assertEquals(entry.fingerprint(), LanHistoryEntry.fromJson(entry.toJson()).fingerprint())
        val badRef = JsonObject().apply {
            addProperty("vodName", "剧"); addProperty("createTime", 100L); addProperty("position", 50L); addProperty("duration", 1000L)
            addProperty("mediaRef", "source:1:site:100")
        }
        assertThrows(IllegalArgumentException::class.java) { LanHistoryEntry(scope, "s@@@1", 10L, "d1", false, badRef) }
        val badKind = entry.toJson().apply { addProperty("kind", "keep") }
        assertThrows(IllegalArgumentException::class.java) { LanHistoryEntry.fromJson(badKind) }
    }

    @Test fun tokenMatchesUsesConstantTimeAndRejectsBlank() {
        assertTrue(LanSyncProtocol.tokenMatches("ab3k9xqp4mtz", "ab3k9xqp4mtz"))
        assertFalse(LanSyncProtocol.tokenMatches("ab3k9xqp4mtz", "wrong"))
        assertFalse(LanSyncProtocol.tokenMatches("", ""))
    }

    @Test fun journalTracksLocalSeqOriginSuppressionAndRoundTrips() {
        val scope = SyncDocument.scope(0, "https://example.com/sub.json")
        val state = LanSyncJournal.State.empty()
        val local = LanHistoryEntry(scope, "s@@@1", 100L, "", false, historyJson("A", 100L, 10L, 100L))
        state.observeLocal(mapOf(local.id() to local), "node-a", 1000L)
        assertEquals(1L, state.latestSeq)
        // Remote winning record from peer-b is recorded with originNodeId = "peer-b" and suppressed when pushing back to peer-b, but NOT when pushing to relay.
        val remote = LanHistoryEntry(scope, "s@@@2", 2000L, "node-b", false, historyJson("B", 2000L, 50L, 100L))
        val winners = state.applyRemoteWinning(listOf(remote), "peer-b")
        assertEquals(1, winners.size)
        assertEquals(2L, state.latestSeq)
        // Re-applying identical entry does NOT bump seq.
        assertTrue(state.applyRemoteWinning(listOf(remote), "peer-b").isEmpty())
        assertEquals(2L, state.latestSeq)
        assertTrue(state.pendingPushFor("peer-b", LanSyncJournal.PeerCursor("e", 0L, 1L)).isEmpty())
        assertEquals(1, state.pendingPushFor("relay-1", LanSyncJournal.PeerCursor("e", 0L, 1L)).size)
        val decoded = LanSyncJournal.State.decode(state.encode())
        assertEquals(state.latestSeq, decoded.latestSeq)
        assertEquals(state.epoch, decoded.epoch)
        assertEquals("peer-b", decoded.changes[remote.id()]?.originNodeId)
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./tools/dev.py test` (or via `./tools/dev.py gha test --staged ...` if local SDK 37 is absent; verify compilation failure on missing classes first).
Expected: FAIL (unresolved `LanHistoryEntry`, `LanSyncProtocol`, `LanSyncJournal`).

- [ ] **Step 3: Implement `LanHistoryEntry.kt`, `LanSyncProtocol.kt`, and `LanSyncJournal.kt`**

- Validate all 15 fields strictly (matching Task 1's Python validation rules byte-for-byte, including `DiscoverMediaKey.parse` for `mediaRef`, non-negative exact integers for `mediaSeason`/`mediaEpisode`, boolean `episodeLabelGenerated`, portable HTTP(S) `vodPic`).
- In `LanSyncJournal.State.observeLocal`: on first-ever observation of an existing local record (`previous == null && !changes.containsKey(id)`), preserve `item.revision` when `> 0` so a freshly enabled device does not overwrite another device's newer progress; deletions only emit tombstones for IDs previously present in `observed`.
- In `LanSyncJournal.State.applyRemoteWinning`: only overwrite and increment `latestSeq` when `existing == null || LanHistoryEntry.compare(incoming, existing.entry) > 0`; bump `clock = max(clock, incoming.revision)`. If `changes.size > MAX_RECORDS`, prune tombstones older than 90 days and rotate `epoch`.

- [ ] **Step 4: Run tests to verify pass**

Run: `./gradlew :app:testLeanbackArm64_v8aDebugUnitTest --tests "com.fongmi.android.tv.sync.lan.LanSyncProtocolTest"` (or `./tools/dev.py gha test ...`).
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/fongmi/android/tv/sync/lan/LanHistoryEntry.kt \
        app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncProtocol.kt \
        app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncJournal.kt \
        app/src/test/java/com/fongmi/android/tv/sync/lan/LanSyncProtocolTest.kt
git commit -m "Add Android LAN history entry, wire protocol, and atomic journal"
```

---

### Task 3: Android Hybrid Sync Coordinator (Preflight, Pull-Then-Push, Relay-First + P2P Fallback)

**Files:**
- Create: `app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncCoordinator.kt`
- Test: `app/src/test/java/com/fongmi/android/tv/sync/lan/LanSyncCoordinatorTest.kt`

**Interfaces:**
- Consumes: `LanHistoryEntry`, `LanSyncProtocol`, `LanSyncJournal` (Task 2).
- Produces:
  - `LanSyncCoordinator`:
    - `interface LocalStore { fun snapshot(): Snapshot; fun apply(winners: List<LanHistoryEntry>, before: Snapshot): Applied }`
    - `data class Snapshot(val entries: Map<String, LanHistoryEntry>, val fingerprints: Map<String, String>)`
    - `data class Applied(val after: Snapshot, val settled: Set<String>, val updated: Int, val deleted: Int, val skipped: Int)`
    - `interface RemoteClient { fun info(baseUrl: String): NodeInfo; fun pull(baseUrl: String, since: Long, limit: Int, token: String): ChangesPage; fun push(baseUrl: String, request: PushRequest, token: String): PushResponse }`
    - `data class Target(val baseUrl: String, val role: String, val nodeId: String = "")`
    - `enum class Mode { RELAY, P2P }`
    - `data class SyncOutcome(val mode: Mode, val targetNodeId: String, val targetName: String, val updated: Int, val deleted: Int, val skipped: Int, val pushed: Int)`
    - `class Failure(val code: String, message: String = code) : IOException(message)` (codes: `SYNC_NOT_ENABLED`, `TOKEN_REQUIRED`, `AUTH_MISMATCH`, `UNAUTHORIZED`, `PROTOCOL_MISMATCH`, `SELF_TARGET`, `NO_REACHABLE_TARGET`, `SYNC_CANCELED`, `LOCAL_STORE_ERROR`).
    - `fun syncTarget(store: LocalStore, journal: LanSyncJournal.Store, client: RemoteClient, target: Target, selfNodeId: String, token: String, now: Long): SyncOutcome`
    - `fun syncHybrid(store: LocalStore, journal: LanSyncJournal.Store, client: RemoteClient, relayUrls: List<String>, peerUrls: List<String>, allowP2pFallback: Boolean, selfNodeId: String, token: String, now: Long): SyncOutcome` (tries `relayUrls` first; on first relay success stops immediately; only if all relays fail or none exist and `allowP2pFallback`, syncs up to 3 reachable `peerUrls`, aggregating `updated`/`deleted`/`skipped`/`pushed`; surfaces `AUTH_MISMATCH`/`UNAUTHORIZED` if a configured relay explicitly rejected credentials instead of masking it silently unless a peer succeeds — wait: if configured relay returns `AUTH_MISMATCH` or `UNAUTHORIZED`, fail immediately with that code so the user fixes their password!).

- [ ] **Step 1: Write failing tests in `app/src/test/java/com/fongmi/android/tv/sync/lan/LanSyncCoordinatorTest.kt`**

```kotlin
class LanSyncCoordinatorTest {
    @Test fun preflightRejectsGroupHashMismatchAndAuthDisabled() {
        val wrongHashRemote = fakeRemote(groupHash = LanSyncProtocol.groupHash("other-token"), authRequired = true)
        val e1 = assertThrows(LanSyncCoordinator.Failure::class.java) {
            LanSyncCoordinator.syncTarget(fakeStore(), memoryJournal(), wrongHashRemote, Target("http://192.168.1.2:9979", "relay"), "self", "secret123456", 1000L)
        }
        assertEquals("AUTH_MISMATCH", e1.code)
        val openRemote = fakeRemote(groupHash = LanSyncProtocol.groupHash("secret123456"), authRequired = false)
        val e2 = assertThrows(LanSyncCoordinator.Failure::class.java) {
            LanSyncCoordinator.syncTarget(fakeStore(), memoryJournal(), openRemote, Target("http://192.168.1.2:9979", "relay"), "self", "secret123456", 1000L)
        }
        assertEquals("AUTH_MISMATCH", e2.code)
        assertEquals(0, wrongHashRemote.pullCalls + wrongHashRemote.pushCalls)
    }

    @Test fun noOpRoundPerformsZeroPullAndZeroPushRequests() {
        // After an initial sync brings cursor.lastPulledSeq == info.latestSeq and local has no edits,
        // a second syncTarget call performs 0 pull() and 0 push() RPCs.
        val outcome = LanSyncCoordinator.syncTarget(store, journal, remote, target, "self", "secret123456", 2000L)
        assertEquals(0, outcome.updated + outcome.deleted + outcome.pushed)
        assertEquals(0, remote.pullCallsSinceReset)
        assertEquals(0, remote.pushCallsSinceReset)
    }

    @Test fun incrementalPullPushAdvancesCursorsAndPreservesConcurrentLocalEdits() {
        // Local row changes mid-flight between snapshot() and apply(): skipped == 1, local newer edit survives,
        // and the next sync round pushes the newer local edit to remote.
        assertEquals(1, firstOutcome.skipped)
        assertEquals(1, secondOutcome.pushed)
        assertEquals(999L, remote.entry("s@@@1")!!.value.get("position").asLong)
    }

    @Test fun epochChangeResetsCursorsAndReconvergesWithoutDataLoss() {
        // After syncing record A (relay seq=1), wipe relay storage (new epoch, latestSeq=0).
        // Next syncTarget detects epoch change, resets cursors to 0, and re-pushes record A so relay has it again.
        assertEquals(1, recoveredOutcome.pushed)
        assertNotNull(relay.entry("s@@@1"))
    }

    @Test fun offlineDeletionPropagatesTombstoneAndEmptyDeviceDoesNotDeleteRemote() {
        // 1. Fresh empty device B pulls record A from relay -> B gets A, relay keeps A (not deleted).
        // 2. Device A deletes record A offline -> syncs -> tombstone pushed -> B pulls tombstone -> deleted == 1.
        assertEquals(1, bFirstPull.updated)
        assertEquals(1, bAfterDelete.deleted)
        assertTrue(relay.entry("s@@@1")!!.deleted)
    }

    @Test fun hybridFallsBackToP2pWhenRelayDownThenBackfillsRelayOnRecoveryWithoutEchoLoop() {
        // 1. Relay offline -> A edits s@@@1, syncHybrid falls back to Peer B (Mode.P2P) -> B receives s@@@1 (origin = A).
        // 2. B syncs back with A -> 0 pushed, seq unchanged on both (no echo loop).
        // 3. Relay comes online -> B syncHybrid hits Relay (Mode.RELAY) -> Relay receives s@@@1 (B's origin A != Relay).
        // 4. A syncs with Relay -> 0 pushed, 0 updated, A.latestSeq unchanged.
        assertEquals(LanSyncCoordinator.Mode.P2P, aToB.mode)
        assertEquals(0, bToA.pushed)
        assertEquals(LanSyncCoordinator.Mode.RELAY, bToRelay.mode)
        assertNotNull(relay.entry("s@@@1"))
        assertEquals(0, aToRelay.pushed + aToRelay.updated)
    }

    @Test fun relayAuthFailureStopsImmediatelyWithoutMaskingAsUnreachable() {
        val err = assertThrows(LanSyncCoordinator.Failure::class.java) {
            LanSyncCoordinator.syncHybrid(store, journal, client, listOf("http://192.168.1.10:9979"), listOf("http://192.168.1.20:9978"), true, "self", "wrong-pass", 1000L)
        }
        assertEquals("AUTH_MISMATCH", err.code)
        assertEquals(0, peer.infoCalls)
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testLeanbackArm64_v8aDebugUnitTest --tests "com.fongmi.android.tv.sync.lan.LanSyncCoordinatorTest"` (or GHA equivalent).
Expected: FAIL (missing `LanSyncCoordinator`).

- [ ] **Step 3: Implement `LanSyncCoordinator.kt`**

- Implement `syncTarget` following Spec Section 5.5 verbatim: Preflight `/info` (validate `protocol == 1`, `nodeId != selfNodeId`, `authRequired == true`, `groupHash == expectedGroupHash`) -> Observe & write journal -> Epoch/seq reset check -> Paginated Pull (skipped if `cursor.lastPulledSeq == info.latestSeq`) -> Apply winning remote entries to `LocalStore` & acknowledge settled rows -> Batched Push (skipped if pending list empty; batch size 200; advance `cursor.lastPushedLocalSeq` per batch and persist).
- Implement `syncHybrid`: Relay-first, short-circuit on relay success; stop immediately on `AUTH_MISMATCH`/`UNAUTHORIZED` from configured relay; otherwise if `allowP2pFallback`, try up to 3 discovered peer URLs (`maxPeers = 3`) and aggregate results.

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :app:testLeanbackArm64_v8aDebugUnitTest --tests "com.fongmi.android.tv.sync.lan.LanSyncCoordinatorTest"`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncCoordinator.kt \
        app/src/test/java/com/fongmi/android/tv/sync/lan/LanSyncCoordinatorTest.kt
git commit -m "Add hybrid Relay-first and P2P-fallback LAN sync coordinator"
```

---

### Task 4: Android LAN Sync Settings & Room History Store (with TV Library Guards)

**Files:**
- Create: `app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncSettings.kt`
- Create: `app/src/main/java/com/fongmi/android/tv/sync/lan/LanHistoryStore.kt`
- Test: `app/src/test/java/com/fongmi/android/tv/sync/lan/LanHistoryStoreTest.kt`

**Interfaces:**
- Consumes: `LanHistoryEntry`, `LanSyncCoordinator.LocalStore`/`Snapshot`/`Applied`, `DiagnosticManager.isLocalPeer`, `AppDatabase`, `History`, `Config`, `DiscoverMediaKey.parse`.
- Produces:
  - `LanSyncSettings`:
    - `data class Options(val enabled: Boolean, val relayUrl: String, val token: String, val allowP2pFallback: Boolean)` with `isValid(): Boolean`, `groupHash(): String`, `fingerprint(): String`.
    - `data class LastStatus(val timeMs: Long, val mode: String, val targetName: String, val updated: Int, val deleted: Int, val skipped: Int, val errorCode: String)`
    - `fun get(): Options`, `fun save(options: Options)`, `fun nodeId(): String` (reuses `webdav-sync` `device` UUID if present, else generates and persists in `lan-sync` prefs), `fun lastStatus(): LastStatus`, `fun recordSuccess(outcome: LanSyncCoordinator.SyncOutcome, now: Long)`, `fun recordError(code: String, now: Long)`, `fun cachedRelayUrl(): String`, `fun updateCachedRelayUrl(url: String)`, `fun normalizeRelayUrl(raw: String): String` (empty allowed; non-empty MUST be `http://<local-ip>:<1..65535>` with no userinfo/query/fragment/path, default port `9979` if omitted).
  - `LanHistoryStore(db: AppDatabase, allowed: () -> Boolean) : LanSyncCoordinator.LocalStore`:
    - Pure JVM-testable helper object `LanHistoryMapper`:
      - `fun toEntry(history: History, scope: String): LanHistoryEntry` (omits non-portable `vodPic` and omits `mediaRef` unless `DiscoverMediaKey.parse(history.mediaRef) != null`).
      - `fun mergeIntoLocal(entry: LanHistoryEntry, local: History?, cid: Int): History` (overlays fields, resets `episodeUrl = ""`, preserves local `speed`/`scale`/`revSort`/`revPlay`; preserves local portable `mediaRef` if incoming omits it; if incoming omits `mediaSeason`/`mediaEpisode` and `vodRemarks` or `vodFlag` changed relative to `local`, clears `mediaSeason = null` and `mediaEpisode = null`; if only `position` changed in same episode, preserves local `mediaSeason`/`mediaEpisode`).

- [ ] **Step 1: Write failing tests in `app/src/test/java/com/fongmi/android/tv/sync/lan/LanHistoryStoreTest.kt`**

```kotlin
class LanHistoryStoreTest {
    @Test fun normalizeRelayUrlAcceptsLocalHttpAndRejectsPublicOrHttpsOrCreds() {
        assertEquals("", LanSyncSettings.normalizeRelayUrl("   "))
        assertEquals("http://192.168.1.10:9979", LanSyncSettings.normalizeRelayUrl("192.168.1.10"))
        assertEquals("http://192.168.1.10:9981", LanSyncSettings.normalizeRelayUrl("http://192.168.1.10:9981/"))
        assertThrows(IllegalArgumentException::class.java) { LanSyncSettings.normalizeRelayUrl("http://8.8.8.8:9979") }
        assertThrows(IllegalArgumentException::class.java) { LanSyncSettings.normalizeRelayUrl("https://192.168.1.10:9979") }
        assertThrows(IllegalArgumentException::class.java) { LanSyncSettings.normalizeRelayUrl("http://u:p@192.168.1.10:9979") }
    }

    @Test fun exportStripsDeviceLocalMediaRefAndNonPortablePoster() {
        val h = History().apply {
            key = "s@@@1"; vodName = "剧"; vodPic = "https://a:b@img.test/p.jpg"; vodFlag = "f1"; vodRemarks = "第1集"
            createTime = 100L; position = 50L; duration = 1000L; mediaRef = "source:1:s:1"; mediaSeason = 1; mediaEpisode = 1
        }
        val entry = LanHistoryMapper.toEntry(h, SyncDocument.scope(0, "https://example.com/sub.json"))
        assertFalse(entry.value.has("mediaRef"))
        assertFalse(entry.value.has("vodPic"))
        assertEquals(1, entry.value.get("mediaEpisode").asInt)
    }

    @Test fun mobileEpisodeAdvanceClearsStaleTvMediaSeasonAndEpisodeWhileKeepingPortableMediaRef() {
        val local = History().apply {
            key = "s@@@1"; cid = 2; vodName = "剧"; vodFlag = "f1"; vodRemarks = "第03集"
            position = 300L; duration = 1000L; speed = 1.5f; scale = 2; episodeUrl = "http://old"
            mediaRef = "tmdb:tv:12345"; mediaSeason = 1; mediaEpisode = 3
        }
        val mobileAdvance = LanHistoryEntry(
            SyncDocument.scope(0, "https://example.com/sub.json"), "s@@@1", 500L, "phone", false,
            JsonObject().apply { addProperty("vodName", "剧"); addProperty("vodFlag", "f1"); addProperty("vodRemarks", "第05集"); addProperty("createTime", 500L); addProperty("position", 120L); addProperty("duration", 1000L) }
        )
        val merged = LanHistoryMapper.mergeIntoLocal(mobileAdvance, local, 2)
        assertEquals("tmdb:tv:12345", merged.mediaRef)
        assertNull(merged.mediaSeason)
        assertNull(merged.mediaEpisode)
        assertEquals(1.5f, merged.speed, 0.001f)
        assertEquals(2, merged.scale)
        assertEquals("", merged.episodeUrl)
    }

    @Test fun mobileSameEpisodePositionSeekPreservesLocalTvMediaSeasonAndEpisode() {
        val local = History().apply {
            key = "s@@@1"; cid = 2; vodName = "剧"; vodFlag = "f1"; vodRemarks = "第03集"
            position = 300L; duration = 1000L; mediaRef = "tmdb:tv:12345"; mediaSeason = 1; mediaEpisode = 3
        }
        val mobileSeek = LanHistoryEntry(
            SyncDocument.scope(0, "https://example.com/sub.json"), "s@@@1", 500L, "phone", false,
            JsonObject().apply { addProperty("vodName", "剧"); addProperty("vodFlag", "f1"); addProperty("vodRemarks", "第03集"); addProperty("createTime", 500L); addProperty("position", 700L); addProperty("duration", 1000L) }
        )
        val merged = LanHistoryMapper.mergeIntoLocal(mobileSeek, local, 2)
        assertEquals(1, merged.mediaSeason)
        assertEquals(3, merged.mediaEpisode)
        assertEquals(700L, merged.position)
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testLeanbackArm64_v8aDebugUnitTest --tests "com.fongmi.android.tv.sync.lan.LanHistoryStoreTest"`
Expected: FAIL (missing `LanSyncSettings`, `LanHistoryMapper`, `LanHistoryStore`).

- [ ] **Step 3: Implement `LanSyncSettings.kt` and `LanHistoryStore.kt`**

- `LanSyncSettings.kt`: standalone `SharedPreferences("lan-sync")`; `normalizeRelayUrl` strips trailing `/`, prepends `http://` when scheme omitted, defaults port to `9979`, rejects anything failing `DiagnosticManager.isLocalPeer(host)` or containing userinfo/query/fragment/path; `save` validates that `enabled` requires non-empty `token` and valid `relayUrl`.
- `LanHistoryStore.kt`: Room transaction snapshot + optimistic fingerprint-checked apply (matching `WebDavSyncStore`'s collision guard for different `cid` with same `key`, `episodeUrl = ""`, and capturing `committed` snapshot before releasing the Room lock).

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :app:testLeanbackArm64_v8aDebugUnitTest --tests "com.fongmi.android.tv.sync.lan.LanHistoryStoreTest"`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncSettings.kt \
        app/src/main/java/com/fongmi/android/tv/sync/lan/LanHistoryStore.kt \
        app/src/test/java/com/fongmi/android/tv/sync/lan/LanHistoryStoreTest.kt
git commit -m "Add LAN sync settings and TV-library-safe Room history store"
```

---

### Task 5: Android HTTP Transport, UDP Discovery & Embedded `Nano` P2P Endpoint

**Files:**
- Create: `app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncTransport.kt`
- Create: `app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncDiscovery.kt`
- Create: `app/src/main/java/com/fongmi/android/tv/server/process/LanSyncProcess.kt`
- Modify: `app/src/main/java/com/fongmi/android/tv/server/Nano.java:27-88`
- Test: `app/src/test/java/com/fongmi/android/tv/sync/lan/LanSyncTransportAndProcessTest.kt`

**Interfaces:**
- Consumes: `LanSyncProtocol`, `LanSyncCoordinator.RemoteClient`/`Failure`, `DiagnosticManager.isLocalPeer`, `NanoHTTPD.IHTTPSession`/`Response`.
- Produces:
  - `LanSyncTransport(connectTimeoutMs: Long = 1500L, readTimeoutMs: Long = 4000L) : LanSyncCoordinator.RemoteClient`: enforces `isLocalPeer` on target URL before dialing, disables OkHttp redirects (`followRedirects(false)`, `followSslRedirects(false)`), attaches `X-Lan-Sync-Token`, maps HTTP `401` → `Failure("UNAUTHORIZED")`, non-2xx → `Failure("HTTP_<code>")`, exposes `cancel()`.
  - `LanSyncDiscovery`:
    - `data class DiscoveredNode(val baseUrl: String, val nodeId: String, val role: String, val name: String, val deviceType: String, val authRequired: Boolean, val groupHash: String, val seenAtMs: Long)`
    - `fun scan(selfNodeId: String, groupHash: String, timeoutMs: Long = 2000L, port: Int = DEFAULT_DISCOVERY_PORT): List<DiscoveredNode>` (broadcasts to `255.255.255.255` + interface broadcast addresses, builds `baseUrl = "http://${packet.address.hostAddress}:${announce.httpPort}"`, filters non-local peers and self).
    - `class Responder(private val port: Int, private val provider: () -> DiscoveryPacket?)` with `start()` / `stop()` (binds UDP socket only while foreground & enabled; silently degrades if port is busy).
  - `LanSyncProcess(private val handler: Handler) : Process`:
    - `interface Handler { fun isEnabled(): Boolean; fun info(): NodeInfo; fun verifyToken(candidate: String?): Boolean; fun changesSince(since: Long, limit: Int): ChangesPage; fun receivePush(request: PushRequest): PushResponse }`
    - Registered in `Nano.java` **before** `if (session.getMethod() == Method.POST) parse(session, files);` (just like `CalendarAccount.kt`).
    - Rejects non-`isLocalPeer` with `403`, disabled with `503`, bad/missing token on `/history/changes` with `401`, wrong content-type with `415`, missing/invalid `Content-Length` or `> 1 MiB` with `400`/`413`, invalid payload with `400`.

- [ ] **Step 1: Write failing tests in `app/src/test/java/com/fongmi/android/tv/sync/lan/LanSyncTransportAndProcessTest.kt`**

```kotlin
class LanSyncTransportAndProcessTest {
    @Test fun transportRejectsNonLocalHostAndDoesNotFollowRedirects() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "http://example.com/steal"))
        server.start()
        try {
            val transport = LanSyncTransport()
            assertThrows(LanSyncCoordinator.Failure::class.java) { transport.info("http://8.8.8.8:9979") }
            val err = assertThrows(LanSyncCoordinator.Failure::class.java) { transport.pull(server.url("").toString().trimEnd('/'), 0L, 200, "secret123456") }
            assertEquals("HTTP_302", err.code)
            assertEquals(1, server.requestCount) // Never followed redirect.
        } finally { server.shutdown() }
    }

    @Test fun lanSyncProcessEnforcesLanPeerAuthBoundsAndServesIncrementalPullPush() {
        // Direct session test: remoteIp="8.8.8.8" -> Status.FORBIDDEN (403); handler.isEnabled()==false -> Status.SERVICE_UNAVAILABLE (503).
        // Real loopback NanoHTTPD on ephemeral port 0 wrapping LanSyncProcess(inMemoryHandler):
        val info = transport.info(baseUrl)
        assertTrue(info.authRequired)
        assertEquals(LanSyncProtocol.groupHash("secret123456"), info.groupHash)
        val unauth = assertThrows(LanSyncCoordinator.Failure::class.java) { transport.pull(baseUrl, 0L, 200, "wrong-token") }
        assertEquals("UNAUTHORIZED", unauth.code)
        // Raw OkHttp POST > 1 MiB -> HTTP 413.
        assertEquals(413, oversizedResponse.code)
        // Valid round-trip push then pull via LanSyncTransport.
        val pushRes = transport.push(baseUrl, LanSyncProtocol.PushRequest(1, "node-a", listOf(sampleEntry)), "secret123456")
        assertEquals(1, pushRes.accepted)
        val page = transport.pull(baseUrl, 0L, 200, "secret123456")
        assertEquals(1, page.changes.size)
        assertEquals(sampleEntry.key, page.changes[0].entry.key)
    }

    @Test fun udpDiscoveryResponderRepliesToLocalDiscoverProbe() {
        val responder = LanSyncDiscovery.Responder(0) {
            LanSyncProtocol.DiscoveryPacket("tv-lan-sync", 1, "announce", "node-tv", "peer", "Living-TV", "tv", 9978, true, LanSyncProtocol.groupHash("secret123456"))
        }
        responder.start()
        try {
            val ann = LanSyncDiscovery.probeUnicast("127.0.0.1", responder.boundPort(), "node-phone", LanSyncProtocol.groupHash("secret123456"), 1500L)
            assertNotNull(ann)
            assertEquals("Living-TV", ann!!.name)
            assertEquals(9978, ann.httpPort)
            assertTrue(ann.authRequired)
        } finally { responder.stop() }
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testLeanbackArm64_v8aDebugUnitTest --tests "com.fongmi.android.tv.sync.lan.LanSyncTransportAndProcessTest"`
Expected: FAIL (missing `LanSyncTransport`, `LanSyncDiscovery`, `LanSyncProcess`).

- [ ] **Step 3: Implement `LanSyncTransport.kt`, `LanSyncDiscovery.kt`, `LanSyncProcess.kt`, and wire `LanSyncProcess` into `Nano.java`**

- In `LanSyncProcess.kt`: primary constructor takes `private val handlerProvider: () -> Handler` (plus secondary constructor `constructor(handler: Handler) : this({ handler })` for unit tests and default no-arg constructor using `companion object { @Volatile var defaultHandlerProvider: () -> Handler = { DisabledHandler } }`). This keeps Task 5 independently compilable and green before Task 6 introduces `LanSyncManager`.
- In `Nano.java`: add `private final LanSyncProcess lanSync = new LanSyncProcess();` and intercept `if (lanSync.isRequest(session, url)) return lanSync.doResponse(session, url, files);` immediately after `accounts.isRequest(...)` (before `parse(session, files)`).

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :app:testLeanbackArm64_v8aDebugUnitTest --tests "com.fongmi.android.tv.sync.lan.LanSyncTransportAndProcessTest"`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncTransport.kt \
        app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncDiscovery.kt \
        app/src/main/java/com/fongmi/android/tv/server/process/LanSyncProcess.kt \
        app/src/main/java/com/fongmi/android/tv/server/Nano.java \
        app/src/test/java/com/fongmi/android/tv/sync/lan/LanSyncTransportAndProcessTest.kt
git commit -m "Add LAN sync OkHttp transport, UDP discovery, and Nano P2P endpoint"
```

---

### Task 6: Android `LanSyncManager` & Automatic Lifecycle / Playback / Delete Hooks

**Files:**
- Create: `app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncManager.kt`
- Modify: `app/src/main/java/com/fongmi/android/tv/server/process/LanSyncProcess.kt` (bind default handler provider to `LanSyncManager.get().asServerHandler()`)
- Modify: `app/src/main/java/com/fongmi/android/tv/App.java:35-45,145-163`
- Modify: `app/src/main/java/com/fongmi/android/tv/playback/vod/VodHistoryPolicy.java:70-81`
- Modify: `app/src/main/java/com/fongmi/android/tv/api/config/VodConfig.java:106-111`
- Modify: `app/src/leanback/java/com/fongmi/android/tv/ui/activity/HomeActivity.java:913-923,1166-1182`
- Modify: `app/src/leanback/java/com/fongmi/android/tv/ui/activity/WatchHistoryActivity.java:69-77,168-184`
- Modify: `app/src/mobile/java/com/fongmi/android/tv/ui/activity/HistoryActivity.java:49-54,91-97`
- Modify: `app/src/mobile/java/com/fongmi/android/tv/ui/adapter/HistoryAdapter.java:54-60`
- Test: `app/src/test/java/com/fongmi/android/tv/sync/lan/LanSyncSchedulePolicyTest.kt`

**Interfaces:**
- Consumes: `LanSyncSettings`, `LanSyncJournal`, `LanHistoryStore`, `LanSyncCoordinator`, `LanSyncTransport`, `LanSyncDiscovery`, `LanSyncProcess.Handler`, `RefreshEvent.history()`.
- Produces:
  - Pure JVM-testable `LanSyncSchedulePolicy` (inside `LanSyncManager.kt`): encapsulates debounce delays (`EXIT_DEBOUNCE_MS = 1500L`, `SAVE_DEBOUNCE_MS = 2000L`, `DELETE_DEBOUNCE_MS = 1500L`), playback periodic throttle (`PLAYBACK_THROTTLE_MS = 60_000L`), foreground/history throttle (`FOREGROUND_THROTTLE_MS = 5_000L`), relay unreachable cooldown (`RELAY_COOLDOWN_MS = 30_000L`), and exponential backoff (`15s -> 30s -> 60s -> 120s -> 300s`, reset on foreground or manual trigger).
  - `LanSyncManager.get()` public Java-friendly hooks (`@JvmStatic`):
    - `onAppForeground()`, `onAppBackground()`, `onVodConfigLoaded()`, `onHistoryScreenResumed()`
    - `onPlaybackSaved(exit: Boolean)`, `onPlaybackProgressTick()`, `onHistoryDeleted()`
    - `onSettingsChanged()`, `isRunning(): Boolean`, `cancel()`
    - `syncNow(callback: (SyncResult) -> Unit)` (manual trigger bypassing cooldown/backoff)
    - `scanLan(callback: (List<LanSyncDiscovery.DiscoveredNode>) -> Unit)` (2s UDP scan off main thread)
    - `asServerHandler(): LanSyncProcess.Handler` (serialized through the same single-thread executor / lock as outbound sync so inbound P2P `POST` and outbound sync never race on `LanSyncJournal`!).

- [ ] **Step 1: Write failing tests in `app/src/test/java/com/fongmi/android/tv/sync/lan/LanSyncSchedulePolicyTest.kt`**

```kotlin
class LanSyncSchedulePolicyTest {
    @Test fun playbackProgressThrottlesTo60SecondsWhileExitUsesShortDebounce() {
        val policy = LanSyncSchedulePolicy()
        assertEquals(0L, policy.playbackTickDelayMs(100_000L))
        policy.markPlaybackTickScheduled(100_000L)
        assertNull(policy.playbackTickDelayMs(130_000L))
        assertEquals(0L, policy.playbackTickDelayMs(160_000L))
        assertEquals(1500L, policy.exitDebounceMs())
    }

    @Test fun exponentialBackoffCapsAt5MinutesAndResetsOnForegroundOrSuccess() {
        val policy = LanSyncSchedulePolicy()
        assertEquals(15_000L, policy.recordFailure(1_000L))
        assertEquals(30_000L, policy.recordFailure(20_000L))
        assertEquals(60_000L, policy.recordFailure(60_000L))
        assertEquals(120_000L, policy.recordFailure(130_000L))
        assertEquals(300_000L, policy.recordFailure(260_000L))
        assertEquals(300_000L, policy.recordFailure(600_000L))
        policy.resetBackoff()
        assertTrue(policy.canAutoSync(601_000L))
    }

    @Test fun relayCooldownSkipsUnreachableRelayBrieflyThenReprobes() {
        val policy = LanSyncSchedulePolicy()
        policy.markRelayUnreachable(10_000L)
        assertTrue(policy.isRelayInCooldown(25_000L))
        assertFalse(policy.isRelayInCooldown(40_001L))
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testLeanbackArm64_v8aDebugUnitTest --tests "com.fongmi.android.tv.sync.lan.LanSyncSchedulePolicyTest"`
Expected: FAIL (missing `LanSyncSchedulePolicy`).

- [ ] **Step 3: Implement `LanSyncManager.kt`, bind `LanSyncProcess`, and wire lifecycle/playback/delete hooks**

- Serialize BOTH outbound sync AND inbound `LanSyncProcess.Handler` (`info`, `changesSince`, `receivePush`) on the same single-thread state executor (bounded timeout on `Nano` threads) so `LanSyncJournal` + Room apply never race. Inbound `receivePush` applies strictly winning entries to Room, notifies `RefreshEvent.history()`, and does NOT schedule an echo push back.
- Update `LanSyncProcess.kt`'s `defaultHandlerProvider` to `{ LanSyncManager.get().asServerHandler() }`.
- Connectivity check: skip automatic sync silently when `ConnectivityManager` shows only cellular (`TRANSPORT_CELLULAR` without `TRANSPORT_WIFI`/`TRANSPORT_ETHERNET`).
- Wire hooks cleanly:
  - `App.java`: call `LanSyncManager.get().onAppForeground()` when `startedActivities` transitions `0 -> 1`, and `LanSyncManager.get().onAppBackground()` in `backgroundSync`.
  - `VodHistoryPolicy.java`: call `LanSyncManager.get().onPlaybackSaved(exit)` after `history.merge().save()`, and `LanSyncManager.get().onPlaybackProgressTick()` after `history::save` in `sync()`.
  - `VodConfig.java`: call `LanSyncManager.get().onVodConfigLoaded()` in `postEvent()`.
  - `HomeActivity.java` (leanback): call `LanSyncManager.get().onHistoryDeleted()` after `History.delete(cid)` and `database.getHistoryDao().delete(cid, key)`.
  - `WatchHistoryActivity.java`: call `LanSyncManager.get().onHistoryScreenResumed()` in `onResume()`, `LanSyncManager.get().onHistoryDeleted()` after DB delete, AND add `@Subscribe(threadMode = ThreadMode.MAIN) public void onRefreshEvent(RefreshEvent event)` reloading `load()` when `resumed && event.getType() == RefreshEvent.Type.HISTORY`.
  - Mobile `HistoryActivity.java` & `HistoryAdapter.java`: call `LanSyncManager.get().onHistoryScreenResumed()` in `onResume()` and `LanSyncManager.get().onHistoryDeleted()` on single delete & `clear()`.

- [ ] **Step 4: Run tests to verify pass**

Run: `./gradlew :app:testLeanbackArm64_v8aDebugUnitTest --tests "com.fongmi.android.tv.sync.lan.*"`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/fongmi/android/tv/sync/lan/LanSyncManager.kt \
        app/src/main/java/com/fongmi/android/tv/server/process/LanSyncProcess.kt \
        app/src/main/java/com/fongmi/android/tv/App.java \
        app/src/main/java/com/fongmi/android/tv/playback/vod/VodHistoryPolicy.java \
        app/src/main/java/com/fongmi/android/tv/api/config/VodConfig.java \
        app/src/leanback/java/com/fongmi/android/tv/ui/activity/HomeActivity.java \
        app/src/leanback/java/com/fongmi/android/tv/ui/activity/WatchHistoryActivity.java \
        app/src/mobile/java/com/fongmi/android/tv/ui/activity/HistoryActivity.java \
        app/src/mobile/java/com/fongmi/android/tv/ui/adapter/HistoryAdapter.java \
        app/src/test/java/com/fongmi/android/tv/sync/lan/LanSyncSchedulePolicyTest.kt
git commit -m "Add LanSyncManager and automatic playback, delete, and lifecycle sync hooks"
```

---

### Task 7: Shared `LanSyncDialog`, TV & Mobile Settings Integration, Localization, Docs & Full Verification

**Files:**
- Create: `app/src/main/java/com/fongmi/android/tv/ui/dialog/LanSyncDialog.kt`
- Create: `app/src/main/res/values/lan_sync.xml`
- Create: `app/src/main/res/values-zh-rCN/lan_sync.xml`
- Create: `app/src/main/res/values-zh-rTW/lan_sync.xml`
- Modify: `app/src/leanback/java/com/fongmi/android/tv/ui/custom/JetStreamSettingView.kt:625-635,735-745`
- Modify: `app/src/leanback/java/com/fongmi/android/tv/ui/activity/SettingActivity.java:260-275,340-355,485-500`
- Modify: `app/src/mobile/res/layout/fragment_setting.xml:670-715`
- Modify: `app/src/mobile/java/com/fongmi/android/tv/ui/fragment/SettingFragment.java:115-180`
- Create: `docs/lan-history-sync.md`

**Interfaces:**
- Consumes: `LanSyncSettings`, `LanSyncManager`, `LanSyncDiscovery.DiscoveredNode`, `JetStreamDialogDecor.tintButtons`.
- Produces:
  - `LanSyncDialog.show(context: Context, onChanged: Runnable?): AlertDialog` + `LanSyncDialog.statusSummary(context: Context): String` (shared concise status formatter used by both TV `SettingActivity` and Mobile `SettingFragment`).
  - `JetStreamSettingView.KEY_LAN_SYNC = "lan_sync"`.
  - Mobile setting row `@+id/lanSync` + `@+id/lanSyncText` in `fragment_setting.xml`.

- [ ] **Step 1: Add localized string resources (`values/lan_sync.xml`, `values-zh-rCN/lan_sync.xml`, `values-zh-rTW/lan_sync.xml`)**

Include concise strings for title, toggles (enable LAN sync, P2P fallback), relay URL hint, scan button, scan picker labels (`relay`/`peer`, password matched vs mismatch), required password hint, buttons (Save, Sync Now, Cancel), status summary (`Off` / `Syncing…` / `Relay · MM-dd HH:mm` / `P2P · MM-dd HH:mm` / `Auth mismatch` / `On`), and error messages (`TOKEN_REQUIRED`, `INVALID_RELAY_URL`, `AUTH_MISMATCH`/`UNAUTHORIZED`, `NO_REACHABLE_TARGET`, `SYNC_BUSY`, generic failure).

- [ ] **Step 2: Implement `LanSyncDialog.kt` and wire TV (`JetStreamSettingView.kt`, `SettingActivity.java`) and Mobile (`fragment_setting.xml`, `SettingFragment.java`)**

- Match `WebDavSyncDialog` visual structure and TV D-pad focusability; keep copy minimal (no redundant secondary paragraphs).
- Validate non-empty password and valid LAN relay URL on Save / Sync Now.
- Scan button calls `LanSyncManager.get().scanLan(...)` and opens a `MaterialAlertDialogBuilder` single-choice list of discovered nodes showing name, role (`Relay`/`Peer`), address, and password match indicator; selecting a relay fills the relay URL input.
- Wire `KEY_LAN_SYNC` right next to `KEY_WEBDAV` in `JetStreamSettingView.kt` & `SettingActivity.java` (tinted via `JetStreamDialogDecor.tintButtons`), and add matching row right below Backup/Restore in `fragment_setting.xml` & `SettingFragment.java` (updating `lanSyncText` in `setOtherText()`, `onResume()`, and the `LanSyncDialog` `onChanged` callback).

- [ ] **Step 3: Write `docs/lan-history-sync.md`**

Document architecture (Windows Python relay + P2P fallback), quick-start for Windows + NSSM (`install-nssm.ps1`, `token.txt`, firewall rules), TV & Mobile setup, protocol overview, TV Library compatibility, and troubleshooting (leave shared `docs/README.md` index untouched on this feature branch until integration per `AGENTS.md`).

- [ ] **Step 4: Run full verification (Python + Android unit tests, lint, TV & Mobile debug builds)**

1. Python relay tests:
   `python3 -m unittest discover -s tools/lan-sync-relay -v`
   Expected: PASS (all tests OK)
2. Android verification (local if SDK 37 + Media3 available, otherwise via `AGENTS.md` GHA snapshot flow):
   - `./tools/dev.py gha test --staged --dry-run --json` → review diff → `--staged --expect-tree <tree> --wait --json` (or push branch & run `gha test`, `gha lint`, `gha tv`, `gha mobile` with `--wait --json`).
   Expected: ALL PASS (including all new `sync.lan.*` tests AND all existing `SyncMergerTest`, `SyncCoordinatorTest`, `WebDavTransportTest` regressions, lint clean, both `leanback` and `mobile` APKs build).

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/fongmi/android/tv/ui/dialog/LanSyncDialog.kt \
        app/src/main/res/values/lan_sync.xml \
        app/src/main/res/values-zh-rCN/lan_sync.xml \
        app/src/main/res/values-zh-rTW/lan_sync.xml \
        app/src/leanback/java/com/fongmi/android/tv/ui/custom/JetStreamSettingView.kt \
        app/src/leanback/java/com/fongmi/android/tv/ui/activity/SettingActivity.java \
        app/src/mobile/res/layout/fragment_setting.xml \
        app/src/mobile/java/com/fongmi/android/tv/ui/fragment/SettingFragment.java \
        docs/lan-history-sync.md
git commit -m "Add LAN history sync settings UI for TV and mobile and usage docs"
```
