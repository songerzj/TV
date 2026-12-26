package com.fongmi.android.tv.sync.lan

import com.fongmi.android.tv.sync.SyncDocument
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.LinkedHashMap
import java.util.UUID

class LanSyncCoordinatorTest {

    companion object {
        private val TEST_SCOPE: String = SyncDocument.scope(0, "https://example.com/sub.json")

        private fun idForKey(key: String): String =
            SyncDocument.hash("${LanHistoryEntry.KIND}\n$TEST_SCOPE\n$key")
    }

    private val scope: String = TEST_SCOPE

    private fun historyValue(
        name: String,
        createTime: Long,
        position: Long,
        duration: Long = 1000L
    ): JsonObject = JsonObject().apply {
        addProperty("vodName", name)
        addProperty("createTime", createTime)
        addProperty("position", position)
        addProperty("duration", duration)
    }

    private fun entry(
        key: String,
        position: Long,
        revision: Long = position,
        device: String = "",
        name: String = "Show-$key",
        deleted: Boolean = false
    ): LanHistoryEntry = if (deleted) {
        LanHistoryEntry(scope, key, revision, device, true, JsonObject())
    } else {
        LanHistoryEntry(scope, key, revision, device, false, historyValue(name, revision, position))
    }

    private class MemoryJournal(initial: LanSyncJournal.State = LanSyncJournal.State.empty()) : LanSyncJournal.Store {
        private var encoded: String = initial.encode()
        var writes: Int = 0

        override fun read(): LanSyncJournal.State = LanSyncJournal.State.decode(encoded)

        override fun write(state: LanSyncJournal.State) {
            encoded = state.encode()
            writes++
        }
    }

    private class FakeLocalStore(initial: List<LanHistoryEntry> = emptyList()) : LanSyncCoordinator.LocalStore {
        val entries: MutableMap<String, LanHistoryEntry> = LinkedHashMap()
        var snapshotCalls: Int = 0
        var applyCalls: Int = 0
        var onSnapshot: (() -> Unit)? = null
        var onApply: (() -> Unit)? = null

        init {
            for (item in initial) {
                entries[item.id()] = item
            }
        }

        fun put(item: LanHistoryEntry) {
            entries[item.id()] = item
        }

        fun removeByKey(key: String) {
            entries.remove(idForKey(key))
        }

        fun findByKey(key: String): LanHistoryEntry? = entries[idForKey(key)]

        override fun snapshot(): LanSyncCoordinator.Snapshot {
            snapshotCalls++
            onSnapshot?.invoke()
            val copy = LinkedHashMap(entries)
            val fingerprints = LinkedHashMap<String, String>(copy.size)
            for ((id, item) in copy) {
                fingerprints[id] = item.fingerprint()
            }
            return LanSyncCoordinator.Snapshot(copy, fingerprints)
        }

        override fun apply(
            winners: List<LanHistoryEntry>,
            before: LanSyncCoordinator.Snapshot
        ): LanSyncCoordinator.Applied {
            applyCalls++
            onApply?.invoke()
            val settled = LinkedHashSet<String>()
            var updated = 0
            var deleted = 0
            var skipped = 0
            for (incoming in winners) {
                val id = incoming.id()
                val currentFp = entries[id]?.fingerprint()
                if (before.fingerprints[id] != currentFp) {
                    skipped++
                    continue
                }
                if (incoming.deleted) {
                    if (entries.remove(id) != null) deleted++
                } else {
                    entries[id] = incoming
                    updated++
                }
                settled.add(id)
            }
            val afterEntries = LinkedHashMap(entries)
            val afterFps = LinkedHashMap<String, String>(afterEntries.size)
            for ((id, item) in afterEntries) {
                afterFps[id] = item.fingerprint()
            }
            return LanSyncCoordinator.Applied(
                after = LanSyncCoordinator.Snapshot(afterEntries, afterFps),
                settled = settled,
                updated = updated,
                deleted = deleted,
                skipped = skipped
            )
        }
    }

    private class FakeRemoteNode(
        val nodeId: String = "relay-1",
        val role: String = "relay",
        val name: String = "Home-PC",
        val deviceType: String = if (role == "relay") "relay" else "tv",
        var protocol: Int = LanSyncProtocol.PROTOCOL,
        var authRequired: Boolean = true,
        var token: String = "secret123456",
        var groupHashOverride: String? = null,
        var online: Boolean = true,
        val journal: MemoryJournal = MemoryJournal(),
        val localStore: FakeLocalStore? = null
    ) : LanSyncCoordinator.RemoteClient {
        var infoCalls: Int = 0
        var pullCalls: Int = 0
        var pushCalls: Int = 0
        var pullCallsSinceReset: Int = 0
        var pushCallsSinceReset: Int = 0
        val pushRequests: MutableList<LanSyncProtocol.PushRequest> = ArrayList()
        var onPull: ((since: Long, limit: Int) -> LanSyncProtocol.ChangesPage?)? = null
        var onPush: ((request: LanSyncProtocol.PushRequest) -> LanSyncProtocol.PushResponse?)? = null

        fun resetCallCounters() {
            pullCallsSinceReset = 0
            pushCallsSinceReset = 0
        }

        fun entry(key: String): LanHistoryEntry? = journal.read().changes[idForKey(key)]?.entry

        fun seed(vararg items: LanHistoryEntry, originNodeId: String = nodeId) {
            val state = journal.read()
            state.applyRemoteWinning(items.toList(), originNodeId)
            journal.write(state)
            if (localStore != null) {
                for (item in items) {
                    if (item.deleted) localStore.entries.remove(item.id()) else localStore.put(item)
                }
            }
        }

        fun wipe(newEpoch: String = UUID.randomUUID().toString()) {
            val fresh = LanSyncJournal.State(
                epoch = newEpoch,
                latestSeq = 0L,
                clock = 0L,
                changes = LinkedHashMap(),
                observed = LinkedHashMap(),
                peers = LinkedHashMap()
            )
            journal.write(fresh)
        }

        override fun info(baseUrl: String): LanSyncProtocol.NodeInfo {
            infoCalls++
            if (!online) throw IOException("OFFLINE")
            val state = journal.read()
            val hash = groupHashOverride ?: LanSyncProtocol.groupHash(token)
            return LanSyncProtocol.NodeInfo(
                protocol = protocol,
                nodeId = nodeId,
                role = role,
                name = name,
                deviceType = deviceType,
                epoch = state.epoch,
                latestSeq = state.latestSeq,
                authRequired = authRequired,
                groupHash = hash
            )
        }

        override fun pull(baseUrl: String, since: Long, limit: Int, token: String): LanSyncProtocol.ChangesPage {
            pullCalls++
            pullCallsSinceReset++
            if (!online) throw IOException("OFFLINE")
            if (!LanSyncProtocol.tokenMatches(this.token, token)) {
                throw LanSyncCoordinator.Failure("UNAUTHORIZED")
            }
            onPull?.invoke(since, limit)?.let { return it }
            return journal.read().changesSince(since, limit, nodeId)
        }

        override fun push(
            baseUrl: String,
            request: LanSyncProtocol.PushRequest,
            token: String
        ): LanSyncProtocol.PushResponse {
            pushCalls++
            pushCallsSinceReset++
            pushRequests.add(request)
            if (!online) throw IOException("OFFLINE")
            if (!LanSyncProtocol.tokenMatches(this.token, token)) {
                throw LanSyncCoordinator.Failure("UNAUTHORIZED")
            }
            onPush?.invoke(request)?.let { return it }
            val state = journal.read()
            val winners = state.applyRemoteWinning(request.entries, request.fromNodeId)
            if (localStore != null && winners.isNotEmpty()) {
                val before = localStore.snapshot()
                val applied = localStore.apply(winners, before)
                state.acknowledge(applied.after.entries, applied.settled)
            }
            journal.write(state)
            return LanSyncProtocol.PushResponse(
                protocol = LanSyncProtocol.PROTOCOL,
                nodeId = nodeId,
                epoch = state.epoch,
                accepted = winners.size,
                ignored = request.entries.size - winners.size,
                latestSeq = state.latestSeq
            )
        }
    }

