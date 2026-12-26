package com.fongmi.android.tv.sync.lan

import android.util.AtomicFile
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.TreeMap
import java.util.UUID

object LanSyncJournal {
    const val STATE_SCHEMA = "tv-lan-sync-journal"
    const val STATE_VERSION = 1
    const val TOMBSTONE_PRUNE_AGE_MS = 90L * 24L * 3600L * 1000L

    private const val MAX_ID_LENGTH = 128

    data class StoredChange(
        val seq: Long,
        val entry: LanHistoryEntry,
        val originNodeId: String
    ) {
        init {
            if (seq < 1L) throw IllegalArgumentException("INVALID_SYNC_SEQ")
            if (originNodeId.length > MAX_ID_LENGTH) throw IllegalArgumentException("INVALID_ORIGIN_NODE_ID")
        }
    }

    data class PeerCursor(
        val epoch: String,
        val lastPulledSeq: Long,
        val lastPushedLocalSeq: Long
    ) {
        init {
            if (epoch.length > MAX_ID_LENGTH) throw IllegalArgumentException("INVALID_EPOCH")
            if (lastPulledSeq < 0L || lastPushedLocalSeq < 0L) throw IllegalArgumentException("INVALID_PEER_CURSOR")
        }
    }

    interface Store {
        @Throws(IOException::class)
        fun read(): State

        @Throws(IOException::class)
        fun write(state: State)
    }

    internal interface TransactionalStore : Store {
        fun <T> runAtomic(block: () -> T): T
    }

