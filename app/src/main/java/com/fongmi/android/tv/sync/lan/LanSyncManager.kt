package com.fongmi.android.tv.sync.lan

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import com.fongmi.android.tv.App
import com.fongmi.android.tv.Product
import com.fongmi.android.tv.db.AppDatabase
import com.fongmi.android.tv.event.RefreshEvent
import com.fongmi.android.tv.server.Server
import com.fongmi.android.tv.server.process.LanSyncProcess
import com.fongmi.android.tv.utils.Util
import com.github.catvod.Proxy
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-JVM scheduling policy for automatic LAN history sync debounce, throttling,
 * relay unreachable cooldown, and exponential failure backoff.
 */
class LanSyncSchedulePolicy {
    private var lastPlaybackTickMs: Long = Long.MIN_VALUE
    private var lastForegroundTriggerMs: Long = Long.MIN_VALUE
    private var relayCooldownUntilMs: Long = 0L
    private var consecutiveFailures: Int = 0
    private var backoffUntilMs: Long = 0L

    fun exitDebounceMs(): Long = EXIT_DEBOUNCE_MS

    fun saveDebounceMs(): Long = SAVE_DEBOUNCE_MS

    fun deleteDebounceMs(): Long = DELETE_DEBOUNCE_MS

    @Synchronized
    fun playbackTickDelayMs(nowMs: Long): Long? {
        if (lastPlaybackTickMs != Long.MIN_VALUE &&
            nowMs >= lastPlaybackTickMs &&
            nowMs - lastPlaybackTickMs < PLAYBACK_THROTTLE_MS
        ) {
            return null
        }
        return 0L
    }

    @Synchronized
    fun markPlaybackTickScheduled(nowMs: Long) {
        lastPlaybackTickMs = nowMs
    }

    @Synchronized
    fun canTriggerForeground(nowMs: Long): Boolean {
        if (lastForegroundTriggerMs == Long.MIN_VALUE) return true
        if (nowMs < lastForegroundTriggerMs) return true
        return nowMs - lastForegroundTriggerMs >= FOREGROUND_THROTTLE_MS
    }

    @Synchronized
    fun markForegroundTriggered(nowMs: Long) {
        lastForegroundTriggerMs = nowMs
    }

    @Synchronized
    fun canAutoSync(nowMs: Long): Boolean = backoffUntilMs == 0L || nowMs >= backoffUntilMs

    @Synchronized
    fun recordFailure(nowMs: Long): Long {
        val index = consecutiveFailures.coerceAtMost(BACKOFF_STEPS_MS.lastIndex)
        val delay = BACKOFF_STEPS_MS[index]
        consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(BACKOFF_STEPS_MS.size)
        backoffUntilMs = nowMs + delay
        return delay
    }

    @Synchronized
    fun recordSuccess() {
        resetBackoff()
    }

    @Synchronized
    fun resetBackoff() {
        consecutiveFailures = 0
        backoffUntilMs = 0L
    }

    @Synchronized
    fun markRelayUnreachable(nowMs: Long) {
        relayCooldownUntilMs = nowMs + RELAY_COOLDOWN_MS
    }

    @Synchronized
    fun clearRelayCooldown() {
        relayCooldownUntilMs = 0L
    }

    @Synchronized
    fun isRelayInCooldown(nowMs: Long): Boolean =
        relayCooldownUntilMs > 0L && nowMs < relayCooldownUntilMs

    @Synchronized
    fun resetAll() {
        lastPlaybackTickMs = Long.MIN_VALUE
        lastForegroundTriggerMs = Long.MIN_VALUE
        relayCooldownUntilMs = 0L
        consecutiveFailures = 0
        backoffUntilMs = 0L
    }

    companion object {
        const val EXIT_DEBOUNCE_MS = 1500L
        const val SAVE_DEBOUNCE_MS = 2000L
        const val DELETE_DEBOUNCE_MS = 1500L
        const val PLAYBACK_THROTTLE_MS = 60_000L
        const val FOREGROUND_THROTTLE_MS = 5_000L
        const val RELAY_COOLDOWN_MS = 30_000L

        private val BACKOFF_STEPS_MS = longArrayOf(
            15_000L,
            30_000L,
            60_000L,
            120_000L,
            300_000L
        )
    }
}

/**
 * Nonblocking singleton coordinator for automatic and manual LAN incremental history sync,
 * foreground UDP discovery responder lifecycle, and embedded NanoHTTPD P2P endpoints.
 *
 * Concurrency model:
 * - Outbound sync runs sequentially on a single-threaded daemon executor (`LanSync-worker`),
 *   coalescing busy automatic triggers via [pendingAutoSync].
 * - [journalLock] protects ONLY local journal reads/writes and local Room snapshots/applies,
 *   never network I/O, preventing A<->B simultaneous P2P deadlocks.
 * - Inbound `LanSyncProcess.Handler` calls run immediately under [journalLock], and outbound
 *   journal writes perform a three-way merge with disk state whenever an inbound write landed
 *   mid-flight so neither inbound records nor outbound peer cursors are lost.
 */
