package com.fongmi.android.tv.sync.lan

import java.io.IOException

/**
 * Pure-JVM hybrid LAN history synchronization coordinator.
 *
 * Implements single-target Preflight + Pull-Then-Push ([syncTarget]) and
 * Relay-first + bounded P2P-fallback scheduling ([syncHybrid]).
 */
object LanSyncCoordinator {
    const val ROLE_RELAY = "relay"
    const val ROLE_PEER = "peer"
    const val MAX_P2P_PEERS = 3

    const val CODE_SYNC_NOT_ENABLED = "SYNC_NOT_ENABLED"
    const val CODE_TOKEN_REQUIRED = "TOKEN_REQUIRED"
    const val CODE_AUTH_MISMATCH = "AUTH_MISMATCH"
    const val CODE_UNAUTHORIZED = "UNAUTHORIZED"
    const val CODE_RATE_LIMITED = "RATE_LIMITED"
    const val CODE_PROTOCOL_MISMATCH = "PROTOCOL_MISMATCH"
    const val CODE_SELF_TARGET = "SELF_TARGET"
    const val CODE_NO_REACHABLE_TARGET = "NO_REACHABLE_TARGET"
    const val CODE_SYNC_CANCELED = "SYNC_CANCELED"
    const val CODE_LOCAL_STORE_ERROR = "LOCAL_STORE_ERROR"

    private const val PULL_LIMIT = LanSyncProtocol.DEFAULT_CHANGES_LIMIT
    private const val PUSH_BATCH_LIMIT = LanSyncProtocol.DEFAULT_CHANGES_LIMIT
    private const val MAX_EPOCH_RETRIES = 3
    private const val MAX_PULL_PAGES = LanSyncProtocol.MAX_RECORDS + 100

    interface LocalStore {
        fun snapshot(): Snapshot
        fun apply(winners: List<LanHistoryEntry>, before: Snapshot): Applied
    }

    data class Snapshot(
        val entries: Map<String, LanHistoryEntry>,
        val fingerprints: Map<String, String>,
        val activeScopes: Set<String>? = null
    )

    data class Applied(
        val after: Snapshot,
        val settled: Set<String>,
        val updated: Int,
        val deleted: Int,
        val skipped: Int,
        val unmappedSkipped: Set<String> = emptySet(),
        val conflictSkipped: Set<String> = emptySet()
    )

    interface RemoteClient {
        @Throws(IOException::class)
        fun info(baseUrl: String): LanSyncProtocol.NodeInfo

        @Throws(IOException::class)
        fun info(baseUrl: String, token: String): LanSyncProtocol.NodeInfo = info(baseUrl)

        @Throws(IOException::class)
        fun pull(baseUrl: String, since: Long, limit: Int, token: String): LanSyncProtocol.ChangesPage

