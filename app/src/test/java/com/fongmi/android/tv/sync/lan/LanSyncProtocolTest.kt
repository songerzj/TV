package com.fongmi.android.tv.sync.lan

import com.fongmi.android.tv.sync.SyncDocument
import com.github.catvod.utils.Json
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

class LanSyncProtocolTest {

    private fun historyJson(
        name: String,
        createTime: Long,
        position: Long,
        duration: Long
    ): JsonObject = JsonObject().apply {
        addProperty("vodName", name)
        addProperty("createTime", createTime)
        addProperty("position", position)
        addProperty("duration", duration)
    }

    @Test
    fun matchesCrossPlatformCanonicalAndGroupHashVectors() {
        assertEquals(
            SyncDocument.hash("tv-lan-sync-group\nab3k9xqp4mtz").substring(0, 16),
            LanSyncProtocol.groupHash("ab3k9xqp4mtz")
        )
        assertEquals("d3f33773e4070556", LanSyncProtocol.groupHash("ab3k9xqp4mtz"))
        assertEquals("", LanSyncProtocol.groupHash(""))
        assertEquals("", LanSyncProtocol.groupHash("   "))

        val value = JsonObject().apply {
            addProperty("vodName", "测试剧集")
            addProperty("position", 1200)
            addProperty("a", true)
        }
        assertEquals("{\"a\":true,\"position\":1200,\"vodName\":\"测试剧集\"}", SyncDocument.canonical(value))

        val htmlLike = JsonObject().apply {
            addProperty("vodName", "测试剧集 <1&2='3'>")
            addProperty("position", 1200)
        }
        assertEquals(
            "{\"position\":1200,\"vodName\":\"测试剧集 <1&2='3'>\"}",
            SyncDocument.canonical(htmlLike)
        )

        val scope = SyncDocument.scope(0, "https://example.com/sub.json")
        assertEquals("f6f59a70451f22d146b429f133a5de838bfd66134bae0f3b0cab0b560c0c1600", scope)
        val entry = LanHistoryEntry(scope, "site@@@100", 1L, "d1", false, historyJson("剧", 1L, 0L, 10L))
        assertEquals("74a85ec2626ada39d2775b39310e42b8a4ef0ec466902a053a8e62936eaabf73", entry.id())
    }

    @Test
    fun validatesLibraryFieldsAndRejectsNonPortableMediaRefAndNonHistoryKind() {
        val scope = SyncDocument.scope(0, "https://example.com/sub.json")
        val valid = JsonObject().apply {
            addProperty("vodName", "剧")
            addProperty("vodPic", "https://example.com/poster.jpg?w=300")
            addProperty("vodFlag", "线路1")
            addProperty("vodRemarks", "第05集")
            addProperty("createTime", 100L)
            addProperty("position", 50L)
            addProperty("duration", 1000L)
            addProperty("opening", 90L)
            addProperty("ending", 120L)
            addProperty("openingSource", "manual")
            addProperty("endingSource", "manual")
            addProperty("mediaRef", "tmdb:tv:12345")
            addProperty("mediaSeason", 1)
            addProperty("mediaEpisode", 5)
            addProperty("episodeLabelGenerated", false)
        }
        val entry = LanHistoryEntry(scope, "s@@@1", 10L, "d1", false, valid)
        val decoded = LanHistoryEntry.fromJson(entry.toJson())
        assertEquals(entry.fingerprint(), decoded.fingerprint())
        assertEquals(entry, decoded)

        assertTrue(LanHistoryEntry.isPortableMediaRef("tmdb:movie:1"))
        assertTrue(LanHistoryEntry.isPortableMediaRef("tmdb:tv:12345"))
        for (badRefValue in listOf(
            "source:1:site:100",
            "tmdb:tv:0",
            "tmdb:tv:-1",
            "tmdb:person:123",
            "tmdb:tv:123\n",
            "TMDB:tv:123",
            "tmdb:tv:00123",
            "tmdb:tv:+123",
            " tmdb:tv:123 "
        )) {
            assertFalse(badRefValue, LanHistoryEntry.isPortableMediaRef(badRefValue))
            val badRef = historyJson("剧", 100L, 50L, 1000L).apply { addProperty("mediaRef", badRefValue) }
            assertThrows(badRefValue, IllegalArgumentException::class.java) {
                LanHistoryEntry(scope, "s@@@1", 10L, "d1", false, badRef)
            }
        }

        val badKind = entry.toJson().apply { addProperty("kind", "keep") }
        assertThrows(IllegalArgumentException::class.java) { LanHistoryEntry.fromJson(badKind) }
    }