    private class RoutingRemoteClient(
        private val routes: Map<String, LanSyncCoordinator.RemoteClient>
    ) : LanSyncCoordinator.RemoteClient {
        private fun target(baseUrl: String): LanSyncCoordinator.RemoteClient =
            routes[baseUrl] ?: throw IOException("UNKNOWN_HOST: $baseUrl")

        override fun info(baseUrl: String): LanSyncProtocol.NodeInfo = target(baseUrl).info(baseUrl)

        override fun pull(baseUrl: String, since: Long, limit: Int, token: String): LanSyncProtocol.ChangesPage =
            target(baseUrl).pull(baseUrl, since, limit, token)

        override fun push(
            baseUrl: String,
            request: LanSyncProtocol.PushRequest,
            token: String
        ): LanSyncProtocol.PushResponse = target(baseUrl).push(baseUrl, request, token)
    }

    @Test
    fun preflightRejectsGroupHashMismatchAuthDisabledProtocolMismatchSelfAndBlankToken() {
        val wrongHashRemote = FakeRemoteNode(
            groupHashOverride = LanSyncProtocol.groupHash("other-token"),
            authRequired = true
        )
        val e1 = assertThrows(LanSyncCoordinator.Failure::class.java) {
            LanSyncCoordinator.syncTarget(
                FakeLocalStore(),
                MemoryJournal(),
                wrongHashRemote,
                LanSyncCoordinator.Target("http://192.168.1.2:9979", "relay"),
                "self",
                "secret123456",
                1000L
            )
        }
        assertEquals("AUTH_MISMATCH", e1.code)
        assertEquals(0, wrongHashRemote.pullCalls + wrongHashRemote.pushCalls)

        val openRemote = FakeRemoteNode(
            groupHashOverride = LanSyncProtocol.groupHash("secret123456"),
            authRequired = false
        )
        val e2 = assertThrows(LanSyncCoordinator.Failure::class.java) {
            LanSyncCoordinator.syncTarget(
                FakeLocalStore(),
                MemoryJournal(),
                openRemote,
                LanSyncCoordinator.Target("http://192.168.1.2:9979", "relay"),
                "self",
                "secret123456",
                1000L
            )
        }
        assertEquals("AUTH_MISMATCH", e2.code)
        assertEquals(0, openRemote.pullCalls + openRemote.pushCalls)

        val badProtoRemote = FakeRemoteNode(protocol = 2)
        val e3 = assertThrows(LanSyncCoordinator.Failure::class.java) {
            LanSyncCoordinator.syncTarget(
                FakeLocalStore(),
                MemoryJournal(),
                badProtoRemote,
                LanSyncCoordinator.Target("http://192.168.1.2:9979", "relay"),
                "self",
                "secret123456",
                1000L
            )
        }
        assertEquals("PROTOCOL_MISMATCH", e3.code)
        assertEquals(0, badProtoRemote.pullCalls + badProtoRemote.pushCalls)

        val selfRemote = FakeRemoteNode(nodeId = "self")
        val e4 = assertThrows(LanSyncCoordinator.Failure::class.java) {
            LanSyncCoordinator.syncTarget(
                FakeLocalStore(),
                MemoryJournal(),
                selfRemote,
                LanSyncCoordinator.Target("http://192.168.1.2:9978", "peer"),
                "self",
                "secret123456",
                1000L
            )
        }
        assertEquals("SELF_TARGET", e4.code)
        assertEquals(0, selfRemote.pullCalls + selfRemote.pushCalls)

        val normalRemote = FakeRemoteNode()
        val e5 = assertThrows(LanSyncCoordinator.Failure::class.java) {
            LanSyncCoordinator.syncTarget(
                FakeLocalStore(),
                MemoryJournal(),
                normalRemote,
                LanSyncCoordinator.Target("http://192.168.1.2:9979", "relay"),
                "self",
                "   ",
                1000L
            )
        }
        assertEquals("TOKEN_REQUIRED", e5.code)
        assertEquals(0, normalRemote.infoCalls + normalRemote.pullCalls + normalRemote.pushCalls)
    }

    @Test
    fun noOpRoundPerformsZeroPullAndZeroPushRequests() {
        // Case 1: Initial sync pulls remote record, second round does 0 pull and 0 push.
        val store = FakeLocalStore()
        val journal = MemoryJournal()
        val remote = FakeRemoteNode()
        remote.seed(entry("s@@@1", position = 120L, revision = 100L, device = "other"))
        val target = LanSyncCoordinator.Target("http://192.168.1.2:9979", "relay")

        val initial = LanSyncCoordinator.syncTarget(store, journal, remote, target, "self", "secret123456", 1000L)
        assertEquals(1, initial.updated)
        assertEquals(0, initial.pushed)
        assertEquals(0, remote.pushCalls)

        remote.resetCallCounters()
        val outcome = LanSyncCoordinator.syncTarget(store, journal, remote, target, "self", "secret123456", 2000L)
        assertEquals(0, outcome.updated + outcome.deleted + outcome.pushed)
        assertEquals(0, remote.pullCallsSinceReset)
        assertEquals(0, remote.pushCallsSinceReset)

        // Case 2: Initial sync pushes local record to empty remote, immediate second round ALSO does 0 pull and 0 push.
        val store2 = FakeLocalStore(listOf(entry("s@@@2", position = 240L, revision = 500L)))
        val journal2 = MemoryJournal()
        val emptyRemote = FakeRemoteNode(nodeId = "relay-2")
        val firstPush = LanSyncCoordinator.syncTarget(store2, journal2, emptyRemote, target, "self", "secret123456", 1000L)
        assertEquals(1, firstPush.pushed)
        assertEquals(0, emptyRemote.pullCalls)

        emptyRemote.resetCallCounters()
        val secondNoOp = LanSyncCoordinator.syncTarget(store2, journal2, emptyRemote, target, "self", "secret123456", 2000L)
        assertEquals(0, secondNoOp.updated + secondNoOp.deleted + secondNoOp.pushed)
        assertEquals(0, emptyRemote.pullCallsSinceReset)
        assertEquals(0, emptyRemote.pushCallsSinceReset)
    }

    @Test
    fun incrementalPullPushAdvancesCursorsAndPreservesConcurrentLocalEdits() {
        val store = FakeLocalStore(listOf(entry("s@@@1", position = 100L, revision = 10L)))
        val journal = MemoryJournal()
        val remote = FakeRemoteNode()
        val target = LanSyncCoordinator.Target("http://192.168.1.2:9979", "relay")

        // Initial baseline sync so both share s@@@1 at position 100.
        LanSyncCoordinator.syncTarget(store, journal, remote, target, "self", "secret123456", 100L)
        // Remote receives newer progress from another device.
        remote.seed(entry("s@@@1", position = 500L, revision = 200L, device = "other"), originNodeId = "other")

        // Mid-flight between snapshot() and apply(), the local player advances s@@@1 to 999.
        var injected = false
        remote.onPull = { _, _ ->
            if (!injected) {
                injected = true
                store.put(entry("s@@@1", position = 999L, revision = 150L))
            }
            null
        }

        val firstOutcome = LanSyncCoordinator.syncTarget(store, journal, remote, target, "self", "secret123456", 1000L)
        assertEquals(1, firstOutcome.skipped)
        assertEquals(0, firstOutcome.updated)
        assertEquals(999L, store.findByKey("s@@@1")!!.value.get("position").asLong)

        val secondOutcome = LanSyncCoordinator.syncTarget(store, journal, remote, target, "self", "secret123456", 2000L)
        assertEquals(1, secondOutcome.pushed)
        assertEquals(999L, remote.entry("s@@@1")!!.value.get("position").asLong)
    }