        @Throws(IOException::class)
        fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String): LanSyncProtocol.PushResponse
    }

    data class Target(
        val baseUrl: String,
        val role: String,
        val nodeId: String = ""
    )

    enum class Mode {
        RELAY,
        P2P
    }

    data class SyncOutcome(
        val mode: Mode,
        val targetNodeId: String,
        val targetName: String,
        val updated: Int,
        val deleted: Int,
        val skipped: Int,
        val pushed: Int,
        val conflictSkipped: Int = 0
    )

    class Failure @JvmOverloads constructor(
        val code: String,
        message: String = code,
        cause: Throwable? = null
    ) : IOException(message, cause)

    private class ObservedContext(
        val state: LanSyncJournal.State,
        val before: Snapshot
    )

    private class ObservedHolder(var current: ObservedContext?) {
        inline fun takeOrObserve(observe: () -> ObservedContext): ObservedContext {
            val cached = current
            current = null
            return cached ?: observe()
        }
    }

    @JvmStatic
    @Throws(IOException::class)
    fun syncTarget(
        store: LocalStore,
        journal: LanSyncJournal.Store,
        client: RemoteClient,
        target: Target,
        selfNodeId: String,
        token: String,
        now: Long
    ): SyncOutcome {
        if (token.isBlank()) throw Failure(CODE_TOKEN_REQUIRED)
        checkNotCanceled()
        // Persist local edits and offline deletions before network I/O so failures cannot lose them.
        val holder = ObservedHolder(observeLocalAndPersist(store, journal, selfNodeId, now))
        return syncTargetInternal(
            store = store,
            journal = journal,
            client = client,
            target = target,
            selfNodeId = selfNodeId,
            token = token,
            expectedGroupHash = LanSyncProtocol.groupHash(token),
            now = now,
            holder = holder,
            skipNodeIds = emptySet()
        ) ?: throw Failure(CODE_NO_REACHABLE_TARGET)
    }

    @JvmStatic
    @Throws(IOException::class)
    fun syncHybrid(
        store: LocalStore,
        journal: LanSyncJournal.Store,
        client: RemoteClient,
        relayUrls: List<String>,
        peerUrls: List<String>,
        allowP2pFallback: Boolean,
        selfNodeId: String,
        token: String,
        now: Long
    ): SyncOutcome {
        if (token.isBlank()) throw Failure(CODE_TOKEN_REQUIRED)
        checkNotCanceled()
        val expectedGroupHash = LanSyncProtocol.groupHash(token)
        // Observe once up front so offline deletes/edits survive even when no relay or peer is reachable.
        val holder = ObservedHolder(observeLocalAndPersist(store, journal, selfNodeId, now))

        val cleanedRelays = cleanUrls(relayUrls)
        for (url in cleanedRelays) {
            checkNotCanceled()
            try {
                val outcome = syncTargetInternal(
                    store = store,
                    journal = journal,
                    client = client,
                    target = Target(url, ROLE_RELAY),
                    selfNodeId = selfNodeId,
                    token = token,
                    expectedGroupHash = expectedGroupHash,
                    now = now,
                    holder = holder,
                    skipNodeIds = emptySet()
                )
                if (outcome != null) return outcome
            } catch (e: Failure) {
                if (isFatalRelayFailure(e.code)) throw e
                checkNotCanceled()
            } catch (_: IOException) {
                checkNotCanceled()
                // Relay unreachable; try next configured/discovered relay or fall back to P2P.
            }
        }

        if (!allowP2pFallback) {
            throw Failure(CODE_NO_REACHABLE_TARGET)
        }

        val cleanedPeers = cleanUrls(peerUrls)
        val syncedNodeIds = LinkedHashSet<String>()
        val succeededPeers = ArrayList<SyncOutcome>(MAX_P2P_PEERS)
        var totalUpdated = 0
        var totalDeleted = 0
        var totalSkipped = 0
        var totalPushed = 0
        var totalConflictSkipped = 0

        for (url in cleanedPeers) {
            if (succeededPeers.size >= MAX_P2P_PEERS) break
            checkNotCanceled()
            try {
                val outcome = syncTargetInternal(
                    store = store,
                    journal = journal,
                    client = client,
                    target = Target(url, ROLE_PEER),
                    selfNodeId = selfNodeId,
                    token = token,
                    expectedGroupHash = expectedGroupHash,
                    now = now,
                    holder = holder,
                    skipNodeIds = syncedNodeIds
                ) ?: continue
                syncedNodeIds.add(outcome.targetNodeId)
                succeededPeers.add(outcome)
                totalUpdated += outcome.updated
                totalDeleted += outcome.deleted
                totalSkipped += outcome.skipped
                totalPushed += outcome.pushed
                totalConflictSkipped += outcome.conflictSkipped
            } catch (e: Failure) {
                if (isFatalPeerFailure(e.code)) throw e
                checkNotCanceled()
            } catch (_: IOException) {
                checkNotCanceled()
                // Unreachable peer; continue to remaining discovered peers.
            }
        }

        if (succeededPeers.isEmpty()) {
            throw Failure(CODE_NO_REACHABLE_TARGET)
        }

        val firstPeer = succeededPeers.first()
        val combinedName = succeededPeers
            .map { it.targetName }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(", ")
            .ifEmpty { firstPeer.targetName }

        return SyncOutcome(
            mode = Mode.P2P,
            targetNodeId = firstPeer.targetNodeId,
            targetName = combinedName,
            updated = totalUpdated,
            deleted = totalDeleted,
            skipped = totalSkipped,
            pushed = totalPushed,
            conflictSkipped = totalConflictSkipped
        )
    }

    @JvmStatic
    fun reconcilePendingEntries(
        store: LocalStore,
        journal: LanSyncJournal.Store,
        selfNodeId: String,
        now: Long
    ): Applied = runLocalStore {
        val action: () -> Applied = {
            val state = journal.read()
            val before = store.snapshot()
            val prevObserved = HashMap(state.observed)
            val mutated = state.observeLocal(before.entries, selfNodeId, now, before.activeScopes)
            val pending = state.pendingLocalApply(before)
            if (pending.isEmpty()) {
                if (mutated > 0 || state.observed != prevObserved) {
                    journal.write(state)
                }
                Applied(before, emptySet(), 0, 0, 0)
            } else {
                val applied = store.apply(pending, before)
                state.acknowledge(applied.after.entries, applied.settled)
                if (mutated > 0 || applied.settled.isNotEmpty() || state.observed != prevObserved) {
                    journal.write(state)
                }
                applied
            }
        }
        if (journal is LanSyncJournal.TransactionalStore) journal.runAtomic(action) else action()
    }

    internal fun canonicalizeEntry(
        entry: LanHistoryEntry,
        knownIds: Set<String> = emptySet()
    ): LanHistoryEntry {
        if (entry.id() in knownIds) return entry
        val canonical = LanHistoryMapper.canonicalKey(entry.key)
        return if (canonical == entry.key) entry else entry.copy(key = canonical)
    }

    private fun mergeEntriesById(
        primary: List<LanHistoryEntry>,
        secondary: List<LanHistoryEntry>
    ): List<LanHistoryEntry> {
        if (secondary.isEmpty()) return primary
        if (primary.isEmpty()) return secondary
        val merged = LinkedHashMap<String, LanHistoryEntry>(primary.size + secondary.size)
        for (entry in primary) {
            merged[entry.id()] = entry
        }
        for (entry in secondary) {
            val id = entry.id()
            val prev = merged[id]
            if (prev == null || LanHistoryEntry.compare(entry, prev) > 0) {
                merged[id] = entry
            }
        }
        return ArrayList(merged.values)
    }

    private fun syncTargetInternal(
        store: LocalStore,
        journal: LanSyncJournal.Store,
        client: RemoteClient,
        target: Target,
        selfNodeId: String,
        token: String,
        expectedGroupHash: String,
        now: Long,
        holder: ObservedHolder,
        skipNodeIds: Set<String>
    ): SyncOutcome? {
        checkNotCanceled()
        if (target.baseUrl.isBlank()) throw Failure(CODE_NO_REACHABLE_TARGET)
        if (target.nodeId.isNotEmpty() && target.nodeId == selfNodeId) throw Failure(CODE_SELF_TARGET)

        // 1. Preflight /info validation.
        val info = callRemote { client.info(target.baseUrl, token) }
        if (info.protocol != LanSyncProtocol.PROTOCOL) throw Failure(CODE_PROTOCOL_MISMATCH)
        if (info.nodeId == selfNodeId) throw Failure(CODE_SELF_TARGET)
        if (!info.authRequired || !LanSyncProtocol.tokenMatches(expectedGroupHash, info.groupHash)) {
            throw Failure(CODE_AUTH_MISMATCH)
        }
        if (info.nodeId in skipNodeIds) return null

        // 2. Consume pre-observed snapshot or take a fresh local observation.
        val observed = holder.takeOrObserve { observeLocalAndPersist(store, journal, selfNodeId, now) }
        val state = observed.state
        val before = observed.before

        // 3. Cursor lookup and epoch / sequence reset check.
        val targetNodeId = info.nodeId
        val persistedCursor = state.peers[targetNodeId]
        var cursor = persistedCursor ?: LanSyncJournal.PeerCursor("", 0L, 0L)
        if (info.epoch != cursor.epoch || cursor.lastPulledSeq > info.latestSeq) {
            cursor = LanSyncJournal.PeerCursor(info.epoch, 0L, 0L)
        } else if (cursor.lastPushedLocalSeq > state.latestSeq) {
            cursor = cursor.copy(lastPushedLocalSeq = 0L)
        }

        // 4. Paginated Pull (skipped completely when cursor.lastPulledSeq == info.latestSeq).
        val pulledEntries = ArrayList<LanHistoryEntry>()
        if (cursor.lastPulledSeq < info.latestSeq) {
            var since = cursor.lastPulledSeq
            var epochRetries = 0
            var pagesFetched = 0
            while (true) {
                checkNotCanceled()
                if (++pagesFetched > MAX_PULL_PAGES) {
                    throw Failure(CODE_PROTOCOL_MISMATCH, "PULL_PAGE_LIMIT_EXCEEDED")
                }
                val page = callRemote { client.pull(target.baseUrl, since, PULL_LIMIT, token) }
                if (page.nodeId.isNotEmpty() && page.nodeId != targetNodeId) {
                    throw Failure(CODE_PROTOCOL_MISMATCH, "NODE_ID_MISMATCH")
                }
                if (page.nextSeq > page.latestSeq) {
                    throw Failure(CODE_PROTOCOL_MISMATCH, "INVALID_NEXT_SEQ")
                }
                if (page.epoch != cursor.epoch) {
                    if (++epochRetries > MAX_EPOCH_RETRIES) {
                        throw Failure(CODE_PROTOCOL_MISMATCH, "REMOTE_EPOCH_CHANGED")
                    }
                    pulledEntries.clear()
                    cursor = LanSyncJournal.PeerCursor(page.epoch, 0L, 0L)
                    since = 0L
                    if (page.latestSeq == 0L) break
                    continue
                }
                if (page.nextSeq < since) {
                    if (++epochRetries > MAX_EPOCH_RETRIES) {
                        throw Failure(CODE_PROTOCOL_MISMATCH, "REMOTE_SEQ_REGRESSED")
                    }
                    pulledEntries.clear()
                    cursor = LanSyncJournal.PeerCursor(page.epoch, 0L, 0L)
                    since = 0L
                    if (page.latestSeq == 0L) break
                    continue
                }
                if (page.hasMore && (page.nextSeq <= since || page.changes.isEmpty())) {
                    throw Failure(CODE_PROTOCOL_MISMATCH, "NON_ADVANCING_CURSOR")
                }
                val knownIds = state.changes.keys + before.entries.keys
                for (change in page.changes) {
                    pulledEntries.add(canonicalizeEntry(change.entry, knownIds))
                }
                if (pulledEntries.size > LanSyncProtocol.MAX_RECORDS * 2) {
                    throw Failure(CODE_PROTOCOL_MISMATCH, "PULL_RECORD_LIMIT_EXCEEDED")
                }
                since = page.nextSeq
                if (!page.hasMore) {
                    cursor = cursor.copy(lastPulledSeq = since)
                    break
                }
            }
        }

        val pulledBestById = HashMap<String, LanHistoryEntry>(pulledEntries.size)
        for (item in pulledEntries) {
            val id = item.id()
            val prev = pulledBestById[id]
            if (prev == null || LanHistoryEntry.compare(item, prev) > 0) {
                pulledBestById[id] = item
            }
        }

        // 5. Apply winning remote entries and any previously unapplied journal entries to LocalStore.
        var updated = 0
        var deleted = 0
        var skipped = 0
        var conflictSkipped = 0
        val winners = runLocalStore {
            state.applyRemoteWinning(pulledEntries, targetNodeId, now)
        }
        val pendingLocal = runLocalStore {
            state.pendingLocalApply(before)
        }
        val toApply = mergeEntriesById(winners, pendingLocal)
        if (toApply.isNotEmpty()) {
            checkNotCanceled()
            val applied = runLocalStore {
                store.apply(toApply, before)
            }
            updated = applied.updated
            deleted = applied.deleted
            skipped = applied.skipped
            conflictSkipped = applied.conflictSkipped.size
            runLocalStore {
                state.acknowledge(applied.after.entries, applied.settled)
            }
        }

        // 6. Compute pending pushes, filtering entries already confirmed equal/newer on remote this round.
        val pendingAll = state.pendingPushFor(targetNodeId, cursor)
        val toPush = ArrayList<LanSyncJournal.StoredChange>(pendingAll.size)
        for (stored in pendingAll) {
            val remoteEntry = pulledBestById[stored.entry.id()]
            if (remoteEntry != null && LanHistoryEntry.compare(stored.entry, remoteEntry) <= 0) {
                continue
            }
            toPush.add(stored)
        }

        if (toPush.isEmpty() && cursor.lastPushedLocalSeq < state.latestSeq) {
            cursor = cursor.copy(lastPushedLocalSeq = state.latestSeq)
        }

        if (winners.isNotEmpty() || toApply.isNotEmpty() || cursor != persistedCursor) {
            state.peers[targetNodeId] = cursor
            runLocalStore { journal.write(state) }
        }

        // 7. Batched Push respecting both <= 200 entries and <= MAX_POST_BYTES (1 MiB).
        var pushed = 0
        if (toPush.isNotEmpty()) {
            val batches = chunkPushBatches(selfNodeId, toPush)
            val startedFromZero = cursor.lastPushedLocalSeq == 0L
            val lastSameOriginBatchIndex = if (startedFromZero) {
                batches.indexOfLast { batch -> batch.any { it.originNodeId == targetNodeId } }
            } else {
                -1
            }
            for (batchIndex in batches.indices) {
                val batch = batches[batchIndex]
                val request = LanSyncProtocol.PushRequest(
                    protocol = LanSyncProtocol.PROTOCOL,
                    fromNodeId = selfNodeId,
                    entries = batch.map { it.entry }
                )
                val response = callRemote { client.push(target.baseUrl, request, token) }
                if (response.nodeId != targetNodeId) {
                    throw Failure(CODE_PROTOCOL_MISMATCH, "NODE_ID_MISMATCH")
                }
                if (response.accepted > batch.size ||
                    response.accepted.toLong() + response.ignored.toLong() > batch.size.toLong()
                ) {
                    throw Failure(CODE_PROTOCOL_MISMATCH, "INVALID_PUSH_RESPONSE")
                }
                pushed += response.accepted

                if (response.epoch != cursor.epoch) {
                    cursor = LanSyncJournal.PeerCursor(response.epoch, 0L, 0L)
                    state.peers[targetNodeId] = cursor
                    runLocalStore { journal.write(state) }
                    break
                }

                val batchLastSeq = batch.last().seq
                val nextPushedSeq = when {
                    startedFromZero && batchIndex < lastSameOriginBatchIndex -> 0L
                    batchIndex == batches.lastIndex -> maxOf(batchLastSeq, state.latestSeq)
                    else -> batchLastSeq
                }
                val expectedLatestSeq = cursor.lastPulledSeq + response.accepted.toLong()
                val nextPulledSeq = if (response.latestSeq == expectedLatestSeq) {
                    response.latestSeq
                } else {
                    cursor.lastPulledSeq
                }
                cursor = LanSyncJournal.PeerCursor(cursor.epoch, nextPulledSeq, nextPushedSeq)
                state.peers[targetNodeId] = cursor
                runLocalStore { journal.write(state) }
            }
        }

        return SyncOutcome(
            mode = resolveMode(info.role, target.role),
            targetNodeId = targetNodeId,
            targetName = info.name,
            updated = updated,
            deleted = deleted,
            skipped = skipped,
            pushed = pushed,
            conflictSkipped = conflictSkipped
        )
    }

    private fun observeLocalAndPersist(
        store: LocalStore,
        journal: LanSyncJournal.Store,
        selfNodeId: String,
        now: Long
    ): ObservedContext = runLocalStore {
        val action: () -> ObservedContext = {
            val state = journal.read()
            val before = store.snapshot()
            val prevObserved = HashMap(state.observed)
            val mutated = state.observeLocal(before.entries, selfNodeId, now, before.activeScopes)
            if (mutated > 0 || state.observed != prevObserved) {
                journal.write(state)
            }
            ObservedContext(state, before)
        }
        if (journal is LanSyncJournal.TransactionalStore) journal.runAtomic(action) else action()
    }

    private fun chunkPushBatches(
        selfNodeId: String,
        pending: List<LanSyncJournal.StoredChange>
    ): List<List<LanSyncJournal.StoredChange>> {
        val baseBytes = LanSyncProtocol.PushRequest(
            protocol = LanSyncProtocol.PROTOCOL,
            fromNodeId = selfNodeId,
            entries = emptyList()
        ).encode().toByteArray(Charsets.UTF_8).size

        val batches = ArrayList<List<LanSyncJournal.StoredChange>>()
        var current = ArrayList<LanSyncJournal.StoredChange>()
        var currentBytes = baseBytes

        for (change in pending) {
            val entryBytes = change.entry.toJson().toString().toByteArray(Charsets.UTF_8).size
            if (baseBytes + entryBytes > LanSyncProtocol.MAX_POST_BYTES) {
                throw Failure(CODE_LOCAL_STORE_ERROR, "PUSH_ENTRY_TOO_LARGE")
            }
            val addedBytes = entryBytes + if (current.isEmpty()) 0 else 1
            if (current.isNotEmpty() &&
                (current.size >= PUSH_BATCH_LIMIT || currentBytes + addedBytes > LanSyncProtocol.MAX_POST_BYTES)
            ) {
                batches.add(current)
                current = ArrayList()
                currentBytes = baseBytes
            }
            current.add(change)
            currentBytes += entryBytes + if (current.size == 1) 0 else 1
        }
        if (current.isNotEmpty()) {
            batches.add(current)
        }
        return batches
    }

    private fun resolveMode(infoRole: String, targetRole: String): Mode = when {
        infoRole.equals(ROLE_RELAY, ignoreCase = true) -> Mode.RELAY
        infoRole.equals(ROLE_PEER, ignoreCase = true) -> Mode.P2P
        targetRole.equals(ROLE_RELAY, ignoreCase = true) -> Mode.RELAY
        else -> Mode.P2P
    }

    private fun isFatalRelayFailure(code: String): Boolean =
        code == CODE_AUTH_MISMATCH ||
            code == CODE_UNAUTHORIZED ||
            code == CODE_RATE_LIMITED ||
            code == CODE_SYNC_CANCELED ||
            code == CODE_TOKEN_REQUIRED ||
            code == CODE_LOCAL_STORE_ERROR

    private fun isFatalPeerFailure(code: String): Boolean =
        code == CODE_SYNC_CANCELED ||
            code == CODE_TOKEN_REQUIRED ||
            code == CODE_LOCAL_STORE_ERROR

    private fun cleanUrls(urls: List<String>): List<String> {
        val unique = LinkedHashSet<String>(urls.size)
        for (raw in urls) {
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty()) unique.add(trimmed)
        }
        return ArrayList(unique)
    }

    private fun checkNotCanceled() {
        if (Thread.currentThread().isInterrupted) {
            throw Failure(CODE_SYNC_CANCELED)
        }
    }

    private inline fun <T> callRemote(block: () -> T): T {
        checkNotCanceled()
        return try {
            block()
        } catch (e: Failure) {
            if (e.code == CODE_SYNC_CANCELED) throw e
            checkNotCanceled()
            throw e
        } catch (e: IOException) {
            checkNotCanceled()
            throw e
        }
    }

    private inline fun <T> runLocalStore(block: () -> T): T {
        return try {
            block()
        } catch (e: Failure) {
            throw e
        } catch (e: Exception) {
            throw Failure(CODE_LOCAL_STORE_ERROR, e.message ?: CODE_LOCAL_STORE_ERROR, e)
        }
    }
}