    class State(
        var epoch: String,
        var latestSeq: Long,
        var clock: Long,
        val changes: MutableMap<String, StoredChange>,
        val observed: MutableMap<String, String>,
        val peers: MutableMap<String, PeerCursor>,
        val pendingApply: MutableSet<String> = LinkedHashSet()
    ) {
        init {
            if (epoch.isEmpty() || epoch.length > MAX_ID_LENGTH) throw IllegalArgumentException("INVALID_EPOCH")
            if (latestSeq < 0L) throw IllegalArgumentException("INVALID_SYNC_SEQ")
            if (clock < 0L || clock >= Long.MAX_VALUE) throw IllegalArgumentException("INVALID_SYNC_CLOCK")
        }

        fun encode(): String {
            if (epoch.isEmpty() || epoch.length > MAX_ID_LENGTH) throw IllegalArgumentException("INVALID_EPOCH")
            if (latestSeq < 0L) throw IllegalArgumentException("INVALID_SYNC_SEQ")
            if (clock < 0L || clock >= Long.MAX_VALUE) throw IllegalArgumentException("INVALID_SYNC_CLOCK")
            if (changes.size > LanSyncProtocol.MAX_RECORDS) throw IllegalArgumentException("SYNC_DOCUMENT_TOO_LARGE")
            val text = serializeState(epoch, latestSeq, clock, changes, observed, peers, pendingApply)
            if (text.toByteArray(Charsets.UTF_8).size > LanSyncProtocol.MAX_DOCUMENT_BYTES) {
                throw IllegalArgumentException("SYNC_DOCUMENT_TOO_LARGE")
            }
            return text
        }

        fun observeLocal(
            local: Map<String, LanHistoryEntry>,
            selfNodeId: String,
            now: Long,
            activeScopes: Set<String>? = null
        ): Int {
            if (selfNodeId.isEmpty() || selfNodeId.length > MAX_ID_LENGTH) {
                throw IllegalArgumentException("INVALID_NODE_ID")
            }
            val stagedChanges = LinkedHashMap(changes)
            val stagedObserved = LinkedHashMap(observed)
            val stagedPendingApply = LinkedHashSet(pendingApply)
            var stagedSeq = latestSeq
            var stagedClock = clock
            var maxRevision = stagedChanges.values.maxOfOrNull { it.entry.revision } ?: 0L
            var mutated = 0

            val localSorted = local.values.sortedBy { it.id() }
            val localIds = HashSet<String>(localSorted.size)
            for (item in localSorted) {
                val id = item.id()
                localIds.add(id)
                val fingerprint = item.fingerprint()
                val previous = stagedObserved[id]
                if (fingerprint != previous) {
                    val first = previous == null && !stagedChanges.containsKey(id)
                    val revision = if (first && item.revision > 0L) {
                        item.revision
                    } else {
                        nextClock(stagedClock, maxRevision, now)
                    }
                    val updated = item.changed(revision, selfNodeId)
                    stagedSeq += 1L
                    stagedChanges[id] = StoredChange(stagedSeq, updated, selfNodeId)
                    stagedPendingApply.remove(id)
                    stagedClock = maxOf(stagedClock, revision)
                    maxRevision = maxOf(maxRevision, revision)
                    mutated++
                }
                stagedObserved[id] = fingerprint
            }

            var observedChanged = false
            for (id in stagedObserved.keys.toList().sorted()) {
                if (id !in localIds) {
                    val old = stagedChanges[id]
                    val scopeStillActive = activeScopes == null || old == null || old.entry.scope in activeScopes
                    if (scopeStillActive && old != null && !old.entry.deleted) {
                        val revision = nextClock(stagedClock, maxRevision, now)
                        val tomb = old.entry.tombstone(revision, selfNodeId)
                        stagedSeq += 1L
                        stagedChanges[id] = StoredChange(stagedSeq, tomb, selfNodeId)
                        stagedPendingApply.remove(id)
                        stagedClock = maxOf(stagedClock, revision)
                        maxRevision = maxOf(maxRevision, revision)
                        mutated++
                    }
                    stagedObserved.remove(id)
                    observedChanged = true
                }
            }

            if (mutated > 0) {
                val finalEpoch = enforceLimitsAndPrune(
                    stagedChanges = stagedChanges,
                    stagedObserved = stagedObserved,
                    stagedPendingApply = stagedPendingApply,
                    peers = peers,
                    currentEpoch = epoch,
                    latestSeq = stagedSeq,
                    clock = stagedClock,
                    now = now
                )
                epoch = finalEpoch
                latestSeq = stagedSeq
                clock = stagedClock
                changes.clear()
                changes.putAll(stagedChanges)
                observed.clear()
                observed.putAll(stagedObserved)
                pendingApply.clear()
                pendingApply.addAll(stagedPendingApply)
            } else if (observedChanged) {
                observed.clear()
                observed.putAll(stagedObserved)
            }
            return mutated
        }

        fun pendingLocalApply(snapshot: LanSyncCoordinator.Snapshot): List<LanHistoryEntry> {
            val activeScopes = snapshot.activeScopes
            val pending = ArrayList<LanHistoryEntry>()
            for (stored in changes.values.sortedBy { it.seq }) {
                val entry = stored.entry
                if (activeScopes != null && entry.scope !in activeScopes) continue
                val id = entry.id()
                val localEntry = snapshot.entries[id]
                val explicitlyPending = id in pendingApply
                if (entry.deleted) {
                    if (explicitlyPending && localEntry != null) {
                        pending.add(entry)
                    }
                } else {
                    if (localEntry == null || explicitlyPending) {
                        pending.add(entry)
                    }
                }
            }
            return pending
        }

        fun applyRemoteWinning(
            incoming: List<LanHistoryEntry>,
            fromNodeId: String,
            now: Long = System.currentTimeMillis()
        ): List<LanHistoryEntry> {
            if (fromNodeId.isEmpty() || fromNodeId.length > MAX_ID_LENGTH) {
                throw IllegalArgumentException("INVALID_FROM_NODE_ID")
            }
            if (incoming.isEmpty()) return emptyList()

            val stagedChanges = LinkedHashMap(changes)
            val stagedObserved = LinkedHashMap(observed)
            val stagedPendingApply = LinkedHashSet(pendingApply)
            var stagedSeq = latestSeq
            var stagedClock = clock
            val winnersById = LinkedHashMap<String, LanHistoryEntry>()

            for (entry in incoming) {
                val id = entry.id()
                val existing = stagedChanges[id]
                if (existing == null || LanHistoryEntry.compare(entry, existing.entry) > 0) {
                    stagedSeq += 1L
                    stagedChanges[id] = StoredChange(stagedSeq, entry, fromNodeId)
                    stagedPendingApply.add(id)
                    stagedClock = maxOf(stagedClock, entry.revision)
                    winnersById[id] = entry
                }
            }

            if (winnersById.isEmpty()) return emptyList()

            val sizingObserved = LinkedHashMap(stagedObserved)
            val sizingPendingApply = LinkedHashSet(stagedPendingApply)
            for ((id, winner) in winnersById) {
                if (!winner.deleted) {
                    if (!sizingObserved.containsKey(id)) {
                        sizingObserved[id] = winner.fingerprint()
                    }
                    sizingPendingApply.remove(id)
                }
            }
            val sizingPeers = LinkedHashMap(peers)
            sizingPeers[fromNodeId] = PeerCursor("0".repeat(MAX_ID_LENGTH), Long.MAX_VALUE, Long.MAX_VALUE)

            val finalEpoch = enforceLimitsAndPrune(
                stagedChanges = stagedChanges,
                stagedObserved = stagedObserved,
                sizingObserved = sizingObserved,
                stagedPendingApply = stagedPendingApply,
                sizingPendingApply = sizingPendingApply,
                peers = sizingPeers,
                currentEpoch = epoch,
                latestSeq = stagedSeq,
                clock = stagedClock,
                now = now
            )
            epoch = finalEpoch
            latestSeq = stagedSeq
            clock = stagedClock
            changes.clear()
            changes.putAll(stagedChanges)
            observed.clear()
            observed.putAll(stagedObserved)
            pendingApply.clear()
            pendingApply.addAll(stagedPendingApply)
            return winnersById.values.toList()
        }

        fun acknowledge(after: Map<String, LanHistoryEntry>, settled: Set<String>) {
            val latestRev = changes.values.maxOfOrNull { it.entry.revision } ?: 0L
            clock = maxOf(clock, latestRev)
            for (id in settled) {
                val item = after[id]
                if (item == null) observed.remove(id)
                else observed[id] = item.fingerprint()
                pendingApply.remove(id)
            }
        }

        fun changesSince(
            since: Long,
            limit: Int,
            nodeId: String = ""
        ): LanSyncProtocol.ChangesPage {
            if (since < 0L) throw IllegalArgumentException("INVALID_SINCE")
            if (limit !in 1..LanSyncProtocol.MAX_BATCH) throw IllegalArgumentException("INVALID_LIMIT")
            if (nodeId.length > MAX_ID_LENGTH) throw IllegalArgumentException("INVALID_NODE_ID")

            val matching = changes.values.filter { it.seq > since }.sortedBy { it.seq }
            val page = matching.take(limit)
            val hasMore = matching.size > limit
            val nextSeq = page.lastOrNull()?.seq ?: latestSeq
            return LanSyncProtocol.ChangesPage(
                protocol = LanSyncProtocol.PROTOCOL,
                nodeId = nodeId,
                epoch = epoch,
                latestSeq = latestSeq,
                nextSeq = nextSeq,
                hasMore = hasMore,
                changes = page.map { LanSyncProtocol.SequencedChange(it.seq, it.entry) }
            )
        }

        fun pendingPushFor(targetNodeId: String, cursor: PeerCursor): List<StoredChange> {
            if (cursor.lastPushedLocalSeq == 0L) {
                return changes.values.sortedBy { it.seq }
            }
            return changes.values
                .filter { it.seq > cursor.lastPushedLocalSeq && it.originNodeId != targetNodeId }
                .sortedBy { it.seq }
        }

        companion object {
            fun empty(): State = State(
                epoch = UUID.randomUUID().toString(),
                latestSeq = 0L,
                clock = 0L,
                changes = LinkedHashMap(),
                observed = LinkedHashMap(),
                peers = LinkedHashMap()
            )

            fun decode(text: String): State {
                val obj = LanSyncJson.parseObject(
                    text,
                    LanSyncProtocol.MAX_DOCUMENT_BYTES,
                    "SYNC_DOCUMENT_TOO_LARGE"
                )
                val schema = LanSyncJson.requireString(obj.get("schema"), "UNSUPPORTED_SYNC_STATE")
                val version = LanSyncJson.requireExactIntInRange(obj.get("version"), 0, Int.MAX_VALUE, "UNSUPPORTED_SYNC_STATE")
                if (schema != STATE_SCHEMA || version != STATE_VERSION) {
                    throw IllegalArgumentException("UNSUPPORTED_SYNC_STATE")
                }

                val epoch = LanSyncJson.requireString(obj.get("epoch"), "UNSUPPORTED_SYNC_STATE")
                val latestSeq = LanSyncJson.requireExactLong(obj.get("latestSeq"), "UNSUPPORTED_SYNC_STATE")
                val clock = LanSyncJson.requireExactLong(obj.get("clock"), "UNSUPPORTED_SYNC_STATE")
                if (epoch.isEmpty() || epoch.length > MAX_ID_LENGTH || latestSeq < 0L || clock < 0L || clock >= Long.MAX_VALUE) {
                    throw IllegalArgumentException("UNSUPPORTED_SYNC_STATE")
                }

                val changeRows = LanSyncJson.requireArray(obj.get("changes"), "UNSUPPORTED_SYNC_STATE")
                if (changeRows.size() > LanSyncProtocol.MAX_RECORDS) {
                    throw IllegalArgumentException("SYNC_DOCUMENT_TOO_LARGE")
                }

                val alreadyCanonical = if (obj.has("canonicalKeys")) {
                    LanSyncJson.requireBoolean(obj.get("canonicalKeys"), "UNSUPPORTED_SYNC_STATE")
                } else {
                    false
                }

                val loadedChanges = LinkedHashMap<String, StoredChange>(changeRows.size())
                val seenRawIds = HashSet<String>(changeRows.size())
                val seenSeqs = HashSet<Long>(changeRows.size())
                val idRemap = HashMap<String, String>(changeRows.size())
                val rawEntryByRawId = HashMap<String, LanHistoryEntry>(changeRows.size())
                val migratedCanonicalIds = LinkedHashSet<String>()
                var maxSeq = latestSeq
                var maxClock = clock
                for (item in changeRows) {
                    val row = LanSyncJson.requireObject(item, "UNSUPPORTED_SYNC_STATE")
                    val seq = LanSyncJson.requireExactLong(row.get("seq"), "UNSUPPORTED_SYNC_STATE")
                    val origin = if (row.has("originNodeId")) {
                        LanSyncJson.requireString(row.get("originNodeId"), "UNSUPPORTED_SYNC_STATE")
                    } else {
                        ""
                    }
                    val rawEntry = LanHistoryEntry.fromJson(LanSyncJson.requireObject(row.get("entry"), "INVALID_SYNC_RECORD"))
                    val rawId = rawEntry.id()
                    if (!seenRawIds.add(rawId)) {
                        throw IllegalArgumentException("DUPLICATE_SYNC_RECORD")
                    }
                    if (!seenSeqs.add(seq)) {
                        throw IllegalArgumentException("DUPLICATE_SYNC_SEQ")
                    }
                    rawEntryByRawId[rawId] = rawEntry

                    val canonicalKey = if (alreadyCanonical) rawEntry.key else LanHistoryMapper.canonicalKey(rawEntry.key)
                    val keyMigrated = canonicalKey != rawEntry.key
                    val entry = if (keyMigrated) rawEntry.copy(key = canonicalKey) else rawEntry
                    val canonicalId = entry.id()
                    idRemap[rawId] = canonicalId
                    if (keyMigrated) {
                        migratedCanonicalIds.add(canonicalId)
                    }

                    val existing = loadedChanges[canonicalId]
                    if (existing == null) {
                        loadedChanges[canonicalId] = StoredChange(seq, entry, origin)
                    } else {
                        migratedCanonicalIds.add(canonicalId)
                        val cmp = LanHistoryEntry.compare(entry, existing.entry)
                        val mergedSeq = maxOf(existing.seq, seq)
                        if (cmp > 0 || (cmp == 0 && !keyMigrated)) {
                            loadedChanges[canonicalId] = StoredChange(mergedSeq, entry, origin)
                        } else {
                            loadedChanges[canonicalId] = existing.copy(seq = mergedSeq)
                        }
                    }
                    if (seq > maxSeq) maxSeq = seq
                    if (entry.revision > maxClock) maxClock = entry.revision
                }

                val observedEntries = LanSyncJson.requireObject(obj.get("observed"), "UNSUPPORTED_SYNC_STATE").entrySet()
                val loadedObserved = LinkedHashMap<String, String>(observedEntries.size)
                val observedWinnerByCanonicalId = HashMap<String, LanHistoryEntry>(observedEntries.size)
                for ((k, v) in observedEntries) {
                    val fp = LanSyncJson.requireString(v, "UNSUPPORTED_SYNC_STATE")
                    if (k.isEmpty() || k.length > MAX_ID_LENGTH || fp.length > MAX_ID_LENGTH) {
                        throw IllegalArgumentException("UNSUPPORTED_SYNC_STATE")
                    }
                    val remapped = idRemap[k]
                    if (remapped != null) {
                        val candidateEntry = rawEntryByRawId[k]
                        val prevWinner = observedWinnerByCanonicalId[remapped]
                        val shouldReplace = !loadedObserved.containsKey(remapped) ||
                            (candidateEntry != null && (prevWinner == null || LanHistoryEntry.compare(candidateEntry, prevWinner) > 0))
                        if (shouldReplace) {
                            loadedObserved[remapped] = fp
                            if (candidateEntry != null) {
                                observedWinnerByCanonicalId[remapped] = candidateEntry
                            }
                        }
                    } else if (!loadedObserved.containsKey(k)) {
                        loadedObserved[k] = fp
                    }
                }

                val peerEntries = LanSyncJson.requireObject(obj.get("peers"), "UNSUPPORTED_SYNC_STATE").entrySet()
                val loadedPeers = LinkedHashMap<String, PeerCursor>(peerEntries.size)
                for ((peerId, cursorElement) in peerEntries) {
                    if (peerId.isEmpty() || peerId.length > MAX_ID_LENGTH) {
                        throw IllegalArgumentException("UNSUPPORTED_SYNC_STATE")
                    }
                    val cursorObj = LanSyncJson.requireObject(cursorElement, "UNSUPPORTED_SYNC_STATE")
                    val cursorEpoch = LanSyncJson.requireString(cursorObj.get("epoch"), "UNSUPPORTED_SYNC_STATE")
                    val lastPulled = LanSyncJson.requireExactLong(cursorObj.get("lastPulledSeq"), "UNSUPPORTED_SYNC_STATE")
                    val lastPushed = LanSyncJson.requireExactLong(cursorObj.get("lastPushedLocalSeq"), "UNSUPPORTED_SYNC_STATE")
                    loadedPeers[peerId] = PeerCursor(cursorEpoch, lastPulled, lastPushed)
                }

                val loadedPendingApply = LinkedHashSet<String>()
                if (obj.has("pendingApply")) {
                    val pendingRows = LanSyncJson.requireArray(obj.get("pendingApply"), "UNSUPPORTED_SYNC_STATE")
                    for (item in pendingRows) {
                        val rawId = LanSyncJson.requireString(item, "UNSUPPORTED_SYNC_STATE")
                        if (rawId.isEmpty() || rawId.length > MAX_ID_LENGTH) {
                            throw IllegalArgumentException("UNSUPPORTED_SYNC_STATE")
                        }
                        val mappedId = idRemap[rawId] ?: rawId
                        if (loadedChanges.containsKey(mappedId)) {
                            loadedPendingApply.add(mappedId)
                        }
                    }
                }
                for (id in migratedCanonicalIds) {
                    val migratedEntry = loadedChanges[id]?.entry ?: continue
                    if (!migratedEntry.deleted || loadedObserved.containsKey(id)) {
                        loadedPendingApply.add(id)
                    }
                }

                return State(epoch, maxSeq, maxClock, loadedChanges, loadedObserved, loadedPeers, loadedPendingApply)
            }
        }
    }