    @Test
    fun concurrentRemoteWriteBetweenPullAndPushIsNotSkippedOnNextSync() {
        val store = FakeLocalStore(listOf(entry("s@@@local", position = 100L, revision = 10L)))
        val journal = MemoryJournal()
        val remote = FakeRemoteNode()
        val target = LanSyncCoordinator.Target("http://192.168.1.2:9979", "relay")

        // Another device writes to remote right before our push executes.
        var injected = false
        remote.onPush = { _ ->
            if (!injected) {
                injected = true
                remote.seed(entry("s@@@other", position = 777L, revision = 50L, device = "other"), originNodeId = "other")
            }
            null
        }

        val first = LanSyncCoordinator.syncTarget(store, journal, remote, target, "self", "secret123456", 1000L)
        assertEquals(1, first.pushed)
        assertNull(store.findByKey("s@@@other"))

        // Next sync MUST pull s@@@other because pushResponse.latestSeq (2) != lastPulledSeq (0) + accepted (1).
        val second = LanSyncCoordinator.syncTarget(store, journal, remote, target, "self", "secret123456", 2000L)
        assertEquals(1, second.updated)
        assertEquals(777L, store.findByKey("s@@@other")!!.value.get("position").asLong)
    }

    @Test
    fun epochChangeResetsCursorsAndReconvergesWithoutDataLoss() {
        val store = FakeLocalStore(listOf(entry("s@@@1", position = 300L, revision = 100L)))
        val journal = MemoryJournal()
        val relay = FakeRemoteNode(nodeId = "relay-1")
        val target = LanSyncCoordinator.Target("http://192.168.1.2:9979", "relay")

        val initial = LanSyncCoordinator.syncTarget(store, journal, relay, target, "self", "secret123456", 1000L)
        assertEquals(1, initial.pushed)
        assertNotNull(relay.entry("s@@@1"))

        // Wipe relay storage (new epoch, latestSeq = 0).
        relay.wipe()
        assertNull(relay.entry("s@@@1"))

        val recoveredOutcome = LanSyncCoordinator.syncTarget(store, journal, relay, target, "self", "secret123456", 2000L)
        assertEquals(1, recoveredOutcome.pushed)
        assertNotNull(relay.entry("s@@@1"))
        assertEquals(300L, relay.entry("s@@@1")!!.value.get("position").asLong)

        // Also test cursor.lastPulledSeq > info.latestSeq under the SAME epoch.
        val staleState = journal.read()
        val currentCursor = staleState.peers["relay-1"]!!
        staleState.peers["relay-1"] = currentCursor.copy(lastPulledSeq = 999L, lastPushedLocalSeq = 999L)
        journal.write(staleState)
        relay.seed(entry("s@@@2", position = 400L, revision = 200L, device = "other"), originNodeId = "other")

        val resynced = LanSyncCoordinator.syncTarget(store, journal, relay, target, "self", "secret123456", 3000L)
        assertEquals(1, resynced.updated)
        assertEquals(400L, store.findByKey("s@@@2")!!.value.get("position").asLong)
    }

    @Test
    fun offlineDeletionPropagatesTombstoneAndEmptyDeviceDoesNotDeleteRemote() {
        val relay = FakeRemoteNode(nodeId = "relay-1")
        val target = LanSyncCoordinator.Target("http://192.168.1.2:9979", "relay")

        // Device A seeds record A on relay.
        val storeA = FakeLocalStore(listOf(entry("s@@@1", position = 150L, revision = 100L)))
        val journalA = MemoryJournal()
        LanSyncCoordinator.syncTarget(storeA, journalA, relay, target, "node-a", "secret123456", 1000L)

        // 1. Fresh empty device B pulls record A -> B gets A, relay keeps A (not deleted), 0 pushes from B.
        val storeB = FakeLocalStore()
        val journalB = MemoryJournal()
        relay.resetCallCounters()
        val bFirstPull = LanSyncCoordinator.syncTarget(storeB, journalB, relay, target, "node-b", "secret123456", 1100L)
        assertEquals(1, bFirstPull.updated)
        assertEquals(0, bFirstPull.deleted)
        assertEquals(0, bFirstPull.pushed)
        assertEquals(0, relay.pushCallsSinceReset)
        assertFalse(relay.entry("s@@@1")!!.deleted)

        // 2. Device A deletes record A offline -> syncs -> tombstone pushed -> B pulls tombstone -> deleted == 1.
        storeA.removeByKey("s@@@1")
        val aDeletePush = LanSyncCoordinator.syncTarget(storeA, journalA, relay, target, "node-a", "secret123456", 1200L)
        assertEquals(1, aDeletePush.pushed)
        assertTrue(relay.entry("s@@@1")!!.deleted)

        val bAfterDelete = LanSyncCoordinator.syncTarget(storeB, journalB, relay, target, "node-b", "secret123456", 1300L)
        assertEquals(1, bAfterDelete.deleted)
        assertNull(storeB.findByKey("s@@@1"))
        assertTrue(relay.entry("s@@@1")!!.deleted)
    }

    @Test
    fun offlineDeletionSurvivesUnreachableHybridSyncInJournal() {
        val store = FakeLocalStore(listOf(entry("s@@@x", position = 50L, revision = 10L)))
        val journal = MemoryJournal()
        // Baseline observation.
        val baseState = journal.read()
        baseState.observeLocal(store.snapshot().entries, "node-a", 100L)
        journal.write(baseState)

        // Delete offline while all targets are unreachable.
        store.removeByKey("s@@@x")
        val offlineRelay = FakeRemoteNode(nodeId = "relay-1", online = false)
        val offlinePeer = FakeRemoteNode(nodeId = "peer-1", role = "peer", online = false)
        val client = RoutingRemoteClient(
            mapOf(
                "http://192.168.1.10:9979" to offlineRelay,
                "http://192.168.1.20:9978" to offlinePeer
            )
        )

        val err = assertThrows(LanSyncCoordinator.Failure::class.java) {
            LanSyncCoordinator.syncHybrid(
                store = store,
                journal = journal,
                client = client,
                relayUrls = listOf("http://192.168.1.10:9979"),
                peerUrls = listOf("http://192.168.1.20:9978"),
                allowP2pFallback = true,
                selfNodeId = "node-a",
                token = "secret123456",
                now = 200L
            )
        }
        assertEquals("NO_REACHABLE_TARGET", err.code)
        val id = entry("s@@@x", 50L, 10L).id()
        assertTrue(journal.read().changes[id]!!.entry.deleted)
        assertEquals(0, store.applyCalls)
    }

