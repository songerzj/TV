import errno
import hashlib
import http.client
import json
import os
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from pathlib import Path
from unittest import mock

import relay_store
from relay_store import (
    MAX_BATCH,
    MAX_POST_BYTES,
    MAX_RECORD_BYTES,
    TOKEN_ALPHABET,
    TOMBSTONE_PRUNE_AGE_MS,
    RelayStore,
    canonical_json,
    entry_id,
    group_hash,
    is_local_peer,
    is_portable_url,
)
from relay_server import DiscoveryResponder, RelayHttpServer, RelayRequestHandler


class RelayTests(unittest.TestCase):
    def test_cross_platform_vectors(self):
        # Fixed parity vectors mirrored verbatim in Android LanSyncProtocolTest.
        self.assertEqual(
            group_hash("ab3k9xqp4mtz"),
            hashlib.sha256(b"tv-lan-sync-group\nab3k9xqp4mtz").hexdigest()[:16],
        )
        self.assertEqual(
            canonical_json({"vodName": "测试剧集", "position": 1200, "a": True}),
            '{"a":true,"position":1200,"vodName":"测试剧集"}',
        )
        scope = hashlib.sha256(b"0\nhttps://example.com/sub.json").hexdigest()
        self.assertEqual(
            entry_id("history", scope, "site@@@100"),
            hashlib.sha256(f"history\n{scope}\nsite@@@100".encode()).hexdigest(),
        )
        self.assertEqual(group_hash(""), "")
        self.assertEqual(group_hash("   "), "")

    def test_auto_token_generation_and_persistence_across_restart(self):
        with tempfile.TemporaryDirectory() as tmp:
            store1 = RelayStore(Path(tmp))
            self.assertEqual(len(store1.token), 12)
            self.assertTrue(all(ch in TOKEN_ALPHABET for ch in store1.token))
            self.assertTrue((Path(tmp) / "token.txt").is_file())
            self.assertTrue((Path(tmp) / "state.json").is_file())
            self.assertTrue(store1.token_generated)
            self.assertTrue(store1.verify_token(store1.token))
            self.assertFalse(store1.verify_token("wrongtoken12"))
            self.assertFalse(store1.verify_token(None))
            self.assertFalse(store1.verify_token(""))

            store2 = RelayStore(Path(tmp))
            self.assertFalse(store2.token_generated)
            self.assertEqual(store1.token, store2.token)
            self.assertEqual(store1.node_id, store2.node_id)
            self.assertEqual(store1.epoch, store2.epoch)

            # token_override must not overwrite persisted token.txt and must reject blank.
            store_override = RelayStore(Path(tmp), token_override="override1234")
            self.assertEqual(store_override.token, "override1234")
            self.assertEqual((Path(tmp) / "token.txt").read_text(encoding="utf-8").strip(), store1.token)
            with self.assertRaises(ValueError):
                RelayStore(Path(tmp), token_override="   ")

    def test_is_local_peer_and_ipv4_mapped_ipv6(self):
        for ok in [
            "127.0.0.1",
            "127.255.255.254",
            "192.168.1.50",
            "10.0.0.5",
            "172.16.0.9",
            "172.31.255.254",
            "169.254.1.2",
            "::1",
            "fe80::1",
            "fe80::1%eth0",
            "fc00::1",
            "fd12:3456::1",
            "::ffff:192.168.1.50",
            "::ffff:10.0.0.1",
            "::ffff:127.0.0.1",
        ]:
            self.assertTrue(is_local_peer(ok), ok)
        for bad in [
            "8.8.8.8",
            "1.1.1.1",
            "0.0.0.0",
            "100.64.0.1",
            "100.127.255.254",
            "172.15.255.255",
            "172.32.0.1",
            "192.0.2.1",
            "198.51.100.1",
            "203.0.113.1",
            "::",
            "2001:db8::1",
            "2606:4700::1",
            "::ffff:8.8.8.8",
            "::ffff:100.64.0.1",
            "::ffff:192.0.2.1",
            "not-an-ip",
            "",
        ]:
            self.assertFalse(is_local_peer(bad), bad)

    def test_portable_vod_pic_validation(self):
        for ok in [
            "https://example.com/poster.jpg",
            "http://192.168.1.10:8080/img/cover.webp?w=400&h=600",
            "https://cdn.example.org/p.png?size=large",
        ]:
            self.assertTrue(is_portable_url(ok), ok)
        for bad in [
            "",
            "file:///sdcard/poster.jpg",
            "ftp://example.com/poster.jpg",
            "javascript:alert(1)",
            "https:///missing-host.jpg",
            "https://user:pass@example.com/poster.jpg",
            "https://user@example.com/poster.jpg",
            "https://:pass@example.com/poster.jpg",
            "https://@example.com/poster.jpg",
            "https://example.com/poster.jpg?token=abc",
            "https://example.com/poster.jpg?access_token=abc",
            "https://example.com/poster.jpg?PASSWORD=123",
            "https://example.com/poster.jpg?passwd",
            "https://example.com/poster.jpg?my_secret=1",
            "https://example.com/poster.jpg?auth=1",
            "https://example.com/poster.jpg?api_key=1",
            "https://example.com/poster.jpg?X-Amz-Signature=deadbeef",
            "https://example.com/poster.jpg?%74oken=abc",
            "https://example.com:99999/poster.jpg",
            "https://example.com/a\nb.jpg",
        ]:
            self.assertFalse(is_portable_url(bad), bad)

    def test_validation_rejects_bad_kind_and_non_portable_media_ref(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            scope = hashlib.sha256(b"0\nhttps://example.com/sub.json").hexdigest()
            base_val = {"vodName": "剧", "createTime": 100, "position": 50, "duration": 1000}

            # Reject non-history kind
            with self.assertRaises(ValueError):
                store.merge_entries(
                    [{"kind": "keep", "scope": scope, "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": base_val}],
                    "d1",
                )
            # Reject non-portable mediaRef
            bad_ref = dict(base_val, mediaRef="source:1:site:100")
            with self.assertRaises(ValueError):
                store.merge_entries(
                    [{"kind": "history", "scope": scope, "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": bad_ref}],
                    "d1",
                )
            for bad_media_ref in ["tmdb:tv:0", "tmdb:tv:-1", "tmdb:person:123", "tmdb:tv:123\n", "TMDB:tv:123"]:
                with self.assertRaises(ValueError, msg=bad_media_ref):
                    store.merge_entries(
                        [{"kind": "history", "scope": scope, "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": dict(base_val, mediaRef=bad_media_ref)}],
                        "d1",
                    )

            # Reject bad scope, revision, unknown field, non-empty tombstone, bool-for-int, bad vodPic, negative season/episode, oversized record
            bad_cases = [
                {"kind": "history", "scope": "global", "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": base_val},
                {"kind": "history", "scope": scope.upper(), "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": base_val},
                {"kind": "history", "scope": scope + "\n", "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": base_val},
                {"kind": "history", "scope": scope, "key": "", "revision": 10, "device": "d1", "deleted": False, "value": base_val},
                {"kind": "history", "scope": scope, "key": "k" * 8193, "revision": 10, "device": "d1", "deleted": False, "value": base_val},
                {"kind": "history", "scope": scope, "key": "k", "revision": -1, "device": "d1", "deleted": False, "value": base_val},
                {"kind": "history", "scope": scope, "key": "k", "revision": (1 << 63) - 1, "device": "d1", "deleted": False, "value": base_val},
                {"kind": "history", "scope": scope, "key": "k", "revision": True, "device": "d1", "deleted": False, "value": base_val},
                {"kind": "history", "scope": scope, "key": "k", "revision": 10, "device": "d" * 129, "deleted": False, "value": base_val},
                {"kind": "history", "scope": scope, "key": "k", "revision": 10, "device": "d1", "deleted": True, "value": {"vodName": "x"}},
                {"kind": "history", "scope": scope, "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": dict(base_val, speed=1.5)},
                {"kind": "history", "scope": scope, "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": dict(base_val, position=True)},
                {"kind": "history", "scope": scope, "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": dict(base_val, position=12.5)},
                {"kind": "history", "scope": scope, "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": dict(base_val, mediaSeason=-1)},
                {"kind": "history", "scope": scope, "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": dict(base_val, mediaEpisode=False)},
                {"kind": "history", "scope": scope, "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": dict(base_val, episodeLabelGenerated="false")},
                {"kind": "history", "scope": scope, "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": dict(base_val, vodPic="https://example.com/a.jpg?token=secret")},
                {"kind": "history", "scope": scope, "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": dict(base_val, vodName="x" * (MAX_RECORD_BYTES + 1))},
            ]
            for idx, entry in enumerate(bad_cases):
                with self.assertRaises(ValueError, msg=f"bad_case[{idx}]"):
                    store.merge_entries([entry], "d1")

            # Accept all 15 valid fields
            full_valid = {
                "vodName": "剧",
                "vodPic": "https://example.com/poster.jpg?w=300",
                "vodFlag": "线路1",
                "vodRemarks": "第05集",
                "createTime": 100,
                "position": 50,
                "duration": 1000,
                "opening": 90,
                "ending": 120,
                "openingSource": "manual",
                "endingSource": "manual",
                "mediaRef": "tmdb:tv:12345",
                "mediaSeason": 1,
                "mediaEpisode": 5,
                "episodeLabelGenerated": False,
            }
            res = store.merge_entries(
                [{"kind": "history", "scope": scope, "key": "k", "revision": 10, "device": "d1", "deleted": False, "value": full_valid}],
                "d1",
            )
            self.assertEqual((res["accepted"], res["ignored"], res["latestSeq"]), (1, 0, 1))

    def test_idempotent_merge_pagination_tombstone_and_persistence(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            scope = hashlib.sha256(b"0\nhttps://example.com/sub.json").hexdigest()
            e1 = {
                "kind": "history",
                "scope": scope,
                "key": "s@@@1",
                "revision": 100,
                "device": "a",
                "deleted": False,
                "value": {"vodName": "A", "createTime": 100, "position": 10, "duration": 100},
            }
            e2 = {
                "kind": "history",
                "scope": scope,
                "key": "s@@@2",
                "revision": 101,
                "device": "a",
                "deleted": False,
                "value": {"vodName": "B", "createTime": 101, "position": 20, "duration": 100},
            }
            self.assertEqual(store.merge_entries([e1, e2], "a")["latestSeq"], 2)
            # Re-submitting identical or older entries must NOT advance seq.
            older = dict(e1, revision=99)
            res_dup = store.merge_entries([e1, older], "b")
            self.assertEqual((res_dup["accepted"], res_dup["ignored"], res_dup["latestSeq"]), (0, 2, 2))

            # Deterministic tie-breaking: same revision -> higher device wins; same device -> deleted True wins.
            tie_device = dict(e2, device="b")
            self.assertEqual(store.merge_entries([tie_device], "b")["accepted"], 1)
            tie_deleted = {"kind": "history", "scope": scope, "key": "s@@@2", "revision": 101, "device": "b", "deleted": True, "value": {}}
            self.assertEqual(store.merge_entries([tie_deleted], "b")["accepted"], 1)
            # Reset back to clean 2-record state in a fresh store for exact pagination vector check
            store2_dir = Path(tmp) / "sub"
            store2 = RelayStore(store2_dir, token_override="secret123456")
            self.assertEqual(store2.merge_entries([e1, e2], "a")["latestSeq"], 2)
            res_dup2 = store2.merge_entries([e1, older], "b")
            self.assertEqual((res_dup2["accepted"], res_dup2["ignored"], res_dup2["latestSeq"]), (0, 2, 2))
            # Tombstone wins on higher revision and clears value.
            tomb = {"kind": "history", "scope": scope, "key": "s@@@1", "revision": 200, "device": "b", "deleted": True, "value": {}}
            self.assertEqual(store2.merge_entries([tomb], "b")["latestSeq"], 3)
            page1 = store2.changes_since(0, limit=1)
            self.assertEqual((len(page1["changes"]), page1["nextSeq"], page1["hasMore"]), (1, 2, True))
            page2 = store2.changes_since(page1["nextSeq"], limit=10)
            self.assertEqual((len(page2["changes"]), page2["nextSeq"], page2["hasMore"]), (1, 3, False))
            self.assertTrue(page2["changes"][0]["entry"]["deleted"])
            self.assertEqual(page2["changes"][0]["entry"]["value"], {})
            self.assertNotIn("originNodeId", page2["changes"][0])

            # since > latestSeq handled gracefully
            future = store2.changes_since(999, limit=10)
            self.assertEqual((future["changes"], future["nextSeq"], future["hasMore"], future["latestSeq"]), ([], 3, False, 3))
            with self.assertRaises(ValueError):
                store2.changes_since(-1, limit=10)
            with self.assertRaises(ValueError):
                store2.changes_since(0, limit=0)
            with self.assertRaises(ValueError):
                store2.changes_since(0, limit=501)

            # Reload from disk preserves seq & records.
            reloaded = RelayStore(store2_dir, token_override="secret123456")
            self.assertEqual(reloaded.changes_since(0, limit=10)["latestSeq"], 3)
            self.assertEqual(len(reloaded.changes_since(0, limit=10)["changes"]), 2)

    def test_tombstone_prune_and_epoch_rotation_when_exceeding_max_records(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            orig_epoch = store.epoch
            scope = hashlib.sha256(b"0\nhttps://example.com/sub.json").hexdigest()
            now_ms = 2_000_000_000_000
            old_rev_1 = now_ms - TOMBSTONE_PRUNE_AGE_MS - 20_000
            old_rev_2 = now_ms - TOMBSTONE_PRUNE_AGE_MS - 10_000
            with mock.patch.object(relay_store, "MAX_RECORDS", 3):
                tomb_old_1 = {"kind": "history", "scope": scope, "key": "s@@@old1", "revision": old_rev_1, "device": "a", "deleted": True, "value": {}}
                tomb_old_2 = {"kind": "history", "scope": scope, "key": "s@@@old2", "revision": old_rev_2, "device": "a", "deleted": True, "value": {}}
                live_1 = {"kind": "history", "scope": scope, "key": "s@@@1", "revision": now_ms - 1000, "device": "a", "deleted": False, "value": {"vodName": "A", "createTime": 1, "position": 1, "duration": 10}}
                live_2 = {"kind": "history", "scope": scope, "key": "s@@@2", "revision": now_ms, "device": "a", "deleted": False, "value": {"vodName": "B", "createTime": 2, "position": 2, "duration": 10}}
                live_3 = {"kind": "history", "scope": scope, "key": "s@@@3", "revision": now_ms + 1, "device": "a", "deleted": False, "value": {"vodName": "C", "createTime": 3, "position": 3, "duration": 10}}
                live_4 = {"kind": "history", "scope": scope, "key": "s@@@4", "revision": now_ms + 2, "device": "a", "deleted": False, "value": {"vodName": "D", "createTime": 4, "position": 4, "duration": 10}}
                store.merge_entries([tomb_old_1, tomb_old_2, live_1], "a", now_ms=now_ms)
                self.assertEqual(store.epoch, orig_epoch)
                # Adding live_2 exceeds MAX_RECORDS=3 -> prunes ALL expired tombstones in one pass & rotates epoch once
                with mock.patch.object(store, "_serialize_state", wraps=store._serialize_state) as spy_ser:
                    res = store.merge_entries([live_2], "a", now_ms=now_ms)
                    self.assertLessEqual(spy_ser.call_count, 2)
                rotated_epoch = res["epoch"]
                self.assertNotEqual(rotated_epoch, orig_epoch)
                self.assertEqual(store.epoch, rotated_epoch)
                keys = {c["entry"]["key"] for c in store.changes_since(0, limit=10)["changes"]}
                self.assertEqual(keys, {"s@@@1", "s@@@2"})
                # Adding live_3 fits within MAX_RECORDS=3 and does NOT rotate epoch again
                res3 = store.merge_entries([live_3], "a", now_ms=now_ms)
                self.assertEqual(res3["epoch"], rotated_epoch)
                # Adding live_4 with no prunable tombstones fails without corrupting state
                with self.assertRaises(ValueError):
                    store.merge_entries([live_4], "a", now_ms=now_ms)
                keys_after = {c["entry"]["key"] for c in store.changes_since(0, limit=10)["changes"]}
                self.assertEqual(keys_after, {"s@@@1", "s@@@2", "s@@@3"})

    def test_concurrent_merges_are_thread_safe(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            scope = hashlib.sha256(b"0\nhttps://example.com/sub.json").hexdigest()
            errors: list[BaseException] = []

            def worker(idx: int):
                try:
                    for j in range(10):
                        entry = {
                            "kind": "history",
                            "scope": scope,
                            "key": f"s@@@{idx}_{j}",
                            "revision": 1000 + idx * 100 + j,
                            "device": f"dev-{idx}",
                            "deleted": False,
                            "value": {"vodName": f"V{idx}_{j}", "createTime": 100, "position": j, "duration": 100},
                        }
                        store.merge_entries([entry], f"dev-{idx}")
                except BaseException as exc:
                    errors.append(exc)

            threads = [threading.Thread(target=worker, args=(i,)) for i in range(4)]
            for th in threads:
                th.start()
            for th in threads:
                th.join()
            self.assertEqual(errors, [])
            page = store.changes_since(0, limit=100)
            self.assertEqual(len(page["changes"]), 40)
            self.assertEqual(page["latestSeq"], 40)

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
                    self.assertEqual(r.headers.get("Cache-Control"), "no-store")
                    self.assertEqual(r.headers.get("X-Content-Type-Options"), "nosniff")
                    info = json.loads(r.read())
                self.assertEqual(info["protocol"], 1)
                self.assertTrue(info["authRequired"])
                self.assertEqual(info["groupHash"], group_hash("secret123456"))
                self.assertEqual(info["role"], "relay")
                self.assertEqual(info["deviceType"], "relay")
                self.assertEqual(info["name"], "Home-PC")

                # Missing token -> 401
                with self.assertRaises(urllib.error.HTTPError) as ctx:
                    urllib.request.urlopen(f"http://127.0.0.1:{port}/lan-sync/v1/history/changes?since=0")
                self.assertEqual(ctx.exception.code, 401)
                self.assertEqual(ctx.exception.headers.get("Cache-Control"), "no-store")
                ctx.exception.close()

                # Wrong token -> 401
                bad_auth = urllib.request.Request(
                    f"http://127.0.0.1:{port}/lan-sync/v1/history/changes?since=0",
                    headers={"X-Lan-Sync-Token": "wrong"},
                )
                with self.assertRaises(urllib.error.HTTPError) as ctx_bad_auth:
                    urllib.request.urlopen(bad_auth)
                self.assertEqual(ctx_bad_auth.exception.code, 401)
                ctx_bad_auth.exception.close()

                # Wrong Content-Type -> 415
                bad_ct = urllib.request.Request(
                    f"http://127.0.0.1:{port}/lan-sync/v1/history/changes",
                    data=b"{}",
                    headers={"Content-Type": "text/plain", "X-Lan-Sync-Token": "secret123456"},
                    method="POST",
                )
                with self.assertRaises(urllib.error.HTTPError) as ctx_ct:
                    urllib.request.urlopen(bad_ct)
                self.assertEqual(ctx_ct.exception.code, 415)
                ctx_ct.exception.close()

                # Missing Content-Length (chunked) -> 411/400
                conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                try:
                    conn.putrequest("POST", "/lan-sync/v1/history/changes")
                    conn.putheader("Content-Type", "application/json")
                    conn.putheader("X-Lan-Sync-Token", "secret123456")
                    conn.endheaders()
                    resp = conn.getresponse()
                    self.assertIn(resp.status, (400, 411))
                    resp.read()
                finally:
                    conn.close()

                # Oversized POST -> 413
                req = urllib.request.Request(
                    f"http://127.0.0.1:{port}/lan-sync/v1/history/changes",
                    data=b"x" * (MAX_POST_BYTES + 10),
                    headers={"Content-Type": "application/json", "X-Lan-Sync-Token": "secret123456"},
                    method="POST",
                )
                with self.assertRaises(urllib.error.HTTPError) as ctx2:
                    urllib.request.urlopen(req)
                self.assertEqual(ctx2.exception.code, 413)
                ctx2.exception.close()

                # Valid POST + authenticated GET roundtrip
                scope = hashlib.sha256(b"0\nhttps://example.com/sub.json").hexdigest()
                push_payload = json.dumps(
                    {
                        "protocol": 1,
                        "fromNodeId": "peer-tv-1",
                        "entries": [
                            {
                                "kind": "history",
                                "scope": scope,
                                "key": "site@@@42",
                                "revision": 500,
                                "device": "peer-tv-1",
                                "deleted": False,
                                "value": {
                                    "vodName": "测试剧集",
                                    "createTime": 500,
                                    "position": 1200,
                                    "duration": 3600,
                                    "mediaRef": "tmdb:movie:999",
                                },
                            }
                        ],
                    },
                    ensure_ascii=False,
                ).encode("utf-8")
                push_req = urllib.request.Request(
                    f"http://127.0.0.1:{port}/lan-sync/v1/history/changes",
                    data=push_payload,
                    headers={"Content-Type": "application/json; charset=utf-8", "X-Lan-Sync-Token": "secret123456"},
                    method="POST",
                )
                with urllib.request.urlopen(push_req) as r:
                    push_res = json.loads(r.read())
                self.assertEqual((push_res["accepted"], push_res["ignored"], push_res["latestSeq"]), (1, 0, 1))

                get_req = urllib.request.Request(
                    f"http://127.0.0.1:{port}/lan-sync/v1/history/changes?since=0&limit=10",
                    headers={"X-Lan-Sync-Token": "secret123456"},
                )
                with urllib.request.urlopen(get_req) as r:
                    pull_res = json.loads(r.read())
                self.assertEqual(len(pull_res["changes"]), 1)
                self.assertEqual(pull_res["changes"][0]["entry"]["value"]["vodName"], "测试剧集")

                # Invalid batch / protocol -> 400
                bad_push = urllib.request.Request(
                    f"http://127.0.0.1:{port}/lan-sync/v1/history/changes",
                    data=json.dumps({"protocol": 2, "fromNodeId": "p", "entries": []}).encode(),
                    headers={"Content-Type": "application/json", "X-Lan-Sync-Token": "secret123456"},
                    method="POST",
                )
                with self.assertRaises(urllib.error.HTTPError) as ctx_bad_proto:
                    urllib.request.urlopen(bad_push)
                self.assertEqual(ctx_bad_proto.exception.code, 400)
                ctx_bad_proto.exception.close()

                # Invalid query params -> 400
                for bad_qs in ["since=-1", "limit=0", "limit=501", "since=abc"]:
                    bad_get = urllib.request.Request(
                        f"http://127.0.0.1:{port}/lan-sync/v1/history/changes?{bad_qs}",
                        headers={"X-Lan-Sync-Token": "secret123456"},
                    )
                    with self.assertRaises(urllib.error.HTTPError, msg=bad_qs) as ctx_qs:
                        urllib.request.urlopen(bad_get)
                    self.assertEqual(ctx_qs.exception.code, 400)
                    ctx_qs.exception.close()

                # Batch > MAX_BATCH -> 400
                too_many = [
                    {
                        "kind": "history",
                        "scope": scope,
                        "key": f"k{i}",
                        "revision": 10 + i,
                        "device": "p",
                        "deleted": True,
                        "value": {},
                    }
                    for i in range(MAX_BATCH + 1)
                ]
                big_batch = urllib.request.Request(
                    f"http://127.0.0.1:{port}/lan-sync/v1/history/changes",
                    data=json.dumps({"protocol": 1, "fromNodeId": "p", "entries": too_many}).encode(),
                    headers={"Content-Type": "application/json", "X-Lan-Sync-Token": "secret123456"},
                    method="POST",
                )
                with self.assertRaises(urllib.error.HTTPError) as ctx_batch:
                    urllib.request.urlopen(big_batch)
                self.assertEqual(ctx_batch.exception.code, 400)
                ctx_batch.exception.close()

                # Unknown path -> 404, unsupported method -> 405
                with self.assertRaises(urllib.error.HTTPError) as ctx_404:
                    urllib.request.urlopen(f"http://127.0.0.1:{port}/lan-sync/v1/unknown")
                self.assertEqual(ctx_404.exception.code, 404)
                ctx_404.exception.close()

                post_info = urllib.request.Request(
                    f"http://127.0.0.1:{port}/lan-sync/v1/info",
                    data=b"{}",
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with self.assertRaises(urllib.error.HTTPError) as ctx_405:
                    urllib.request.urlopen(post_info)
                self.assertEqual(ctx_405.exception.code, 405)
                ctx_405.exception.close()

                # Non-LAN peer guard when --lan-only (allow_wan=False) -> 403
                with mock.patch.object(srv, "allow_wan", False), mock.patch("relay_server.is_local_peer", return_value=False):
                    with self.assertRaises(urllib.error.HTTPError) as ctx_403:
                        urllib.request.urlopen(f"http://127.0.0.1:{port}/lan-sync/v1/info")
                    self.assertEqual(ctx_403.exception.code, 403)
                    ctx_403.exception.close()

                # UDP discover -> announce (ignores junk & self-probes, still announces to different groupHash for UI scan)
                probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                try:
                    probe.settimeout(0.3)
                    # Ignored packets: malformed JSON, wrong magic, self-probe
                    probe.sendto(b"not-json", ("127.0.0.1", udp.port))
                    probe.sendto(
                        json.dumps({"magic": "other", "protocol": 1, "type": "discover", "fromNodeId": "peer1"}).encode(),
                        ("127.0.0.1", udp.port),
                    )
                    probe.sendto(
                        json.dumps({"magic": "tv-lan-sync", "protocol": 1, "type": "discover", "fromNodeId": store.node_id}).encode(),
                        ("127.0.0.1", udp.port),
                    )
                    with self.assertRaises(socket.timeout):
                        probe.recvfrom(2048)

                    probe.settimeout(2.0)
                    probe.sendto(
                        json.dumps(
                            {
                                "magic": "tv-lan-sync",
                                "protocol": 1,
                                "type": "discover",
                                "fromNodeId": "peer1",
                                "groupHash": "",
                            }
                        ).encode(),
                        ("127.0.0.1", udp.port),
                    )
                    raw, _ = probe.recvfrom(2048)
                    ann = json.loads(raw)
                    self.assertEqual(
                        (ann["magic"], ann["protocol"], ann["type"], ann["httpPort"], ann["role"], ann["deviceType"], ann["authRequired"], ann["groupHash"], ann["nodeId"], ann["name"]),
                        ("tv-lan-sync", 1, "announce", port, "relay", "relay", True, group_hash("secret123456"), store.node_id, "Home-PC"),
                    )
                    self.assertNotIn("token", ann)
                finally:
                    probe.close()

                # Disabled discovery responder is a clean no-op
                noop_udp = DiscoveryResponder(None, store, name="Home-PC", http_port=port)
                noop_udp.start()
                self.assertEqual(noop_udp.port, 0)
                noop_udp.stop()
            finally:
                udp.stop()
                srv.shutdown()
                srv.server_close()
                t.join(timeout=2.0)

    def test_token_file_with_utf8_bom(self):
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / "token.txt").write_bytes("\ufeffmybomtoken99\r\n".encode("utf-8"))
            store = RelayStore(Path(tmp))
            self.assertEqual(store.token, "mybomtoken99")
            self.assertFalse(store.token_generated)

    def test_cli_show_token_and_graceful_shutdown_hides_token_in_logs(self):
        script = Path(__file__).resolve().parent / "lan_sync_relay.py"
        with tempfile.TemporaryDirectory() as tmp:
            proc = subprocess.run(
                [sys.executable, str(script), "--data-dir", tmp, "--show-token"],
                capture_output=True,
                text=True,
                check=True,
            )
            token_file = Path(tmp) / "token.txt"
            self.assertTrue(token_file.is_file())
            token = token_file.read_text(encoding="utf-8").strip()
            self.assertIn(token, proc.stdout)

            # Pick an ephemeral free port, run relay process, query it, then stop with SIGTERM.
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
                s.bind(("127.0.0.1", 0))
                free_port = s.getsockname()[1]

            child = subprocess.Popen(
                [
                    sys.executable,
                    "-u",
                    str(script),
                    "--host",
                    "127.0.0.1",
                    "--port",
                    str(free_port),
                    "--discover-port",
                    "0",
                    "--data-dir",
                    tmp,
                    "--name",
                    "Test-Relay",
                ],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            )
            try:
                info = None
                deadline = time.monotonic() + 5.0
                while time.monotonic() < deadline:
                    try:
                        with urllib.request.urlopen(f"http://127.0.0.1:{free_port}/lan-sync/v1/info", timeout=1.0) as r:
                            info = json.loads(r.read())
                            break
                    except OSError:
                        time.sleep(0.05)
                self.assertIsNotNone(info, "Relay HTTP server did not start in time")
                self.assertEqual(info["name"], "Test-Relay")
                self.assertEqual(info["groupHash"], group_hash(token))

                req = urllib.request.Request(
                    f"http://127.0.0.1:{free_port}/lan-sync/v1/history/changes?since=0",
                    headers={"X-Lan-Sync-Token": token},
                )
                with urllib.request.urlopen(req, timeout=2.0) as r:
                    self.assertEqual(json.loads(r.read())["changes"], [])
            finally:
                child.send_signal(signal.SIGTERM)
                stdout, stderr = child.communicate(timeout=5.0)

            self.assertEqual(child.returncode, 0, stderr)
            combined_logs = stdout + "\n" + stderr
            self.assertNotIn(token, combined_logs)
            self.assertIn(str(token_file), combined_logs)

    def test_discovery_responder_recovers_from_transient_udp_errors(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            responder = DiscoveryResponder(0, store, name="Home-PC", http_port=9979)
            probe_payload = json.dumps(
                {
                    "magic": "tv-lan-sync",
                    "protocol": 1,
                    "type": "discover",
                    "fromNodeId": "peer1",
                    "groupHash": group_hash("secret123456"),
                }
            ).encode("utf-8")
            sent: list[tuple[bytes, tuple[str, int]]] = []
            events = iter(
                [
                    ConnectionResetError(10054, "An existing connection was forcibly closed by the remote host"),
                    OSError(errno.EMSGSIZE, "Message too long"),
                    OSError(10040, "WSAEMSGSIZE"),
                    (probe_payload, ("192.168.1.50", 54321)),
                ]
            )

            class FakeUdpSocket:
                def recvfrom(self, _bufsize: int):
                    item = next(events, None)
                    if item is None:
                        responder._stop_event.set()
                        raise socket.timeout()
                    if isinstance(item, BaseException):
                        raise item
                    return item

                def sendto(self, data: bytes, addr: tuple[str, int]) -> int:
                    sent.append((data, addr))
                    return len(data)

            responder._sock = FakeUdpSocket()  # type: ignore[assignment]
            responder._serve_loop()

            self.assertEqual(len(sent), 1)
            ann = json.loads(sent[0][0].decode("utf-8"))
            self.assertEqual(sent[0][1], ("192.168.1.50", 54321))
            self.assertEqual((ann["type"], ann["httpPort"], ann["role"]), ("announce", 9979, "relay"))

    def test_http_unrecognized_verb_malformed_url_and_socket_timeout(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            logs: list[str] = []
            srv = RelayHttpServer(("127.0.0.1", 0), store, name="Home-PC", log_fn=logs.append)
            port = srv.server_address[1]
            t = threading.Thread(target=srv.serve_forever, daemon=True)
            t.start()
            try:
                # Handler must have a bounded socket timeout
                self.assertIsNotNone(RelayRequestHandler.timeout)
                self.assertGreater(RelayRequestHandler.timeout, 0)

                # Unrecognized verb (TRACE / PROPFIND) from LAN peer -> JSON 405/501 with security headers
                for verb, path in [("TRACE", "/lan-sync/v1/info"), ("PROPFIND", "/lan-sync/v1/history/changes")]:
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                    try:
                        conn.request(verb, path)
                        resp = conn.getresponse()
                        body = resp.read()
                        self.assertIn(resp.status, (405, 501), verb)
                        self.assertEqual(resp.getheader("Cache-Control"), "no-store")
                        self.assertEqual(resp.getheader("X-Content-Type-Options"), "nosniff")
                        self.assertIn("application/json", resp.getheader("Content-Type") or "")
                        parsed = json.loads(body.decode("utf-8"))
                        self.assertIn("error", parsed)
                    finally:
                        conn.close()

                # Unrecognized verb from non-LAN peer in --lan-only mode MUST return JSON 403 with security headers
                with mock.patch.object(srv, "allow_wan", False), mock.patch("relay_server.is_local_peer", return_value=False):
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                    try:
                        conn.request("TRACE", "/lan-sync/v1/info")
                        resp = conn.getresponse()
                        body = resp.read()
                        self.assertEqual(resp.status, 403)
                        self.assertEqual(resp.getheader("Cache-Control"), "no-store")
                        self.assertEqual(resp.getheader("X-Content-Type-Options"), "nosniff")
                        self.assertIn("application/json", resp.getheader("Content-Type") or "")
                        self.assertEqual(json.loads(body.decode("utf-8"))["error"], "FORBIDDEN_NON_LAN")
                    finally:
                        conn.close()

                # Unrecognized verb from non-LAN peer in WAN mode without token MUST return JSON 401
                with mock.patch("relay_server.is_local_peer", return_value=False):
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                    try:
                        conn.request("TRACE", "/lan-sync/v1/info")
                        resp = conn.getresponse()
                        body = resp.read()
                        self.assertEqual(resp.status, 401)
                        self.assertEqual(resp.getheader("Cache-Control"), "no-store")
                        self.assertEqual(resp.getheader("X-Content-Type-Options"), "nosniff")
                        self.assertEqual(json.loads(body.decode("utf-8"))["error"], "UNAUTHORIZED")
                    finally:
                        conn.close()

                # Malformed URL path must not crash log_request or handler
                raw_sock = socket.create_connection(("127.0.0.1", port), timeout=2.0)
                try:
                    raw_sock.sendall(b"GET http://[bad HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
                    raw_resp = raw_sock.recv(4096)
                    self.assertIn(b"400", raw_resp)
                    self.assertIn(b"application/json", raw_resp)
                    self.assertIn(b"no-store", raw_resp)
                finally:
                    raw_sock.close()

                # Mid-body stall must time out cleanly instead of hanging forever
                with mock.patch.object(RelayRequestHandler, "timeout", 0.2):
                    stall_sock = socket.create_connection(("127.0.0.1", port), timeout=2.0)
                    try:
                        stall_sock.sendall(
                            b"POST /lan-sync/v1/history/changes HTTP/1.1\r\n"
                            b"Host: 127.0.0.1\r\n"
                            b"Content-Type: application/json\r\n"
                            b"X-Lan-Sync-Token: secret123456\r\n"
                            b"Content-Length: 100\r\n"
                            b"\r\n"
                            b"{\"pro"
                        )
                        stall_sock.settimeout(1.5)
                        start = time.monotonic()
                        chunk = stall_sock.recv(1024)
                        elapsed = time.monotonic() - start
                        self.assertEqual(chunk, b"")
                        self.assertLess(elapsed, 1.2)
                    finally:
                        stall_sock.close()

                # Logs must never leak plaintext token
                self.assertFalse(any("secret123456" in line for line in logs))
            finally:
                srv.shutdown()
                srv.server_close()
                t.join(timeout=2.0)

    def test_discovery_responder_starts_cleanly_on_windows_nt(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            real_socket_cls = socket.socket

            class WindowsCompatSocket(real_socket_cls):
                def ioctl(self, control: int, option: object):
                    # Mirror CPython Windows socket.ioctl(), which raises ValueError for SIO_UDP_CONNRESET.
                    raise ValueError(f"invalid ioctl command {control:#x}")

            udp = DiscoveryResponder(0, store, name="Win-PC", http_port=9979, bind_host="127.0.0.1")
            with mock.patch.object(os, "name", "nt"), mock.patch("relay_server.socket.socket", WindowsCompatSocket):
                udp.start()
            try:
                self.assertGreater(udp.port, 0)
                probe = real_socket_cls(socket.AF_INET, socket.SOCK_DGRAM)
                try:
                    probe.settimeout(2.0)
                    probe.sendto(
                        json.dumps(
                            {
                                "magic": "tv-lan-sync",
                                "protocol": 1,
                                "type": "discover",
                                "fromNodeId": "peer1",
                                "groupHash": group_hash("secret123456"),
                            }
                        ).encode("utf-8"),
                        ("127.0.0.1", udp.port),
                    )
                    raw, _ = probe.recvfrom(2048)
                    ann = json.loads(raw.decode("utf-8"))
                    self.assertEqual((ann["type"], ann["name"], ann["httpPort"]), ("announce", "Win-PC", 9979))
                finally:
                    probe.close()
            finally:
                udp.stop()

    def test_ascii_only_tokens_startup_lines_strict_int_and_431_close(self):
        import lan_sync_relay
        import relay_server

        # Finding 8: non-printable-ASCII tokens rejected from override and token.txt.
        for bad_token in ("密码123", "abc\x07def", "line1\nline2", "tab\there"):
            with tempfile.TemporaryDirectory() as tmp:
                with self.assertRaisesRegex(ValueError, "INVALID_TOKEN"):
                    RelayStore(Path(tmp), token_override=bad_token)
            with tempfile.TemporaryDirectory() as tmp:
                (Path(tmp) / "token.txt").write_text(bad_token + "\n", encoding="utf-8")
                with self.assertRaisesRegex(ValueError, "INVALID_TOKEN"):
                    RelayStore(Path(tmp))

        # Finding 13: startup lines distinguish --discover-port 0 vs UDP bind failure, and use effective relay name.
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            disabled_lines = lan_sync_relay.format_startup_lines(
                store=store,
                name="Relay-A",
                host="0.0.0.0",
                port=9979,
                discover_port=0,
                token_from_override=True,
                requested_discover_port=0,
            )
            self.assertTrue(any("disabled (--discover-port 0)" in line for line in disabled_lines))
            failed_lines = lan_sync_relay.format_startup_lines(
                store=store,
                name="Relay-A",
                host="0.0.0.0",
                port=9979,
                discover_port=0,
                token_from_override=True,
                requested_discover_port=9980,
            )
            self.assertTrue(any("failed to bind :9980" in line for line in failed_lines))
            self.assertFalse(any("--discover-port 0" in line for line in failed_lines))

            srv_empty_name = RelayHttpServer(("127.0.0.1", 0), store, name="")
            try:
                self.assertTrue(bool(srv_empty_name.relay_name))
            finally:
                srv_empty_name.server_close()

        # Finding 14: _parse_strict_int rejects non-ASCII digits and signed Content-Length, and 431 sends Connection: close.
        for bad_int in ("١٢٣", "²", "1_0", ""):
            with self.assertRaises(ValueError):
                relay_server._parse_strict_int(bad_int)
        with self.assertRaises(ValueError):
            relay_server._parse_strict_int("+10", allow_sign=False)
        with self.assertRaises(ValueError):
            relay_server._parse_strict_int("-1", allow_sign=False)
        self.assertEqual(relay_server._parse_strict_int("42", allow_sign=False), 42)

        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            srv = RelayHttpServer(("127.0.0.1", 0), store, name="Strict-Relay")
            port = srv.server_address[1]
            t = threading.Thread(target=srv.serve_forever, daemon=True)
            t.start()
            try:
                # Non-ASCII digits in query parameter rejected with 400.
                conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                try:
                    conn.request(
                        "GET",
                        "/lan-sync/v1/history/changes?since=%D9%A1",
                        headers={"X-Lan-Sync-Token": "secret123456"},
                    )
                    resp = conn.getresponse()
                    resp.read()
                    self.assertEqual(resp.status, 400)
                finally:
                    conn.close()

                # Signed or non-ASCII Content-Length rejected with 400 INVALID_CONTENT_LENGTH.
                for bad_cl in (b"+2", b"-1", b"\xb2"):
                    raw_sock = socket.create_connection(("127.0.0.1", port), timeout=2.0)
                    try:
                        raw_sock.sendall(
                            b"POST /lan-sync/v1/history/changes HTTP/1.1\r\n"
                            b"Host: 127.0.0.1\r\n"
                            b"Content-Type: application/json\r\n"
                            b"X-Lan-Sync-Token: secret123456\r\n"
                            b"Content-Length: " + bad_cl + b"\r\n"
                            b"\r\n"
                            b"{}"
                        )
                        raw_sock.settimeout(2.0)
                        chunks = []
                        while True:
                            chunk = raw_sock.recv(4096)
                            if not chunk:
                                break
                            chunks.append(chunk)
                        raw_resp = b"".join(chunks)
                        self.assertIn(b"400", raw_resp)
                        self.assertIn(b"INVALID_CONTENT_LENGTH", raw_resp)
                    finally:
                        raw_sock.close()

                # HTTP 431 (exceeding >100 headers) returns JSON 431 with Connection: close.
                hdrs = "".join(f"X-Pad-{i}: v\r\n" for i in range(120)).encode("ascii")
                raw_sock = socket.create_connection(("127.0.0.1", port), timeout=2.0)
                try:
                    raw_sock.sendall(b"GET /lan-sync/v1/info HTTP/1.1\r\nHost: 127.0.0.1\r\n" + hdrs + b"\r\n")
                    raw_sock.settimeout(2.0)
                    chunks = []
                    while True:
                        chunk = raw_sock.recv(4096)
                        if not chunk:
                            break
                        chunks.append(chunk)
                    raw_resp = b"".join(chunks)
                    self.assertIn(b"431", raw_resp)
                    self.assertIn(b"Connection: close", raw_resp)
                    self.assertIn(b"REQUEST_HEADER_FIELDS_TOO_LARGE", raw_resp)
                finally:
                    raw_sock.close()
            finally:
                srv.shutdown()
                srv.server_close()
                t.join(timeout=2.0)

    def test_wan_mode_requires_auth_on_info_and_rate_limits_by_ip_and_ipv6_prefix(self):
        import relay_server

        # Verify AuthRateLimiter groups public IPv6 by /64, unwraps IPv4-mapped IPv6, and bounds memory.
        limiter = relay_server.AuthRateLimiter(max_failures=3, window_seconds=60.0, max_keys=16)
        self.assertEqual(relay_server._rate_limit_key("::ffff:203.0.113.5"), "203.0.113.5")
        self.assertEqual(relay_server._rate_limit_key("240e:3b4:1234:5678::1"), "240e:3b4:1234:5678::/64")
        self.assertEqual(relay_server._rate_limit_key("240e:3b4:1234:5678::abcd"), "240e:3b4:1234:5678::/64")
        self.assertEqual(relay_server._rate_limit_key("fe80::1"), "fe80::1")

        limiter.record_failure("240e:3b4:1234:5678::1", now=100.0)
        limiter.record_failure("240e:3b4:1234:5678::2", now=105.0)
        self.assertEqual(limiter.retry_after("240e:3b4:1234:5678::9", now=106.0), 0)
        limiter.record_failure("240e:3b4:1234:5678::3", now=110.0)
        self.assertGreater(limiter.retry_after("240e:3b4:1234:5678::99", now=115.0), 0)
        # Separate /64 is unaffected.
        self.assertEqual(limiter.retry_after("240e:3b4:1234:9999::1", now=115.0), 0)
        # Window expiration unblocks cleanly.
        self.assertEqual(limiter.retry_after("240e:3b4:1234:5678::1", now=161.0), 0)
        # Bounded key map under flood.
        for i in range(40):
            limiter.record_failure(f"198.51.100.{i + 1}", now=200.0 + i)
        self.assertLessEqual(len(limiter._failures), 16)

        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            srv = RelayHttpServer(("127.0.0.1", 0), store, name="WAN-PC", auth_rate_limit=3, auth_rate_window=60.0)
            port = srv.server_address[1]
            t = threading.Thread(target=srv.serve_forever, daemon=True)
            t.start()
            try:
                wan_ip = {"value": "240e:3b4:1234:5678::1"}
                with mock.patch.object(
                    relay_server.RelayRequestHandler, "_client_ip", lambda _self: wan_ip["value"]
                ):
                    # Unauthenticated WAN GET /info and unknown path -> 401 (no metadata or route leak)
                    for path in ("/lan-sync/v1/info", "/lan-sync/v1/unknown"):
                        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                        try:
                            conn.request("GET", path)
                            resp = conn.getresponse()
                            body = json.loads(resp.read().decode("utf-8"))
                            self.assertEqual(resp.status, 401, path)
                            self.assertEqual(body, {"error": "UNAUTHORIZED"})
                            self.assertNotIn("groupHash", body)
                            self.assertNotIn("nodeId", body)
                        finally:
                            conn.close()

                    # Third failed auth from another host in the same /64 -> 401; fourth -> 429 TOO_MANY_REQUESTS
                    wan_ip["value"] = "240e:3b4:1234:5678::2"
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                    try:
                        conn.request("GET", "/lan-sync/v1/info", headers={"X-Lan-Sync-Token": "wrong"})
                        resp = conn.getresponse()
                        resp.read()
                        self.assertEqual(resp.status, 401)
                    finally:
                        conn.close()

                    wan_ip["value"] = "240e:3b4:1234:5678::99"
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                    try:
                        conn.request("GET", "/lan-sync/v1/info", headers={"X-Lan-Sync-Token": "secret123456"})
                        resp = conn.getresponse()
                        body = json.loads(resp.read().decode("utf-8"))
                        self.assertEqual(resp.status, 429)
                        self.assertEqual(body["error"], "TOO_MANY_REQUESTS")
                        self.assertGreaterEqual(int(resp.getheader("Retry-After") or "0"), 1)
                    finally:
                        conn.close()

                    # A different WAN /64 with valid token succeeds on /info and /history/changes
                    wan_ip["value"] = "240e:3b4:1234:9999::1"
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                    try:
                        conn.request("GET", "/lan-sync/v1/info", headers={"X-Lan-Sync-Token": "secret123456"})
                        resp = conn.getresponse()
                        info = json.loads(resp.read().decode("utf-8"))
                        self.assertEqual(resp.status, 200)
                        self.assertEqual(info["name"], "WAN-PC")
                        self.assertEqual(info["groupHash"], group_hash("secret123456"))
                    finally:
                        conn.close()

                    push_body = json.dumps(
                        {
                            "protocol": 1,
                            "fromNodeId": "phone-5g",
                            "entries": [
                                {
                                    "kind": "history",
                                    "scope": "a" * 64,
                                    "key": "s@@@1",
                                    "revision": 5000,
                                    "device": "phone-5g",
                                    "deleted": False,
                                    "value": {"vodName": "WAN Show", "createTime": 5000, "position": 12000, "duration": 60000},
                                }
                            ],
                        }
                    ).encode("utf-8")
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                    try:
                        conn.request(
                            "POST",
                            "/lan-sync/v1/history/changes",
                            body=push_body,
                            headers={"Content-Type": "application/json", "X-Lan-Sync-Token": "secret123456"},
                        )
                        resp = conn.getresponse()
                        pushed = json.loads(resp.read().decode("utf-8"))
                        self.assertEqual(resp.status, 200)
                        self.assertEqual(pushed["accepted"], 1)
                    finally:
                        conn.close()
            finally:
                srv.shutdown()
                srv.server_close()
                t.join(timeout=2.0)

    def test_dual_stack_ipv6_and_optional_tls_and_cli_flags(self):
        import lan_sync_relay
        import shutil
        import ssl

        # CLI defaults & flags
        with mock.patch.dict(os.environ, {}, clear=False):
            for k in ("TV_LAN_SYNC_HOST", "TV_LAN_SYNC_ALLOW_WAN", "TV_LAN_SYNC_TLS_CERT", "TV_LAN_SYNC_TLS_KEY"):
                os.environ.pop(k, None)
            args_default = lan_sync_relay.build_parser().parse_args([])
            self.assertEqual(args_default.host, "")
            self.assertTrue(args_default.allow_wan)
            args_lan = lan_sync_relay.build_parser().parse_args(["--lan-only"])
            self.assertFalse(args_lan.allow_wan)

        with mock.patch.dict(os.environ, {"TV_LAN_SYNC_ALLOW_WAN": "0"}, clear=False):
            self.assertFalse(lan_sync_relay.build_parser().parse_args([]).allow_wan)
            self.assertTrue(lan_sync_relay.build_parser().parse_args(["--allow-wan"]).allow_wan)

        # Startup formatting brackets IPv6 hosts and shows scheme/dual-stack/WAN mode
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            lines = lan_sync_relay.format_startup_lines(
                store=store,
                name="Home-V6",
                host="::",
                port=9979,
                discover_port=9980,
                token_from_override=False,
                allow_wan=True,
                tls_enabled=True,
                dual_stack=True,
            )
            self.assertTrue(any("https://[::]:9979/lan-sync/v1 (dual-stack IPv4+IPv6)" in line for line in lines))
            self.assertTrue(any("TLS + mandatory token" in line for line in lines))

            # Half-configured TLS rejected by server and CLI
            with self.assertRaisesRegex(ValueError, "TLS_CERT_AND_KEY_REQUIRED"):
                RelayHttpServer(("127.0.0.1", 0), store, tls_cert="/tmp/only-cert.pem")
            self.assertEqual(lan_sync_relay.main(["--data-dir", tmp, "--tls-cert", "/tmp/only-cert.pem"]), 2)

        # Dual-stack IPv6 '::' serves both [::1] and 127.0.0.1 on the same port when supported by OS
        if socket.has_ipv6:
            with tempfile.TemporaryDirectory() as tmp:
                store = RelayStore(Path(tmp), token_override="secret123456")
                logs: list[str] = []
                try:
                    srv = RelayHttpServer(("::", 0), store, name="DualStack-PC", log_fn=logs.append)
                except OSError:
                    srv = None
                if srv is not None:
                    port = srv.server_address[1]
                    t = threading.Thread(target=srv.serve_forever, daemon=True)
                    t.start()
                    try:
                        conn6 = http.client.HTTPConnection("::1", port, timeout=2.0)
                        try:
                            conn6.request("GET", "/lan-sync/v1/info", headers={"X-Lan-Sync-Token": "secret123456"})
                            resp6 = conn6.getresponse()
                            info6 = json.loads(resp6.read().decode("utf-8"))
                            self.assertEqual(resp6.status, 200)
                            self.assertEqual(info6["name"], "DualStack-PC")
                        finally:
                            conn6.close()

                        if srv.dual_stack:
                            conn4 = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                            try:
                                conn4.request("GET", "/lan-sync/v1/info", headers={"X-Lan-Sync-Token": "secret123456"})
                                resp4 = conn4.getresponse()
                                info4 = json.loads(resp4.read().decode("utf-8"))
                                self.assertEqual(resp4.status, 200)
                                self.assertEqual(info4["name"], "DualStack-PC")
                            finally:
                                conn4.close()
                            self.assertTrue(any("peer=127.0.0.1" in line for line in logs))
                    finally:
                        srv.shutdown()
                        srv.server_close()
                        t.join(timeout=2.0)

        # Native optional TLS test (when openssl is available)
        if shutil.which("openssl"):
            with tempfile.TemporaryDirectory() as tmp:
                cert_path = Path(tmp) / "cert.pem"
                key_path = Path(tmp) / "key.pem"
                subprocess.run(
                    [
                        "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                        "-keyout", str(key_path), "-out", str(cert_path),
                        "-days", "1", "-subj", "/CN=localhost",
                        "-addext", "subjectAltName=DNS:localhost,IP:127.0.0.1,IP:::1",
                    ],
                    check=True,
                    capture_output=True,
                )
                store = RelayStore(Path(tmp) / "data", token_override="secret123456")
                srv = RelayHttpServer(("127.0.0.1", 0), store, name="TLS-PC", tls_cert=cert_path, tls_key=key_path)
                port = srv.server_address[1]
                self.assertTrue(srv.tls_enabled)
                t = threading.Thread(target=srv.serve_forever, daemon=True)
                t.start()
                try:
                    # Plaintext garbage must fail TLS handshake cleanly without crashing the server.
                    bad = socket.create_connection(("127.0.0.1", port), timeout=2.0)
                    try:
                        bad.sendall(b"GET /lan-sync/v1/info HTTP/1.1\r\nHost: localhost\r\n\r\n")
                        bad.settimeout(1.0)
                        try:
                            bad.recv(1024)
                        except OSError:
                            pass
                    finally:
                        bad.close()

                    client_ctx = ssl.create_default_context(cafile=str(cert_path))
                    conn = http.client.HTTPSConnection("127.0.0.1", port, timeout=2.0, context=client_ctx)
                    try:
                        conn.request("GET", "/lan-sync/v1/info", headers={"X-Lan-Sync-Token": "secret123456"})
                        resp = conn.getresponse()
                        info = json.loads(resp.read().decode("utf-8"))
                        self.assertEqual(resp.status, 200)
                        self.assertEqual(info["name"], "TLS-PC")
                    finally:
                        conn.close()
                finally:
                    srv.shutdown()
                    srv.server_close()
                    t.join(timeout=2.0)

    def test_all_json_responses_include_connection_close_header(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            srv = RelayHttpServer(("127.0.0.1", 0), store, name="Close-PC")
            port = srv.server_address[1]
            t = threading.Thread(target=srv.serve_forever, daemon=True)
            t.start()
            try:
                push_body = json.dumps(
                    {
                        "protocol": 1,
                        "fromNodeId": "peer-close",
                        "entries": [
                            {
                                "kind": "history",
                                "scope": "b" * 64,
                                "key": "site@@@ep1",
                                "revision": 1234,
                                "device": "peer-close",
                                "deleted": False,
                                "value": {"vodName": "Show", "createTime": 1234, "position": 1000, "duration": 2000},
                            }
                        ],
                    }
                ).encode("utf-8")

                cases = [
                    ("GET", "/lan-sync/v1/info", None, {}, 200),
                    ("GET", "/lan-sync/v1/history/changes?since=0&limit=50", None, {"X-Lan-Sync-Token": "secret123456"}, 200),
                    (
                        "POST",
                        "/lan-sync/v1/history/changes",
                        push_body,
                        {"Content-Type": "application/json", "X-Lan-Sync-Token": "secret123456"},
                        200,
                    ),
                    ("GET", "/lan-sync/v1/history/changes?since=0", None, {}, 401),
                    ("GET", "/lan-sync/v1/unknown", None, {}, 404),
                    ("POST", "/lan-sync/v1/info", b"{}", {"Content-Type": "application/json"}, 405),
                ]
                for method, path, body, headers, expected_status in cases:
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                    try:
                        conn.request(method, path, body=body, headers=headers)
                        resp = conn.getresponse()
                        resp.read()
                        self.assertEqual(resp.status, expected_status, f"{method} {path}")
                        conn_headers = [v.lower() for k, v in resp.getheaders() if k.lower() == "connection"]
                        self.assertEqual(conn_headers, ["close"], f"{method} {path} headers={resp.getheaders()}")
                    finally:
                        conn.close()

                # Responses that pass Connection: close explicitly (e.g. 403) must not duplicate the header.
                with mock.patch.object(srv, "allow_wan", False), mock.patch("relay_server.is_local_peer", return_value=False):
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                    try:
                        conn.request("GET", "/lan-sync/v1/info")
                        resp = conn.getresponse()
                        resp.read()
                        self.assertEqual(resp.status, 403)
                        conn_headers = [v.lower() for k, v in resp.getheaders() if k.lower() == "connection"]
                        self.assertEqual(conn_headers, ["close"], f"403 headers={resp.getheaders()}")
                    finally:
                        conn.close()

                # Raw HTTP/1.1 Keep-Alive wire request must receive explicit Connection: close and EOF after body.
                raw_sock = socket.create_connection(("127.0.0.1", port), timeout=2.0)
                try:
                    raw_sock.sendall(
                        b"GET /lan-sync/v1/info HTTP/1.1\r\n"
                        b"Host: 127.0.0.1\r\n"
                        b"Connection: Keep-Alive\r\n\r\n"
                    )
                    chunks: list[bytes] = []
                    while True:
                        chunk = raw_sock.recv(4096)
                        if not chunk:
                            break
                        chunks.append(chunk)
                    raw_resp = b"".join(chunks)
                    header_block = raw_resp.split(b"\r\n\r\n", 1)[0].decode("iso-8859-1")
                    self.assertIn("connection: close", header_block.lower())
                finally:
                    raw_sock.close()
            finally:
                srv.shutdown()
                srv.server_close()
                t.join(timeout=2.0)

    def test_reverse_proxy_auth_headers_and_per_client_rate_limiting(self):
        import relay_server

        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")

            # 1) trust_proxy=False: loopback requests carrying forwarding headers MUST be treated as WAN.
            srv_untrusted = RelayHttpServer(("127.0.0.1", 0), store, name="Proxy-Untrusted", trust_proxy=False)
            port = srv_untrusted.server_address[1]
            t = threading.Thread(target=srv_untrusted.serve_forever, daemon=True)
            t.start()
            try:
                # Plain loopback without forwarding headers remains local (200 on /info without token).
                conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                try:
                    conn.request("GET", "/lan-sync/v1/info")
                    resp = conn.getresponse()
                    resp.read()
                    self.assertEqual(resp.status, 200)
                finally:
                    conn.close()

                # Loopback WITH any forwarding header requires auth on /info even when trust_proxy=False.
                for hdr_name, hdr_val in (
                    ("X-Forwarded-For", "203.0.113.5"),
                    ("X-Forwarded-For", "192.168.1.50"),
                    ("X-Real-IP", "203.0.113.5"),
                    ("Forwarded", "for=203.0.113.5;proto=https"),
                ):
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                    try:
                        conn.request("GET", "/lan-sync/v1/info", headers={hdr_name: hdr_val})
                        resp = conn.getresponse()
                        body = json.loads(resp.read().decode("utf-8"))
                        self.assertEqual(resp.status, 401, f"{hdr_name}: {hdr_val}")
                        self.assertEqual(body["error"], "UNAUTHORIZED")
                    finally:
                        conn.close()

                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                    try:
                        conn.request(
                            "GET",
                            "/lan-sync/v1/info",
                            headers={hdr_name: hdr_val, "X-Lan-Sync-Token": "secret123456"},
                        )
                        resp = conn.getresponse()
                        resp.read()
                        self.assertEqual(resp.status, 200, f"{hdr_name}: {hdr_val}")
                    finally:
                        conn.close()

                # --lan-only rejects proxied requests on loopback when trust_proxy=False.
                with mock.patch.object(srv_untrusted, "allow_wan", False):
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                    try:
                        conn.request(
                            "GET",
                            "/lan-sync/v1/info",
                            headers={"X-Forwarded-For": "203.0.113.5", "X-Lan-Sync-Token": "secret123456"},
                        )
                        resp = conn.getresponse()
                        body = json.loads(resp.read().decode("utf-8"))
                        self.assertEqual(resp.status, 403)
                        self.assertEqual(body["error"], "FORBIDDEN_NON_LAN")
                    finally:
                        conn.close()
            finally:
                srv_untrusted.shutdown()
                srv_untrusted.server_close()
                t.join(timeout=2.0)

            # 2) trust_proxy=True: extracts real client IP from loopback only, enforces per-client rate limits.
            logs: list[str] = []
            srv_trusted = RelayHttpServer(
                ("127.0.0.1", 0),
                store,
                name="Proxy-Trusted",
                log_fn=logs.append,
                trust_proxy=True,
                auth_rate_limit=3,
                auth_rate_window=60.0,
            )
            port2 = srv_trusted.server_address[1]
            t2 = threading.Thread(target=srv_trusted.serve_forever, daemon=True)
            t2.start()
            try:
                # Header extraction edge cases on loopback:
                cases = [
                    # Spoofed leftmost loopback ignored; rightmost non-loopback WAN IP wins -> 401
                    ({"X-Forwarded-For": "127.0.0.1, 203.0.113.10"}, 401),
                    # Chained local proxy hop -> rightmost non-loopback WAN IP wins -> 401
                    ({"X-Forwarded-For": "203.0.113.11, 127.0.0.1"}, 401),
                    # All loopback entries -> leftmost valid loopback -> local 200
                    ({"X-Forwarded-For": "127.0.0.1, ::1"}, 200),
                    # Invalid X-Forwarded-For -> proxy-unknown (non-local) -> 401
                    ({"X-Forwarded-For": "not-an-ip"}, 401),
                    # X-Real-IP WAN IPv6 -> 401; invalid -> proxy-unknown -> 401
                    ({"X-Real-IP": "240e:3b4:1234:5678::1"}, 401),
                    ({"X-Real-IP": "bad-ip"}, 401),
                    # RFC 7239 Forwarded with quoted bracketed IPv6 + port -> WAN -> 401
                    ({"Forwarded": 'for="[2001:db8:cafe::17]:4711";proto=https'}, 401),
                    # RFC 7239 Forwarded with quoted host containing decoy ;for=127.0.0.1 -> WAN -> 401
                    ({"Forwarded": 'for=203.0.113.12:54321;host="a,b;for=127.0.0.1"'}, 401),
                    # RFC 7239 Forwarded unknown -> proxy-unknown -> 401
                    ({"Forwarded": "for=unknown;proto=https"}, 401),
                    # Direct loopback without forwarding headers -> genuine local -> 200
                    ({}, 200),
                    # Proxied LAN client -> local -> 200
                    ({"X-Forwarded-For": "192.168.1.50"}, 200),
                ]
                for hdrs, expected_status in cases:
                    conn = http.client.HTTPConnection("127.0.0.1", port2, timeout=2.0)
                    try:
                        conn.request("GET", "/lan-sync/v1/info", headers=hdrs)
                        resp = conn.getresponse()
                        resp.read()
                        self.assertEqual(resp.status, expected_status, f"headers={hdrs}")
                    finally:
                        conn.close()
                self.assertTrue(any("peer=proxy-unknown" in line for line in logs), logs)

                # Per-client rate limiting behind proxy: client A gets 429, client B is unaffected!
                for _ in range(3):
                    conn = http.client.HTTPConnection("127.0.0.1", port2, timeout=2.0)
                    try:
                        conn.request(
                            "GET",
                            "/lan-sync/v1/info",
                            headers={"X-Forwarded-For": "198.51.100.10", "X-Lan-Sync-Token": "wrong"},
                        )
                        resp = conn.getresponse()
                        resp.read()
                        self.assertEqual(resp.status, 401)
                    finally:
                        conn.close()

                conn = http.client.HTTPConnection("127.0.0.1", port2, timeout=2.0)
                try:
                    conn.request(
                        "GET",
                        "/lan-sync/v1/info",
                        headers={"X-Forwarded-For": "198.51.100.10", "X-Lan-Sync-Token": "secret123456"},
                    )
                    resp = conn.getresponse()
                    resp.read()
                    self.assertEqual(resp.status, 429)
                finally:
                    conn.close()

                # Different client behind the same loopback proxy succeeds with valid token.
                conn = http.client.HTTPConnection("127.0.0.1", port2, timeout=2.0)
                try:
                    conn.request(
                        "GET",
                        "/lan-sync/v1/info",
                        headers={"X-Forwarded-For": "198.51.100.20", "X-Lan-Sync-Token": "secret123456"},
                    )
                    resp = conn.getresponse()
                    resp.read()
                    self.assertEqual(resp.status, 200)
                finally:
                    conn.close()

                # --lan-only with trust_proxy=True rejects proxied WAN client with 403, allows proxied LAN.
                with mock.patch.object(srv_trusted, "allow_wan", False):
                    conn = http.client.HTTPConnection("127.0.0.1", port2, timeout=2.0)
                    try:
                        conn.request(
                            "GET",
                            "/lan-sync/v1/info",
                            headers={"X-Forwarded-For": "198.51.100.20", "X-Lan-Sync-Token": "secret123456"},
                        )
                        resp = conn.getresponse()
                        resp.read()
                        self.assertEqual(resp.status, 403)
                    finally:
                        conn.close()

                    conn = http.client.HTTPConnection("127.0.0.1", port2, timeout=2.0)
                    try:
                        conn.request("GET", "/lan-sync/v1/info", headers={"X-Forwarded-For": "192.168.1.50"})
                        resp = conn.getresponse()
                        resp.read()
                        self.assertEqual(resp.status, 200)
                    finally:
                        conn.close()

                # Non-loopback socket peer MUST NEVER have forwarding headers trusted (anti-spoofing).
                with mock.patch.object(relay_server.RelayRequestHandler, "_client_ip", lambda _self: "203.0.113.99"):
                    conn = http.client.HTTPConnection("127.0.0.1", port2, timeout=2.0)
                    try:
                        conn.request("GET", "/lan-sync/v1/info", headers={"X-Forwarded-For": "127.0.0.1"})
                        resp = conn.getresponse()
                        resp.read()
                        self.assertEqual(resp.status, 401)
                    finally:
                        conn.close()

                    with mock.patch.object(srv_trusted, "allow_wan", False):
                        conn = http.client.HTTPConnection("127.0.0.1", port2, timeout=2.0)
                        try:
                            conn.request("GET", "/lan-sync/v1/info", headers={"X-Forwarded-For": "127.0.0.1"})
                            resp = conn.getresponse()
                            resp.read()
                            self.assertEqual(resp.status, 403)
                        finally:
                            conn.close()

                # Dual-stack IPv4-mapped loopback ::ffff:127.0.0.1 is recognized as loopback.
                with mock.patch.object(
                    relay_server.RelayRequestHandler, "_client_ip", lambda _self: "::ffff:127.0.0.1"
                ):
                    conn = http.client.HTTPConnection("127.0.0.1", port2, timeout=2.0)
                    try:
                        conn.request("GET", "/lan-sync/v1/info", headers={"X-Forwarded-For": "198.51.100.30"})
                        resp = conn.getresponse()
                        resp.read()
                        self.assertEqual(resp.status, 401)
                    finally:
                        conn.close()

                # Regression tests for fail-closed proxy parsing & cross-header spoofing:
                self.assertIsNone(relay_server._split_unquoted('for="unterminated', ","))
                self.assertIsNone(relay_server._split_unquoted('for="trailing-escape\\', ","))
                self.assertEqual(
                    relay_server._pick_forwarded_client_ip(["192.168.1.50", "unknown"]),
                    relay_server.PROXY_UNKNOWN_PEER,
                )
                self.assertEqual(
                    relay_server._pick_forwarded_client_ip(["bad", "127.0.0.1"]),
                    relay_server.PROXY_UNKNOWN_PEER,
                )
                self.assertEqual(
                    relay_server._pick_forwarded_client_ip(
                        relay_server._extract_forwarded_for_tokens(['for=192.168.1.50;host="unclosed, for=203.0.113.5'])
                    ),
                    relay_server.PROXY_UNKNOWN_PEER,
                )
                self.assertEqual(
                    relay_server._pick_forwarded_client_ip(
                        relay_server._extract_forwarded_for_tokens(["for=192.168.1.50, proto=https"])
                    ),
                    relay_server.PROXY_UNKNOWN_PEER,
                )
                self.assertEqual(
                    relay_server._pick_forwarded_client_ip(
                        relay_server._extract_forwarded_for_tokens(["for=192.168.1.50;for=203.0.113.5"])
                    ),
                    relay_server.PROXY_UNKNOWN_PEER,
                )

                spoof_cases = [
                    # Unclosed quote in Forwarded -> fail closed (401)
                    {"Forwarded": 'for=192.168.1.50;host="unclosed, for=203.0.113.5'},
                    # Trailing escape in Forwarded -> fail closed (401)
                    {"Forwarded": 'for="192.168.1.50\\'},
                    # Obfuscated/unknown rightmost hop after spoofed LAN IP -> fail closed (401)
                    {"X-Forwarded-For": "192.168.1.50, unknown"},
                    {"Forwarded": "for=192.168.1.50, for=_hidden"},
                    # Missing for= on rightmost Forwarded element -> fail closed (401)
                    {"Forwarded": "for=192.168.1.50, proto=https"},
                    # Duplicate for= in single Forwarded element -> fail closed (401)
                    {"Forwarded": "for=192.168.1.50;for=203.0.113.5"},
                    # Cross-header spoofing: attacker sends X-Forwarded-For LAN while proxy sets X-Real-IP WAN
                    {"X-Forwarded-For": "192.168.1.50", "X-Real-IP": "203.0.113.5"},
                    # Cross-header spoofing: attacker sends X-Forwarded-For LAN while proxy sets Forwarded WAN
                    {"X-Forwarded-For": "192.168.1.50", "Forwarded": "for=203.0.113.6"},
                    # Cross-header spoofing: attacker sends X-Forwarded-For LAN while proxy sets invalid X-Real-IP
                    {"X-Forwarded-For": "192.168.1.50", "X-Real-IP": "not-an-ip"},
                ]
                for spoof_hdrs in spoof_cases:
                    srv_trusted.rate_limiter.record_success(relay_server.PROXY_UNKNOWN_PEER)
                    conn = http.client.HTTPConnection("127.0.0.1", port2, timeout=2.0)
                    try:
                        conn.request("GET", "/lan-sync/v1/info", headers=spoof_hdrs)
                        resp = conn.getresponse()
                        resp.read()
                        self.assertEqual(resp.status, 401, f"spoof_hdrs={spoof_hdrs}")
                    finally:
                        conn.close()

                # Cross-header spoofing is also rejected with 403 in --lan-only mode.
                with mock.patch.object(srv_trusted, "allow_wan", False):
                    for lan_only_spoof in (
                        {"X-Forwarded-For": "192.168.1.50", "X-Real-IP": "203.0.113.5"},
                        {"X-Forwarded-For": "192.168.1.50", "Forwarded": "for=203.0.113.6"},
                        {"X-Forwarded-For": "192.168.1.50, unknown"},
                    ):
                        conn = http.client.HTTPConnection("127.0.0.1", port2, timeout=2.0)
                        try:
                            conn.request(
                                "GET",
                                "/lan-sync/v1/info",
                                headers={**lan_only_spoof, "X-Lan-Sync-Token": "secret123456"},
                            )
                            resp = conn.getresponse()
                            resp.read()
                            self.assertEqual(resp.status, 403, f"lan_only_spoof={lan_only_spoof}")
                        finally:
                            conn.close()

                # When ALL present forwarding headers agree the client is local, local access succeeds (200).
                conn = http.client.HTTPConnection("127.0.0.1", port2, timeout=2.0)
                try:
                    conn.request(
                        "GET",
                        "/lan-sync/v1/info",
                        headers={
                            "X-Forwarded-For": "192.168.1.50",
                            "X-Real-IP": "192.168.1.50",
                            "Forwarded": "for=192.168.1.50;proto=https",
                        },
                    )
                    resp = conn.getresponse()
                    resp.read()
                    self.assertEqual(resp.status, 200)
                finally:
                    conn.close()
            finally:
                srv_trusted.shutdown()
                srv_trusted.server_close()
                t2.join(timeout=2.0)

    def test_require_auth_all_and_new_cli_flags(self):
        import lan_sync_relay
        import relay_server

        with mock.patch.dict(os.environ, {}, clear=False):
            for k in ("TV_LAN_SYNC_TRUST_PROXY", "TV_LAN_SYNC_REQUIRE_AUTH_ALL"):
                os.environ.pop(k, None)
            args_default = lan_sync_relay.build_parser().parse_args([])
            self.assertFalse(args_default.trust_proxy)
            self.assertFalse(args_default.require_auth_all)
            args_flags = lan_sync_relay.build_parser().parse_args(["--trust-proxy", "--require-auth-all"])
            self.assertTrue(args_flags.trust_proxy)
            self.assertTrue(args_flags.require_auth_all)

        with mock.patch.dict(
            os.environ,
            {"TV_LAN_SYNC_TRUST_PROXY": "1", "TV_LAN_SYNC_REQUIRE_AUTH_ALL": "true"},
            clear=False,
        ):
            args_env = lan_sync_relay.build_parser().parse_args([])
            self.assertTrue(args_env.trust_proxy)
            self.assertTrue(args_env.require_auth_all)

        # Non-canonical unspecified IPv6 addresses are recognized properly.
        for unspec in ("::", "::0", "0:0:0:0:0:0:0:0"):
            self.assertTrue(relay_server._is_unspecified_ipv6(unspec), unspec)
        self.assertFalse(relay_server._is_unspecified_ipv6("::1"))
        self.assertFalse(relay_server._is_unspecified_ipv6("0.0.0.0"))

        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            lines = lan_sync_relay.format_startup_lines(
                store=store,
                name="AuthAll-PC",
                host="127.0.0.1",
                port=9979,
                discover_port=0,
                token_from_override=True,
                trust_proxy=True,
                require_auth_all=True,
            )
            self.assertTrue(any("--trust-proxy" in line for line in lines))
            self.assertTrue(any("--require-auth-all" in line for line in lines))

            srv = RelayHttpServer(("127.0.0.1", 0), store, name="AuthAll-PC", require_auth_all=True)
            port = srv.server_address[1]
            t = threading.Thread(target=srv.serve_forever, daemon=True)
            t.start()
            try:
                # Even direct loopback /info and unknown path require X-Lan-Sync-Token.
                for path in ("/lan-sync/v1/info", "/lan-sync/v1/unknown"):
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                    try:
                        conn.request("GET", path)
                        resp = conn.getresponse()
                        resp.read()
                        self.assertEqual(resp.status, 401, path)
                    finally:
                        conn.close()

                conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                try:
                    conn.request("GET", "/lan-sync/v1/info", headers={"X-Lan-Sync-Token": "secret123456"})
                    resp = conn.getresponse()
                    info = json.loads(resp.read().decode("utf-8"))
                    self.assertEqual(resp.status, 200)
                    self.assertEqual(info["name"], "AuthAll-PC")
                finally:
                    conn.close()
            finally:
                srv.shutdown()
                srv.server_close()
                t.join(timeout=2.0)

    def test_tls_discovery_scheme_cert_hot_reload_and_oversized_post(self):
        import shutil
        import ssl

        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp) / "data", token_override="secret123456")

            # DiscoveryResponder scheme parameter: http omits 'scheme', https includes 'scheme': 'https'.
            udp_http = DiscoveryResponder(0, store, name="HTTP-PC", http_port=9979, scheme="http")
            ann_http = json.loads(udp_http._build_announce().decode("utf-8"))
            self.assertEqual(ann_http["httpPort"], 9979)
            self.assertNotIn("scheme", ann_http)

            udp_https = DiscoveryResponder(0, store, name="HTTPS-PC", http_port=9979, scheme="https")
            ann_https = json.loads(udp_https._build_announce().decode("utf-8"))
            self.assertEqual(ann_https["httpPort"], 9979)
            self.assertEqual(ann_https["scheme"], "https")

            with self.assertRaisesRegex(ValueError, "INVALID_SCHEME"):
                DiscoveryResponder(0, store, name="Bad-PC", http_port=9979, scheme="ftp")

            if not shutil.which("openssl"):
                return

            def _gen_cert(cert_file: Path, key_file: Path, cn: str) -> None:
                subprocess.run(
                    [
                        "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                        "-keyout", str(key_file), "-out", str(cert_file),
                        "-days", "1", "-subj", f"/CN={cn}",
                        "-addext", "subjectAltName=DNS:localhost,IP:127.0.0.1",
                    ],
                    check=True,
                    capture_output=True,
                )

            cert1 = Path(tmp) / "cert1.pem"
            key1 = Path(tmp) / "key1.pem"
            cert2 = Path(tmp) / "cert2.pem"
            key2 = Path(tmp) / "key2.pem"
            active_cert = Path(tmp) / "active-cert.pem"
            active_key = Path(tmp) / "active-key.pem"
            _gen_cert(cert1, key1, "relay-v1")
            _gen_cert(cert2, key2, "relay-v2")
            active_cert.write_bytes(cert1.read_bytes())
            active_key.write_bytes(key1.read_bytes())

            logs: list[str] = []
            srv = RelayHttpServer(
                ("127.0.0.1", 0),
                store,
                name="TLS-Reload",
                log_fn=logs.append,
                tls_cert=active_cert,
                tls_key=active_key,
                tls_reload_interval=0.01,
            )
            port = srv.server_address[1]
            t = threading.Thread(target=srv.serve_forever, daemon=True)
            t.start()
            try:
                ctx1 = ssl.create_default_context(cafile=str(cert1))
                ctx2 = ssl.create_default_context(cafile=str(cert2))

                # Initial cert1 serves cleanly.
                conn = http.client.HTTPSConnection("127.0.0.1", port, timeout=2.0, context=ctx1)
                try:
                    conn.request("GET", "/lan-sync/v1/info", headers={"X-Lan-Sync-Token": "secret123456"})
                    resp = conn.getresponse()
                    resp.read()
                    self.assertEqual(resp.status, 200)
                finally:
                    conn.close()

                # Oversized POST over TLS returns 413 cleanly without corrupting TLS teardown.
                conn_big = http.client.HTTPSConnection("127.0.0.1", port, timeout=3.0, context=ctx1)
                try:
                    conn_big.request(
                        "POST",
                        "/lan-sync/v1/history/changes",
                        body=b"x" * (MAX_POST_BYTES + 128),
                        headers={"Content-Type": "application/json", "X-Lan-Sync-Token": "secret123456"},
                    )
                    resp_big = conn_big.getresponse()
                    body_big = json.loads(resp_big.read().decode("utf-8"))
                    self.assertEqual(resp_big.status, 413)
                    self.assertEqual(body_big["error"], "PAYLOAD_TOO_LARGE")
                finally:
                    conn_big.close()

                # Simulate transient mid-renewal failure: cert replaced with cert2 while key is still key1.
                active_cert.write_bytes(cert2.read_bytes())
                future_ns = time.time_ns() + 10_000_000_000
                os.utime(active_cert, ns=(future_ns, future_ns))
                srv._get_tls_context(force=True)
                self.assertTrue(any("reload failed" in line for line in logs), logs)

                # Previous valid cert1 MUST still keep serving during the failed reload!
                conn_still1 = http.client.HTTPSConnection("127.0.0.1", port, timeout=2.0, context=ctx1)
                try:
                    conn_still1.request("GET", "/lan-sync/v1/info", headers={"X-Lan-Sync-Token": "secret123456"})
                    resp_still1 = conn_still1.getresponse()
                    resp_still1.read()
                    self.assertEqual(resp_still1.status, 200)
                finally:
                    conn_still1.close()

                # Now complete renewal by writing matching key2 with a bumped mtime.
                active_key.write_bytes(key2.read_bytes())
                future_ns2 = future_ns + 10_000_000_000
                os.utime(active_cert, ns=(future_ns2, future_ns2))
                os.utime(active_key, ns=(future_ns2, future_ns2))
                time.sleep(0.02)

                # Next connection automatically reloads and presents cert2!
                conn2 = http.client.HTTPSConnection("127.0.0.1", port, timeout=2.0, context=ctx2)
                try:
                    conn2.request("GET", "/lan-sync/v1/info", headers={"X-Lan-Sync-Token": "secret123456"})
                    resp2 = conn2.getresponse()
                    resp2.read()
                    self.assertEqual(resp2.status, 200)
                finally:
                    conn2.close()
                self.assertTrue(any("Reloaded TLS certificate and key" in line for line in logs), logs)

                # Old CA cert1 no longer validates the rotated cert2.
                conn_old = http.client.HTTPSConnection("127.0.0.1", port, timeout=2.0, context=ctx1)
                try:
                    with self.assertRaises(ssl.SSLError):
                        conn_old.request("GET", "/lan-sync/v1/info")
                finally:
                    conn_old.close()
            finally:
                srv.shutdown()
                srv.server_close()
                t.join(timeout=2.0)

    def test_atomic_replace_retry_pruned_tombstone_next_seq_and_strict_portable_url(self):
        # 1) Strict is_portable_url rejects NBSP/whitespace/backslash/@ in authority, leading/trailing Unicode space,
        # and C0/DEL/C1 controls anywhere, while preserving Release 5/6 compatibility for spaces/backslashes in path/query.
        for bad in (
            "https://example.com\u00a0/poster.jpg",
            "https://my example.com/poster.jpg",
            "https://example.com\u3000/poster.jpg",
            "https://example.com\\evil.com/poster.jpg",
            "https://example.com/poster.jpg\u00a0",
            "\u00a0https://example.com/poster.jpg",
            "https://example.com/poster\t.jpg",
            "https://example.com/poster\x7f.jpg",
            "https://example.com/poster\x85.jpg",
            "https://example.com/poster\x9b.jpg",
            "https://@example.com/poster.jpg",
        ):
            self.assertFalse(is_portable_url(bad), repr(bad))
        for legacy_ok in (
            "https://example.com/my poster.jpg",
            "https://example.com/a\\b.jpg",
            "https://example.com/pic.jpg?q=a b",
            "https://example.com/poster\u00a01.jpg",
        ):
            self.assertTrue(is_portable_url(legacy_ok), repr(legacy_ok))

        # 2) _atomic_write_text retries transient PermissionError / Windows sharing errors and cleans up on failure.
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / "state.json"
            real_replace = os.replace
            calls = {"count": 0}

            def flaky_replace(src, dst):
                calls["count"] += 1
                if calls["count"] == 1:
                    raise PermissionError("locked by antivirus")
                if calls["count"] == 2:
                    err = OSError("sharing violation")
                    err.winerror = 32
                    raise err
                return real_replace(src, dst)

            with mock.patch("relay_store.os.replace", side_effect=flaky_replace), mock.patch("relay_store.time.sleep"):
                relay_store._atomic_write_text(target, '{"ok":true}')
            self.assertEqual(calls["count"], 3)
            self.assertEqual(target.read_text(encoding="utf-8"), '{"ok":true}')
            self.assertEqual(list(Path(tmp).glob(".*.tmp")), [])

            # Exhausting all attempts raises and removes the temporary file.
            fail_calls = {"count": 0}

            def always_locked(src, dst):
                fail_calls["count"] += 1
                err = OSError("access denied")
                err.winerror = 5
                raise err

            with mock.patch("relay_store.os.replace", side_effect=always_locked), mock.patch("relay_store.time.sleep"):
                with self.assertRaises(OSError):
                    relay_store._atomic_write_text(target, '{"ok":false}')
            self.assertEqual(fail_calls["count"], relay_store._REPLACE_MAX_ATTEMPTS)
            self.assertEqual(list(Path(tmp).glob(".*.tmp")), [])
            self.assertEqual(target.read_text(encoding="utf-8"), '{"ok":true}')

        # 3) changes_since() final page returns nextSeq == latestSeq even when top tombstone was pruned.
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            scope = hashlib.sha256(b"0\nhttps://example.com/sub.json").hexdigest()
            now_ms = 2_000_000_000_000
            old_rev = now_ms - TOMBSTONE_PRUNE_AGE_MS - 10_000
            with mock.patch.object(relay_store, "MAX_RECORDS", 2):
                live_1 = {
                    "kind": "history",
                    "scope": scope,
                    "key": "s@@@1",
                    "revision": now_ms - 2,
                    "device": "a",
                    "deleted": False,
                    "value": {"vodName": "A", "createTime": 1, "position": 1, "duration": 10},
                }
                live_2 = {
                    "kind": "history",
                    "scope": scope,
                    "key": "s@@@2",
                    "revision": now_ms - 1,
                    "device": "a",
                    "deleted": False,
                    "value": {"vodName": "B", "createTime": 2, "position": 2, "duration": 10},
                }
                top_expired_tomb = {
                    "kind": "history",
                    "scope": scope,
                    "key": "s@@@old_top",
                    "revision": old_rev,
                    "device": "a",
                    "deleted": True,
                    "value": {},
                }
                store.merge_entries([live_1, live_2], "a", now_ms=now_ms)
                res = store.merge_entries([top_expired_tomb], "a", now_ms=now_ms)
                # Top tombstone took seq=3 and was pruned immediately; remaining records have max seq=2.
                self.assertEqual(res["latestSeq"], 3)
                final_page = store.changes_since(0, limit=10)
                self.assertFalse(final_page["hasMore"])
                self.assertEqual(final_page["latestSeq"], 3)
                self.assertEqual(final_page["changes"][-1]["seq"], 2)
                self.assertEqual(final_page["nextSeq"], 3)

    def test_logging_sanitization_oserror_500_windows_sockets_semaphore_and_graceful_shutdown(self):
        import lan_sync_relay
        import relay_server

        # 1) _configure_utf8_stdio reconfigures stdout/stderr safely and ignores stream errors.
        class FakeStream:
            def __init__(self, fail: bool = False):
                self.fail = fail
                self.calls: list[dict[str, str]] = []

            def reconfigure(self, **kwargs):
                if self.fail:
                    raise OSError("not supported")
                self.calls.append(kwargs)

        fake_out = FakeStream()
        fake_err = FakeStream(fail=True)
        with mock.patch.object(sys, "stdout", fake_out), mock.patch.object(sys, "stderr", fake_err):
            lan_sync_relay._configure_utf8_stdio()
        self.assertEqual(fake_out.calls, [{"encoding": "utf-8", "errors": "replace"}])

        # 2) Raw scanner bytes (0x80..0xFF) & log injection sanitized; throwing log_fn never aborts HTTP response.
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            logs: list[str] = []
            srv = RelayHttpServer(("127.0.0.1", 0), store, name="LogSafe-PC", log_fn=logs.append)
            port = srv.server_address[1]
            t = threading.Thread(target=srv.serve_forever, daemon=True)
            t.start()
            try:
                raw_sock = socket.create_connection(("127.0.0.1", port), timeout=2.0)
                try:
                    raw_sock.sendall(b"GET /scan/\x80\xff\x9b\x07 HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
                    chunks = []
                    while True:
                        c = raw_sock.recv(4096)
                        if not c:
                            break
                        chunks.append(c)
                    raw_resp = b"".join(chunks)
                    self.assertIn(b"404", raw_resp)
                    self.assertIn(b"NOT_FOUND", raw_resp)
                finally:
                    raw_sock.close()

                self.assertTrue(logs)
                for line in logs:
                    self.assertTrue(all(0x20 <= ord(ch) <= 0x7E for ch in line), repr(line))

                # Throwing log_fn must never prevent sending 200 OK.
                def exploding_log(_msg: str) -> None:
                    raise UnicodeEncodeError("gbk", "x", 0, 1, "illegal multibyte sequence")

                with mock.patch.object(srv, "log_fn", exploding_log):
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                    try:
                        conn.request("GET", "/lan-sync/v1/info")
                        resp = conn.getresponse()
                        info = json.loads(resp.read().decode("utf-8"))
                        self.assertEqual(resp.status, 200)
                        self.assertEqual(info["name"], "LogSafe-PC")
                    finally:
                        conn.close()

                # Unexpected OSError during store.merge_entries returns JSON 500 INTERNAL_ERROR instead of 0-byte drop.
                push_body = json.dumps(
                    {
                        "protocol": 1,
                        "fromNodeId": "peer1",
                        "entries": [
                            {
                                "kind": "history",
                                "scope": "a" * 64,
                                "key": "s@@@1",
                                "revision": 100,
                                "device": "peer1",
                                "deleted": False,
                                "value": {"vodName": "Show", "createTime": 100, "position": 10, "duration": 100},
                            }
                        ],
                    }
                ).encode("utf-8")
                with mock.patch.object(store, "merge_entries", side_effect=OSError(errno.ENOSPC, "No space left")):
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2.0)
                    try:
                        conn.request(
                            "POST",
                            "/lan-sync/v1/history/changes",
                            body=push_body,
                            headers={"Content-Type": "application/json", "X-Lan-Sync-Token": "secret123456"},
                        )
                        resp = conn.getresponse()
                        body = json.loads(resp.read().decode("utf-8"))
                        self.assertEqual(resp.status, 500)
                        self.assertEqual(body["error"], "INTERNAL_ERROR")
                    finally:
                        conn.close()
            finally:
                srv.shutdown()
                srv.server_close()
                t.join(timeout=2.0)

        # 3) Windows (os.name == "nt") disables SO_REUSEADDR and sets SO_EXCLUSIVEADDRUSE when available.
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            recorded_opts: list[tuple[int, int, int]] = []
            real_socket_cls = socket.socket

            class SpySocket(real_socket_cls):
                def setsockopt(self, level: int, optname: int, value: int, *args):
                    recorded_opts.append((level, optname, value))
                    if optname == 0x5A5A:
                        return
                    return super().setsockopt(level, optname, value, *args)

            with (
                mock.patch.object(os, "name", "nt"),
                mock.patch.object(socket, "SO_EXCLUSIVEADDRUSE", 0x5A5A, create=True),
                mock.patch("socket.socket", SpySocket),
                mock.patch("relay_server.socket.socket", SpySocket),
            ):
                srv_nt = RelayHttpServer(("127.0.0.1", 0), store, name="WinSock")
                udp_nt = DiscoveryResponder(0, store, name="WinSock", http_port=srv_nt.server_address[1], bind_host="127.0.0.1")
                udp_nt.start()
                try:
                    self.assertFalse(srv_nt.allow_reuse_address)
                finally:
                    udp_nt.stop()
                    srv_nt.server_close()

            reuse_calls = [o for o in recorded_opts if o[0] == socket.SOL_SOCKET and o[1] == socket.SO_REUSEADDR]
            excl_calls = [o for o in recorded_opts if o[0] == socket.SOL_SOCKET and o[1] == 0x5A5A and o[2] == 1]
            self.assertEqual(reuse_calls, [])
            self.assertEqual(len(excl_calls), 2)

        # 4) Bounded concurrency semaphore rejects excess connections cleanly without thread exhaustion.
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            srv_lim = RelayHttpServer(
                ("127.0.0.1", 0),
                store,
                name="Limited-PC",
                max_concurrent_requests=2,
                shutdown_join_timeout=1.0,
            )
            port_lim = srv_lim.server_address[1]
            t_lim = threading.Thread(target=srv_lim.serve_forever, daemon=True)
            t_lim.start()
            s1 = s2 = s3 = None
            try:
                # Hold 2 slots open with partial HTTP requests.
                s1 = socket.create_connection(("127.0.0.1", port_lim), timeout=2.0)
                s2 = socket.create_connection(("127.0.0.1", port_lim), timeout=2.0)
                s1.sendall(b"GET /lan-sync/v1/info HTTP/1.1\r\n")
                s2.sendall(b"GET /lan-sync/v1/info HTTP/1.1\r\n")
                # Wait briefly until both slots are acquired by worker threads.
                deadline = time.monotonic() + 2.0
                while time.monotonic() < deadline:
                    with srv_lim._threads_lock:
                        if len(srv_lim._active_threads) == 2:
                            break
                    time.sleep(0.01)

                # 3rd connection exceeds semaphore=2 and is closed immediately by the server.
                s3 = socket.create_connection(("127.0.0.1", port_lim), timeout=2.0)
                s3.settimeout(1.5)
                try:
                    data = s3.recv(1024)
                    self.assertEqual(data, b"")
                except ConnectionResetError:
                    pass
                s3.close()
                s3 = None

                # Finish s1 and s2; wait until both worker threads drain and release semaphore slots.
                s1.sendall(b"Host: 127.0.0.1\r\n\r\n")
                s2.sendall(b"Host: 127.0.0.1\r\n\r\n")
                self.assertIn(b"200", s1.recv(4096))
                self.assertIn(b"200", s2.recv(4096))
                s1.close()
                s2.close()
                s1 = s2 = None

                drain_deadline = time.monotonic() + 2.0
                while time.monotonic() < drain_deadline:
                    with srv_lim._threads_lock:
                        if len(srv_lim._active_threads) == 0:
                            break
                    time.sleep(0.01)
                with srv_lim._threads_lock:
                    self.assertEqual(len(srv_lim._active_threads), 0)

                conn_after = http.client.HTTPConnection("127.0.0.1", port_lim, timeout=2.0)
                try:
                    conn_after.request("GET", "/lan-sync/v1/info")
                    resp_after = conn_after.getresponse()
                    resp_after.read()
                    self.assertEqual(resp_after.status, 200)
                finally:
                    conn_after.close()

                drain_deadline2 = time.monotonic() + 2.0
                while time.monotonic() < drain_deadline2:
                    with srv_lim._threads_lock:
                        if len(srv_lim._active_threads) == 0:
                            break
                    time.sleep(0.01)
                with srv_lim._threads_lock:
                    self.assertEqual(len(srv_lim._active_threads), 0)

                # Thread.start() failure must not register an unstarted thread and must release semaphore + close socket.
                fake_req = mock.Mock()
                with (
                    mock.patch.object(threading.Thread, "start", side_effect=RuntimeError("thread limit")),
                    mock.patch.object(srv_lim, "shutdown_request") as mock_shutdown_req,
                ):
                    with self.assertRaises(RuntimeError):
                        srv_lim.process_request(fake_req, ("127.0.0.1", 55555))
                mock_shutdown_req.assert_called_once_with(fake_req)
                with srv_lim._threads_lock:
                    self.assertEqual(len(srv_lim._active_threads), 0)
                # Semaphore slot was cleanly released (both slots still available).
                self.assertTrue(srv_lim._request_semaphore.acquire(blocking=False))
                self.assertTrue(srv_lim._request_semaphore.acquire(blocking=False))
                self.assertFalse(srv_lim._request_semaphore.acquire(blocking=False))
                srv_lim._request_semaphore.release()
                srv_lim._request_semaphore.release()
            finally:
                for sock in (s1, s2, s3):
                    if sock is not None:
                        sock.close()
                srv_lim.shutdown()
                srv_lim.server_close()
                t_lim.join(timeout=2.0)

        # 5) Client disconnects during readline()/parse/flush outside method() return cleanly without stderr tracebacks.
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            srv_disc = RelayHttpServer(("127.0.0.1", 0), store, name="Disc-PC")
            try:
                handler = RelayRequestHandler.__new__(RelayRequestHandler)
                handler.server = srv_disc
                handler.client_address = ("127.0.0.1", 43210)
                handler.close_connection = False
                handler.rfile = mock.Mock()
                handler.wfile = mock.Mock()
                handler.rfile.readline.side_effect = ConnectionResetError("peer reset during readline")
                handler.handle_one_request()
                self.assertTrue(handler.close_connection)

                handler2 = RelayRequestHandler.__new__(RelayRequestHandler)
                handler2.server = srv_disc
                handler2.client_address = ("127.0.0.1", 43211)
                handler2.close_connection = False
                handler2.rfile = mock.Mock()
                handler2.wfile = mock.Mock()
                handler2.rfile.readline.return_value = b"GET /lan-sync/v1/info HTTP/1.1\r\n"
                handler2.parse_request = mock.Mock(return_value=True)
                handler2.command = "GET"
                handler2.path = "/lan-sync/v1/info"
                handler2.headers = mock.Mock()
                handler2.headers.get_all.return_value = None
                handler2.do_GET = mock.Mock()
                handler2.wfile.flush.side_effect = BrokenPipeError("peer reset during flush")
                handler2.handle_one_request()
                self.assertTrue(handler2.close_connection)
            finally:
                srv_disc.server_close()

        # 6) Graceful shutdown waits for in-flight POST write before server_close() returns.
        with tempfile.TemporaryDirectory() as tmp:
            store = RelayStore(Path(tmp), token_override="secret123456")
            srv_grace = RelayHttpServer(("127.0.0.1", 0), store, name="Graceful-PC", shutdown_join_timeout=3.0)
            port_g = srv_grace.server_address[1]
            t_g = threading.Thread(target=srv_grace.serve_forever, daemon=True)
            t_g.start()

            entered_merge = threading.Event()
            orig_merge = store.merge_entries

            def slow_merge(*args, **kwargs):
                entered_merge.set()
                time.sleep(0.15)
                return orig_merge(*args, **kwargs)

            post_result: dict[str, int | None] = {"status": None}

            def do_post_client():
                body = json.dumps(
                    {
                        "protocol": 1,
                        "fromNodeId": "peer-grace",
                        "entries": [
                            {
                                "kind": "history",
                                "scope": "c" * 64,
                                "key": "s@@@grace",
                                "revision": 999,
                                "device": "peer-grace",
                                "deleted": False,
                                "value": {"vodName": "Graceful", "createTime": 999, "position": 50, "duration": 100},
                            }
                        ],
                    }
                ).encode("utf-8")
                conn = http.client.HTTPConnection("127.0.0.1", port_g, timeout=3.0)
                try:
                    conn.request(
                        "POST",
                        "/lan-sync/v1/history/changes",
                        body=body,
                        headers={"Content-Type": "application/json", "X-Lan-Sync-Token": "secret123456"},
                    )
                    resp = conn.getresponse()
                    resp.read()
                    post_result["status"] = resp.status
                finally:
                    conn.close()

            with mock.patch.object(store, "merge_entries", side_effect=slow_merge):
                client_th = threading.Thread(target=do_post_client)
                client_th.start()
                self.assertTrue(entered_merge.wait(timeout=2.0))
                srv_grace.shutdown()
                srv_grace.server_close()
                # server_close() must have waited for the in-flight POST write to finish!
                self.assertEqual(store.latest_seq, 1)
                client_th.join(timeout=2.0)
                t_g.join(timeout=2.0)
            self.assertEqual(post_result["status"], 200)


if __name__ == "__main__":
    unittest.main()