class LanSyncManager internal constructor(
    private val optionsProvider: () -> LanSyncSettings.Options,
    private val nodeIdProvider: () -> String,
    private val cachedRelayProvider: () -> String,
    private val updateCachedRelay: (String) -> Unit,
    private val recordSuccess: (LanSyncCoordinator.SyncOutcome, Long) -> Unit,
    private val recordError: (String, Long) -> Unit,
    private val localStoreProvider: (() -> Boolean) -> LanSyncCoordinator.LocalStore,
    private val journalStoreProvider: () -> LanSyncJournal.Store,
    private val clientFactory: (Long, Long) -> LanSyncCoordinator.RemoteClient,
    private val scanner: (String, String, Long) -> List<LanSyncDiscovery.DiscoveredNode>,
    private val responderFactory: (Int, () -> LanSyncProtocol.DiscoveryPacket?) -> ResponderHandle,
    private val isLanConnected: () -> Boolean,
    private val isServerRunning: () -> Boolean,
    private val serverPort: () -> Int,
    private val deviceTypeProvider: () -> Int,
    private val deviceNameProvider: () -> String,
    private val onHistoryRefreshed: () -> Unit,
    private val clock: () -> Long,
    private val postMain: (Runnable) -> Unit,
    private val runResponderTask: (Runnable) -> Unit,
    private val policy: LanSyncSchedulePolicy
) {

    data class SyncResult(
        val success: Boolean,
        val mode: LanSyncCoordinator.Mode?,
        val targetName: String,
        val updated: Int,
        val deleted: Int,
        val skipped: Int,
        val pushed: Int,
        val errorCode: String
    )

    internal interface ResponderHandle {
        fun isRunning(): Boolean
        fun start(): Boolean
        fun stop()
    }

    private val running = AtomicBoolean(false)
    private val pendingAutoSync = AtomicBoolean(false)
    private val cancelGeneration = AtomicLong(0L)

    private val runLock = Any()
    private val scheduleLock = Any()
    private val responderLock = Any()
    private val discoveryLock = Any()
    private val journalLock = Any()

    @Volatile
    private var appForeground: Boolean = false

    @Volatile
    private var activeTransport: LanSyncTransport? = null

    private var activeFuture: Future<*>? = null
    private var scheduledAutoTask: ScheduledFuture<*>? = null
    private var responder: ResponderHandle? = null

    private val discoveredCache = LinkedHashMap<String, LanSyncDiscovery.DiscoveredNode>()
    private var lastScanAtMs: Long = Long.MIN_VALUE

    // Protected by journalLock.
    private var journalVersion: Long = 0L
    private var activeSession: MergingJournalStore? = null

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "LanSync-worker").apply { isDaemon = true }
    }

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "LanSync-scheduler").apply { isDaemon = true }
    }

    private val scanExecutor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "LanSync-scan").apply { isDaemon = true }
    }

    private val serverHandler: LanSyncProcess.Handler = object : LanSyncProcess.Handler {
        override fun isEnabled(): Boolean = safeOptions().isValid()

        override fun verifyToken(candidate: String?): Boolean {
            val options = safeOptions()
            if (!options.isValid()) return false
            return LanSyncProtocol.tokenMatches(options.token, candidate)
        }

        override fun info(): LanSyncProtocol.NodeInfo {
            val options = safeOptions()
            if (!options.isValid()) throw IllegalStateException("DISABLED")
            val selfNodeId = safeNodeId()
            if (selfNodeId.isEmpty()) throw IllegalStateException("DISABLED")
            val state = synchronized(journalLock) {
                if (!safeOptions().isValid()) throw IllegalStateException("DISABLED")
                observeLocalIntoJournalLocked(selfNodeId, clock())
            }
            return LanSyncProtocol.NodeInfo(
                protocol = LanSyncProtocol.PROTOCOL,
                nodeId = selfNodeId,
                role = LanSyncCoordinator.ROLE_PEER,
                name = sanitizedDeviceName(),
                deviceType = resolveDeviceType(),
                epoch = state.epoch,
                latestSeq = state.latestSeq,
                authRequired = true,
                groupHash = options.groupHash()
            )
        }

        override fun changesSince(since: Long, limit: Int): LanSyncProtocol.ChangesPage {
            val options = safeOptions()
            if (!options.isValid()) throw IllegalStateException("DISABLED")
            val selfNodeId = safeNodeId()
            if (selfNodeId.isEmpty()) throw IllegalStateException("DISABLED")
            return synchronized(journalLock) {
                if (!safeOptions().isValid()) throw IllegalStateException("DISABLED")
                val state = observeLocalIntoJournalLocked(selfNodeId, clock())
                state.changesSince(since, limit, selfNodeId)
            }
        }

        override fun receivePush(request: LanSyncProtocol.PushRequest): LanSyncProtocol.PushResponse {
            val options = safeOptions()
            if (!options.isValid()) throw IllegalStateException("DISABLED")
            val selfNodeId = safeNodeId()
            if (selfNodeId.isEmpty()) throw IllegalStateException("DISABLED")
            val now = clock()
            var shouldRefreshHistory = false

            val response = synchronized(journalLock) {
                if (!safeOptions().isValid()) throw IllegalStateException("DISABLED")
                val backingJournal = journalStoreProvider()
                val state = backingJournal.read()
                val prevLatestSeq = state.latestSeq
                val prevObservedSize = state.observed.size
                val store = localStoreProvider { safeOptions().isValid() }
                val before = store.snapshot()
                // Observe unobserved local Room edits first so stale remote pushes cannot clobber them.
                val localMutated = state.observeLocal(before.entries, selfNodeId, now)
                val winners = state.applyRemoteWinning(request.entries, request.fromNodeId, now)
                if (winners.isNotEmpty()) {
                    val applied = store.apply(winners, before)
                    state.acknowledge(applied.after.entries, applied.settled)
                    shouldRefreshHistory = applied.updated + applied.deleted > 0
                }
                if (localMutated > 0 || state.observed.size != prevObservedSize || winners.isNotEmpty()) {
                    backingJournal.write(state)
                    val firstNewSeq = if (state.latestSeq > prevLatestSeq) prevLatestSeq + 1L else null
                    recordExternalJournalMutationLocked(firstNewSeq)
                }
                val accepted = winners.size
                val ignored = (request.entries.size - accepted).coerceAtLeast(0)
                LanSyncProtocol.PushResponse(
                    protocol = LanSyncProtocol.PROTOCOL,
                    nodeId = selfNodeId,
                    epoch = state.epoch,
                    accepted = accepted,
                    ignored = ignored,
                    latestSeq = state.latestSeq
                )
            }

            if (shouldRefreshHistory) {
                postMain(Runnable { onHistoryRefreshed() })
            }
            // Never schedule an echo push back on inbound P2P receive.
            return response
        }
    }

    fun asServerHandler(): LanSyncProcess.Handler = serverHandler

    fun isRunning(): Boolean = running.get()

    fun cancel() {
        cancelGeneration.incrementAndGet()
        pendingAutoSync.set(false)
        cancelScheduledAutoSync()
        activeTransport?.cancel()
        synchronized(runLock) {
            activeFuture?.cancel(true)
        }
    }

    fun onAppForeground() {
        appForeground = true
        policy.resetBackoff()
        policy.clearRelayCooldown()
        updateResponderAsync()
        if (!safeOptions().isValid()) return
        val now = clock()
        if (policy.canTriggerForeground(now)) {
            policy.markForegroundTriggered(now)
            scheduleAutoSync(0L)
        }
    }

    fun onAppBackground() {
        appForeground = false
        updateResponderAsync()
        if (!safeOptions().isValid()) {
            cancelScheduledAutoSync()
            return
        }
        // Flush one final push immediately (canceling any pending debounce timer).
        scheduleAutoSync(0L)
    }

    fun onVodConfigLoaded() {
        if (!safeOptions().isValid()) return
        scheduleAutoSync(0L)
    }

    fun onHistoryScreenResumed() {
        if (!safeOptions().isValid()) return
        val now = clock()
        if (policy.canTriggerForeground(now)) {
            policy.markForegroundTriggered(now)
            scheduleAutoSync(0L)
        }
    }

    fun onPlaybackSaved(exit: Boolean) {
        if (!safeOptions().isValid()) return
        val delay = if (exit) policy.exitDebounceMs() else policy.saveDebounceMs()
        scheduleAutoSync(delay)
    }

    fun onPlaybackProgressTick() {
        if (!safeOptions().isValid()) return
        val now = clock()
        val delay = policy.playbackTickDelayMs(now) ?: return
        policy.markPlaybackTickScheduled(now)
        scheduleAutoSync(delay)
    }

    fun onHistoryDeleted() {
        if (!safeOptions().isValid()) return
        scheduleAutoSync(policy.deleteDebounceMs())
    }

    fun onSettingsChanged() {
        cancel()
        policy.resetAll()
        synchronized(discoveryLock) {
            discoveredCache.clear()
            lastScanAtMs = Long.MIN_VALUE
        }
        updateResponderAsync()
    }

    fun syncNow(callback: (SyncResult) -> Unit) {
        policy.resetBackoff()
        policy.clearRelayCooldown()
        cancelScheduledAutoSync()
        val options = safeOptions()
        if (!options.enabled) {
            deliver(callback, errorResult(LanSyncCoordinator.CODE_SYNC_NOT_ENABLED))
            return
        }
        if (options.token.isBlank()) {
            deliver(callback, errorResult(LanSyncCoordinator.CODE_TOKEN_REQUIRED))
            return
        }
        if (!options.isValid()) {
            deliver(callback, errorResult(CODE_INVALID_RELAY_URL))
            return
        }
        val generation = cancelGeneration.get()
        if (!running.compareAndSet(false, true)) {
            deliver(callback, errorResult(CODE_SYNC_BUSY))
            return
        }
        submitSync(manual = true, generation = generation, callback = callback)
    }

    fun scanLan(callback: (List<LanSyncDiscovery.DiscoveredNode>) -> Unit) {
        scanExecutor.execute {
            val nodes = try {
                val selfNodeId = safeNodeId()
                if (selfNodeId.isEmpty()) {
                    emptyList()
                } else {
                    val groupHash = safeOptions().groupHash()
                    val found = scanner(selfNodeId, groupHash, LanSyncDiscovery.DEFAULT_SCAN_TIMEOUT_MS)
                    recordDiscoveredNodes(found, selfNodeId, clock())
                    found
                }
            } catch (_: RuntimeException) {
                emptyList()
            }
            postMain(Runnable { callback(nodes) })
        }
    }

    private fun scheduleAutoSync(delayMs: Long) {
        synchronized(scheduleLock) {
            scheduledAutoTask?.cancel(false)
            scheduledAutoTask = null
            if (delayMs <= 0L) {
                dispatchAutoSync()
            } else {
                scheduledAutoTask = scheduler.schedule(
                    {
                        synchronized(scheduleLock) {
                            scheduledAutoTask = null
                        }
                        dispatchAutoSync()
                    },
                    delayMs,
                    TimeUnit.MILLISECONDS
                )
            }
        }
    }

    private fun cancelScheduledAutoSync() {
        synchronized(scheduleLock) {
            scheduledAutoTask?.cancel(false)
            scheduledAutoTask = null
        }
    }

    private fun dispatchAutoSync() {
        if (!safeOptions().isValid()) return
        val now = clock()
        if (!policy.canAutoSync(now)) return
        if (!isLanConnected()) return
        val generation = cancelGeneration.get()
        if (!running.compareAndSet(false, true)) {
            pendingAutoSync.set(true)
            return
        }
        submitSync(manual = false, generation = generation, callback = null)
    }

    private fun submitSync(
        manual: Boolean,
        generation: Long,
        callback: ((SyncResult) -> Unit)?
    ) {
        synchronized(runLock) {
            val future = worker.submit {
                runSyncTask(manual, generation, callback)
            }
            activeFuture = future
            if (generation != cancelGeneration.get()) {
                future.cancel(true)
            }
        }
    }

    private fun runSyncTask(
        manual: Boolean,
        generation: Long,
        callback: ((SyncResult) -> Unit)?
    ) {
        var result: SyncResult? = null
        var notifyHistory = false
        try {
            // Clear any leftover interrupt state from a previous canceled run before checking generation.
            Thread.interrupted()
            checkNotCanceled(generation)
            val outcome = executeSync(manual, generation)
            if (outcome != null) {
                val finishedAt = clock()
                recordSuccess(outcome, finishedAt)
                policy.recordSuccess()
                notifyHistory = outcome.updated + outcome.deleted > 0
                result = SyncResult(
                    success = true,
                    mode = outcome.mode,
                    targetName = outcome.targetName,
                    updated = outcome.updated,
                    deleted = outcome.deleted,
                    skipped = outcome.skipped,
                    pushed = outcome.pushed,
                    errorCode = ""
                )
            }
        } catch (failure: LanSyncCoordinator.Failure) {
            if (failure.code == LanSyncCoordinator.CODE_SYNC_CANCELED) {
                result = errorResult(LanSyncCoordinator.CODE_SYNC_CANCELED)
            } else {
                val finishedAt = clock()
                if (failure.code != LanSyncCoordinator.CODE_SYNC_NOT_ENABLED &&
                    failure.code != LanSyncCoordinator.CODE_TOKEN_REQUIRED
                ) {
                    recordError(failure.code, finishedAt)
                    if (!manual) policy.recordFailure(finishedAt)
                }
                result = errorResult(failure.code)
            }
        } catch (_: IOException) {
            if (generation != cancelGeneration.get() || Thread.currentThread().isInterrupted) {
                result = errorResult(LanSyncCoordinator.CODE_SYNC_CANCELED)
            } else {
                val finishedAt = clock()
                recordError(CODE_NETWORK_ERROR, finishedAt)
                if (!manual) policy.recordFailure(finishedAt)
                result = errorResult(CODE_NETWORK_ERROR)
            }
        } catch (_: RuntimeException) {
            val finishedAt = clock()
            recordError(LanSyncCoordinator.CODE_LOCAL_STORE_ERROR, finishedAt)
            if (!manual) policy.recordFailure(finishedAt)
            result = errorResult(LanSyncCoordinator.CODE_LOCAL_STORE_ERROR)
        } finally {
            activeTransport = null
            synchronized(runLock) {
                activeFuture = null
            }
            synchronized(journalLock) {
                activeSession = null
            }
            Thread.interrupted()
            running.set(false)
        }

        if (notifyHistory) {
            postMain(Runnable { onHistoryRefreshed() })
        }
        if (callback != null && result != null) {
            deliver(callback, result)
        }
        if (pendingAutoSync.compareAndSet(true, false) && generation == cancelGeneration.get()) {
            dispatchAutoSync()
        }
    }

    @Throws(IOException::class)
    private fun executeSync(manual: Boolean, generation: Long): LanSyncCoordinator.SyncOutcome? {
        val options = safeOptions()
        if (!options.enabled) {
            if (manual) throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_SYNC_NOT_ENABLED)
            return null
        }
        if (options.token.isBlank()) {
            if (manual) throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_TOKEN_REQUIRED)
            return null
        }
        if (!options.isValid()) {
            if (manual) throw LanSyncCoordinator.Failure(CODE_INVALID_RELAY_URL)
            return null
        }
        if (!manual && !isLanConnected()) {
            return null
        }
        val selfNodeId = safeNodeId()
        if (selfNodeId.isEmpty()) {
            throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_LOCAL_STORE_ERROR)
        }

        val allowed: () -> Boolean = {
            generation == cancelGeneration.get() && !Thread.currentThread().isInterrupted
        }
        val lockedStore = LockedLocalStore(localStoreProvider(allowed))
        val backingJournal = journalStoreProvider()
        val mergingJournal = MergingJournalStore(backingJournal, selfNodeId)
        synchronized(journalLock) {
            activeSession = mergingJournal
        }

        val expectedGroupHash = options.groupHash()
        val configuredRelay = options.relayUrl.trim()
        val cachedRelay = safeCachedRelay().trim()
        val startNow = clock()
        var scannedThisPass = false

        fun scanAndUpdateCache() {
            checkNotCanceled(generation)
            val found = scanner(selfNodeId, expectedGroupHash, AUTO_SCAN_TIMEOUT_MS)
            scannedThisPass = true
            recordDiscoveredNodes(found, selfNodeId, clock())
        }

        // Phase 1: Relay attempt (bypassed during automatic cooldown window so P2P fallback is immediate).
        val shouldTryRelay = manual || !policy.isRelayInCooldown(startNow)
        if (shouldTryRelay) {
            if (configuredRelay.isEmpty() &&
                cachedRelay.isEmpty() &&
                cachedMatchingRelays(expectedGroupHash, selfNodeId, startNow).isEmpty() &&
                !isDiscoveryCacheFresh(startNow)
            ) {
                scanAndUpdateCache()
            }

            val triedRelayUrls = LinkedHashSet<String>()
            var relayAttempted = false
            var relayUnreachable = false

            fun tryRelays(candidates: List<String>): Pair<LanSyncCoordinator.SyncOutcome, String>? {
                for (url in candidates) {
                    if (url.isBlank() || !triedRelayUrls.add(url)) continue
                    checkNotCanceled(generation)
                    relayAttempted = true
                    val transport = createTransport(
                        LanSyncTransport.DEFAULT_CONNECT_TIMEOUT_MS,
                        LanSyncTransport.DEFAULT_READ_TIMEOUT_MS,
                        generation
                    )
                    try {
                        val outcome = LanSyncCoordinator.syncTarget(
                            store = lockedStore,
                            journal = mergingJournal,
                            client = transport,
                            target = LanSyncCoordinator.Target(url, LanSyncCoordinator.ROLE_RELAY),
                            selfNodeId = selfNodeId,
                            token = options.token,
                            now = clock()
                        )
                        return outcome to url
                    } catch (e: LanSyncCoordinator.Failure) {
                        if (isFatalRelayFailure(e.code)) throw e
                        checkNotCanceled(generation)
                        relayUnreachable = true
                    } catch (_: IOException) {
                        checkNotCanceled(generation)
                        relayUnreachable = true
                    }
                }
                return null
            }

            val initialRelays = collectRelayCandidates(
                configuredRelay = configuredRelay,
                cachedRelay = cachedRelay,
                expectedGroupHash = expectedGroupHash,
                selfNodeId = selfNodeId,
                nowMs = clock()
            )
            var relayHit = tryRelays(initialRelays)

            // If configured/cached relay was unreachable (e.g. DHCP IP change), do one scan for a fresh relay.
            if (relayHit == null && relayUnreachable && !scannedThisPass) {
                scanAndUpdateCache()
                val discoveredRelays = cachedMatchingRelays(expectedGroupHash, selfNodeId, clock())
                relayHit = tryRelays(discoveredRelays)
            }

            if (relayHit != null) {
                val (outcome, winningUrl) = relayHit
                if (outcome.mode == LanSyncCoordinator.Mode.RELAY) {
                    policy.clearRelayCooldown()
                    if ((configuredRelay.isEmpty() || winningUrl != configuredRelay) && winningUrl != cachedRelay) {
                        safeUpdateCachedRelay(winningUrl)
                    }
                }
                return outcome
            }

            if (relayAttempted && relayUnreachable) {
                policy.markRelayUnreachable(clock())
            }
        }

        // Phase 2: P2P fallback when enabled.
        if (!options.allowP2pFallback) {
            observeLocalOnce(lockedStore, mergingJournal, selfNodeId, clock())
            throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_NO_REACHABLE_TARGET)
        }

        var peerUrls = cachedMatchingPeers(expectedGroupHash, selfNodeId, clock())
        if (peerUrls.isEmpty() && !scannedThisPass) {
            scanAndUpdateCache()
            peerUrls = cachedMatchingPeers(expectedGroupHash, selfNodeId, clock())
        }
        if (peerUrls.isEmpty()) {
            observeLocalOnce(lockedStore, mergingJournal, selfNodeId, clock())
            throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_NO_REACHABLE_TARGET)
        }

        checkNotCanceled(generation)
        val peerTransport = createTransport(
            P2P_CONNECT_TIMEOUT_MS,
            LanSyncTransport.DEFAULT_READ_TIMEOUT_MS,
            generation
        )
        return LanSyncCoordinator.syncHybrid(
            store = lockedStore,
            journal = mergingJournal,
            client = peerTransport,
            relayUrls = emptyList(),
            peerUrls = peerUrls,
            allowP2pFallback = true,
            selfNodeId = selfNodeId,
            token = options.token,
            now = clock()
        )
    }

    private fun observeLocalOnce(
        store: LanSyncCoordinator.LocalStore,
        journal: LanSyncJournal.Store,
        selfNodeId: String,
        now: Long
    ) {
        try {
            val state = journal.read()
            val before = store.snapshot()
            val prevObservedSize = state.observed.size
            val mutated = state.observeLocal(before.entries, selfNodeId, now)
            if (mutated > 0 || state.observed.size != prevObservedSize) {
                journal.write(state)
            }
        } catch (e: LanSyncCoordinator.Failure) {
            throw e
        } catch (e: Exception) {
            throw LanSyncCoordinator.Failure(
                LanSyncCoordinator.CODE_LOCAL_STORE_ERROR,
                e.message ?: LanSyncCoordinator.CODE_LOCAL_STORE_ERROR,
                e
            )
        }
    }

    private fun createTransport(
        connectTimeoutMs: Long,
        readTimeoutMs: Long,
        generation: Long
    ): LanSyncCoordinator.RemoteClient {
        val client = clientFactory(connectTimeoutMs, readTimeoutMs)
        if (client is LanSyncTransport) {
            activeTransport = client
            if (generation != cancelGeneration.get() || Thread.currentThread().isInterrupted) {
                client.cancel()
                throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_SYNC_CANCELED)
            }
        }
        return client
    }

    private fun updateResponderAsync() {
        runResponderTask(Runnable { syncResponderState() })
    }

    private fun syncResponderState() {
        val shouldRun = appForeground && safeOptions().isValid()
        synchronized(responderLock) {
            if (shouldRun) {
                val current = responder
                if (current != null && current.isRunning()) return
                val created = responderFactory(LanSyncProtocol.DEFAULT_DISCOVERY_PORT, ::buildAnnouncePacket)
                if (created.start()) {
                    responder = created
                }
            } else {
                val current = responder
                responder = null
                current?.stop()
            }
        }
    }

    private fun buildAnnouncePacket(): LanSyncProtocol.DiscoveryPacket? {
        val options = safeOptions()
        if (!options.isValid()) return null
        if (!isServerRunning()) return null
        val port = serverPort()
        if (port !in 1..65535) return null
        val selfNodeId = safeNodeId()
        if (selfNodeId.isEmpty()) return null
        val groupHash = options.groupHash()
        if (groupHash.isEmpty()) return null
        return try {
            LanSyncProtocol.DiscoveryPacket.announce(
                nodeId = selfNodeId,
                role = LanSyncCoordinator.ROLE_PEER,
                name = sanitizedDeviceName(),
                deviceType = resolveDeviceType(),
                httpPort = port,
                authRequired = true,
                groupHash = groupHash
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun collectRelayCandidates(
        configuredRelay: String,
        cachedRelay: String,
        expectedGroupHash: String,
        selfNodeId: String,
        nowMs: Long
    ): List<String> {
        val urls = LinkedHashSet<String>()
        if (configuredRelay.isNotEmpty()) urls.add(configuredRelay)
        if (cachedRelay.isNotEmpty()) urls.add(cachedRelay)
        urls.addAll(cachedMatchingRelays(expectedGroupHash, selfNodeId, nowMs))
        return ArrayList(urls)
    }

    private fun recordDiscoveredNodes(
        nodes: List<LanSyncDiscovery.DiscoveredNode>,
        selfNodeId: String,
        nowMs: Long
    ) {
        synchronized(discoveryLock) {
            lastScanAtMs = nowMs
            val cutoff = nowMs - DISCOVERY_CACHE_TTL_MS
            val iterator = discoveredCache.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value.seenAtMs < cutoff) iterator.remove()
            }
            for (node in nodes) {
                if (node.nodeId == selfNodeId) continue
                discoveredCache[node.nodeId] = node.copy(seenAtMs = nowMs)
            }
        }
    }

    private fun isDiscoveryCacheFresh(nowMs: Long): Boolean = synchronized(discoveryLock) {
        lastScanAtMs != Long.MIN_VALUE && nowMs >= lastScanAtMs && nowMs - lastScanAtMs < DISCOVERY_CACHE_TTL_MS
    }

    private fun cachedMatchingRelays(
        expectedGroupHash: String,
        selfNodeId: String,
        nowMs: Long
    ): List<String> = synchronized(discoveryLock) {
        val cutoff = nowMs - DISCOVERY_CACHE_TTL_MS
        discoveredCache.values
            .filter {
                it.seenAtMs >= cutoff &&
                    it.nodeId != selfNodeId &&
                    it.role.equals(LanSyncCoordinator.ROLE_RELAY, ignoreCase = true) &&
                    it.authRequired &&
                    LanSyncProtocol.tokenMatches(expectedGroupHash, it.groupHash)
            }
            .sortedWith(
                compareByDescending<LanSyncDiscovery.DiscoveredNode> { it.seenAtMs }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
                    .thenBy { it.nodeId }
            )
            .map { it.baseUrl }
    }

    private fun cachedMatchingPeers(
        expectedGroupHash: String,
        selfNodeId: String,
        nowMs: Long
    ): List<String> = synchronized(discoveryLock) {
        val cutoff = nowMs - DISCOVERY_CACHE_TTL_MS
        discoveredCache.values
            .filter {
                it.seenAtMs >= cutoff &&
                    it.nodeId != selfNodeId &&
                    it.role.equals(LanSyncCoordinator.ROLE_PEER, ignoreCase = true) &&
                    it.authRequired &&
                    LanSyncProtocol.tokenMatches(expectedGroupHash, it.groupHash)
            }
            .sortedWith(
                compareByDescending<LanSyncDiscovery.DiscoveredNode> { it.seenAtMs }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
                    .thenBy { it.nodeId }
            )
            .map { it.baseUrl }
    }

    // Must be called while holding journalLock.
    private fun observeLocalIntoJournalLocked(selfNodeId: String, now: Long): LanSyncJournal.State {
        val backingJournal = journalStoreProvider()
        val state = backingJournal.read()
        val prevLatestSeq = state.latestSeq
        val prevObservedSize = state.observed.size
        val store = localStoreProvider { true }
        val before = store.snapshot()
        val mutated = state.observeLocal(before.entries, selfNodeId, now)
        if (mutated > 0 || state.observed.size != prevObservedSize) {
            backingJournal.write(state)
            val firstNewSeq = if (state.latestSeq > prevLatestSeq) prevLatestSeq + 1L else null
            recordExternalJournalMutationLocked(firstNewSeq)
        }
        return state
    }

    // Must be called while holding journalLock.
    private fun recordExternalJournalMutationLocked(firstNewSeq: Long?) {
        journalVersion += 1L
        if (firstNewSeq != null) {
            activeSession?.onConcurrentInboundSeq(firstNewSeq)
        }
    }

    private inner class LockedLocalStore(
        private val delegate: LanSyncCoordinator.LocalStore
    ) : LanSyncCoordinator.LocalStore {
        override fun snapshot(): LanSyncCoordinator.Snapshot = synchronized(journalLock) {
            delegate.snapshot()
        }

        override fun apply(
            winners: List<LanHistoryEntry>,
            before: LanSyncCoordinator.Snapshot
        ): LanSyncCoordinator.Applied = synchronized(journalLock) {
            delegate.apply(winners, before)
        }
    }

    /**
     * Journal wrapper for an outbound sync session. Acquires [journalLock] only around disk I/O
     * and merges with any concurrent inbound writes so neither inbound entries nor peer cursors are lost.
     */
    private inner class MergingJournalStore(
        private val backing: LanSyncJournal.Store,
        private val selfNodeId: String
    ) : LanSyncJournal.Store {
        private var baseVersion: Long = -1L
        private var baseEpoch: String = ""
        private var baseChanges: Map<String, LanSyncJournal.StoredChange> = emptyMap()
        private var baseObserved: Map<String, String> = emptyMap()
        private var minInboundSeqForSession: Long = Long.MAX_VALUE

        fun onConcurrentInboundSeq(firstNewSeq: Long) {
            if (firstNewSeq < minInboundSeqForSession) {
                minInboundSeqForSession = firstNewSeq
            }
        }

        override fun read(): LanSyncJournal.State = synchronized(journalLock) {
            val state = backing.read()
            baseVersion = journalVersion
            baseEpoch = state.epoch
            baseChanges = HashMap(state.changes)
            baseObserved = HashMap(state.observed)
            minInboundSeqForSession = Long.MAX_VALUE
            state
        }

        override fun write(state: LanSyncJournal.State) = synchronized(journalLock) {
            if (journalVersion == baseVersion) {
                clampPeersForConcurrentInbound(state.peers)
                backing.write(state)
                journalVersion += 1L
                baseVersion = journalVersion
                baseEpoch = state.epoch
                baseChanges = HashMap(state.changes)
                baseObserved = HashMap(state.observed)
                return
            }

            val disk = backing.read()
            val mergedChanges = LinkedHashMap(disk.changes)
            var mergedSeq = maxOf(disk.latestSeq, state.latestSeq)
            var mergedClock = maxOf(disk.clock, state.clock)

            for ((id, outChange) in state.changes.entries.sortedBy { it.value.seq }) {
                val diskChange = mergedChanges[id]
                if (isRedundantLocalReobservation(id, outChange, disk)) {
                    continue
                }
                if (diskChange == null) {
                    if (baseChanges[id] == outChange) {
                        // Entry existed before outbound started and was pruned on disk concurrently.
                        continue
                    }
                    mergedSeq += 1L
                    mergedChanges[id] = LanSyncJournal.StoredChange(mergedSeq, outChange.entry, outChange.originNodeId)
                    mergedClock = maxOf(mergedClock, outChange.entry.revision)
                } else if (LanHistoryEntry.compare(outChange.entry, diskChange.entry) > 0) {
                    mergedSeq += 1L
                    mergedChanges[id] = LanSyncJournal.StoredChange(mergedSeq, outChange.entry, outChange.originNodeId)
                    mergedClock = maxOf(mergedClock, outChange.entry.revision)
                }
            }

            val mergedObserved = LinkedHashMap(disk.observed)
            val allObservedIds = HashSet<String>(baseObserved.size + state.observed.size)
            allObservedIds.addAll(baseObserved.keys)
            allObservedIds.addAll(state.observed.keys)
            for (id in allObservedIds) {
                val baseFp = baseObserved[id]
                val diskFp = disk.observed[id]
                val outFp = state.observed[id]
                if (diskFp == baseFp && outFp != baseFp) {
                    if (outFp == null) mergedObserved.remove(id) else mergedObserved[id] = outFp
                }
            }

            val mergedPeers = LinkedHashMap(state.peers)
            clampPeersForConcurrentInbound(mergedPeers)

            val mergedEpoch = if (disk.epoch != baseEpoch) disk.epoch else state.epoch
            val merged = LanSyncJournal.State(
                epoch = mergedEpoch,
                latestSeq = mergedSeq,
                clock = mergedClock,
                changes = mergedChanges,
                observed = mergedObserved,
                peers = mergedPeers
            )
            backing.write(merged)

            // Sync merged truth back into caller's in-memory state for any remaining batches.
            state.epoch = merged.epoch
            state.latestSeq = merged.latestSeq
            state.clock = merged.clock
            state.changes.clear()
            state.changes.putAll(merged.changes)
            state.observed.clear()
            state.observed.putAll(merged.observed)
            state.peers.clear()
            state.peers.putAll(merged.peers)

            journalVersion += 1L
            baseVersion = journalVersion
            baseEpoch = merged.epoch
            baseChanges = HashMap(merged.changes)
            baseObserved = HashMap(merged.observed)
        }

        private fun isRedundantLocalReobservation(
            id: String,
            outChange: LanSyncJournal.StoredChange,
            disk: LanSyncJournal.State
        ): Boolean {
            if (outChange.originNodeId != selfNodeId) return false
            val diskChange = disk.changes[id] ?: return false
            val baseFp = baseObserved[id]
            val diskFp = disk.observed[id]
            if (!outChange.entry.deleted) {
                // Inbound push wrote this exact row into Room between outbound's read() and snapshot().
                return diskFp != baseFp && diskFp == outChange.entry.fingerprint()
            }
            // Inbound push applied a tombstone between outbound's read() and snapshot().
            return diskFp == null && baseFp != null && diskChange.entry.deleted
        }

        private fun clampPeersForConcurrentInbound(peers: MutableMap<String, LanSyncJournal.PeerCursor>) {
            val minSeq = minInboundSeqForSession
            if (minSeq == Long.MAX_VALUE) return
            val clampedSeq = (minSeq - 1L).coerceAtLeast(0L)
            for ((peerId, cursor) in peers) {
                if (cursor.lastPushedLocalSeq >= minSeq) {
                    peers[peerId] = cursor.copy(lastPushedLocalSeq = clampedSeq)
                }
            }
        }
    }

    private fun isFatalRelayFailure(code: String): Boolean =
        code == LanSyncCoordinator.CODE_AUTH_MISMATCH ||
            code == LanSyncCoordinator.CODE_UNAUTHORIZED ||
            code == LanSyncCoordinator.CODE_SYNC_CANCELED ||
            code == LanSyncCoordinator.CODE_TOKEN_REQUIRED ||
            code == LanSyncCoordinator.CODE_LOCAL_STORE_ERROR

    private fun checkNotCanceled(generation: Long) {
        if (generation != cancelGeneration.get() || Thread.currentThread().isInterrupted) {
            throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_SYNC_CANCELED)
        }
    }

    private fun safeOptions(): LanSyncSettings.Options = try {
        optionsProvider()
    } catch (_: RuntimeException) {
        LanSyncSettings.Options()
    }

    private fun safeNodeId(): String = try {
        nodeIdProvider().trim()
    } catch (_: RuntimeException) {
        ""
    }

    private fun safeCachedRelay(): String = try {
        cachedRelayProvider()
    } catch (_: RuntimeException) {
        ""
    }

    private fun safeUpdateCachedRelay(url: String) {
        try {
            updateCachedRelay(url)
        } catch (_: RuntimeException) {
        }
    }

    private fun resolveDeviceType(): String = if (deviceTypeProvider() == 0) "tv" else "mobile"

    private fun sanitizedDeviceName(): String = try {
        deviceNameProvider().trim().take(MAX_NAME_LENGTH)
    } catch (_: RuntimeException) {
        ""
    }

    private fun deliver(callback: (SyncResult) -> Unit, result: SyncResult) {
        postMain(Runnable { callback(result) })
    }

    private fun errorResult(code: String): SyncResult = SyncResult(
        success = false,
        mode = null,
        targetName = "",
        updated = 0,
        deleted = 0,
        skipped = 0,
        pushed = 0,
        errorCode = code
    )

    companion object {
        const val CODE_SYNC_BUSY = "SYNC_BUSY"
        const val CODE_INVALID_RELAY_URL = "INVALID_RELAY_URL"
        const val CODE_NETWORK_ERROR = "NETWORK_ERROR"

        private const val AUTO_SCAN_TIMEOUT_MS = 1200L
        private const val P2P_CONNECT_TIMEOUT_MS = 1200L
        private const val DISCOVERY_CACHE_TTL_MS = 300_000L
        private const val MAX_NAME_LENGTH = 256

        private val mainHandler: Handler? by lazy {
            val looper = try {
                Looper.getMainLooper()
            } catch (_: RuntimeException) {
                null
            }
            if (looper != null) Handler(looper) else null
        }

        private val responderExecutor: ExecutorService by lazy {
            Executors.newSingleThreadExecutor { task ->
                Thread(task, "LanSync-responder").apply { isDaemon = true }
            }
        }

        private val INSTANCE: LanSyncManager by lazy { createDefault() }

        @JvmStatic
        fun get(): LanSyncManager = INSTANCE

        private fun createDefault(): LanSyncManager = LanSyncManager(
            optionsProvider = {
                if (App.get() == null) LanSyncSettings.Options() else LanSyncSettings.get()
            },
            nodeIdProvider = {
                if (App.get() == null) "" else LanSyncSettings.nodeId()
            },
            cachedRelayProvider = {
                if (App.get() == null) "" else LanSyncSettings.cachedRelayUrl()
            },
            updateCachedRelay = { url ->
                if (App.get() != null) LanSyncSettings.updateCachedRelayUrl(url)
            },
            recordSuccess = { outcome, now ->
                if (App.get() != null) LanSyncSettings.recordSuccess(outcome, now)
            },
            recordError = { code, now ->
                if (App.get() != null) LanSyncSettings.recordError(code, now)
            },
            localStoreProvider = { allowed ->
                LanHistoryStore(AppDatabase.get(), allowed)
            },
            journalStoreProvider = {
                val app = App.get() ?: throw IOException("APP_UNAVAILABLE")
                LanSyncJournal.atomicFileStore(File(File(app.filesDir, "lan-sync"), "journal.json"))
            },
            clientFactory = { connectMs, readMs ->
                LanSyncTransport(connectMs, readMs)
            },
            scanner = { selfNodeId, groupHash, timeoutMs ->
                LanSyncDiscovery.scan(selfNodeId, groupHash, timeoutMs)
            },
            responderFactory = { port, provider ->
                val delegate = LanSyncDiscovery.Responder(port, provider)
                object : ResponderHandle {
                    override fun isRunning(): Boolean = delegate.isRunning()
                    override fun start(): Boolean = delegate.start()
                    override fun stop() = delegate.stop()
                }
            },
            isLanConnected = ::defaultIsLanConnected,
            isServerRunning = { Server.get().isRunning },
            serverPort = { Proxy.getPort() },
            deviceTypeProvider = { Product.getDeviceType() },
            deviceNameProvider = { Util.getDeviceName().orEmpty() },
            onHistoryRefreshed = { RefreshEvent.history() },
            clock = { System.currentTimeMillis() },
            postMain = { action ->
                val handler = mainHandler
                if (handler != null) handler.post(action) else action.run()
            },
            runResponderTask = { action ->
                responderExecutor.execute(action)
            },
            policy = LanSyncSchedulePolicy()
        )

        private fun defaultIsLanConnected(): Boolean {
            val app = App.get() ?: return false
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
            val active = try {
                cm.activeNetwork
            } catch (_: SecurityException) {
                return true
            } ?: return false
            val caps = try {
                cm.getNetworkCapabilities(active)
            } catch (_: SecurityException) {
                return true
            } ?: return false
            val hasLan = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (hasLan) return true
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return false
            return true
        }
    }
}