    @Test
    fun hybridFallsBackToP2pWhenRelayDownThenBackfillsRelayOnRecoveryWithoutEchoLoop() {
        val relayUrl = "http://192.168.1.10:9979"
        val peerAUrl = "http://192.168.1.21:9978"
        val peerBUrl = "http://192.168.1.22:9978"

        val relay = FakeRemoteNode(nodeId = "relay-1", role = "relay", name = "Home-PC", online = false)
        val storeA = FakeLocalStore(listOf(entry("s@@@1", position = 420L, revision = 100L)))
        val journalA = MemoryJournal()
        val nodeAAsPeer = FakeRemoteNode(
            nodeId = "node-a",
            role = "peer",
            name = "Living-TV",
            journal = journalA,
            localStore = storeA
        )

        val storeB = FakeLocalStore()
        val journalB = MemoryJournal()
        val nodeBAsPeer = FakeRemoteNode(
            nodeId = "node-b",
            role = "peer",
            name = "Phone",
            journal = journalB,
            localStore = storeB
        )

        val client = RoutingRemoteClient(
            mapOf(
                relayUrl to relay,
                peerAUrl to nodeAAsPeer,
                peerBUrl to nodeBAsPeer
            )
        )

        // 1. Relay offline -> A edits s@@@1, syncHybrid falls back to Peer B (Mode.P2P) -> B receives s@@@1 (origin = node-a).
        val aToB = LanSyncCoordinator.syncHybrid(
            store = storeA,
            journal = journalA,
            client = client,
            relayUrls = listOf(relayUrl),
            peerUrls = listOf(peerBUrl),
            allowP2pFallback = true,
            selfNodeId = "node-a",
            token = "secret123456",
            now = 1000L
        )
        assertEquals(LanSyncCoordinator.Mode.P2P, aToB.mode)
        assertEquals(1, aToB.pushed)
        val id = entry("s@@@1", 420L, 100L).id()
        assertEquals("node-a", journalB.read().changes[id]!!.originNodeId)
        assertEquals(420L, storeB.findByKey("s@@@1")!!.value.get("position").asLong)

        // 2. B syncs back with A -> 0 pushed, seq unchanged on both (no echo loop).
        val seqABefore = journalA.read().latestSeq
        val seqBBefore = journalB.read().latestSeq
        nodeAAsPeer.resetCallCounters()
        val bToA = LanSyncCoordinator.syncHybrid(
            store = storeB,
            journal = journalB,
            client = client,
            relayUrls = listOf(relayUrl),
            peerUrls = listOf(peerAUrl),
            allowP2pFallback = true,
            selfNodeId = "node-b",
            token = "secret123456",
            now = 1100L
        )
        assertEquals(LanSyncCoordinator.Mode.P2P, bToA.mode)
        assertEquals(0, bToA.pushed)
        assertEquals(0, nodeAAsPeer.pushCallsSinceReset)
        assertEquals(seqABefore, journalA.read().latestSeq)
        assertEquals(seqBBefore, journalB.read().latestSeq)

        // 3. Relay comes online -> B syncHybrid hits Relay (Mode.RELAY) -> Relay receives s@@@1 (B's origin node-a != relay-1).
        relay.online = true
        nodeAAsPeer.infoCalls = 0
        val bToRelay = LanSyncCoordinator.syncHybrid(
            store = storeB,
            journal = journalB,
            client = client,
            relayUrls = listOf(relayUrl),
            peerUrls = listOf(peerAUrl),
            allowP2pFallback = true,
            selfNodeId = "node-b",
            token = "secret123456",
            now = 1200L
        )
        assertEquals(LanSyncCoordinator.Mode.RELAY, bToRelay.mode)
        assertEquals(1, bToRelay.pushed)
        assertEquals(0, nodeAAsPeer.infoCalls)
        assertNotNull(relay.entry("s@@@1"))
        assertEquals(420L, relay.entry("s@@@1")!!.value.get("position").asLong)

        // 4. A syncs with Relay -> 0 pushed, 0 updated, A.latestSeq unchanged.
        val seqABeforeRelay = journalA.read().latestSeq
        relay.resetCallCounters()
        val aToRelay = LanSyncCoordinator.syncHybrid(
            store = storeA,
            journal = journalA,
            client = client,
            relayUrls = listOf(relayUrl),
            peerUrls = listOf(peerBUrl),
            allowP2pFallback = true,
            selfNodeId = "node-a",
            token = "secret123456",
            now = 1300L
        )
        assertEquals(LanSyncCoordinator.Mode.RELAY, aToRelay.mode)
        assertEquals(0, aToRelay.pushed + aToRelay.updated)
        assertEquals(0, relay.pushCallsSinceReset)
        assertEquals(seqABeforeRelay, journalA.read().latestSeq)
    }

    @Test
    fun relayAuthFailureStopsImmediatelyWithoutMaskingAsUnreachable() {
        val relayUrl = "http://192.168.1.10:9979"
        val peerUrl = "http://192.168.1.20:9978"
        val relay = FakeRemoteNode(nodeId = "relay-1", role = "relay", token = "correct-pass")
        val peer = FakeRemoteNode(nodeId = "peer-1", role = "peer", token = "wrong-pass")
        val client = RoutingRemoteClient(mapOf(relayUrl to relay, peerUrl to peer))

        val err = assertThrows(LanSyncCoordinator.Failure::class.java) {
            LanSyncCoordinator.syncHybrid(
                store = FakeLocalStore(),
                journal = MemoryJournal(),
                client = client,
                relayUrls = listOf(relayUrl),
                peerUrls = listOf(peerUrl),
                allowP2pFallback = true,
                selfNodeId = "self",
                token = "wrong-pass",
                now = 1000L
            )
        }
        assertEquals("AUTH_MISMATCH", err.code)
        assertEquals(0, peer.infoCalls)

        // Also verify UNAUTHORIZED returned during pull/push from relay fails immediately without P2P fallback.
        val relayUnauth = FakeRemoteNode(
            nodeId = "relay-2",
            role = "relay",
            token = "server-secret",
            groupHashOverride = LanSyncProtocol.groupHash("client-pass")
        )
        relayUnauth.seed(entry("s@@@1", position = 10L, revision = 10L))
        val client2 = RoutingRemoteClient(mapOf(relayUrl to relayUnauth, peerUrl to peer))
        val err2 = assertThrows(LanSyncCoordinator.Failure::class.java) {
            LanSyncCoordinator.syncHybrid(
                store = FakeLocalStore(),
                journal = MemoryJournal(),
                client = client2,
                relayUrls = listOf(relayUrl),
                peerUrls = listOf(peerUrl),
                allowP2pFallback = true,
                selfNodeId = "self",
                token = "client-pass",
                now = 1000L
            )
        }
        assertEquals("UNAUTHORIZED", err2.code)
        assertEquals(0, peer.infoCalls)

        // Verify allowP2pFallback == false does not try peers when relay is offline.
        relay.online = false
        val err3 = assertThrows(LanSyncCoordinator.Failure::class.java) {
            LanSyncCoordinator.syncHybrid(
                store = FakeLocalStore(),
                journal = MemoryJournal(),
                client = client,
                relayUrls = listOf(relayUrl),
                peerUrls = listOf(peerUrl),
                allowP2pFallback = false,
                selfNodeId = "self",
                token = "wrong-pass",
                now = 1000L
            )
        }
        assertEquals("NO_REACHABLE_TARGET", err3.code)
        assertEquals(0, peer.infoCalls)
    }