    @JvmStatic
    fun atomicFileStore(file: File): Store = object : Store {
        private val atomic = AtomicFile(file)

        override fun read(): State {
            // openRead restores AtomicFile's backup after an interrupted write, even if base is absent.
            try {
                atomic.openRead().use { input ->
                    val bytes = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count == -1) break
                        if (bytes.size() + count > LanSyncProtocol.MAX_DOCUMENT_BYTES) {
                            throw IOException("LOCAL_SYNC_STATE_TOO_LARGE")
                        }
                        bytes.write(buffer, 0, count)
                    }
                    return State.decode(bytes.toString(StandardCharsets.UTF_8.name()))
                }
            } catch (missing: FileNotFoundException) {
                if (atomic.baseFile.exists() || File("${atomic.baseFile}.bak").exists()) {
                    throw missing
                }
                return State.empty()
            } catch (error: RuntimeException) {
                throw IOException("INVALID_LOCAL_SYNC_STATE", error)
            }
        }

        override fun write(state: State) {
            val parent = file.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("SYNC_DIRECTORY_UNAVAILABLE")
            }
            val payload = try {
                state.encode().toByteArray(Charsets.UTF_8)
            } catch (error: RuntimeException) {
                throw IOException("SYNC_STATE_SAVE_FAILED", error)
            }
            val output = atomic.startWrite()
            try {
                output.write(payload)
                atomic.finishWrite(output)
            } catch (error: Exception) {
                atomic.failWrite(output)
                throw IOException("SYNC_STATE_SAVE_FAILED", error)
            }
        }
    }

    private fun nextClock(currentClock: Long, maxRevision: Long, now: Long): Long {
        if (currentClock < 0L || currentClock >= Long.MAX_VALUE - 1L || maxRevision >= Long.MAX_VALUE - 1L) {
            throw IllegalArgumentException("INVALID_SYNC_CLOCK")
        }
        val next = maxOf(maxOf(currentClock + 1L, maxRevision + 1L), now)
        if (next < 0L || next >= Long.MAX_VALUE) {
            throw IllegalArgumentException("INVALID_SYNC_CLOCK")
        }
        return next
    }

    private fun enforceLimitsAndPrune(
        stagedChanges: MutableMap<String, StoredChange>,
        stagedObserved: MutableMap<String, String>,
        sizingObserved: MutableMap<String, String> = stagedObserved,
        stagedPendingApply: MutableSet<String> = LinkedHashSet(),
        sizingPendingApply: MutableSet<String> = stagedPendingApply,
        peers: Map<String, PeerCursor>,
        currentEpoch: String,
        latestSeq: Long,
        clock: Long,
        now: Long
    ): String {
        val countExceeded = stagedChanges.size > LanSyncProtocol.MAX_RECORDS
        val upperBytes = quickUpperBoundBytes(currentEpoch, stagedChanges, sizingObserved, peers, sizingPendingApply)
        if (!countExceeded && upperBytes <= LanSyncProtocol.MAX_DOCUMENT_BYTES) {
            return currentEpoch
        }

        var workingEpoch = currentEpoch
        var serializedBytes = serializeState(
            workingEpoch,
            latestSeq,
            clock,
            stagedChanges,
            sizingObserved,
            peers,
            sizingPendingApply
        ).toByteArray(Charsets.UTF_8).size
        val needsPrune = stagedChanges.size > LanSyncProtocol.MAX_RECORDS ||
            serializedBytes > LanSyncProtocol.MAX_DOCUMENT_BYTES

        if (needsPrune) {
            val cutoffMs = now - TOMBSTONE_PRUNE_AGE_MS
            val prunable = stagedChanges.entries
                .filter { (_, rec) -> rec.entry.deleted && rec.entry.revision < cutoffMs }
                .map { it.key }
            if (prunable.isNotEmpty()) {
                for (id in prunable) {
                    stagedChanges.remove(id)
                    stagedObserved.remove(id)
                    stagedPendingApply.remove(id)
                    if (sizingObserved !== stagedObserved) {
                        sizingObserved.remove(id)
                    }
                    if (sizingPendingApply !== stagedPendingApply) {
                        sizingPendingApply.remove(id)
                    }
                }
                workingEpoch = nextEpoch(currentEpoch)
                serializedBytes = serializeState(
                    workingEpoch,
                    latestSeq,
                    clock,
                    stagedChanges,
                    sizingObserved,
                    peers,
                    sizingPendingApply
                ).toByteArray(Charsets.UTF_8).size
            }
        }

        if (stagedChanges.size > LanSyncProtocol.MAX_RECORDS ||
            serializedBytes > LanSyncProtocol.MAX_DOCUMENT_BYTES
        ) {
            throw IllegalArgumentException("SYNC_DOCUMENT_TOO_LARGE")
        }
        return workingEpoch
    }

    private fun nextEpoch(previous: String): String {
        var candidate: String
        do {
            candidate = UUID.randomUUID().toString()
        } while (candidate == previous)
        return candidate
    }

    private fun quickUpperBoundBytes(
        epoch: String,
        changes: Map<String, StoredChange>,
        observed: Map<String, String>,
        peers: Map<String, PeerCursor>,
        pendingApply: Set<String>
    ): Long {
        var total = 288L + 6L * epoch.length
        for (rec in changes.values) {
            val e = rec.entry
            total += 240L + 6L * rec.originNodeId.length + 6L * e.key.length + 6L * e.device.length + e.canonicalValueBytes
        }
        for ((k, v) in observed) {
            total += 16L + 6L * k.length + 6L * v.length
        }
        for ((k, v) in peers) {
            total += 128L + 6L * k.length + 6L * v.epoch.length
        }
        if (pendingApply.isNotEmpty()) {
            total += 32L
            for (id in pendingApply) {
                total += 8L + 6L * id.length
            }
        }
        return total
    }

    private fun serializeState(
        epoch: String,
        latestSeq: Long,
        clock: Long,
        changes: Map<String, StoredChange>,
        observed: Map<String, String>,
        peers: Map<String, PeerCursor>,
        pendingApply: Set<String>
    ): String {
        val root = JsonObject()
        root.addProperty("schema", STATE_SCHEMA)
        root.addProperty("version", STATE_VERSION)
        root.addProperty("canonicalKeys", true)
        root.addProperty("epoch", epoch)
        root.addProperty("latestSeq", latestSeq)
        root.addProperty("clock", clock)

        val rows = JsonArray()
        for (rec in changes.values.sortedBy { it.seq }) {
            val row = JsonObject()
            row.addProperty("seq", rec.seq)
            row.addProperty("originNodeId", rec.originNodeId)
            row.add("entry", rec.entry.toJson())
            rows.add(row)
        }
        root.add("changes", rows)

        val observedObj = JsonObject()
        for ((k, v) in TreeMap(observed)) {
            observedObj.addProperty(k, v)
        }
        root.add("observed", observedObj)

        val peersObj = JsonObject()
        for ((peerId, cursor) in TreeMap(peers)) {
            val cursorObj = JsonObject()
            cursorObj.addProperty("epoch", cursor.epoch)
            cursorObj.addProperty("lastPulledSeq", cursor.lastPulledSeq)
            cursorObj.addProperty("lastPushedLocalSeq", cursor.lastPushedLocalSeq)
            peersObj.add(peerId, cursorObj)
        }
        root.add("peers", peersObj)

        if (pendingApply.isNotEmpty()) {
            val pendingRows = JsonArray()
            for (id in pendingApply.sorted()) {
                pendingRows.add(id)
            }
            root.add("pendingApply", pendingRows)
        }
        return root.toString()
    }
}