    @Test
    fun rejectsMalformedEnvelopeFieldsTypesPortableUrlsAndRecordSize() {
        val scope = SyncDocument.scope(0, "https://example.com/sub.json")
        val base = historyJson("剧", 100L, 50L, 1000L)

        // Scope, key, revision, device, tombstone constraints
        assertThrows(IllegalArgumentException::class.java) { LanHistoryEntry("global", "k", 1L, "d1", false, base) }
        assertThrows(IllegalArgumentException::class.java) { LanHistoryEntry(scope.uppercase(), "k", 1L, "d1", false, base) }
        assertThrows(IllegalArgumentException::class.java) { LanHistoryEntry("$scope\n", "k", 1L, "d1", false, base) }
        assertThrows(IllegalArgumentException::class.java) { LanHistoryEntry(scope, "", 1L, "d1", false, base) }
        assertThrows(IllegalArgumentException::class.java) { LanHistoryEntry(scope, "k".repeat(8193), 1L, "d1", false, base) }
        assertThrows(IllegalArgumentException::class.java) { LanHistoryEntry(scope, "k", -1L, "d1", false, base) }
        assertThrows(IllegalArgumentException::class.java) { LanHistoryEntry(scope, "k", Long.MAX_VALUE, "d1", false, base) }
        assertThrows(IllegalArgumentException::class.java) { LanHistoryEntry(scope, "k", 1L, "d".repeat(129), false, base) }
        assertThrows(IllegalArgumentException::class.java) { LanHistoryEntry(scope, "k", 1L, "d1", true, base) }

        // Unknown field, missing required integer, null/float/bool/string-for-int, negative/non-int season/episode, non-bool flag
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry(scope, "k", 1L, "d1", false, historyJson("剧", 100L, 50L, 1000L).apply { addProperty("speed", 1.5) })
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry(scope, "k", 1L, "d1", false, JsonObject().apply { addProperty("createTime", 100L); addProperty("position", 50L) })
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry(scope, "k", 1L, "d1", false, historyJson("剧", 100L, 50L, 1000L).apply { addProperty("position", 12.5) })
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry(scope, "k", 1L, "d1", false, historyJson("剧", 100L, 50L, 1000L).apply { addProperty("position", 12.0) })
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry(scope, "k", 1L, "d1", false, historyJson("剧", 100L, 50L, 1000L).apply { addProperty("position", true) })
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry(scope, "k", 1L, "d1", false, historyJson("剧", 100L, 50L, 1000L).apply { addProperty("mediaSeason", -1) })
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry(scope, "k", 1L, "d1", false, historyJson("剧", 100L, 50L, 1000L).apply { addProperty("mediaEpisode", Int.MAX_VALUE.toLong() + 1L) })
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry(scope, "k", 1L, "d1", false, historyJson("剧", 100L, 50L, 1000L).apply { add("mediaSeason", JsonNull.INSTANCE) })
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry(scope, "k", 1L, "d1", false, historyJson("剧", 100L, 50L, 1000L).apply { addProperty("episodeLabelGenerated", "false") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry(scope, "k", 1L, "d1", false, historyJson("剧", 100L, 50L, 1000L).apply { add("vodName", JsonNull.INSTANCE) })
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry(scope, "k", 1L, "d1", false, historyJson("剧", 100L, 50L, 1000L).apply { addProperty("vodName", 123) })
        }

        // Portable vodPic checks
        assertTrue(LanHistoryEntry.isPortableVodPic("https://example.com/poster.jpg"))
        assertTrue(LanHistoryEntry.isPortableVodPic("http://192.168.1.10:8080/img/cover.webp?w=400"))
        assertTrue(LanHistoryEntry.isPortableVodPic("https://example.com/@user/poster.jpg"))
        for (badPic in listOf(
            "",
            "file:///sdcard/poster.jpg",
            "ftp://example.com/poster.jpg",
            "https://user:pass@example.com/poster.jpg",
            "https://@example.com/poster.jpg",
            "https://example.com/poster.jpg?token=abc",
            "https://example.com/poster.jpg?%74oken=abc",
            "https://example.com/poster.jpg?X-Amz-Signature=deadbeef",
            " https://example.com/poster.jpg ",
            "https://example.com/a\nb.jpg"
        )) {
            assertFalse(badPic, LanHistoryEntry.isPortableVodPic(badPic))
            assertThrows(badPic, IllegalArgumentException::class.java) {
                LanHistoryEntry(scope, "k", 1L, "d1", false, historyJson("剧", 100L, 50L, 1000L).apply { addProperty("vodPic", badPic) })
            }
        }

        // Oversized record (> 64 KiB UTF-8)
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry(scope, "k", 1L, "d1", false, historyJson("剧".repeat(25_000), 100L, 50L, 1000L))
        }

        // Strict JSON envelope type checks (no silent Gson coercion)
        val validJson = LanHistoryEntry(scope, "k", 10L, "d1", false, base).toJson()
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry.fromJson(Json.copy(validJson).apply { addProperty("revision", "10") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry.fromJson(Json.copy(validJson).apply { addProperty("deleted", "false") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry.fromJson(Json.copy(validJson).apply { addProperty("device", 123) })
        }
    }

    @Test
    fun tokenMatchesUsesConstantTimeAndRejectsBlank() {
        assertTrue(LanSyncProtocol.tokenMatches("ab3k9xqp4mtz", "ab3k9xqp4mtz"))
        assertFalse(LanSyncProtocol.tokenMatches("ab3k9xqp4mtz", "wrong"))
        assertFalse(LanSyncProtocol.tokenMatches("ab3k9xqp4mtz", null))
        assertFalse(LanSyncProtocol.tokenMatches("ab3k9xqp4mtz", ""))
        assertFalse(LanSyncProtocol.tokenMatches("", ""))
        assertFalse(LanSyncProtocol.tokenMatches("   ", "   "))
    }

    @Test
    fun compareFollowsDeterministicLwwOrder() {
        val scope = SyncDocument.scope(0, "https://example.com/sub.json")
        val rev10A = LanHistoryEntry(scope, "s@@@1", 10L, "a", false, historyJson("A", 10L, 10L, 100L))
        val rev20A = LanHistoryEntry(scope, "s@@@1", 20L, "a", false, historyJson("A", 20L, 10L, 100L))
        val rev10B = LanHistoryEntry(scope, "s@@@1", 10L, "b", false, historyJson("A", 10L, 10L, 100L))
        val rev10ATomb = LanHistoryEntry(scope, "s@@@1", 10L, "a", true, JsonObject())
        val rev10AHigherVal = LanHistoryEntry(scope, "s@@@1", 10L, "a", false, historyJson("B", 10L, 10L, 100L))
        val fullwidth = LanHistoryEntry(scope, "s@@@1", 10L, "a", false, historyJson("\uFF01", 10L, 10L, 100L))
        val emoji = LanHistoryEntry(scope, "s@@@1", 10L, "a", false, historyJson("\uD83D\uDE00", 10L, 10L, 100L))

        assertTrue(LanHistoryEntry.compare(rev20A, rev10A) > 0)
        assertTrue(LanHistoryEntry.compare(rev10B, rev10A) > 0)
        assertTrue(LanHistoryEntry.compare(rev10ATomb, rev10A) > 0)
        assertTrue(LanHistoryEntry.compare(rev10AHigherVal, rev10A) > 0)
        // Code-point order matches Python str ordering (U+1F600 > U+FF01) even for surrogate pairs.
        assertTrue(LanHistoryEntry.compare(emoji, fullwidth) > 0)
        assertEquals(0, LanHistoryEntry.compare(rev10A, rev10A))
    }

    @Test
    fun wireDtosEncodeDecodeAndValidateBounds() {
        val scope = SyncDocument.scope(0, "https://example.com/sub.json")
        val entry = LanHistoryEntry(scope, "s@@@1", 100L, "node-a", false, historyJson("剧", 100L, 20L, 200L))

        val info = LanSyncProtocol.NodeInfo(1, "node-r", "relay", "Home-PC", "relay", "ep-1", 42L, true, LanSyncProtocol.groupHash("secret"))
        assertEquals(info, LanSyncProtocol.NodeInfo.decode(info.encode()))
        // Preflight DTO preserves non-v1 protocol and authRequired=false so coordinator can report specific failure codes.
        val nonV1Info = LanSyncProtocol.NodeInfo(2, "node-r", "relay", "Home-PC", "relay", "ep-1", 0L, false, "")
        assertEquals(nonV1Info, LanSyncProtocol.NodeInfo.decode(nonV1Info.encode()))

        val page = LanSyncProtocol.ChangesPage(1, "node-r", "ep-1", 42L, 42L, false, listOf(LanSyncProtocol.SequencedChange(42L, entry)))
        assertEquals(page, LanSyncProtocol.ChangesPage.decode(page.encode()))

        val pushReq = LanSyncProtocol.PushRequest(1, "node-a", listOf(entry))
        assertEquals(pushReq, LanSyncProtocol.PushRequest.decode(pushReq.encode()))
        assertThrows(IllegalArgumentException::class.java) {
            LanSyncProtocol.PushRequest(2, "node-a", listOf(entry))
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanSyncProtocol.PushRequest(1, "node-a", List(LanSyncProtocol.MAX_BATCH + 1) { entry })
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanSyncProtocol.PushRequest.decode("{\"protocol\":1,\"fromNodeId\":\"a\",\"entries\":[],\"bad\":NaN}")
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanSyncProtocol.PushRequest.decode("x".repeat(LanSyncProtocol.MAX_POST_BYTES + 1))
        }

        val pushRes = LanSyncProtocol.PushResponse(1, "node-r", "ep-1", 1, 0, 43L)
        assertEquals(pushRes, LanSyncProtocol.PushResponse.decode(pushRes.encode()))

        val discover = LanSyncProtocol.DiscoveryPacket.discover("node-a", LanSyncProtocol.groupHash("secret"))
        assertEquals(discover, LanSyncProtocol.DiscoveryPacket.decode(discover.encode()))
        val announce = LanSyncProtocol.DiscoveryPacket(
            "tv-lan-sync", 1, "announce", "node-tv", "peer", "Living-TV", "tv", 9978, true, LanSyncProtocol.groupHash("secret")
        )
        assertEquals(announce, LanSyncProtocol.DiscoveryPacket.decode(announce.encode()))
        assertThrows(IllegalArgumentException::class.java) {
            LanSyncProtocol.DiscoveryPacket.decode("{\"magic\":\"wrong\",\"protocol\":1,\"type\":\"discover\",\"fromNodeId\":\"a\"}")
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanSyncJournal.State.decode("{\"schema\":\"wrong\",\"version\":1}")
        }
    }

    @Test
    fun journalTracksLocalSeqOriginSuppressionAndRoundTrips() {
        val scope = SyncDocument.scope(0, "https://example.com/sub.json")
        val state = LanSyncJournal.State.empty()
        val local = LanHistoryEntry(scope, "s@@@1", 100L, "", false, historyJson("A", 100L, 10L, 100L))
        state.observeLocal(mapOf(local.id() to local), "node-a", 1000L)
        assertEquals(1L, state.latestSeq)
        // First observation of an existing local record preserves item.revision (> 0) instead of jumping to now.
        assertEquals(100L, state.changes[local.id()]?.entry?.revision)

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
        // When lastPushedLocalSeq == 0 (initial sync / epoch reset), ALL current changes are returned in ascending seq order, even those from targetNodeId.
        val resetPush = state.pendingPushFor("peer-b", LanSyncJournal.PeerCursor("e-new", 0L, 0L))
        assertEquals(listOf(1L, 2L), resetPush.map { it.seq })

        state.peers["peer-b"] = LanSyncJournal.PeerCursor("ep-b", 5L, 2L)
        val decoded = LanSyncJournal.State.decode(state.encode())
        assertEquals(state.latestSeq, decoded.latestSeq)
        assertEquals(state.epoch, decoded.epoch)
        assertEquals(state.clock, decoded.clock)
        assertEquals("peer-b", decoded.changes[remote.id()]?.originNodeId)
        assertEquals(state.observed, decoded.observed)
        assertEquals(state.peers, decoded.peers)
    }

    @Test
    fun changesSinceValidatesBoundsPaginatesAndHandlesSinceBeyondLatestSeq() {
        val scope = SyncDocument.scope(0, "https://example.com/sub.json")
        val state = LanSyncJournal.State.empty()
        val e1 = LanHistoryEntry(scope, "s@@@1", 100L, "a", false, historyJson("A", 100L, 10L, 100L))
        val e2 = LanHistoryEntry(scope, "s@@@2", 101L, "a", false, historyJson("B", 101L, 20L, 100L))
        val tomb1 = e1.tombstone(200L, "b")
        state.applyRemoteWinning(listOf(e1, e2), "a")
        state.applyRemoteWinning(listOf(tomb1), "b")
        // e2 is at seq=2, tomb1 overwrote e1 at seq=3, latestSeq=3
        val page1 = state.changesSince(0L, 1)
        assertEquals(1, page1.changes.size)
        assertEquals(2L, page1.nextSeq)
        assertTrue(page1.hasMore)

        val page2 = state.changesSince(page1.nextSeq, 10)
        assertEquals(1, page2.changes.size)
        assertEquals(3L, page2.nextSeq)
        assertFalse(page2.hasMore)
        assertTrue(page2.changes[0].entry.deleted)

        val beyond = state.changesSince(999L, 10)
        assertTrue(beyond.changes.isEmpty())
        assertEquals(3L, beyond.nextSeq)
        assertEquals(3L, beyond.latestSeq)
        assertFalse(beyond.hasMore)

        assertThrows(IllegalArgumentException::class.java) { state.changesSince(-1L, 10) }
        assertThrows(IllegalArgumentException::class.java) { state.changesSince(0L, 0) }
        assertThrows(IllegalArgumentException::class.java) { state.changesSince(0L, LanSyncProtocol.MAX_BATCH + 1) }
    }

    @Test
    fun observeLocalHandlesOfflineDeletionReaddAndAcknowledgeCorrectly() {
        val scope = SyncDocument.scope(0, "https://example.com/sub.json")
        val state = LanSyncJournal.State.empty()
        // Empty new device never emits deletions for remote-only records
        val remoteOnly = LanHistoryEntry(scope, "s@@@remote", 500L, "peer-b", false, historyJson("R", 500L, 50L, 100L))
        state.applyRemoteWinning(listOf(remoteOnly), "peer-b")
        assertEquals(0, state.observeLocal(emptyMap(), "node-a", 1000L))
        assertFalse(state.changes[remoteOnly.id()]!!.entry.deleted)

        // Observe local item, delete offline -> tombstone emitted and removed from observed
        val local = LanHistoryEntry(scope, "s@@@local", 100L, "", false, historyJson("L", 100L, 10L, 100L))
        assertEquals(1, state.observeLocal(mapOf(local.id() to local), "node-a", 1000L))
        assertEquals(1, state.observeLocal(emptyMap(), "node-a", 1100L))
        val tombstoneRev = state.changes[local.id()]!!.entry.revision
        assertTrue(state.changes[local.id()]!!.entry.deleted)
        assertFalse(state.observed.containsKey(local.id()))

        // Intentional re-add after deletion gets strictly newer revision > tombstoneRev
        assertEquals(1, state.observeLocal(mapOf(local.id() to local), "node-a", 1200L))
        assertFalse(state.changes[local.id()]!!.entry.deleted)
        assertTrue(state.changes[local.id()]!!.entry.revision > tombstoneRev)

        // Acknowledge updates only settled IDs; skipped concurrent edit keeps old observed fingerprint and exports next round
        val remoteWin = LanHistoryEntry(scope, "s@@@local", 2000L, "peer-b", false, historyJson("L", 2000L, 90L, 100L))
        state.applyRemoteWinning(listOf(remoteWin), "peer-b")
        val concurrentLocalEdit = LanHistoryEntry(scope, "s@@@local", 1500L, "", false, historyJson("L", 1500L, 60L, 100L))
        state.acknowledge(mapOf(concurrentLocalEdit.id() to concurrentLocalEdit), emptySet())
        assertEquals(1, state.observeLocal(mapOf(concurrentLocalEdit.id() to concurrentLocalEdit), "node-a", 2100L))
        assertEquals(60L, state.changes[local.id()]!!.entry.value.get("position").asLong)
        assertTrue(state.changes[local.id()]!!.entry.revision > remoteWin.revision)
    }

    @Test
    fun prunesAllExpiredTombstonesInSinglePassAndRotatesEpochOnceUnderMaxRecords() {
        val scope = SyncDocument.scope(0, "https://example.com/sub.json")
        val now = 200L * 24L * 3600L * 1000L
        val cutoff = now - LanSyncJournal.TOMBSTONE_PRUNE_AGE_MS
        val state = LanSyncJournal.State.empty()
        val initialEpoch = state.epoch

        // Fill state to MAX_RECORDS: 3 expired tombstones (< cutoff), 1 boundary tombstone (== cutoff), rest live records.
        for (i in 0 until 3) {
            val tomb = LanHistoryEntry(scope, "expired@@@$i", cutoff - 1L - i, "a", true, JsonObject())
            state.changes[tomb.id()] = LanSyncJournal.StoredChange(i + 1L, tomb, "a")
        }
        val boundaryTomb = LanHistoryEntry(scope, "boundary@@@0", cutoff, "a", true, JsonObject())
        state.changes[boundaryTomb.id()] = LanSyncJournal.StoredChange(4L, boundaryTomb, "a")
        for (i in 4 until LanSyncProtocol.MAX_RECORDS) {
            val live = LanHistoryEntry(scope, "live@@@$i", now - 1000L, "a", false, historyJson("V", now - 1000L, 1L, 10L))
            state.changes[live.id()] = LanSyncJournal.StoredChange(i + 1L, live, "a")
        }
        state.latestSeq = LanSyncProtocol.MAX_RECORDS.toLong()
        state.clock = now - 1000L

        val overflowEntry = LanHistoryEntry(scope, "overflow@@@1", now, "b", false, historyJson("New", now, 5L, 10L))
        val winners = state.applyRemoteWinning(listOf(overflowEntry), "peer-b", now = now)
        assertEquals(1, winners.size)
        // All 3 expired tombstones removed in a single pass; boundary tombstone and overflow entry retained.
        assertEquals(LanSyncProtocol.MAX_RECORDS - 2, state.changes.size)
        assertTrue(state.changes.containsKey(boundaryTomb.id()))
        assertTrue(state.changes.containsKey(overflowEntry.id()))
        assertNotEquals(initialEpoch, state.epoch)

        // Adding 3 more live entries exceeds MAX_RECORDS with NO prunable tombstones -> throws and leaves state untouched.
        val epochBeforeFailure = state.epoch
        val seqBeforeFailure = state.latestSeq
        val countBeforeFailure = state.changes.size
        val extraLive = (1..3).map { idx ->
            LanHistoryEntry(scope, "extra@@@$idx", now + idx, "b", false, historyJson("X", now + idx, 1L, 10L))
        }
        assertThrows(IllegalArgumentException::class.java) {
            state.applyRemoteWinning(extraLive, "peer-b", now = now)
        }
        assertEquals(epochBeforeFailure, state.epoch)
        assertEquals(seqBeforeFailure, state.latestSeq)
        assertEquals(countBeforeFailure, state.changes.size)
    }

    @Test
    fun prunesAllExpiredTombstonesInSinglePassUnderMaxDocumentBytes() {
        val scope = SyncDocument.scope(0, "https://example.com/sub.json")
        val now = 200L * 24L * 3600L * 1000L
        val cutoff = now - LanSyncJournal.TOMBSTONE_PRUNE_AGE_MS
        val state = LanSyncJournal.State.empty()
        val initialEpoch = state.epoch

        // 130 large live records (~60 KiB each ≈ 7.8 MiB) + 2000 expired tombstones (~400 KiB) would exceed 8 MiB on next add.
        val largeTitle = "A".repeat(60 * 1024)
        var seq = 0L
        for (i in 0 until 130) {
            val live = LanHistoryEntry(scope, "big@@@$i", now - 1000L, "a", false, historyJson(largeTitle, now - 1000L, 1L, 10L))
            seq += 1L
            state.changes[live.id()] = LanSyncJournal.StoredChange(seq, live, "a")
        }
        val expiredCount = 1500
        for (i in 0 until expiredCount) {
            val tomb = LanHistoryEntry(scope, "old@@@$i", cutoff - 10L, "a", true, JsonObject())
            seq += 1L
            state.changes[tomb.id()] = LanSyncJournal.StoredChange(seq, tomb, "a")
        }
        state.latestSeq = seq
        state.clock = now - 1000L

        // Adding 3 more 60 KiB live records pushes total over 8 MiB; single-pass tombstone prune frees ~300 KiB so it fits cleanly.
        val incoming = (0 until 3).map { idx ->
            LanHistoryEntry(scope, "big-add@@@$idx", now + idx, "b", false, historyJson(largeTitle, now + idx, 2L, 10L))
        }
        val winners = state.applyRemoteWinning(incoming, "peer-b", now = now)
        assertEquals(3, winners.size)
        assertEquals(133, state.changes.size)
        assertNotEquals(initialEpoch, state.epoch)
        assertTrue(state.encode().toByteArray(Charsets.UTF_8).size <= LanSyncProtocol.MAX_DOCUMENT_BYTES)
    }

    @Test
    fun handlesBigIntegerNumbersWithinAndOutsideLongRangeWithoutApi31Methods() {
        val scope = SyncDocument.scope(0, "https://example.com/sub.json")
        val value = JsonObject().apply {
            add("createTime", JsonPrimitive(BigInteger.valueOf(123456789L)))
            add("position", JsonPrimitive(BigInteger.valueOf(Long.MAX_VALUE)))
            add("duration", JsonPrimitive(BigInteger.valueOf(Long.MIN_VALUE)))
            add("mediaSeason", JsonPrimitive(BigInteger.valueOf(2L)))
        }
        val entry = LanHistoryEntry(scope, "s@@@big", Long.MAX_VALUE - 1L, "d1", false, value)
        assertEquals(123456789L, entry.value.get("createTime").asLong)
        assertEquals(Long.MAX_VALUE, entry.value.get("position").asLong)
        assertEquals(Long.MIN_VALUE, entry.value.get("duration").asLong)
        assertEquals(2, entry.value.get("mediaSeason").asInt)

        val jsonObj = entry.toJson().apply {
            add("revision", JsonPrimitive(BigInteger.valueOf(Long.MAX_VALUE - 1L)))
        }
        assertEquals(Long.MAX_VALUE - 1L, LanHistoryEntry.fromJson(jsonObj).revision)

        val overflowPos = JsonObject().apply {
            addProperty("createTime", 100L)
            add("position", JsonPrimitive(BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)))
            addProperty("duration", 1000L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry(scope, "s@@@big", 1L, "d1", false, overflowPos)
        }

        val underflowPos = JsonObject().apply {
            addProperty("createTime", 100L)
            add("position", JsonPrimitive(BigInteger.valueOf(Long.MIN_VALUE).subtract(BigInteger.ONE)))
            addProperty("duration", 1000L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry(scope, "s@@@big", 1L, "d1", false, underflowPos)
        }

        val overflowRev = entry.toJson().apply {
            add("revision", JsonPrimitive(BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryEntry.fromJson(overflowRev)
        }
    }

    @Test
    fun applyRemoteWinningAccountsForPostAcknowledgeObservedAndPeerCursorHeadroom() {
        val scope = SyncDocument.scope(0, "https://example.com/sub.json")
        val now = 200L * 24L * 3600L * 1000L
        val cutoff = now - LanSyncJournal.TOMBSTONE_PRUNE_AGE_MS
        val incoming = (0 until 200).map { idx ->
            LanHistoryEntry(scope, "inc@@@$idx", now + idx, "peer-new", false, historyJson("Inc", now + idx, 5L, 100L))
        }

        fun buildNearCapState(expiredTombstoneCount: Int): LanSyncJournal.State {
            val state = LanSyncJournal.State.empty()
            val chunk = "A".repeat(60 * 1024)
            var seq = 0L
            for (i in 0 until 130) {
                val live = LanHistoryEntry(scope, "live@@@$i", now - 1000L, "a", false, historyJson(chunk, now - 1000L, 1L, 10L))
                seq += 1L
                state.changes[live.id()] = LanSyncJournal.StoredChange(seq, live, "a")
            }
            for (i in 0 until expiredTombstoneCount) {
                val tomb = LanHistoryEntry(scope, "old@@@$i", cutoff - 10L, "a", true, JsonObject())
                seq += 1L
                state.changes[tomb.id()] = LanSyncJournal.StoredChange(seq, tomb, "a")
            }
            // Pad remaining room so (base + 200 incoming changes) <= 8 MiB, while adding 200 observed entries exceeds 8 MiB.
            state.latestSeq = seq
            state.clock = now - 1000L
            val targetBaseBytes = LanSyncProtocol.MAX_DOCUMENT_BYTES - 70_000
            var remaining = targetBaseBytes - state.encode().toByteArray(Charsets.UTF_8).size
            var padIdx = 0
            while (remaining > 1000) {
                val len = minOf(60 * 1024, remaining - 300)
                val pad = LanHistoryEntry(scope, "pad@@@$padIdx", now - 1000L, "a", false, historyJson("P".repeat(len), now - 1000L, 1L, 10L))
                seq += 1L
                padIdx += 1
                state.changes[pad.id()] = LanSyncJournal.StoredChange(seq, pad, "a")
                state.latestSeq = seq
                remaining = targetBaseBytes - state.encode().toByteArray(Charsets.UTF_8).size
            }
            return state
        }

        // Case A: Expired tombstones present -> applyRemoteWinning prunes them proactively so acknowledge + peer cursor + encode succeeds.
        val withTombstones = buildNearCapState(expiredTombstoneCount = 300)
        val initialEpoch = withTombstones.epoch
        val winners = withTombstones.applyRemoteWinning(incoming, "peer-new", now = now)
        assertEquals(200, winners.size)
        assertNotEquals(initialEpoch, withTombstones.epoch)
        // Committed observed map must NOT be mutated before acknowledge().
        assertTrue(withTombstones.observed.isEmpty())

        withTombstones.acknowledge(winners.associateBy { it.id() }, winners.map { it.id() }.toSet())
        withTombstones.peers["peer-new"] = LanSyncJournal.PeerCursor("ep-remote-1", 200L, withTombstones.latestSeq)
        assertEquals(200, withTombstones.observed.size)
        assertTrue(withTombstones.encode().toByteArray(Charsets.UTF_8).size <= LanSyncProtocol.MAX_DOCUMENT_BYTES)

        // Case B: No expired tombstones -> applyRemoteWinning rejects atomically UP FRONT before Room apply/acknowledge.
        val withoutTombstones = buildNearCapState(expiredTombstoneCount = 0)
        val epochBefore = withoutTombstones.epoch
        val seqBefore = withoutTombstones.latestSeq
        val countBefore = withoutTombstones.changes.size
        assertThrows(IllegalArgumentException::class.java) {
            withoutTombstones.applyRemoteWinning(incoming, "peer-new", now = now)
        }
        assertEquals(epochBefore, withoutTombstones.epoch)
        assertEquals(seqBefore, withoutTombstones.latestSeq)
        assertEquals(countBefore, withoutTombstones.changes.size)
        assertTrue(withoutTombstones.observed.isEmpty())
    }

    @Test
    fun isPortableVodPicRejectsEncodedNewlinesInSensitiveQueryParameterNames() {
        assertTrue(LanHistoryEntry.isPortableVodPic("https://example.com/poster.jpg?w=300&fmt=webp"))
        for (badUrl in listOf(
            "https://example.com/poster.jpg?foo%0Atoken=secret",
            "https://example.com/poster.jpg?x%0AAPI_KEY=123",
            "https://example.com/poster.jpg?a%0D%0Apassword=pw",
            "https://example.com/poster.jpg?prefix%0Asignature=sig"
        )) {
            assertFalse(badUrl, LanHistoryEntry.isPortableVodPic(badUrl))
            val scope = SyncDocument.scope(0, "https://example.com/sub.json")
            val obj = historyJson("剧", 100L, 10L, 100L).apply { addProperty("vodPic", badUrl) }
            assertThrows(badUrl, IllegalArgumentException::class.java) {
                LanHistoryEntry(scope, "s@@@pic", 1L, "d1", false, obj)
            }
        }
    }

    @Test
    fun discoveryPacketSupportsOptionalHttpAndHttpsSchemeAndRejectsInvalidValues() {
        val groupHash = LanSyncProtocol.groupHash("secret123")
        val defaultAnnounce = LanSyncProtocol.DiscoveryPacket.announce(
            nodeId = "node-tv",
            role = "relay",
            name = "Home-Relay",
            deviceType = "relay",
            httpPort = 9979,
            authRequired = true,
            groupHash = groupHash
        )
        assertEquals("http", defaultAnnounce.scheme)
        assertFalse("Default http scheme must be omitted for canonical JSON compat", defaultAnnounce.toJson().has("scheme"))
        assertEquals(defaultAnnounce, LanSyncProtocol.DiscoveryPacket.decode(defaultAnnounce.encode()))

        val httpsAnnounce = LanSyncProtocol.DiscoveryPacket.announce(
            nodeId = "node-relay",
            role = "relay",
            name = "TLS-Relay",
            deviceType = "relay",
            httpPort = 9979,
            authRequired = true,
            groupHash = groupHash,
            scheme = "https"
        )
        assertEquals("https", httpsAnnounce.scheme)
        assertEquals("https", httpsAnnounce.toJson().get("scheme").asString)
        val decodedHttps = LanSyncProtocol.DiscoveryPacket.decode(httpsAnnounce.encode())
        assertEquals(httpsAnnounce, decodedHttps)
        assertEquals("https", decodedHttps.scheme)

        // Legacy announce JSON without "scheme" defaults to "http".
        val legacyJson = httpsAnnounce.toJson().apply { remove("scheme") }
        assertEquals("http", LanSyncProtocol.DiscoveryPacket.fromJson(legacyJson).scheme)

        // Invalid schemes must fail with INVALID_SCHEME.
        for (badScheme in listOf("ftp", "HTTPS", "HTTP", "", "ws")) {
            val ctorErr = assertThrows(badScheme, IllegalArgumentException::class.java) {
                LanSyncProtocol.DiscoveryPacket.announce(
                    nodeId = "node-relay",
                    role = "relay",
                    name = "Bad-Relay",
                    deviceType = "relay",
                    httpPort = 9979,
                    authRequired = true,
                    groupHash = groupHash,
                    scheme = badScheme
                )
            }
            assertEquals("INVALID_SCHEME", ctorErr.message)

            val jsonErr = assertThrows(badScheme, IllegalArgumentException::class.java) {
                LanSyncProtocol.DiscoveryPacket.fromJson(
                    httpsAnnounce.toJson().apply { addProperty("scheme", badScheme) }
                )
            }
            assertEquals("INVALID_SCHEME", jsonErr.message)
        }
        assertEquals(
            "INVALID_SCHEME",
            assertThrows(IllegalArgumentException::class.java) {
                LanSyncProtocol.DiscoveryPacket.fromJson(
                    httpsAnnounce.toJson().apply { addProperty("scheme", 123) }
                )
            }.message
        )
        assertEquals(
            "INVALID_SCHEME",
            assertThrows(IllegalArgumentException::class.java) {
                LanSyncProtocol.DiscoveryPacket.fromJson(
                    httpsAnnounce.toJson().apply { add("scheme", JsonNull.INSTANCE) }
                )
            }.message
        )
    }

    @Test
    fun isPortableVodPicMatchesPythonParityAndPreservesRelease6PathAndQueryCompatibility() {
        val scope = SyncDocument.scope(0, "https://example.com/sub.json")
        // Legacy Release 6 entries with spaces or backslashes in path/query remain valid.
        for (legacyOkUrl in listOf(
            "https://example.com/my poster.jpg",
            "https://example.com/path\\poster.jpg",
            "https://example.com/poster.jpg?title=a b&ref=c\\d"
        )) {
            assertTrue(legacyOkUrl, LanHistoryEntry.isPortableVodPic(legacyOkUrl))
            val obj = historyJson("剧", 100L, 10L, 100L).apply { addProperty("vodPic", legacyOkUrl) }
            assertEquals(legacyOkUrl, LanHistoryEntry(scope, "s@@@pic", 1L, "d1", false, obj).value.get("vodPic").asString)
        }

        // Authority spaces/backslashes, leading/trailing Python spaces, and C0/DEL/C1 controls must be rejected.
        for (badUrl in listOf(
            "https://example\u00A0.com/poster.jpg",
            "https://example\u3000.com/poster.jpg",
            "https://exa mple.com/poster.jpg",
            "https://example.com\\evil/poster.jpg",
            "\u00A0https://example.com/poster.jpg",
            "https://example.com/poster.jpg\u00A0",
            "\u0085https://example.com/poster.jpg",
            "https://example.com/poster.jpg\u0085",
            "https://example.com/poster\u0000.jpg",
            "https://example.com/poster\u001F.jpg",
            "https://example.com/poster\u007F.jpg",
            "https://example.com/poster\u0085.jpg",
            "https://example.com/poster\u009F.jpg"
        )) {
            assertFalse(badUrl, LanHistoryEntry.isPortableVodPic(badUrl))
            val obj = historyJson("剧", 100L, 10L, 100L).apply { addProperty("vodPic", badUrl) }
            assertThrows(badUrl, IllegalArgumentException::class.java) {
                LanHistoryEntry(scope, "s@@@pic", 1L, "d1", false, obj)
            }
        }
    }

    @Test
    fun journalDecodeCanonicalizesLegacyRelease6KeysAndPersistsCanonicalKeysFlag() {
        val scope = SyncDocument.scope(0, "https://example.com/sub.json")
        val legacyOld = LanHistoryEntry(scope, "site@@@vod@@@1", 100L, "node-a", false, historyJson("剧", 100L, 100L, 1000L))
        val legacyNew = LanHistoryEntry(scope, "site@@@vod@@@2", 200L, "node-b", false, historyJson("剧", 200L, 500L, 1000L))
        val canonical = LanHistoryEntry(scope, "site@@@vod", 200L, "node-b", false, historyJson("剧", 200L, 500L, 1000L))

        val rawJournal = JsonObject().apply {
            addProperty("schema", LanSyncJournal.STATE_SCHEMA)
            addProperty("version", LanSyncJournal.STATE_VERSION)
            addProperty("epoch", "ep-legacy")
            addProperty("latestSeq", 2L)
            addProperty("clock", 200L)
            add("changes", com.google.gson.JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("seq", 1L)
                    addProperty("originNodeId", "node-a")
                    add("entry", legacyOld.toJson())
                })
                add(JsonObject().apply {
                    addProperty("seq", 2L)
                    addProperty("originNodeId", "node-b")
                    add("entry", legacyNew.toJson())
                })
            })
            add("observed", JsonObject().apply {
                addProperty(legacyOld.id(), legacyOld.fingerprint())
                addProperty(legacyNew.id(), legacyNew.fingerprint())
            })
            add("peers", JsonObject())
        }

        val decoded = LanSyncJournal.State.decode(rawJournal.toString())
        assertEquals(1, decoded.changes.size)
        val stored = decoded.changes[canonical.id()]!!
        assertEquals("site@@@vod", stored.entry.key)
        assertEquals(200L, stored.entry.revision)
        assertEquals(500L, stored.entry.value.get("position").asLong)
        assertEquals("node-b", stored.originNodeId)
        assertEquals(mapOf(canonical.id() to canonical.fingerprint()), decoded.observed)
        assertTrue("Migrated/collapsed legacy entry must be queued in pendingApply", canonical.id() in decoded.pendingApply)

        // Observing the matching canonical local Room row emits 0 fake edits and 0 false tombstones!
        val mutated = decoded.observeLocal(
            local = mapOf(canonical.id() to canonical),
            selfNodeId = "node-a",
            now = 300L,
            activeScopes = setOf(scope)
        )
        assertEquals(0, mutated)
        assertFalse(decoded.changes[canonical.id()]!!.entry.deleted)

        // Migrated Release 6 tombstones absent from observed must NOT sit in pendingApply forever,
        // while a migrated tombstone colliding with a live observed row MUST be queued in pendingApply.
        val historicalTombstone = LanHistoryEntry(scope, "site@@@hist-tomb@@@1", 150L, "node-a", true, JsonObject())
        val collidingLive = LanHistoryEntry(scope, "site@@@del-collide@@@1", 100L, "node-a", false, historyJson("待删", 100L, 50L, 1000L))
        val collidingTombstone = LanHistoryEntry(scope, "site@@@del-collide@@@2", 250L, "node-b", true, JsonObject())
        val r6TombstoneJournal = JsonObject().apply {
            addProperty("schema", LanSyncJournal.STATE_SCHEMA)
            addProperty("version", LanSyncJournal.STATE_VERSION)
            addProperty("epoch", "ep-legacy-tomb")
            addProperty("latestSeq", 3L)
            addProperty("clock", 250L)
            add("changes", com.google.gson.JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("seq", 1L)
                    addProperty("originNodeId", "node-a")
                    add("entry", historicalTombstone.toJson())
                })
                add(JsonObject().apply {
                    addProperty("seq", 2L)
                    addProperty("originNodeId", "node-a")
                    add("entry", collidingLive.toJson())
                })
                add(JsonObject().apply {
                    addProperty("seq", 3L)
                    addProperty("originNodeId", "node-b")
                    add("entry", collidingTombstone.toJson())
                })
            })
            add("observed", JsonObject().apply {
                addProperty(collidingLive.id(), collidingLive.fingerprint())
            })
            add("peers", JsonObject())
        }
        val decodedTombstones = LanSyncJournal.State.decode(r6TombstoneJournal.toString())
        val histTombId = historicalTombstone.copy(key = "site@@@hist-tomb").id()
        val collidingTombId = collidingTombstone.copy(key = "site@@@del-collide").id()
        assertFalse(
            "Migrated historical tombstone absent from observed must not be added to pendingApply",
            histTombId in decodedTombstones.pendingApply
        )
        assertTrue(
            "Migrated tombstone colliding with live observed row must be added to pendingApply",
            collidingTombId in decodedTombstones.pendingApply
        )

        // Re-encoding persists canonicalKeys=true so keys whose vodId ends in @@@<digits> are NEVER stripped on reload!
        val stateWithNumericVodId = LanSyncJournal.State.empty()
        val numericVodIdEntry = LanHistoryEntry(scope, "siteA@@@show@@@2024", 400L, "node-a", false, historyJson("剧", 400L, 120L, 1000L))
        stateWithNumericVodId.observeLocal(mapOf(numericVodIdEntry.id() to numericVodIdEntry), "node-a", 400L, setOf(scope))
        val encoded = stateWithNumericVodId.encode()
        assertTrue(encoded.contains("\"canonicalKeys\":true"))
        val reloaded = LanSyncJournal.State.decode(encoded)
        assertEquals("siteA@@@show@@@2024", reloaded.changes[numericVodIdEntry.id()]!!.entry.key)
        assertTrue(reloaded.pendingApply.isEmpty())
    }
}