    @Test
    fun paginatedPullHandlesMultiPageMidPaginationEpochChangeAndNonAdvancingSeq() {
        val target = LanSyncCoordinator.Target("http://192.168.1.2:9979", "relay")

        // 1. Multi-page pull: 450 entries pulled across 3 pages (200 + 200 + 50).
        val relay = FakeRemoteNode(nodeId = "relay-pages")
        val items = (1..450).map { i -> entry("s@@@$i", position = i.toLong(), revision = i.toLong(), device = "d") }
        relay.seed(*items.toTypedArray())
        val store = FakeLocalStore()
        val journal = MemoryJournal()

        val outcome = LanSyncCoordinator.syncTarget(store, journal, relay, target, "self", "secret123456", 1000L)
        assertEquals(450, outcome.updated)
        assertEquals(3, relay.pullCalls)
        assertEquals(450, store.entries.size)
        assertEquals(450L, journal.read().peers["relay-pages"]!!.lastPulledSeq)

        // 2. Mid-pagination epoch change between page 1 and page 2 restarts cleanly from seq 0 on the new epoch.
        val rotatingRelay = FakeRemoteNode(nodeId = "relay-rot")
        rotatingRelay.seed(*(1..250).map { i -> entry("r@@@$i", i.toLong(), i.toLong(), "d") }.toTypedArray())
        var rotated = false
        val newEpoch = "epoch-after-rotation"
        val freshItems = (1..5).map { i -> entry("fresh@@@$i", i.toLong(), 1000L + i, "d") }
        rotatingRelay.onPull = { since, _ ->
            if (!rotated && since > 0L) {
                rotated = true
                rotatingRelay.wipe(newEpoch)
                rotatingRelay.seed(*freshItems.toTypedArray())
            }
            null
        }
        val storeRot = FakeLocalStore()
        val journalRot = MemoryJournal()
        val rotOutcome = LanSyncCoordinator.syncTarget(
            storeRot, journalRot, rotatingRelay, target, "self", "secret123456", 2000L
        )
        assertEquals(5, rotOutcome.updated)
        assertEquals(5, storeRot.entries.size)
        assertEquals(newEpoch, journalRot.read().peers["relay-rot"]!!.epoch)
        assertEquals(5L, journalRot.read().peers["relay-rot"]!!.lastPulledSeq)

        // 3. Non-advancing nextSeq with hasMore == true must fail immediately instead of looping infinitely.
        val stuckRelay = FakeRemoteNode(nodeId = "relay-stuck")
        val sample = entry("stuck@@@1", 10L, 10L, "d")
        stuckRelay.seed(sample)
        stuckRelay.onPull = { since, _ ->
            LanSyncProtocol.ChangesPage(
                protocol = LanSyncProtocol.PROTOCOL,
                nodeId = "relay-stuck",
                epoch = stuckRelay.journal.read().epoch,
                latestSeq = 10L,
                nextSeq = since, // Does NOT advance!
                hasMore = true,
                changes = listOf(LanSyncProtocol.SequencedChange(1L, sample))
            )
        }
        val stuckErr = assertThrows(LanSyncCoordinator.Failure::class.java) {
            LanSyncCoordinator.syncTarget(FakeLocalStore(), MemoryJournal(), stuckRelay, target, "self", "secret123456", 3000L)
        }
        assertEquals("PROTOCOL_MISMATCH", stuckErr.code)
        assertEquals(1, stuckRelay.pullCalls)

        // 4. Endless mid-pagination epoch churn hits bounded retry cap.
        val churnRelay = FakeRemoteNode(nodeId = "relay-churn")
        churnRelay.seed(sample)
        var churnCounter = 0
        churnRelay.onPull = { _, _ ->
            churnCounter++
            LanSyncProtocol.ChangesPage(
                protocol = LanSyncProtocol.PROTOCOL,
                nodeId = "relay-churn",
                epoch = "churn-epoch-$churnCounter",
                latestSeq = 10L,
                nextSeq = 1L,
                hasMore = true,
                changes = listOf(LanSyncProtocol.SequencedChange(1L, sample))
            )
        }
        assertThrows(LanSyncCoordinator.Failure::class.java) {
            LanSyncCoordinator.syncTarget(FakeLocalStore(), MemoryJournal(), churnRelay, target, "self", "secret123456", 4000L)
        }
        assertTrue(churnRelay.pullCalls <= 5)
    }

    @Test
    fun batchedPushEnforcesCountAndByteLimitsPersistsPerBatchAndUpdatesChangedEpoch() {
        val target = LanSyncCoordinator.Target("http://192.168.1.2:9979", "relay")

        // 1. Count limit (<= 200 per batch) + per-batch journal persistence + partial retry recovery.
        val localEntries = (1..450).map { i -> entry("p@@@$i", position = i.toLong(), revision = i.toLong()) }
        val store = FakeLocalStore(localEntries)
        val journal = MemoryJournal()
        val relay = FakeRemoteNode(nodeId = "relay-batch")
        var failSecondBatch = true
        relay.onPush = { _ ->
            if (failSecondBatch && relay.pushCalls == 2) {
                failSecondBatch = false
                throw IOException("MID_BATCH_DROP")
            }
            null
        }

        assertThrows(IOException::class.java) {
            LanSyncCoordinator.syncTarget(store, journal, relay, target, "self", "secret123456", 1000L)
        }
        // Batch 1 (200 entries) was accepted and durably advanced lastPushedLocalSeq to 200.
        assertEquals(200L, journal.read().peers["relay-batch"]!!.lastPushedLocalSeq)

        // Retry pushes only remaining 250 entries across 2 batches (200 + 50).
        relay.pushRequests.clear()
        val resumed = LanSyncCoordinator.syncTarget(store, journal, relay, target, "self", "secret123456", 1100L)
        assertEquals(250, resumed.pushed)
        assertEquals(listOf(200, 50), relay.pushRequests.map { it.entries.size })
        assertEquals(450L, journal.read().peers["relay-batch"]!!.lastPushedLocalSeq)

        // 2. Byte limit (<= MAX_POST_BYTES = 1 MiB) even when entry count << 200.
        val largeName = "X".repeat(60 * 1024)
        val largeEntries = (1..25).map { i ->
            entry("big@@@$i", position = i.toLong(), revision = i.toLong(), name = largeName)
        }
        val bigStore = FakeLocalStore(largeEntries)
        val bigJournal = MemoryJournal()
        val bigRelay = FakeRemoteNode(nodeId = "relay-big")
        val bigOutcome = LanSyncCoordinator.syncTarget(
            bigStore, bigJournal, bigRelay, target, "self", "secret123456", 2000L
        )
        assertEquals(25, bigOutcome.pushed)
        assertTrue(bigRelay.pushRequests.size >= 2)
        for (req in bigRelay.pushRequests) {
            assertTrue(req.entries.size <= LanSyncProtocol.DEFAULT_CHANGES_LIMIT)
            val bytes = req.encode().toByteArray(Charsets.UTF_8).size
            assertTrue("Push batch $bytes exceeded MAX_POST_BYTES", bytes <= LanSyncProtocol.MAX_POST_BYTES)
        }

        // 3. PushResponse epoch change updates cursor.epoch.
        val epStore = FakeLocalStore(listOf(entry("e@@@1", position = 10L, revision = 10L)))
        val epJournal = MemoryJournal()
        val epRelay = FakeRemoteNode(nodeId = "relay-ep")
        epRelay.onPush = { req ->
            LanSyncProtocol.PushResponse(
                protocol = LanSyncProtocol.PROTOCOL,
                nodeId = "relay-ep",
                epoch = "pruned-new-epoch",
                accepted = req.entries.size,
                ignored = 0,
                latestSeq = req.entries.size.toLong()
            )
        }
        val epOutcome = LanSyncCoordinator.syncTarget(
            epStore, epJournal, epRelay, target, "self", "secret123456", 3000L
        )
        assertEquals(1, epOutcome.pushed)
        assertEquals(
            LanSyncJournal.PeerCursor("pruned-new-epoch", 0L, 0L),
            epJournal.read().peers["relay-ep"]
        )

        // 4. Remote wipe mid-push between Batch 1 and Batch 2 resets lastPushedLocalSeq to 0 so Batch 1 is recovered next sync.
        val wipeStore = FakeLocalStore((1..250).map { i -> entry("w@@@$i", i.toLong(), i.toLong()) })
        val wipeJournal = MemoryJournal()
        val wipeRelay = FakeRemoteNode(nodeId = "relay-midwipe")
        var wipedMidPush = false
        wipeRelay.onPush = { _ ->
            if (!wipedMidPush && wipeRelay.pushCalls == 2) {
                wipedMidPush = true
                wipeRelay.wipe("epoch-after-midwipe")
            }
            null
        }
        LanSyncCoordinator.syncTarget(wipeStore, wipeJournal, wipeRelay, target, "self", "secret123456", 4000L)
        assertEquals("epoch-after-midwipe", wipeJournal.read().peers["relay-midwipe"]!!.epoch)
        assertEquals(0L, wipeJournal.read().peers["relay-midwipe"]!!.lastPushedLocalSeq)
        assertNull(wipeRelay.entry("w@@@1"))

        val afterMidWipe = LanSyncCoordinator.syncTarget(wipeStore, wipeJournal, wipeRelay, target, "self", "secret123456", 4100L)
        assertEquals(200, afterMidWipe.pushed)
        assertNotNull(wipeRelay.entry("w@@@1"))
        assertNotNull(wipeRelay.entry("w@@@250"))
    }

