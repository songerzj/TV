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
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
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
    private var relayCooldownSetAtMs: Long = Long.MIN_VALUE
    private var relayCooldownUntilMs: Long = 0L
    private var consecutiveFailures: Int = 0
    private var backoffSetAtMs: Long = Long.MIN_VALUE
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
    fun canAutoSync(nowMs: Long): Boolean {
        if (backoffUntilMs == 0L) return true
        if (backoffSetAtMs != Long.MIN_VALUE && nowMs < backoffSetAtMs) {
            resetBackoff()
            return true
        }
        if (nowMs >= backoffUntilMs) return true
        if (backoffUntilMs - nowMs > MAX_BACKOFF_MS) {
            resetBackoff()
            return true
        }
        return false
    }

    @Synchronized
    fun recordFailure(nowMs: Long): Long {
        val index = consecutiveFailures.coerceAtMost(BACKOFF_STEPS_MS.lastIndex)
        val delay = BACKOFF_STEPS_MS[index]
        consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(BACKOFF_STEPS_MS.size)
        backoffSetAtMs = nowMs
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
        backoffSetAtMs = Long.MIN_VALUE
        backoffUntilMs = 0L
    }

    @Synchronized
    fun markRelayUnreachable(nowMs: Long) {
        relayCooldownSetAtMs = nowMs
        relayCooldownUntilMs = nowMs + RELAY_COOLDOWN_MS
    }

    @Synchronized
    fun clearRelayCooldown() {
        relayCooldownSetAtMs = Long.MIN_VALUE
        relayCooldownUntilMs = 0L
    }

    @Synchronized
    fun isRelayInCooldown(nowMs: Long): Boolean {
        if (relayCooldownUntilMs <= 0L) return false
        if (relayCooldownSetAtMs != Long.MIN_VALUE && nowMs < relayCooldownSetAtMs) {
            clearRelayCooldown()
            return false
        }
        if (nowMs >= relayCooldownUntilMs) {
            clearRelayCooldown()
            return false
        }
        if (relayCooldownUntilMs - nowMs > RELAY_COOLDOWN_MS) {
            clearRelayCooldown()
            return false
        }
        return true
    }

    @Synchronized
    fun resetAll() {
        lastPlaybackTickMs = Long.MIN_VALUE
        lastForegroundTriggerMs = Long.MIN_VALUE
        relayCooldownSetAtMs = Long.MIN_VALUE
        relayCooldownUntilMs = 0L
        consecutiveFailures = 0
        backoffSetAtMs = Long.MIN_VALUE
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
        private val MAX_BACKOFF_MS = BACKOFF_STEPS_MS.last()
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
    private val isNetworkConnected: () -> Boolean = isLanConnected,
    private val isServerRunning: () -> Boolean,
    private val serverPort: () -> Int,
    private val deviceTypeProvider: () -> Int,
    private val deviceNameProvider: () -> String,
    private val onHistoryRefreshed: () -> Unit,
    private val clock: () -> Long,
    private val postMain: (Runnable) -> Unit,
    private val runResponderTask: (Runnable) -> Unit,
    private val policy: LanSyncSchedulePolicy,
    workerExecutor: Executor? = null,
    scheduleDelayed: ((Long, Runnable) -> (() -> Unit))? = null,
    localExecutor: Executor? = null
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
    private val localObserveQueued = AtomicBoolean(false)
    private val localReconcileQueued = AtomicBoolean(false)
    private val localObserveTimestampMs = AtomicLong(0L)
    private val localReconcileTimestampMs = AtomicLong(0L)
    private val statusListeners = CopyOnWriteArraySet<Runnable>()

    private val runLock = Any()
    private val scheduleLock = Any()
    private val responderLock = Any()
    private val discoveryLock = Any()
    private val journalLock = Any()

    @Volatile
    private var appForeground: Boolean = false

    @Volatile
    private var activeTransport: LanSyncTransport? = null

    private var activeWorkerThread: Thread? = null
    private var queuedOrActiveRuns: Int = 0
    private var activeRunGeneration: Long = -1L
    private var consecutiveConflictRetries: Int = 0
    private var scheduleGeneration: Long = 0L
    private var scheduledAutoCancel: (() -> Unit)? = null
    private var responder: ResponderHandle? = null

    private val discoveredCache = LinkedHashMap<String, LanSyncDiscovery.DiscoveredNode>()
    private var lastScanAtMs: Long = Long.MIN_VALUE

    // Protected by journalLock.
    private var journalVersion: Long = 0L
    private var activeSession: MergingJournalStore? = null

    private val worker: Executor = workerExecutor ?: Executors.newSingleThreadExecutor { task ->
        Thread(task, "LanSync-worker").apply { isDaemon = true }
    }

    private val localJournalExecutor: Executor = localExecutor ?: Executors.newSingleThreadExecutor { task ->
        Thread(task, "LanSync-local").apply { isDaemon = true }
    }

    private val defaultScheduler: ScheduledExecutorService? = if (scheduleDelayed == null) {
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "LanSync-scheduler").apply { isDaemon = true }
        }
    } else {
        null
    }

    private val delayedScheduler: (Long, Runnable) -> (() -> Unit) = scheduleDelayed ?: { delayMs, task ->
        val future = defaultScheduler!!.schedule(task, delayMs, TimeUnit.MILLISECONDS)
        val cancelAction: () -> Unit = { future.cancel(false) }
        cancelAction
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
            if (!safeOptions().isValid()) throw IllegalStateException("DISABLED")
            val selfNodeId = safeNodeId()
            if (selfNodeId.isEmpty()) throw IllegalStateException("DISABLED")
            val (currentOptions, state) = synchronized(journalLock) {
                val opts = safeOptions()
                if (!opts.isValid()) throw IllegalStateException("DISABLED")
                opts to observeLocalIntoJournalLocked(selfNodeId, clock())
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
                groupHash = currentOptions.groupHash()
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
                val prevObserved = HashMap(state.observed)
                val store = localStoreProvider { safeOptions().isValid() }
                val before = store.snapshot()
                // Observe unobserved local Room edits first so stale remote pushes cannot clobber them.
                val localMutated = state.observeLocal(before.entries, selfNodeId, now, before.activeScopes)
                val knownIds = state.changes.keys + before.entries.keys
                val normalizedEntries = request.entries.map { LanSyncCoordinator.canonicalizeEntry(it, knownIds) }
                val winners = state.applyRemoteWinning(normalizedEntries, request.fromNodeId, now)
                if (winners.isNotEmpty()) {
                    val applied = store.apply(winners, before)
                    state.acknowledge(applied.after.entries, applied.settled)
                    shouldRefreshHistory = applied.updated + applied.deleted > 0
                    for (id in applied.settled) {
                        activeSession?.recordInboundRoomRowFingerprintLocked(id, applied.after.fingerprints[id])
                    }
                }
                if (localMutated > 0 || state.observed != prevObserved || winners.isNotEmpty()) {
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

    fun addStatusListener(listener: Runnable) {
        statusListeners.add(listener)
    }

    fun removeStatusListener(listener: Runnable) {
        statusListeners.remove(listener)
    }

    private fun notifyStatusChanged() {
        if (statusListeners.isEmpty()) return
        postMain(Runnable {
            for (listener in statusListeners) {
                listener.run()
            }
        })
    }

    fun cancel() {
        pendingAutoSync.set(false)
        cancelScheduledAutoSync()
        synchronized(runLock) {
            consecutiveConflictRetries = 0
            cancelGeneration.incrementAndGet()
            activeWorkerThread?.interrupt()
        }
        activeTransport?.cancel()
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
        // Flush one final push immediately; if offline/backoff/busy prevented immediate dispatch,
        // stamp local Room edits/deletions into the journal right away at edit time.
        if (!scheduleAutoSync(0L)) {
            recordLocalChangesAsync()
        }
    }

    fun onVodConfigLoaded() {
        if (!safeOptions().isValid()) return
        // Reconcile any previously synced entries for the newly added VOD subscription immediately (even offline).
        reconcileLocalAsync()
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
        recordLocalChangesAsync()
        val delay = if (exit) policy.exitDebounceMs() else policy.saveDebounceMs()
        scheduleAutoSync(delay)
    }

    fun onPlaybackProgressTick() {
        if (!safeOptions().isValid()) return
        val now = clock()
        val delay = policy.playbackTickDelayMs(now) ?: return
        policy.markPlaybackTickScheduled(now)
        val dispatched = scheduleAutoSync(delay)
        if (delay > 0L || !dispatched) {
            recordLocalChangesAsync()
        }
    }

    fun onHistoryDeleted() {
        if (!safeOptions().isValid()) return
        recordLocalChangesAsync()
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
        notifyStatusChanged()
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
        if (!LanSyncSettings.isValidToken(options.token)) {
            deliver(callback, errorResult(LanSyncSettings.CODE_INVALID_TOKEN))
            return
        }
        if (!options.isValid()) {
            deliver(callback, errorResult(CODE_INVALID_RELAY_URL))
            return
        }
        val generation: Long? = synchronized(runLock) {
            val currentGen = cancelGeneration.get()
            if (queuedOrActiveRuns > 0 && activeRunGeneration == currentGen) {
                null
            } else {
                queuedOrActiveRuns += 1
                activeRunGeneration = currentGen
                running.set(true)
                currentGen
            }
        }
        if (generation == null) {
            deliver(callback, errorResult(CODE_SYNC_BUSY))
            return
        }
        notifyStatusChanged()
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

    private fun recordLocalChangesAsync() {
        if (!safeOptions().isValid()) return
        val selfNodeId = safeNodeId()
        if (selfNodeId.isEmpty()) return
        localObserveTimestampMs.set(clock())
        if (!localObserveQueued.compareAndSet(false, true)) return
        try {
            localJournalExecutor.execute {
                localObserveQueued.set(false)
                if (!safeOptions().isValid()) return@execute
                val capturedNow = localObserveTimestampMs.get()
                try {
                    synchronized(journalLock) {
                        if (!safeOptions().isValid()) return@synchronized
                        observeLocalIntoJournalLocked(selfNodeId, capturedNow)
                    }
                } catch (_: Exception) {
                    // Best-effort local journaling; never crash caller or poison sync error status.
                }
            }
        } catch (_: RuntimeException) {
            localObserveQueued.set(false)
        }
    }

    private fun reconcileLocalAsync() {
        if (!safeOptions().isValid()) return
        val selfNodeId = safeNodeId()
        if (selfNodeId.isEmpty()) return
        localReconcileTimestampMs.set(clock())
        if (!localReconcileQueued.compareAndSet(false, true)) return
        try {
            localJournalExecutor.execute {
                localReconcileQueued.set(false)
                if (!safeOptions().isValid()) return@execute
                val capturedNow = localReconcileTimestampMs.get()
                val refreshed = try {
                    synchronized(journalLock) {
                        if (!safeOptions().isValid()) false
                        else reconcileLocalLocked(selfNodeId, capturedNow)
                    }
                } catch (_: Exception) {
                    false
                }
                if (refreshed) {
                    postMain(Runnable { onHistoryRefreshed() })
                }
            }
        } catch (_: RuntimeException) {
            localReconcileQueued.set(false)
        }
    }

    private fun scheduleAutoSync(delayMs: Long): Boolean {
        var dispatchImmediately = false
        synchronized(scheduleLock) {
            val myGeneration = ++scheduleGeneration
            scheduledAutoCancel?.invoke()
            scheduledAutoCancel = null
            if (delayMs <= 0L) {
                dispatchImmediately = true
            } else {
                scheduledAutoCancel = delayedScheduler(
                    delayMs,
                    Runnable {
                        val stillCurrent = synchronized(scheduleLock) {
                            if (myGeneration != scheduleGeneration) {
                                false
                            } else {
                                scheduledAutoCancel = null
                                true
                            }
                        }
                        if (stillCurrent) {
                            dispatchAutoSync()
                        }
                    }
                )
            }
        }
        return if (dispatchImmediately) {
            dispatchAutoSync()
        } else {
            false
        }
    }

    private fun cancelScheduledAutoSync() {
        synchronized(scheduleLock) {
            scheduleGeneration += 1L
            scheduledAutoCancel?.invoke()
            scheduledAutoCancel = null
        }
    }

    private fun dispatchAutoSync(): Boolean {
        val options = safeOptions()
        if (!options.isValid()) return false
        val now = clock()
        if (!policy.canAutoSync(now)) return false
        if (!canAutoSyncOnCurrentNetwork(options)) return false
        val generation: Long? = synchronized(runLock) {
            val currentGen = cancelGeneration.get()
            if (queuedOrActiveRuns > 0 && activeRunGeneration == currentGen) {
                pendingAutoSync.set(true)
                null
            } else {
                queuedOrActiveRuns += 1
                activeRunGeneration = currentGen
                running.set(true)
                currentGen
            }
        }
        if (generation == null) return false
        notifyStatusChanged()
        submitSync(manual = false, generation = generation, callback = null)
        return true
    }

    private fun submitSync(
        manual: Boolean,
        generation: Long,
        callback: ((SyncResult) -> Unit)?
    ) {
        // Use execute() (not submit()/Future.cancel) so runSyncTask always executes its finally block
        // to release running and deliver CODE_SYNC_CANCELED even if canceled while queued.
        try {
            worker.execute {
                runSyncTask(manual, generation, callback)
            }
        } catch (e: RuntimeException) {
            synchronized(runLock) {
                queuedOrActiveRuns = (queuedOrActiveRuns - 1).coerceAtLeast(0)
                if (queuedOrActiveRuns == 0) {
                    activeRunGeneration = -1L
                    running.set(false)
                }
            }
            notifyStatusChanged()
            throw e
        }
    }

    private fun runSyncTask(
        manual: Boolean,
        generation: Long,
        callback: ((SyncResult) -> Unit)?
    ) {
        var result: SyncResult? = null
        var notifyHistory = false
        var shouldReconcileLocal = false
        var conflictRetryNeeded = false
        try {
            // Clear any leftover interrupt state before publishing activeWorkerThread under runLock.
            Thread.interrupted()
            synchronized(runLock) {
                activeWorkerThread = Thread.currentThread()
                if (generation != cancelGeneration.get()) {
                    Thread.currentThread().interrupt()
                }
            }
            checkNotCanceled(generation)
            val outcome = executeSync(manual, generation)
            if (outcome != null) {
                notifyHistory = outcome.updated + outcome.deleted > 0
                val superseded = synchronized(runLock) {
                    if (generation != cancelGeneration.get()) {
                        true
                    } else {
                        val finishedAt = clock()
                        recordSuccess(outcome, finishedAt)
                        policy.recordSuccess()
                        if (outcome.conflictSkipped > 0) {
                            shouldReconcileLocal = true
                            if (consecutiveConflictRetries < MAX_CONFLICT_RETRIES) {
                                consecutiveConflictRetries += 1
                                conflictRetryNeeded = true
                            }
                        } else {
                            consecutiveConflictRetries = 0
                        }
                        false
                    }
                }
                result = if (superseded) {
                    errorResult(LanSyncCoordinator.CODE_SYNC_CANCELED)
                } else {
                    SyncResult(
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
            }
        } catch (failure: LanSyncCoordinator.Failure) {
            val isCanceled = synchronized(runLock) {
                if (failure.code == LanSyncCoordinator.CODE_SYNC_CANCELED || generation != cancelGeneration.get()) {
                    true
                } else {
                    val finishedAt = clock()
                    if (failure.code != LanSyncCoordinator.CODE_SYNC_NOT_ENABLED &&
                        failure.code != LanSyncCoordinator.CODE_TOKEN_REQUIRED &&
                        failure.code != LanSyncSettings.CODE_INVALID_TOKEN
                    ) {
                        recordError(failure.code, finishedAt)
                        if (!manual) policy.recordFailure(finishedAt)
                    }
                    false
                }
            }
            result = errorResult(if (isCanceled) LanSyncCoordinator.CODE_SYNC_CANCELED else failure.code)
        } catch (_: IOException) {
            val isCanceled = synchronized(runLock) {
                if (generation != cancelGeneration.get() || Thread.currentThread().isInterrupted) {
                    true
                } else {
                    val finishedAt = clock()
                    recordError(CODE_NETWORK_ERROR, finishedAt)
                    if (!manual) policy.recordFailure(finishedAt)
                    false
                }
            }
            result = errorResult(if (isCanceled) LanSyncCoordinator.CODE_SYNC_CANCELED else CODE_NETWORK_ERROR)
        } catch (_: RuntimeException) {
            val isCanceled = synchronized(runLock) {
                if (generation != cancelGeneration.get()) {
                    true
                } else {
                    val finishedAt = clock()
                    recordError(LanSyncCoordinator.CODE_LOCAL_STORE_ERROR, finishedAt)
                    if (!manual) policy.recordFailure(finishedAt)
                    false
                }
            }
            result = errorResult(
                if (isCanceled) LanSyncCoordinator.CODE_SYNC_CANCELED else LanSyncCoordinator.CODE_LOCAL_STORE_ERROR
            )
        } finally {
            activeTransport = null
            synchronized(runLock) {
                activeWorkerThread = null
                queuedOrActiveRuns = (queuedOrActiveRuns - 1).coerceAtLeast(0)
                if (queuedOrActiveRuns == 0) {
                    activeRunGeneration = -1L
                    running.set(false)
                }
            }
            synchronized(journalLock) {
                activeSession = null
            }
            Thread.interrupted()
        }

        if (notifyHistory) {
            postMain(Runnable { onHistoryRefreshed() })
        }
        notifyStatusChanged()
        if (callback != null && result != null) {
            deliver(callback, result)
        }
        if (shouldReconcileLocal && generation == cancelGeneration.get()) {
            reconcileLocalAsync()
        }
        if (conflictRetryNeeded && generation == cancelGeneration.get()) {
            pendingAutoSync.set(true)
        }
        if (generation == cancelGeneration.get() && pendingAutoSync.compareAndSet(true, false)) {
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
        if (!LanSyncSettings.isValidToken(options.token)) {
            if (manual) throw LanSyncCoordinator.Failure(LanSyncSettings.CODE_INVALID_TOKEN)
            return null
        }
        if (!options.isValid()) {
            if (manual) throw LanSyncCoordinator.Failure(CODE_INVALID_RELAY_URL)
            return null
        }
        if (!manual && !canAutoSyncOnCurrentNetwork(options)) {
            return null
        }
        val allowLanAccess = manual || isLanConnected()
        val selfNodeId = safeNodeId()
        if (selfNodeId.isEmpty()) {
            throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_LOCAL_STORE_ERROR)
        }

        val allowed: () -> Boolean = {
            generation == cancelGeneration.get() && !Thread.currentThread().isInterrupted
        }
        val backingJournal = journalStoreProvider()
        val mergingJournal = MergingJournalStore(backingJournal, selfNodeId)
        val lockedStore = LockedLocalStore(localStoreProvider(allowed), mergingJournal)
        synchronized(journalLock) {
            activeSession = mergingJournal
        }

        val expectedGroupHash = options.groupHash()
        val configuredRelay = options.relayUrl.trim()
        val cachedRelay = safeCachedRelay().trim()
        val startNow = clock()
        var scannedThisPass = false
        val triedRelayUrls = LinkedHashSet<String>()
        var relayAttempted = false
        var relayUnreachable = false

        fun scanAndUpdateCache() {
            if (!allowLanAccess) return
            checkNotCanceled(generation)
            val found = scanner(selfNodeId, expectedGroupHash, AUTO_SCAN_TIMEOUT_MS)
            scannedThisPass = true
            checkNotCanceled(generation)
            recordDiscoveredNodes(found, selfNodeId, clock())
        }

        fun tryRelays(candidates: List<String>): Pair<LanSyncCoordinator.SyncOutcome, String>? {
            for (url in candidates) {
                if (url.isBlank() || !triedRelayUrls.add(url)) continue
                val isLocalRelay = LanSyncSettings.isLocalRelayUrl(url)
                if (!allowLanAccess && isLocalRelay) continue
                checkNotCanceled(generation)
                relayAttempted = true
                val connectTimeoutMs = if (isLocalRelay) {
                    LanSyncTransport.DEFAULT_CONNECT_TIMEOUT_MS
                } else {
                    LanSyncTransport.WAN_CONNECT_TIMEOUT_MS
                }
                val readTimeoutMs = if (isLocalRelay) {
                    LanSyncTransport.DEFAULT_READ_TIMEOUT_MS
                } else {
                    LanSyncTransport.WAN_READ_TIMEOUT_MS
                }
                val transport = createTransport(
                    connectTimeoutMs,
                    readTimeoutMs,
                    generation,
                    mergingJournal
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

        fun finishRelayHit(hit: Pair<LanSyncCoordinator.SyncOutcome, String>): LanSyncCoordinator.SyncOutcome {
            val (outcome, winningUrl) = hit
            if (outcome.mode == LanSyncCoordinator.Mode.RELAY) {
                synchronized(runLock) {
                    if (generation == cancelGeneration.get()) {
                        policy.clearRelayCooldown()
                        if ((configuredRelay.isEmpty() || winningUrl != configuredRelay) && winningUrl != cachedRelay) {
                            safeUpdateCachedRelay(winningUrl)
                        }
                    }
                }
            }
            return outcome
        }

        fun tryPeers(peerUrls: List<String>): LanSyncCoordinator.SyncOutcome {
            checkNotCanceled(generation)
            val safeLanPeers = peerUrls.mapNotNull { candidate ->
                try {
                    LanSyncSettings.normalizeLanPeerUrl(candidate).takeIf { it.isNotEmpty() }
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
            if (safeLanPeers.isEmpty()) {
                throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_NO_REACHABLE_TARGET)
            }
            val peerTransport = createTransport(
                P2P_CONNECT_TIMEOUT_MS,
                LanSyncTransport.DEFAULT_READ_TIMEOUT_MS,
                generation,
                mergingJournal
            )
            return LanSyncCoordinator.syncHybrid(
                store = lockedStore,
                journal = mergingJournal,
                client = peerTransport,
                relayUrls = emptyList(),
                peerUrls = safeLanPeers,
                allowP2pFallback = true,
                selfNodeId = selfNodeId,
                token = options.token,
                now = clock()
            )
        }

        // Phase 1: Relay attempt (bypassed during automatic cooldown window only when P2P fallback is available).
        val canUseP2pFallback = options.allowP2pFallback && allowLanAccess
        val shouldTryRelay = manual || !canUseP2pFallback || !policy.isRelayInCooldown(startNow)
        if (shouldTryRelay) {
            if (allowLanAccess &&
                configuredRelay.isEmpty() &&
                cachedRelay.isEmpty() &&
                cachedMatchingRelays(expectedGroupHash, selfNodeId, startNow).isEmpty() &&
                (manual || !isEmptyRelayScanInCooldown(startNow))
            ) {
                scanAndUpdateCache()
            }

            val initialRelays = collectRelayCandidates(
                configuredRelay = configuredRelay,
                cachedRelay = cachedRelay,
                expectedGroupHash = expectedGroupHash,
                selfNodeId = selfNodeId,
                nowMs = clock()
            )
            var relayHit = tryRelays(initialRelays)

            // If configured/cached relay was unreachable (e.g. DHCP IP change or hairpin issue), do one LAN scan.
            if (allowLanAccess && relayHit == null && relayUnreachable && !scannedThisPass) {
                scanAndUpdateCache()
                val discoveredRelays = cachedMatchingRelays(expectedGroupHash, selfNodeId, clock())
                relayHit = tryRelays(discoveredRelays)
            }

            if (relayHit != null) {
                return finishRelayHit(relayHit)
            }

            if (relayAttempted && relayUnreachable) {
                synchronized(runLock) {
                    if (generation == cancelGeneration.get()) {
                        policy.markRelayUnreachable(clock())
                    }
                }
            }
        }

        // Phase 2: P2P fallback when enabled and allowed on current network.
        if (!canUseP2pFallback) {
            observeLocalOnce(lockedStore, mergingJournal, selfNodeId, clock())
            throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_NO_REACHABLE_TARGET)
        }

        var peerUrls = cachedMatchingPeers(expectedGroupHash, selfNodeId, clock())
        if (peerUrls.isEmpty() && !scannedThisPass) {
            scanAndUpdateCache()
            // If this scan discovered a live matching relay, prefer it immediately over P2P fallback.
            val phase2Relays = cachedMatchingRelays(expectedGroupHash, selfNodeId, clock())
            val phase2RelayHit = tryRelays(phase2Relays)
            if (phase2RelayHit != null) {
                return finishRelayHit(phase2RelayHit)
            }
            peerUrls = cachedMatchingPeers(expectedGroupHash, selfNodeId, clock())
        }
        if (peerUrls.isEmpty()) {
            observeLocalOnce(lockedStore, mergingJournal, selfNodeId, clock())
            throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_NO_REACHABLE_TARGET)
        }

        return try {
            tryPeers(peerUrls)
        } catch (e: LanSyncCoordinator.Failure) {
            if (e.code != LanSyncCoordinator.CODE_NO_REACHABLE_TARGET || scannedThisPass) {
                throw e
            }
            evictDiscoveredBaseUrls(peerUrls)
            scanAndUpdateCache()
            val refreshedRelays = cachedMatchingRelays(expectedGroupHash, selfNodeId, clock())
            val refreshedRelayHit = tryRelays(refreshedRelays)
            if (refreshedRelayHit != null) {
                return finishRelayHit(refreshedRelayHit)
            }
            val refreshedPeers = cachedMatchingPeers(expectedGroupHash, selfNodeId, clock())
            if (refreshedPeers.isEmpty()) throw e
            tryPeers(refreshedPeers)
        }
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
            val prevObserved = HashMap(state.observed)
            val mutated = state.observeLocal(before.entries, selfNodeId, now, before.activeScopes)
            if (mutated > 0 || state.observed != prevObserved) {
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
        generation: Long,
        session: MergingJournalStore
    ): LanSyncCoordinator.RemoteClient {
        val client = clientFactory(connectTimeoutMs, readTimeoutMs)
        if (client is LanSyncTransport) {
            activeTransport = client
            if (generation != cancelGeneration.get() || Thread.currentThread().isInterrupted) {
                client.cancel()
                throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_SYNC_CANCELED)
            }
        }
        return object : LanSyncCoordinator.RemoteClient {
            override fun info(baseUrl: String): LanSyncProtocol.NodeInfo = info(baseUrl, "")

            override fun info(baseUrl: String, token: String): LanSyncProtocol.NodeInfo {
                val info = client.info(baseUrl, token)
                session.setCurrentTargetNodeId(info.nodeId)
                return info
            }

            override fun pull(baseUrl: String, since: Long, limit: Int, token: String): LanSyncProtocol.ChangesPage =
                client.pull(baseUrl, since, limit, token)

            override fun push(
                baseUrl: String,
                request: LanSyncProtocol.PushRequest,
                token: String
            ): LanSyncProtocol.PushResponse = client.push(baseUrl, request, token)
        }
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

    private fun evictDiscoveredBaseUrls(baseUrls: Collection<String>) {
        if (baseUrls.isEmpty()) return
        val targets = baseUrls.toHashSet()
        synchronized(discoveryLock) {
            val iterator = discoveredCache.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value.baseUrl in targets) {
                    iterator.remove()
                }
            }
        }
    }

    private fun isEmptyRelayScanInCooldown(nowMs: Long): Boolean = synchronized(discoveryLock) {
        lastScanAtMs != Long.MIN_VALUE &&
            nowMs >= lastScanAtMs &&
            nowMs - lastScanAtMs < EMPTY_RELAY_RESCAN_COOLDOWN_MS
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
        val prevObserved = HashMap(state.observed)
        val store = localStoreProvider { true }
        val before = store.snapshot()
        val mutated = state.observeLocal(before.entries, selfNodeId, now, before.activeScopes)
        if (mutated > 0 || state.observed != prevObserved) {
            backingJournal.write(state)
            val firstNewSeq = if (state.latestSeq > prevLatestSeq) prevLatestSeq + 1L else null
            recordExternalJournalMutationLocked(firstNewSeq)
        }
        return state
    }

    // Must be called while holding journalLock.
    private fun reconcileLocalLocked(selfNodeId: String, now: Long): Boolean {
        val backingJournal = journalStoreProvider()
        val state = backingJournal.read()
        val prevLatestSeq = state.latestSeq
        val prevObserved = HashMap(state.observed)
        val store = localStoreProvider { safeOptions().isValid() }
        val before = store.snapshot()
        val mutated = state.observeLocal(before.entries, selfNodeId, now, before.activeScopes)
        val pending = state.pendingLocalApply(before)
        var refreshed = false
        var appliedSettled = false
        if (pending.isNotEmpty()) {
            val applied = store.apply(pending, before)
            state.acknowledge(applied.after.entries, applied.settled)
            appliedSettled = applied.settled.isNotEmpty()
            refreshed = applied.updated + applied.deleted > 0
            for (id in applied.settled) {
                activeSession?.recordInboundRoomRowFingerprintLocked(id, applied.after.fingerprints[id])
            }
        }
        if (mutated > 0 || appliedSettled || state.observed != prevObserved) {
            backingJournal.write(state)
            val firstNewSeq = if (state.latestSeq > prevLatestSeq) prevLatestSeq + 1L else null
            recordExternalJournalMutationLocked(firstNewSeq)
        }
        return refreshed
    }

    // Must be called while holding journalLock.
    private fun recordExternalJournalMutationLocked(firstNewSeq: Long?) {
        journalVersion += 1L
        if (firstNewSeq != null) {
            activeSession?.onConcurrentInboundSeq(firstNewSeq)
        }
    }

    internal fun runWithOutboundSessionForTest(
        backing: LanSyncJournal.Store,
        delegate: LanSyncCoordinator.LocalStore,
        selfNodeId: String,
        block: (LanSyncJournal.Store, LanSyncCoordinator.LocalStore) -> Unit
    ) {
        val session = MergingJournalStore(backing, selfNodeId)
        val lockedStore = LockedLocalStore(delegate, session)
        synchronized(journalLock) {
            activeSession = session
        }
        try {
            block(session, lockedStore)
        } finally {
            synchronized(journalLock) {
                activeSession = null
            }
        }
    }

    private inner class LockedLocalStore(
        private val delegate: LanSyncCoordinator.LocalStore,
        private val session: MergingJournalStore
    ) : LanSyncCoordinator.LocalStore {
        override fun snapshot(): LanSyncCoordinator.Snapshot = synchronized(journalLock) {
            val snap = delegate.snapshot()
            session.captureDiskAtSnapshotLocked()
            snap
        }

        override fun apply(
            winners: List<LanHistoryEntry>,
            before: LanSyncCoordinator.Snapshot
        ): LanSyncCoordinator.Applied = synchronized(journalLock) {
            session.applyWinnersAtomicallyLocked(delegate, winners, before)
        }
    }

    /**
     * Journal wrapper for an outbound sync session. Acquires [journalLock] only around local
     * Room/disk operations, keeps Room + journal commits atomic on remote apply, and merges with
     * any concurrent inbound writes so neither inbound records nor peer cursors are lost.
     */
    private inner class MergingJournalStore(
        private val backing: LanSyncJournal.Store,
        private val selfNodeId: String
    ) : LanSyncJournal.TransactionalStore {
        private var baseVersion: Long = -1L
        private var baseEpoch: String = ""
        private var baseChanges: Map<String, LanSyncJournal.StoredChange> = emptyMap()
        private var baseObserved: MutableMap<String, String> = HashMap()
        private var basePendingApply: MutableSet<String> = HashSet()
        private var observedAtLastSnapshot: Map<String, String> = emptyMap()
        private var changesAtLastSnapshot: Map<String, LanSyncJournal.StoredChange> = emptyMap()
        private val inboundAppliedRoomRowFp = HashMap<String, String?>()
        private var minInboundSeqForSession: Long = Long.MAX_VALUE

        @Volatile
        private var currentTargetNodeId: String = ""

        override fun <T> runAtomic(block: () -> T): T = synchronized(journalLock) {
            block()
        }

        fun setCurrentTargetNodeId(nodeId: String) {
            currentTargetNodeId = nodeId
        }

        // Must be called while holding journalLock.
        fun onConcurrentInboundSeq(firstNewSeq: Long) {
            if (firstNewSeq < minInboundSeqForSession) {
                minInboundSeqForSession = firstNewSeq
            }
        }

        // Must be called while holding journalLock.
        fun recordInboundRoomRowFingerprintLocked(id: String, rowFingerprint: String?) {
            inboundAppliedRoomRowFp[id] = rowFingerprint
        }

        // Must be called while holding journalLock right after delegate.snapshot().
        fun captureDiskAtSnapshotLocked() {
            // Only track inbound Room mutations occurring strictly after this snapshot().
            inboundAppliedRoomRowFp.clear()
            if (journalVersion == baseVersion) {
                observedAtLastSnapshot = HashMap(baseObserved)
                changesAtLastSnapshot = HashMap(baseChanges)
            } else {
                val disk = backing.read()
                observedAtLastSnapshot = HashMap(disk.observed)
                changesAtLastSnapshot = HashMap(disk.changes)
            }
        }

        // Must be called while holding journalLock.
        fun applyWinnersAtomicallyLocked(
            delegate: LanSyncCoordinator.LocalStore,
            winners: List<LanHistoryEntry>,
            before: LanSyncCoordinator.Snapshot
        ): LanSyncCoordinator.Applied {
            val disk = backing.read()
            val filtered = ArrayList<LanHistoryEntry>(winners.size)
            for (entry in winners) {
                val id = entry.id()
                val diskChange = disk.changes[id]
                val cmp = if (diskChange == null) 1 else LanHistoryEntry.compare(entry, diskChange.entry)
                val needsLocalApply = cmp == 0 && (
                    id in disk.pendingApply ||
                        (!entry.deleted && !before.entries.containsKey(id)) ||
                        (entry.deleted && before.entries.containsKey(id))
                    )
                if (cmp > 0 || needsLocalApply) {
                    filtered.add(entry)
                }
            }
            if (filtered.isEmpty()) {
                return LanSyncCoordinator.Applied(delegate.snapshot(), emptySet(), 0, 0, 0)
            }

            val effectiveFingerprints = HashMap(before.fingerprints)
            for (entry in filtered) {
                val id = entry.id()
                if (inboundAppliedRoomRowFp.containsKey(id)) {
                    val inboundRowFp = inboundAppliedRoomRowFp[id]
                    if (inboundRowFp == null) {
                        effectiveFingerprints.remove(id)
                    } else {
                        effectiveFingerprints[id] = inboundRowFp
                    }
                }
            }
            val effectiveBefore = LanSyncCoordinator.Snapshot(before.entries, effectiveFingerprints, before.activeScopes)
            val applied = delegate.apply(filtered, effectiveBefore)

            // Atomically commit applied winners + observed entries before releasing journalLock so
            // inbound handlers never observe Room ahead of the journal and synthesize fake local edits.
            val originNodeId = currentTargetNodeId.ifEmpty { selfNodeId }
            val committedWinners = disk.applyRemoteWinning(filtered, originNodeId, clock())
            disk.acknowledge(applied.after.entries, applied.settled)
            if (committedWinners.isNotEmpty() || applied.settled.isNotEmpty()) {
                backing.write(disk)
                journalVersion += 1L
                for (id in applied.settled) {
                    val settledFp = disk.observed[id]
                    if (settledFp == null) {
                        baseObserved.remove(id)
                    } else {
                        baseObserved[id] = settledFp
                    }
                    basePendingApply.remove(id)
                    inboundAppliedRoomRowFp.remove(id)
                }
            }
            return applied
        }

        override fun read(): LanSyncJournal.State = synchronized(journalLock) {
            val state = backing.read()
            baseVersion = journalVersion
            baseEpoch = state.epoch
            baseChanges = HashMap(state.changes)
            baseObserved = HashMap(state.observed)
            basePendingApply = HashSet(state.pendingApply)
            observedAtLastSnapshot = HashMap(state.observed)
            changesAtLastSnapshot = HashMap(state.changes)
            inboundAppliedRoomRowFp.clear()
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
                basePendingApply = HashSet(state.pendingApply)
                return
            }

            val disk = backing.read()
            val mergedChanges = LinkedHashMap(disk.changes)
            var mergedSeq = maxOf(disk.latestSeq, state.latestSeq)
            var mergedClock = maxOf(disk.clock, state.clock)
            val droppedIds = HashSet<String>()
            val outChangeWonIds = HashSet<String>()

            for ((id, outChange) in state.changes.entries.sortedBy { it.value.seq }) {
                val diskChange = mergedChanges[id]
                if (isRedundantLocalReobservation(id, outChange, disk)) {
                    droppedIds.add(id)
                    continue
                }
                if (diskChange == null) {
                    if (baseChanges[id] == outChange) {
                        // Entry existed before outbound started and was pruned on disk concurrently.
                        droppedIds.add(id)
                        continue
                    }
                    mergedSeq += 1L
                    mergedChanges[id] = LanSyncJournal.StoredChange(mergedSeq, outChange.entry, outChange.originNodeId)
                    mergedClock = maxOf(mergedClock, outChange.entry.revision)
                    outChangeWonIds.add(id)
                } else if (LanHistoryEntry.compare(outChange.entry, diskChange.entry) > 0) {
                    mergedSeq += 1L
                    mergedChanges[id] = LanSyncJournal.StoredChange(mergedSeq, outChange.entry, outChange.originNodeId)
                    mergedClock = maxOf(mergedClock, outChange.entry.revision)
                    outChangeWonIds.add(id)
                }
            }

            val mergedObserved = LinkedHashMap(disk.observed)
            val allObservedIds = HashSet<String>(baseObserved.size + state.observed.size)
            allObservedIds.addAll(baseObserved.keys)
            allObservedIds.addAll(state.observed.keys)
            for (id in allObservedIds) {
                if (id in droppedIds) continue
                val baseFp = baseObserved[id]
                val diskFp = disk.observed[id]
                val outFp = state.observed[id]
                val shouldApplyOutFp = (id in outChangeWonIds && outFp != baseFp) ||
                    (diskFp == baseFp && disk.changes[id] == baseChanges[id] && outFp != baseFp)
                if (shouldApplyOutFp) {
                    if (outFp == null) mergedObserved.remove(id) else mergedObserved[id] = outFp
                }
            }

            val mergedPendingApply = LinkedHashSet(disk.pendingApply)
            val allPendingIds = HashSet<String>(basePendingApply.size + state.pendingApply.size + outChangeWonIds.size)
            allPendingIds.addAll(basePendingApply)
            allPendingIds.addAll(state.pendingApply)
            allPendingIds.addAll(outChangeWonIds)
            for (id in allPendingIds) {
                if (id in droppedIds || !mergedChanges.containsKey(id)) {
                    mergedPendingApply.remove(id)
                    continue
                }
                val inBase = id in basePendingApply
                val inDisk = id in disk.pendingApply
                val inOut = id in state.pendingApply
                val shouldApplyOut = (id in outChangeWonIds) ||
                    (inDisk == inBase && disk.changes[id] == baseChanges[id] && inOut != inBase)
                if (shouldApplyOut) {
                    if (inOut) mergedPendingApply.add(id) else mergedPendingApply.remove(id)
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
                peers = mergedPeers,
                pendingApply = mergedPendingApply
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
            state.pendingApply.clear()
            state.pendingApply.addAll(merged.pendingApply)

            journalVersion += 1L
            baseVersion = journalVersion
            baseEpoch = merged.epoch
            baseChanges = HashMap(merged.changes)
            baseObserved = HashMap(merged.observed)
            basePendingApply = HashSet(merged.pendingApply)
        }

        private fun isRedundantLocalReobservation(
            id: String,
            outChange: LanSyncJournal.StoredChange,
            disk: LanSyncJournal.State
        ): Boolean {
            if (outChange.originNodeId != selfNodeId) return false
            val baseFp = baseObserved[id]
            val diskFp = disk.observed[id]
            val snapFp = observedAtLastSnapshot[id]
            if (!outChange.entry.deleted) {
                val fp = outChange.entry.fingerprint()
                // Inbound push (even followed by a second inbound push) wrote this exact row before snapshot().
                val matchedAtSnapshot = snapFp != baseFp && snapFp == fp && changesAtLastSnapshot.containsKey(id)
                val matchedOnDisk = diskFp != baseFp && diskFp == fp && disk.changes.containsKey(id)
                return matchedAtSnapshot || matchedOnDisk
            }
            val tombAtSnapshot = snapFp == null && baseFp != null && changesAtLastSnapshot[id]?.entry?.deleted == true
            val tombOnDisk = diskFp == null && baseFp != null && disk.changes[id]?.entry?.deleted == true
            return tombAtSnapshot || tombOnDisk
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
            code == LanSyncCoordinator.CODE_RATE_LIMITED ||
            code == LanSyncCoordinator.CODE_SYNC_CANCELED ||
            code == LanSyncCoordinator.CODE_TOKEN_REQUIRED ||
            code == LanSyncSettings.CODE_INVALID_TOKEN ||
            code == LanSyncCoordinator.CODE_LOCAL_STORE_ERROR

    private fun hasWanConfiguredRelay(options: LanSyncSettings.Options): Boolean {
        val relay = options.relayUrl.trim()
        return relay.isNotEmpty() && !LanSyncSettings.isLocalRelayUrl(relay)
    }

    private fun canAutoSyncOnCurrentNetwork(options: LanSyncSettings.Options): Boolean =
        if (hasWanConfiguredRelay(options)) isNetworkConnected() else isLanConnected()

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
        private const val EMPTY_RELAY_RESCAN_COOLDOWN_MS = LanSyncSchedulePolicy.RELAY_COOLDOWN_MS
        private const val MAX_NAME_LENGTH = 256
        private const val MAX_CONFLICT_RETRIES = 2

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
            isNetworkConnected = ::defaultIsNetworkConnected,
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

        internal fun isLanTransport(
            hasWifi: Boolean,
            hasEthernet: Boolean,
            hasCellular: Boolean,
            hasVpn: Boolean
        ): Boolean {
            if (hasWifi || hasEthernet) return true
            if (hasCellular || hasVpn) return false
            return false
        }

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
            return isLanTransport(
                hasWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                hasEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                hasCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                hasVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            )
        }

        private fun defaultIsNetworkConnected(): Boolean {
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
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
    }
}