    @Test
    fun midPushRemoteWipeWithConcurrentWritesResetsBothCursorsWithoutDataLoss() {
        val target = LanSyncCoordinator.Target("http://192.168.1.2:9979", "relay")

        // Case A: K == cursor.lastPulledSeq (concurrent writes bring wiped relay to same seq as old cursor).
        val storeEq = FakeLocalStore(
            listOf(
                entry("a@@@1", position = 10L, revision = 10L),
                entry("a@@@2", position = 20L, revision = 20L)
            )
        )
        val journalEq = MemoryJournal()
        val relayEq = FakeRemoteNode(nodeId = "relay-wipe-eq")
        LanSyncCoordinator.syncTarget(storeEq, journalEq, relayEq, target, "self", "secret123456", 1000L)
        assertEquals(2L, journalEq.read().peers["relay-wipe-eq"]!!.lastPulledSeq)

        // Local adds a@@@3; right before push lands, relay is wiped to E2 and another device writes K=2 records.
        storeEq.put(entry("a@@@3", position = 30L, revision = 30L))
        var injectedEq = false
        relayEq.onPush = { _ ->
            if (!injectedEq) {
                injectedEq = true
                relayEq.wipe("epoch-wipe-eq")
                relayEq.seed(
                    entry("c@@@1", position = 101L, revision = 101L, device = "other"),
                    entry("c@@@2", position = 102L, revision = 102L, device = "other"),
                    originNodeId = "other"
                )
            }
            null
        }
        val midEq = LanSyncCoordinator.syncTarget(storeEq, journalEq, relayEq, target, "self", "secret123456", 2000L)
        assertEquals(1, midEq.pushed)
        assertEquals(
            LanSyncJournal.PeerCursor("epoch-wipe-eq", 0L, 0L),
            journalEq.read().peers["relay-wipe-eq"]
        )
        assertNull(relayEq.entry("a@@@1"))
        assertNull(storeEq.findByKey("c@@@1"))

        // Next sync pulls both concurrent records c@@@1..2 AND re-pushes lost a@@@1..2.
        val recoveredEq = LanSyncCoordinator.syncTarget(storeEq, journalEq, relayEq, target, "self", "secret123456", 3000L)
        assertEquals(2, recoveredEq.updated)
        assertEquals(2, recoveredEq.pushed)
        assertNotNull(storeEq.findByKey("c@@@1"))
        assertNotNull(storeEq.findByKey("c@@@2"))
        assertNotNull(relayEq.entry("a@@@1"))
        assertNotNull(relayEq.entry("a@@@2"))
        assertNotNull(relayEq.entry("a@@@3"))

        // Case B: K > cursor.lastPulledSeq (concurrent writes push wiped relay past old cursor).
        val storeGt = FakeLocalStore(
            listOf(
                entry("b@@@1", position = 10L, revision = 10L),
                entry("b@@@2", position = 20L, revision = 20L)
            )
        )
        val journalGt = MemoryJournal()
        val relayGt = FakeRemoteNode(nodeId = "relay-wipe-gt")
        LanSyncCoordinator.syncTarget(storeGt, journalGt, relayGt, target, "self", "secret123456", 1000L)

        storeGt.put(entry("b@@@3", position = 30L, revision = 30L))
        var injectedGt = false
        relayGt.onPush = { _ ->
            if (!injectedGt) {
                injectedGt = true
                relayGt.wipe("epoch-wipe-gt")
                val concurrent = (1..5).map { i ->
                    entry("d@@@$i", position = 200L + i, revision = 200L + i, device = "other")
                }
                relayGt.seed(*concurrent.toTypedArray(), originNodeId = "other")
            }
            null
        }
        LanSyncCoordinator.syncTarget(storeGt, journalGt, relayGt, target, "self", "secret123456", 2000L)
        assertEquals(
            LanSyncJournal.PeerCursor("epoch-wipe-gt", 0L, 0L),
            journalGt.read().peers["relay-wipe-gt"]
        )

        val recoveredGt = LanSyncCoordinator.syncTarget(storeGt, journalGt, relayGt, target, "self", "secret123456", 3000L)
        assertEquals(5, recoveredGt.updated)
        assertEquals(2, recoveredGt.pushed)
        for (i in 1..5) assertNotNull(storeGt.findByKey("d@@@$i"))
        assertNotNull(relayGt.entry("b@@@1"))
        assertNotNull(relayGt.entry("b@@@2"))
        assertNotNull(relayGt.entry("b@@@3"))
    }

    @Test
    fun midRecoveryBatchFailurePreservesRemainingSameOriginEntriesOnRetry() {
        val target = LanSyncCoordinator.Target("http://192.168.1.2:9979", "relay")
        val relay = FakeRemoteNode(nodeId = "relay-rec")
        val seeded = (1..250).map { i ->
            entry("rec@@@$i", position = i.toLong(), revision = i.toLong(), device = "other")
        }
        relay.seed(*seeded.toTypedArray(), originNodeId = "other")

        // Device pulls all 250 records from relay-rec -> all 250 have originNodeId == "relay-rec" in local journal.
        val store = FakeLocalStore()
        val journal = MemoryJournal()
        val pulled = LanSyncCoordinator.syncTarget(store, journal, relay, target, "self", "secret123456", 1000L)
        assertEquals(250, pulled.updated)
        assertEquals("relay-rec", journal.read().changes[idForKey("rec@@@250")]!!.originNodeId)

        // Wipe relay -> recovery must re-push all 250 entries across 2 batches (200 + 50).
        relay.wipe("epoch-after-wipe")
        var failBatchTwo = true
        relay.onPush = { _ ->
            if (failBatchTwo && relay.pushCalls == 2) {
                failBatchTwo = false
                throw IOException("RECOVERY_BATCH_2_DROP")
            }
            null
        }
        assertThrows(IOException::class.java) {
            LanSyncCoordinator.syncTarget(store, journal, relay, target, "self", "secret123456", 2000L)
        }
        // Batch 1 succeeded, but because Batch 2 still holds originNodeId == "relay-rec" entries, lastPushedLocalSeq MUST stay 0.
        assertEquals(0L, journal.read().peers["relay-rec"]!!.lastPushedLocalSeq)
        assertEquals(200L, journal.read().peers["relay-rec"]!!.lastPulledSeq)
        assertNull(relay.entry("rec@@@250"))

        // Retry restores the remaining 50 same-origin entries and finally advances lastPushedLocalSeq to 250.
        val recovered = LanSyncCoordinator.syncTarget(store, journal, relay, target, "self", "secret123456", 2100L)
        assertEquals(50, recovered.pushed)
        assertEquals(250L, journal.read().peers["relay-rec"]!!.lastPushedLocalSeq)
        assertEquals(250L, journal.read().peers["relay-rec"]!!.lastPulledSeq)
        for (i in 1..250) {
            assertNotNull("Missing recovered entry rec@@@$i", relay.entry("rec@@@$i"))
        }
    }

    @Test
    fun hybridP2pFallbackCapsAtThreeReachablePeersAndSkipsUnusablePeers() {
        val relay = FakeRemoteNode(nodeId = "relay-down", role = "relay", online = false)
        val selfPeer = FakeRemoteNode(nodeId = "self", role = "peer", name = "Self")
        val wrongAuthPeer = FakeRemoteNode(nodeId = "peer-bad-auth", role = "peer", token = "other-secret")
        val offlinePeer = FakeRemoteNode(nodeId = "peer-down", role = "peer", online = false)
        val peer1 = FakeRemoteNode(nodeId = "peer-1", role = "peer", name = "TV-1")
        val peer2 = FakeRemoteNode(nodeId = "peer-2", role = "peer", name = "TV-2")
        val peer3 = FakeRemoteNode(nodeId = "peer-3", role = "peer", name = "Phone-3")
        val peer4 = FakeRemoteNode(nodeId = "peer-4", role = "peer", name = "Tablet-4")

        peer1.seed(entry("p1@@@1", 10L, 100L, "peer-1"))
        peer2.seed(entry("p2@@@1", 20L, 200L, "peer-2"))
        peer3.seed(entry("p3@@@1", 30L, 300L, "peer-3"))
        peer4.seed(entry("p4@@@1", 40L, 400L, "peer-4"))

        val client = RoutingRemoteClient(
            mapOf(
                "http://192.168.1.10:9979" to relay,
                "http://192.168.1.11:9978" to selfPeer,
                "http://192.168.1.12:9978" to wrongAuthPeer,
                "http://192.168.1.13:9978" to offlinePeer,
                "http://192.168.1.14:9978" to peer1,
                "http://10.0.0.14:9978" to peer1, // Second interface for peer-1; must not consume a second slot.
                "http://192.168.1.15:9978" to peer2,
                "http://192.168.1.16:9978" to peer3,
                "http://192.168.1.17:9978" to peer4
            )
        )

        val store = FakeLocalStore()
        val journal = MemoryJournal()
        val outcome = LanSyncCoordinator.syncHybrid(
            store = store,
            journal = journal,
            client = client,
            relayUrls = listOf("http://192.168.1.10:9979"),
            peerUrls = listOf(
                "http://192.168.1.11:9978",
                "http://192.168.1.12:9978",
                "http://192.168.1.13:9978",
                "http://192.168.1.14:9978",
                "http://10.0.0.14:9978",
                "http://192.168.1.15:9978",
                "http://192.168.1.16:9978",
                "http://192.168.1.17:9978"
            ),
            allowP2pFallback = true,
            selfNodeId = "self",
            token = "secret123456",
            now = 1000L
        )

        assertEquals(LanSyncCoordinator.Mode.P2P, outcome.mode)
        assertEquals(3, outcome.updated)
        assertEquals(3, outcome.pushed)
        assertEquals("TV-1, TV-2, Phone-3", outcome.targetName)
        assertEquals(0, peer4.infoCalls)
        assertNotNull(store.findByKey("p1@@@1"))
        assertNotNull(store.findByKey("p2@@@1"))
        assertNotNull(store.findByKey("p3@@@1"))
        assertNull(store.findByKey("p4@@@1"))
        assertNotNull(peer3.entry("p1@@@1"))
        assertNotNull(peer3.entry("p2@@@1"))
    }

    @Test
    fun interruptionCancelsSyncImmediatelyAndLocalStoreErrorsAreNotMasked() {
        val remote = FakeRemoteNode()
        val target = LanSyncCoordinator.Target("http://192.168.1.2:9979", "relay")

        Thread.currentThread().interrupt()
        try {
            val err = assertThrows(LanSyncCoordinator.Failure::class.java) {
                LanSyncCoordinator.syncTarget(FakeLocalStore(), MemoryJournal(), remote, target, "self", "secret123456", 1000L)
            }
            assertEquals("SYNC_CANCELED", err.code)
            assertEquals(0, remote.infoCalls)
        } finally {
            Thread.interrupted()
        }

        // LocalStore failure propagates as LOCAL_STORE_ERROR and does not fall back to peers.
        val failingStore = object : LanSyncCoordinator.LocalStore {
            override fun snapshot(): LanSyncCoordinator.Snapshot {
                throw IllegalStateException("ROOM_CLOSED")
            }

            override fun apply(
                winners: List<LanHistoryEntry>,
                before: LanSyncCoordinator.Snapshot
            ): LanSyncCoordinator.Applied {
                throw AssertionError("Should not reach apply")
            }
        }
        val peer = FakeRemoteNode(nodeId = "peer-1", role = "peer")
        val client = RoutingRemoteClient(
            mapOf(
                "http://192.168.1.10:9979" to remote,
                "http://192.168.1.20:9978" to peer
            )
        )
        val localErr = assertThrows(LanSyncCoordinator.Failure::class.java) {
            LanSyncCoordinator.syncHybrid(
                store = failingStore,
                journal = MemoryJournal(),
                client = client,
                relayUrls = listOf("http://192.168.1.10:9979"),
                peerUrls = listOf("http://192.168.1.20:9978"),
                allowP2pFallback = true,
                selfNodeId = "self",
                token = "secret123456",
                now = 1000L
            )
        }
        assertEquals("LOCAL_STORE_ERROR", localErr.code)
        assertEquals(0, remote.infoCalls)
        assertEquals(0, peer.infoCalls)
    }

    @Test
    fun threadInterruptionDuringFinalNetworkIoSurfacesSyncCanceled() {
        val interruptingIoClient = object : LanSyncCoordinator.RemoteClient {
            override fun info(baseUrl: String): LanSyncProtocol.NodeInfo {
                Thread.currentThread().interrupt()
                throw IOException("SOCKET_INTERRUPTED")
            }

            override fun pull(baseUrl: String, since: Long, limit: Int, token: String): LanSyncProtocol.ChangesPage {
                throw AssertionError("Unexpected pull")
            }

            override fun push(
                baseUrl: String,
                request: LanSyncProtocol.PushRequest,
                token: String
            ): LanSyncProtocol.PushResponse {
                throw AssertionError("Unexpected push")
            }
        }

        // 1. syncTarget converts IOException on an interrupted thread into SYNC_CANCELED.
        try {
            val err = assertThrows(LanSyncCoordinator.Failure::class.java) {
                LanSyncCoordinator.syncTarget(
                    FakeLocalStore(),
                    MemoryJournal(),
                    interruptingIoClient,
                    LanSyncCoordinator.Target("http://192.168.1.10:9979", "relay"),
                    "self",
                    "secret123456",
                    1000L
                )
            }
            assertEquals("SYNC_CANCELED", err.code)
        } finally {
            Thread.interrupted()
        }

        // 2. syncHybrid with interruption on the last relay (no P2P fallback) throws SYNC_CANCELED, not NO_REACHABLE_TARGET.
        try {
            val err = assertThrows(LanSyncCoordinator.Failure::class.java) {
                LanSyncCoordinator.syncHybrid(
                    store = FakeLocalStore(),
                    journal = MemoryJournal(),
                    client = interruptingIoClient,
                    relayUrls = listOf("http://192.168.1.10:9979"),
                    peerUrls = emptyList(),
                    allowP2pFallback = false,
                    selfNodeId = "self",
                    token = "secret123456",
                    now = 1000L
                )
            }
            assertEquals("SYNC_CANCELED", err.code)
        } finally {
            Thread.interrupted()
        }

        // 3. syncHybrid with offline relay and interruption on the final peer throws SYNC_CANCELED, not NO_REACHABLE_TARGET.
        val offlineRelay = FakeRemoteNode(nodeId = "relay-down", online = false)
        val routingClient = RoutingRemoteClient(
            mapOf(
                "http://192.168.1.10:9979" to offlineRelay,
                "http://192.168.1.20:9978" to interruptingIoClient
            )
        )
        try {
            val err = assertThrows(LanSyncCoordinator.Failure::class.java) {
                LanSyncCoordinator.syncHybrid(
                    store = FakeLocalStore(),
                    journal = MemoryJournal(),
                    client = routingClient,
                    relayUrls = listOf("http://192.168.1.10:9979"),
                    peerUrls = listOf("http://192.168.1.20:9978"),
                    allowP2pFallback = true,
                    selfNodeId = "self",
                    token = "secret123456",
                    now = 1000L
                )
            }
            assertEquals("SYNC_CANCELED", err.code)
        } finally {
            Thread.interrupted()
        }

        // 4. syncHybrid with non-fatal Failure thrown while thread becomes interrupted on final peer throws SYNC_CANCELED.
        val interruptingFailureClient = object : LanSyncCoordinator.RemoteClient {
            override fun info(baseUrl: String): LanSyncProtocol.NodeInfo {
                Thread.currentThread().interrupt()
                throw LanSyncCoordinator.Failure("HTTP_503")
            }

            override fun pull(baseUrl: String, since: Long, limit: Int, token: String): LanSyncProtocol.ChangesPage {
                throw AssertionError("Unexpected pull")
            }

            override fun push(
                baseUrl: String,
                request: LanSyncProtocol.PushRequest,
                token: String
            ): LanSyncProtocol.PushResponse {
                throw AssertionError("Unexpected push")
            }
        }
        val routingClient2 = RoutingRemoteClient(
            mapOf(
                "http://192.168.1.10:9979" to offlineRelay,
                "http://192.168.1.20:9978" to interruptingFailureClient
            )
        )
        try {
            val err = assertThrows(LanSyncCoordinator.Failure::class.java) {
                LanSyncCoordinator.syncHybrid(
                    store = FakeLocalStore(),
                    journal = MemoryJournal(),
                    client = routingClient2,
                    relayUrls = listOf("http://192.168.1.10:9979"),
                    peerUrls = listOf("http://192.168.1.20:9978"),
                    allowP2pFallback = true,
                    selfNodeId = "self",
                    token = "secret123456",
                    now = 1000L
                )
            }
            assertEquals("SYNC_CANCELED", err.code)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun rejectsPushResponseWhenAcceptedOrTotalExceedsBatchSize() {
        val cases = listOf(
            Pair(2, 0), // accepted > batch.size (1)
            Pair(1, 1)  // accepted + ignored > batch.size (1)
        )
        for ((reportedAccepted, reportedIgnored) in cases) {
            val store = FakeLocalStore().apply {
                put(entry("s@@@push-bounds", position = 100L, revision = 1000L))
            }
            val journal = MemoryJournal()
            val remote = FakeRemoteNode(nodeId = "relay-bad", role = "relay").apply {
                onPush = {
                    LanSyncProtocol.PushResponse(
                        protocol = LanSyncProtocol.PROTOCOL,
                        nodeId = "relay-bad",
                        epoch = this.journal.read().epoch,
                        accepted = reportedAccepted,
                        ignored = reportedIgnored,
                        latestSeq = reportedAccepted.toLong()
                    )
                }
            }

            val err = assertThrows(LanSyncCoordinator.Failure::class.java) {
                LanSyncCoordinator.syncTarget(
                    store = store,
                    journal = journal,
                    client = remote,
                    target = LanSyncCoordinator.Target("http://192.168.1.10:9979", "relay"),
                    selfNodeId = "self",
                    token = "secret123456",
                    now = 2000L
                )
            }
            assertEquals(LanSyncCoordinator.CODE_PROTOCOL_MISMATCH, err.code)
            assertEquals("INVALID_PUSH_RESPONSE", err.message)
            val savedCursor = journal.read().peers["relay-bad"]
            assertTrue(savedCursor == null || savedCursor.lastPushedLocalSeq == 0L)
        }
    }

    @Test
    fun pullingLegacyRelease6KeysCanonicalizesAndMergesWithoutDuplicationOrRegression() {
        val target = LanSyncCoordinator.Target("http://192.168.1.10:9979", "relay")
        val localNewer = entry("site@@@vod1", position = 900L, revision = 500L)
        val localOlder = entry("site@@@vod2", position = 100L, revision = 100L)
        val store = FakeLocalStore(listOf(localNewer, localOlder))
        val journal = MemoryJournal()

        // Legacy Release 6 relay still sends cid-suffixed keys ("site@@@vod1@@@1" and "site@@@vod2@@@3").
        val legacyOlderRemote = entry("site@@@vod1@@@1", position = 200L, revision = 200L, device = "legacy-tv")
        val legacyNewerRemote = entry("site@@@vod2@@@3", position = 750L, revision = 400L, device = "legacy-tv")
        val remote = FakeRemoteNode(nodeId = "relay-r6", role = "relay")
        remote.onPull = { _, _ ->
            LanSyncProtocol.ChangesPage(
                protocol = LanSyncProtocol.PROTOCOL,
                nodeId = "relay-r6",
                epoch = remote.journal.read().epoch,
                latestSeq = 2L,
                nextSeq = 2L,
                hasMore = false,
                changes = listOf(
                    LanSyncProtocol.SequencedChange(1L, legacyOlderRemote),
                    LanSyncProtocol.SequencedChange(2L, legacyNewerRemote)
                )
            )
        }
        // Bump remote latestSeq so coordinator triggers pull.
        remote.seed(legacyOlderRemote, legacyNewerRemote)

        val outcome = LanSyncCoordinator.syncTarget(store, journal, remote, target, "self", "secret123456", 1000L)
        // Only vod2 updates (legacyNewerRemote > localOlder); vod1 keeps newer local progress (900) and pushes canonical key!
        assertEquals(1, outcome.updated)
        assertEquals(2, store.entries.size)
        assertEquals(900L, store.findByKey("site@@@vod1")!!.value.get("position").asLong)
        assertEquals(750L, store.findByKey("site@@@vod2")!!.value.get("position").asLong)
        assertNull(store.findByKey("site@@@vod1@@@1"))
        assertNull(store.findByKey("site@@@vod2@@@3"))
    }

    @Test
    fun pullingKnownCanonicalKeyContainingDelimiterDigitsDoesNotStripSuffix() {
        val target = LanSyncCoordinator.Target("http://192.168.1.10:9979", "relay")
        val localInitial = entry("siteA@@@show@@@2024", position = 100L, revision = 100L)
        val store = FakeLocalStore(listOf(localInitial))
        val journal = MemoryJournal()

        val remoteUpdate = entry("siteA@@@show@@@2024", position = 650L, revision = 500L, device = "phone")
        val remote = FakeRemoteNode(nodeId = "relay-r7", role = "relay")
        remote.seed(remoteUpdate)

        val outcome = LanSyncCoordinator.syncTarget(store, journal, remote, target, "self", "secret123456", 1000L)
        assertEquals(1, outcome.updated)
        assertEquals(1, store.entries.size)
        assertEquals(650L, store.findByKey("siteA@@@show@@@2024")!!.value.get("position").asLong)
        assertNull(store.findByKey("siteA@@@show"))
    }
}
