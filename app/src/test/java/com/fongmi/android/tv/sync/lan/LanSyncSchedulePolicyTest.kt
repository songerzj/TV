package com.fongmi.android.tv.sync.lan

import com.fongmi.android.tv.server.process.LanSyncProcess
import com.google.gson.JsonObject
import fi.iki.elonen.NanoHTTPD
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class LanSyncSchedulePolicyTest {

    private val testScope = "a".repeat(64)
    private val testToken = "secret123456"
    private val testGroupHash = LanSyncProtocol.groupHash(testToken)

    @Test
    fun playbackProgressThrottlesTo60SecondsWhileExitUsesShortDebounce() {
        val policy = LanSyncSchedulePolicy()
        assertEquals(0L, policy.playbackTickDelayMs(100_000L))
        policy.markPlaybackTickScheduled(100_000L)
        assertNull(policy.playbackTickDelayMs(130_000L))
        assertEquals(0L, policy.playbackTickDelayMs(160_000L))
        assertEquals(1500L, policy.exitDebounceMs())
    }

    @Test
    fun exponentialBackoffCapsAt5MinutesAndResetsOnForegroundOrSuccess() {
        val policy = LanSyncSchedulePolicy()
        assertEquals(15_000L, policy.recordFailure(1_000L))
        assertEquals(30_000L, policy.recordFailure(20_000L))
        assertEquals(60_000L, policy.recordFailure(60_000L))
        assertEquals(120_000L, policy.recordFailure(130_000L))
        assertEquals(300_000L, policy.recordFailure(260_000L))
        assertEquals(300_000L, policy.recordFailure(600_000L))
        assertFalse(policy.canAutoSync(601_000L))
        policy.resetBackoff()
        assertTrue(policy.canAutoSync(601_000L))
    }

    @Test
    fun relayCooldownSkipsUnreachableRelayBrieflyThenReprobes() {
        val policy = LanSyncSchedulePolicy()
        policy.markRelayUnreachable(10_000L)
        assertTrue(policy.isRelayInCooldown(25_000L))
        assertFalse(policy.isRelayInCooldown(40_001L))
    }

    @Test
    fun debounceConstantsForegroundThrottleAndSuccessResetBehaveAsSpecified() {
        val policy = LanSyncSchedulePolicy()
        assertEquals(1500L, policy.exitDebounceMs())
        assertEquals(2000L, policy.saveDebounceMs())
        assertEquals(1500L, policy.deleteDebounceMs())

        assertTrue(policy.canTriggerForeground(10_000L))
        policy.markForegroundTriggered(10_000L)
        assertFalse(policy.canTriggerForeground(14_999L))
        assertTrue(policy.canTriggerForeground(15_000L))

        policy.markRelayUnreachable(20_000L)
        policy.recordFailure(20_000L)
        assertFalse(policy.canAutoSync(25_000L))
        policy.recordSuccess()
        assertTrue(policy.canAutoSync(25_000L))
        // P2P success resets backoff without clearing active relay cooldown.
        assertTrue(policy.isRelayInCooldown(25_000L))

        policy.clearRelayCooldown()
        assertFalse(policy.isRelayInCooldown(25_000L))
    }

    @Test
    fun backwardWallClockJumpClearsBackoffAndRelayCooldownImmediately() {
        val policy = LanSyncSchedulePolicy()
        policy.recordFailure(1_000_000L)
        policy.markRelayUnreachable(1_000_000L)
        assertFalse(policy.canAutoSync(1_005_000L))
        assertTrue(policy.isRelayInCooldown(1_005_000L))

        // Wall clock jumps backward (e.g. NTP adjustment).
        assertTrue(policy.canAutoSync(999_000L))
        assertFalse(policy.isRelayInCooldown(999_000L))

        // Both stay cleared even when time advances slightly back toward the old timestamp.
        assertTrue(policy.canAutoSync(1_002_000L))
        assertFalse(policy.isRelayInCooldown(1_002_000L))
    }

    @Test
    fun supersededSyncDoesNotStompStatusCachedRelayOrBackoffAfterSettingsChanged() {
        val now = AtomicLong(500_000L)
        val relayUrl = "http://192.168.1.50:9979"
        val relay = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken)
        val cachedRelay = AtomicReference("")
        val recordedSuccess = AtomicReference<LanSyncCoordinator.SyncOutcome?>()
        val recordedErrors = CopyOnWriteArrayList<String>()
        val policy = LanSyncSchedulePolicy()
        val localStore = InMemoryLocalStore().apply {
            put(sampleEntry("site@@@superseded", rev = 2000L, position = 100L, device = "node-tv"))
        }
        val journal = InMemoryJournalStore()
        val managerRef = AtomicReference<LanSyncManager>()

        // Case A: Superseded manual sync finishes cleanly on the wire after onSettingsChanged() fired mid-flight.
        val managerA = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken),
            nodeId = "node-tv",
            cachedRelayProvider = { cachedRelay.get() },
            updateCachedRelay = { cachedRelay.set(it) },
            recordSuccess = { outcome, _ -> recordedSuccess.set(outcome) },
            recordError = { code, _ -> recordedErrors.add(code) },
            localStore = localStore,
            journal = journal,
            scanner = { _, _, _ ->
                listOf(
                    LanSyncDiscovery.DiscoveredNode(
                        baseUrl = relayUrl,
                        nodeId = "node-relay",
                        role = LanSyncCoordinator.ROLE_RELAY,
                        name = "Home-PC",
                        deviceType = "relay",
                        authRequired = true,
                        groupHash = testGroupHash,
                        seenAtMs = now.get()
                    )
                )
            },
            clientFactory = { _, _ ->
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String): LanSyncProtocol.NodeInfo = relay.info()

                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String): LanSyncProtocol.ChangesPage =
                        relay.pull(since, limit, token)

                    override fun push(
                        baseUrl: String,
                        request: LanSyncProtocol.PushRequest,
                        token: String
                    ): LanSyncProtocol.PushResponse {
                        val response = relay.push(request, token)
                        // Simulate settings changing right as the final HTTP push returns a valid outcome.
                        managerRef.get().onSettingsChanged()
                        Thread.interrupted()
                        return response
                    }
                }
            },
            clock = { now.get() },
            policy = policy
        )
        managerRef.set(managerA)

        val latchA = CountDownLatch(1)
        val resultA = AtomicReference<LanSyncManager.SyncResult?>()
        managerA.syncNow { res ->
            resultA.set(res)
            latchA.countDown()
        }
        assertTrue(latchA.await(5, TimeUnit.SECONDS))
        assertNotNull(resultA.get())
        assertFalse(resultA.get()!!.success)
        assertEquals(LanSyncCoordinator.CODE_SYNC_CANCELED, resultA.get()!!.errorCode)
        assertNull("Superseded run must not record success status", recordedSuccess.get())
        assertEquals("Superseded run must not write cachedRelayUrl", "", cachedRelay.get())
        assertTrue("Superseded run must not record error status", recordedErrors.isEmpty())

        // Case B: Superseded auto sync fails after onSettingsChanged() -> must not record error or backoff/cooldown.
        val managerBRef = AtomicReference<LanSyncManager>()
        val failLatch = CountDownLatch(1)
        val managerB = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = relayUrl, token = testToken, allowP2pFallback = false),
            nodeId = "node-tv",
            recordError = { code, _ -> recordedErrors.add(code) },
            localStore = InMemoryLocalStore(),
            journal = InMemoryJournalStore(),
            clientFactory = { _, _ ->
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String): LanSyncProtocol.NodeInfo {
                        managerBRef.get().onSettingsChanged()
                        failLatch.countDown()
                        throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_AUTH_MISMATCH)
                    }

                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String) =
                        throw AssertionError("unexpected pull")

                    override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String) =
                        throw AssertionError("unexpected push")
                }
            },
            clock = { now.get() },
            policy = policy
        )
        managerBRef.set(managerB)

        managerB.onAppForeground()
        assertTrue(failLatch.await(5, TimeUnit.SECONDS))
        // Wait for worker to finish unwinding.
        val waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (managerB.isRunning() && System.nanoTime() < waitUntil) {
            Thread.sleep(10)
        }
        assertFalse(managerB.isRunning())
        assertTrue("Superseded failed auto sync must not record error", recordedErrors.isEmpty())
        assertTrue("Superseded failed auto sync must not arm backoff", policy.canAutoSync(now.get() + 1000L))
        assertFalse("Superseded failed auto sync must not arm relay cooldown", policy.isRelayInCooldown(now.get() + 1000L))
    }

    @Test
    fun syncNowImmediatelyAfterSettingsChangedQueuesCleanlyInsteadOfSyncBusy() {
        val now = AtomicLong(600_000L)
        val oldRelayUrl = "http://192.168.1.10:9979"
        val newRelayUrl = "http://192.168.1.20:9979"
        val newRelay = FakeRemoteNode("node-new-relay", "New-PC", LanSyncCoordinator.ROLE_RELAY, testToken)
        val optionsRef = AtomicReference(
            LanSyncSettings.Options(enabled = true, relayUrl = oldRelayUrl, token = testToken)
        )
        val enteredOldRun = CountDownLatch(1)
        val releaseOldRun = CountDownLatch(1)

        val manager = createManager(
            optionsProvider = { optionsRef.get() },
            nodeId = "node-tv",
            localStore = InMemoryLocalStore(),
            journal = InMemoryJournalStore(),
            clientFactory = { _, _ ->
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String): LanSyncProtocol.NodeInfo {
                        if (baseUrl == oldRelayUrl) {
                            enteredOldRun.countDown()
                            // Stay blocked unwinding even after interruption until test releases.
                            var released = false
                            while (!released) {
                                released = try {
                                    releaseOldRun.await(20, TimeUnit.MILLISECONDS)
                                } catch (_: InterruptedException) {
                                    false
                                }
                            }
                            throw IOException("old relay aborted")
                        }
                        return newRelay.info()
                    }

                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String) =
                        newRelay.pull(since, limit, token)

                    override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String) =
                        newRelay.push(request, token)
                }
            },
            clock = { now.get() }
        )

        val firstDone = CountDownLatch(1)
        val firstResult = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res ->
            firstResult.set(res)
            firstDone.countDown()
        }
        assertTrue(enteredOldRun.await(5, TimeUnit.SECONDS))
        assertTrue(manager.isRunning())

        // User edits settings and immediately hits "Sync now" while the canceled run is still unwinding.
        optionsRef.set(LanSyncSettings.Options(enabled = true, relayUrl = newRelayUrl, token = testToken))
        manager.onSettingsChanged()

        val secondDone = CountDownLatch(1)
        val secondResult = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res ->
            secondResult.set(res)
            secondDone.countDown()
        }
        assertTrue("running must stay true while queued run is pending", manager.isRunning())
        assertNull("second sync must be queued, not synchronously rejected as SYNC_BUSY", secondResult.get())

        // A third syncNow while the live second run is queued/active MUST still reject with SYNC_BUSY.
        val thirdResult = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res -> thirdResult.set(res) }
        assertNotNull(thirdResult.get())
        assertFalse(thirdResult.get()!!.success)
        assertEquals(LanSyncManager.CODE_SYNC_BUSY, thirdResult.get()!!.errorCode)

        // Unblock the old run; it must cancel cleanly and allow the queued manual sync to succeed.
        releaseOldRun.countDown()
        assertTrue(firstDone.await(5, TimeUnit.SECONDS))
        assertTrue(secondDone.await(5, TimeUnit.SECONDS))
        assertFalse(firstResult.get()!!.success)
        assertEquals(LanSyncCoordinator.CODE_SYNC_CANCELED, firstResult.get()!!.errorCode)
        assertTrue(secondResult.get()!!.success)
        assertEquals(LanSyncCoordinator.Mode.RELAY, secondResult.get()!!.mode)
        assertEquals("New-PC", secondResult.get()!!.targetName)
        assertFalse(manager.isRunning())
    }

    @Test
    fun autoSyncSkipsSilentlyOnCellularWithoutBackoffOrErrorStatus() {
        val now = AtomicLong(100_000L)
        val errorCodes = CopyOnWriteArrayList<String>()
        val clientCalls = AtomicInteger(0)
        val localStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val policy = LanSyncSchedulePolicy()
        val isLan = AtomicBoolean(false)

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "http://192.168.1.10:9979", token = testToken),
            nodeId = "node-mobile",
            localStore = localStore,
            journal = journal,
            clientFactory = { _, _ ->
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String): LanSyncProtocol.NodeInfo {
                        clientCalls.incrementAndGet()
                        throw IOException("should not connect")
                    }

                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String) =
                        throw IOException("should not connect")

                    override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String) =
                        throw IOException("should not connect")
                }
            },
            isLanConnected = { isLan.get() },
            recordError = { code, _ -> errorCodes.add(code) },
            clock = { now.get() },
            policy = policy
        )

        manager.onAppForeground()
        waitIdle(manager)

        assertEquals(0, clientCalls.get())
        assertTrue(errorCodes.isEmpty())
        assertTrue(policy.canAutoSync(now.get()))
    }

    @Test
    fun manualSyncNowBypassesCooldownBackoffAndCellularCheckAndCachesDiscoveredRelay() {
        val now = AtomicLong(100_000L)
        val cachedRelay = AtomicReference("")
        val recordedSuccess = AtomicReference<LanSyncCoordinator.SyncOutcome?>()
        val refreshCount = AtomicInteger(0)
        val relayEntry = sampleEntry("site@@@relay1", rev = 5000L, device = "node-other")
        val relay = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken).apply {
            seed(relayEntry)
        }
        val relayUrl = "http://192.168.1.20:9979"
        val localStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val policy = LanSyncSchedulePolicy().apply {
            recordFailure(now.get())
            markRelayUnreachable(now.get())
        }
        assertFalse(policy.canAutoSync(now.get() + 1_000L))
        assertTrue(policy.isRelayInCooldown(now.get() + 1_000L))

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken),
            nodeId = "node-tv",
            cachedRelayProvider = { cachedRelay.get() },
            updateCachedRelay = { cachedRelay.set(it) },
            recordSuccess = { outcome, _ -> recordedSuccess.set(outcome) },
            localStore = localStore,
            journal = journal,
            clientFactory = { _, _ -> RoutingRemoteClient(mapOf(relayUrl to relay)) },
            scanner = { _, _, _ ->
                listOf(
                    LanSyncDiscovery.DiscoveredNode(
                        baseUrl = relayUrl,
                        nodeId = "node-relay",
                        role = LanSyncCoordinator.ROLE_RELAY,
                        name = "Home-PC",
                        deviceType = "relay",
                        authRequired = true,
                        groupHash = testGroupHash,
                        seenAtMs = now.get()
                    )
                )
            },
            isLanConnected = { false },
            onHistoryRefreshed = { refreshCount.incrementAndGet() },
            clock = { now.get() },
            policy = policy
        )

        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res ->
            resultRef.set(res)
            latch.countDown()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))

        val res = resultRef.get()
        assertNotNull(res)
        assertTrue(res!!.success)
        assertEquals(LanSyncCoordinator.Mode.RELAY, res.mode)
        assertEquals("Home-PC", res.targetName)
        assertEquals(1, res.updated)
        assertEquals(0, res.deleted)
        assertEquals("", res.errorCode)
        assertEquals(relayUrl, cachedRelay.get())
        assertEquals(1, refreshCount.get())
        assertNotNull(recordedSuccess.get())
        assertTrue(policy.canAutoSync(now.get()))
        assertFalse(policy.isRelayInCooldown(now.get()))
    }

    @Test
    fun unreachableRelayMarksCooldownAndFallsBackToP2pThenReprobesAfterCooldown() {
        val now = AtomicLong(100_000L)
        val relayUrl = "http://192.168.1.10:9979"
        val peerUrl = "http://192.168.1.30:9978"
        val relayOnline = AtomicBoolean(false)
        val relayAttempts = AtomicInteger(0)
        val relayNode = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken)
        val peerNode = FakeRemoteNode("node-bedroom", "Bedroom-TV", LanSyncCoordinator.ROLE_PEER, testToken).apply {
            seed(sampleEntry("site@@@p2p1", rev = 4000L, device = "node-bedroom"))
        }
        val localStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val policy = LanSyncSchedulePolicy()
        val outcomes = CopyOnWriteArrayList<LanSyncCoordinator.SyncOutcome>()

        val manager = createManager(
            options = LanSyncSettings.Options(
                enabled = true,
                relayUrl = relayUrl,
                token = testToken,
                allowP2pFallback = true
            ),
            nodeId = "node-living",
            recordSuccess = { outcome, _ -> outcomes.add(outcome) },
            localStore = localStore,
            journal = journal,
            clientFactory = { _, _ ->
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String): LanSyncProtocol.NodeInfo {
                        if (baseUrl == relayUrl) {
                            relayAttempts.incrementAndGet()
                            if (!relayOnline.get()) throw IOException("relay offline")
                            return relayNode.info()
                        }
                        if (baseUrl == peerUrl) return peerNode.info()
                        throw IOException("unknown $baseUrl")
                    }

                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String): LanSyncProtocol.ChangesPage {
                        return if (baseUrl == relayUrl) relayNode.pull(since, limit, token)
                        else peerNode.pull(since, limit, token)
                    }

                    override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String): LanSyncProtocol.PushResponse {
                        return if (baseUrl == relayUrl) relayNode.push(request, token)
                        else peerNode.push(request, token)
                    }
                }
            },
            scanner = { _, _, _ ->
                listOf(
                    LanSyncDiscovery.DiscoveredNode(
                        baseUrl = peerUrl,
                        nodeId = "node-bedroom",
                        role = LanSyncCoordinator.ROLE_PEER,
                        name = "Bedroom-TV",
                        deviceType = "tv",
                        authRequired = true,
                        groupHash = testGroupHash,
                        seenAtMs = now.get()
                    )
                )
            },
            clock = { now.get() },
            policy = policy
        )

        // Pass 1: relay unreachable -> marks cooldown -> falls back to P2P peer
        manager.onHistoryScreenResumed()
        waitIdle(manager)
        assertEquals(1, relayAttempts.get())
        assertEquals(1, outcomes.size)
        assertEquals(LanSyncCoordinator.Mode.P2P, outcomes[0].mode)
        assertEquals(1, outcomes[0].updated)
        assertTrue(policy.isRelayInCooldown(now.get() + 10_000L))

        // Pass 2 (within 30s cooldown): skips relay completely, goes straight to P2P
        now.addAndGet(10_000L)
        peerNode.seed(sampleEntry("site@@@p2p2", rev = 5000L, device = "node-bedroom"))
        manager.onHistoryScreenResumed()
        waitIdle(manager)
        assertEquals(1, relayAttempts.get()) // Relay was skipped during cooldown
        assertEquals(2, outcomes.size)
        assertEquals(LanSyncCoordinator.Mode.P2P, outcomes[1].mode)
        assertEquals(1, outcomes[1].updated)

        // Pass 3 (after 30s cooldown expires, relay comes back online): switches back to relay & pushes P2P entries!
        now.addAndGet(25_000L)
        relayOnline.set(true)
        manager.onHistoryScreenResumed()
        waitIdle(manager)
        assertEquals(2, relayAttempts.get())
        assertEquals(3, outcomes.size)
        assertEquals(LanSyncCoordinator.Mode.RELAY, outcomes[2].mode)
        assertEquals(2, outcomes[2].pushed)
        assertFalse(policy.isRelayInCooldown(now.get()))
    }

    @Test
    fun relayAuthMismatchFailsFastWithoutP2pFallbackOrRelayCooldown() {
        val now = AtomicLong(100_000L)
        val relayUrl = "http://192.168.1.10:9979"
        val peerUrl = "http://192.168.1.30:9978"
        val peerTouched = AtomicBoolean(false)
        val relayNode = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, "different-password")
        val localStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val policy = LanSyncSchedulePolicy()
        val errors = CopyOnWriteArrayList<String>()

        val manager = createManager(
            options = LanSyncSettings.Options(
                enabled = true,
                relayUrl = relayUrl,
                token = testToken,
                allowP2pFallback = true
            ),
            nodeId = "node-living",
            recordError = { code, _ -> errors.add(code) },
            localStore = localStore,
            journal = journal,
            clientFactory = { _, _ ->
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String): LanSyncProtocol.NodeInfo {
                        if (baseUrl == relayUrl) return relayNode.info()
                        peerTouched.set(true)
                        throw IOException("peer must not be contacted on auth mismatch")
                    }

                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String) =
                        throw IOException("unexpected")

                    override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String) =
                        throw IOException("unexpected")
                }
            },
            scanner = { _, _, _ ->
                listOf(
                    LanSyncDiscovery.DiscoveredNode(
                        baseUrl = peerUrl,
                        nodeId = "node-bedroom",
                        role = LanSyncCoordinator.ROLE_PEER,
                        name = "Bedroom-TV",
                        deviceType = "tv",
                        authRequired = true,
                        groupHash = testGroupHash,
                        seenAtMs = now.get()
                    )
                )
            },
            clock = { now.get() },
            policy = policy
        )

        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res ->
            resultRef.set(res)
            latch.countDown()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))

        assertFalse(resultRef.get()!!.success)
        assertEquals(LanSyncCoordinator.CODE_AUTH_MISMATCH, resultRef.get()!!.errorCode)
        assertFalse(peerTouched.get())
        assertFalse(policy.isRelayInCooldown(now.get()))
        assertEquals(listOf(LanSyncCoordinator.CODE_AUTH_MISMATCH), errors)
    }

    @Test
    fun concurrentInboundReceivePushAndOutboundSyncNeverDeadlockOrLoseInboundEntries() {
        val now = AtomicLong(200_000L)
        val relayUrl = "http://192.168.1.10:9979"
        val relayEntry = sampleEntry("site@@@from-relay", rev = 2000L, device = "node-relay-peer")
        val inboundEntry = sampleEntry("site@@@from-inbound-peer", rev = 2500L, device = "node-phone")
        val localEntry = sampleEntry("site@@@local-initial", rev = 1000L, device = "node-tv")

        val relayNode = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken).apply {
            seed(relayEntry)
        }
        val localStore = InMemoryLocalStore().apply { put(localEntry) }
        val journal = InMemoryJournalStore()
        val refreshes = AtomicInteger(0)
        val inFlightPullLatch = CountDownLatch(1)
        val allowPullToFinish = CountDownLatch(1)
        val shouldBlockPull = AtomicBoolean(true)

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = relayUrl, token = testToken),
            nodeId = "node-tv",
            localStore = localStore,
            journal = journal,
            clientFactory = { _, _ ->
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String): LanSyncProtocol.NodeInfo = relayNode.info()

                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String): LanSyncProtocol.ChangesPage {
                        if (shouldBlockPull.compareAndSet(true, false)) {
                            inFlightPullLatch.countDown()
                            assertTrue("Timed out waiting for inbound push", allowPullToFinish.await(5, TimeUnit.SECONDS))
                        }
                        return relayNode.pull(since, limit, token)
                    }

                    override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String): LanSyncProtocol.PushResponse =
                        relayNode.push(request, token)
                }
            },
            onHistoryRefreshed = { refreshes.incrementAndGet() },
            clock = { now.get() }
        )

        // Start outbound sync to relay; it will pause inside pull() while holding NO journal lock.
        val firstSyncDone = CountDownLatch(1)
        val firstResult = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res ->
            firstResult.set(res)
            firstSyncDone.countDown()
        }
        assertTrue("Outbound sync did not enter pull()", inFlightPullLatch.await(5, TimeUnit.SECONDS))

        // While outbound sync is mid-HTTP-call, inbound P2P receivePush arrives on Nano thread!
        val handler = manager.asServerHandler()
        val pushResponse = handler.receivePush(
            LanSyncProtocol.PushRequest(
                protocol = LanSyncProtocol.PROTOCOL,
                fromNodeId = "node-phone",
                entries = listOf(inboundEntry)
            )
        )
        assertEquals(1, pushResponse.accepted)
        assertEquals(0, pushResponse.ignored)

        // Release outbound pull and wait for outbound sync to finish.
        allowPullToFinish.countDown()
        assertTrue(firstSyncDone.await(5, TimeUnit.SECONDS))
        assertTrue(firstResult.get()!!.success)

        // Verify BOTH the inbound entry AND the relay entry survived in Room AND Journal!
        val finalSnapshot = localStore.snapshot()
        assertTrue(finalSnapshot.entries.containsKey(inboundEntry.id()))
        assertTrue(finalSnapshot.entries.containsKey(relayEntry.id()))
        assertTrue(finalSnapshot.entries.containsKey(localEntry.id()))

        val persistedJournal = journal.read()
        assertTrue(persistedJournal.changes.containsKey(inboundEntry.id()))
        assertEquals("node-phone", persistedJournal.changes[inboundEntry.id()]!!.originNodeId)
        assertTrue(persistedJournal.changes.containsKey(relayEntry.id()))
        assertTrue(persistedJournal.changes.containsKey(localEntry.id()))
        assertTrue(refreshes.get() >= 2) // 1 from inbound push + 1 from outbound pull

        // Next sync with relay MUST forward the concurrent inboundEntry to relay!
        val secondSyncDone = CountDownLatch(1)
        val secondResult = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res ->
            secondResult.set(res)
            secondSyncDone.countDown()
        }
        assertTrue(secondSyncDone.await(5, TimeUnit.SECONDS))
        assertTrue(secondResult.get()!!.success)
        assertEquals(1, secondResult.get()!!.pushed)
        assertTrue(relayNode.hasEntry(inboundEntry.id()))
    }

    @Test
    fun simultaneousMutualP2pSyncBetweenTwoManagersOverLoopbackNanoNeverDeadlocks() {
        val now = AtomicLong(300_000L)
        val entryA = sampleEntry("site@@@from-a", rev = 3100L, device = "node-a")
        val entryB = sampleEntry("site@@@from-b", rev = 3200L, device = "node-b")

        val storeA = InMemoryLocalStore().apply { put(entryA) }
        val storeB = InMemoryLocalStore().apply { put(entryB) }
        val journalA = InMemoryJournalStore()
        val journalB = InMemoryJournalStore()

        val urlARef = AtomicReference("")
        val urlBRef = AtomicReference("")

        val managerA = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken, allowP2pFallback = true),
            nodeId = "node-a",
            localStore = storeA,
            journal = journalA,
            clientFactory = { connectMs, readMs -> LanSyncTransport(connectMs, readMs) },
            scanner = { _, _, _ ->
                listOf(
                    LanSyncDiscovery.DiscoveredNode(
                        baseUrl = urlBRef.get(),
                        nodeId = "node-b",
                        role = LanSyncCoordinator.ROLE_PEER,
                        name = "TV-B",
                        deviceType = "tv",
                        authRequired = true,
                        groupHash = testGroupHash,
                        seenAtMs = now.get()
                    )
                )
            },
            clock = { now.get() }
        )

        val managerB = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken, allowP2pFallback = true),
            nodeId = "node-b",
            localStore = storeB,
            journal = journalB,
            clientFactory = { connectMs, readMs -> LanSyncTransport(connectMs, readMs) },
            scanner = { _, _, _ ->
                listOf(
                    LanSyncDiscovery.DiscoveredNode(
                        baseUrl = urlARef.get(),
                        nodeId = "node-a",
                        role = LanSyncCoordinator.ROLE_PEER,
                        name = "TV-A",
                        deviceType = "tv",
                        authRequired = true,
                        groupHash = testGroupHash,
                        seenAtMs = now.get()
                    )
                )
            },
            clock = { now.get() }
        )

        val serverA = LoopbackLanSyncServer(managerA.asServerHandler())
        val serverB = LoopbackLanSyncServer(managerB.asServerHandler())
        serverA.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
        serverB.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
        try {
            urlARef.set("http://127.0.0.1:${serverA.listeningPort}")
            urlBRef.set("http://127.0.0.1:${serverB.listeningPort}")

            // Fire both A -> B and B -> A simultaneously.
            val startGate = CountDownLatch(1)
            val bothDone = CountDownLatch(2)
            val resA = AtomicReference<LanSyncManager.SyncResult?>()
            val resB = AtomicReference<LanSyncManager.SyncResult?>()

            val tA = Thread {
                startGate.await()
                managerA.syncNow { r ->
                    resA.set(r)
                    bothDone.countDown()
                }
            }
            val tB = Thread {
                startGate.await()
                managerB.syncNow { r ->
                    resB.set(r)
                    bothDone.countDown()
                }
            }
            tA.start()
            tB.start()
            startGate.countDown()

            assertTrue("Simultaneous A<->B sync deadlocked!", bothDone.await(10, TimeUnit.SECONDS))
            assertTrue(resA.get()!!.success)
            assertTrue(resB.get()!!.success)

            // Both devices must converge to having both A's and B's history entries.
            assertTrue(storeA.snapshot().entries.containsKey(entryA.id()))
            assertTrue(storeA.snapshot().entries.containsKey(entryB.id()))
            assertTrue(storeB.snapshot().entries.containsKey(entryA.id()))
            assertTrue(storeB.snapshot().entries.containsKey(entryB.id()))
        } finally {
            serverA.stop()
            serverB.stop()
        }
    }

    @Test
    fun inboundReceivePushProtectsNewerUnobservedLocalRoomProgress() {
        val now = AtomicLong(400_000L)
        val localNewer = sampleEntry("site@@@ep5", rev = 5000L, position = 1_800_000L, device = "")
        val remoteStale = sampleEntry("site@@@ep5", rev = 2000L, position = 600_000L, device = "node-phone")
        val localStore = InMemoryLocalStore().apply { put(localNewer) }
        val journal = InMemoryJournalStore()
        val refreshCount = AtomicInteger(0)

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken),
            nodeId = "node-tv",
            localStore = localStore,
            journal = journal,
            onHistoryRefreshed = { refreshCount.incrementAndGet() },
            clock = { now.get() }
        )

        val pushResponse = manager.asServerHandler().receivePush(
            LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-phone", listOf(remoteStale))
        )
        assertEquals(0, pushResponse.accepted)
        assertEquals(1, pushResponse.ignored)
        assertEquals(0, refreshCount.get())
        assertEquals(
            1_800_000L,
            localStore.snapshot().entries[localNewer.id()]!!.value.get("position").asLong
        )
    }

    @Test
    fun busyAutoSyncCoalescesIntoOneFollowUpPassAfterCompletion() {
        val now = AtomicLong(500_000L)
        val relayUrl = "http://192.168.1.10:9979"
        val relayNode = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken)
        val localStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val enteredFirst = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondPassDone = CountDownLatch(1)
        val infoCalls = AtomicInteger(0)

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = relayUrl, token = testToken),
            nodeId = "node-tv",
            localStore = localStore,
            journal = journal,
            clientFactory = { _, _ ->
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String): LanSyncProtocol.NodeInfo {
                        val call = infoCalls.incrementAndGet()
                        if (call == 1) {
                            enteredFirst.countDown()
                            assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                        }
                        return relayNode.info()
                    }

                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String) =
                        relayNode.pull(since, limit, token)

                    override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String) =
                        relayNode.push(request, token)
                }
            },
            recordSuccess = { _, _ ->
                if (infoCalls.get() >= 2) secondPassDone.countDown()
            },
            clock = { now.get() }
        )

        manager.onAppForeground()
        assertTrue(enteredFirst.await(5, TimeUnit.SECONDS))
        assertTrue(manager.isRunning())

        // Trigger multiple automatic events while busy -> must coalesce into ONE follow-up pass.
        localStore.put(sampleEntry("site@@@exit-save", rev = 500_500L))
        manager.onVodConfigLoaded()
        manager.onVodConfigLoaded()

        releaseFirst.countDown()
        assertTrue("Expected coalesced follow-up sync pass", secondPassDone.await(5, TimeUnit.SECONDS))
        waitIdle(manager)
        assertEquals(2, infoCalls.get())
        assertTrue(relayNode.hasEntry(sampleEntry("site@@@exit-save", rev = 500_500L).id()))
    }

    @Test
    fun responderLifecycleFollowsForegroundAndSettingsAndValidatesServerPort() {
        val optionsRef = AtomicReference(LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken))
        val serverRunning = AtomicBoolean(true)
        val serverPort = AtomicInteger(9978)
        val starts = AtomicInteger(0)
        val stops = AtomicInteger(0)
        val providerRef = AtomicReference<(() -> LanSyncProtocol.DiscoveryPacket?)?>()

        val fakeResponder = object : LanSyncManager.ResponderHandle {
            private var running = false
            override fun isRunning(): Boolean = running
            override fun start(): Boolean {
                running = true
                starts.incrementAndGet()
                return true
            }

            override fun stop() {
                if (running) {
                    running = false
                    stops.incrementAndGet()
                }
            }
        }

        val manager = createManager(
            optionsProvider = { optionsRef.get() },
            nodeId = "node-tv",
            localStore = InMemoryLocalStore(),
            journal = InMemoryJournalStore(),
            responderFactory = { _, provider ->
                providerRef.set(provider)
                fakeResponder
            },
            isServerRunning = { serverRunning.get() },
            serverPort = { serverPort.get() },
            deviceTypeProvider = { 0 },
            deviceNameProvider = { "Living-TV" },
            isLanConnected = { false }
        )

        assertEquals(0, starts.get())
        manager.onAppForeground()
        assertEquals(1, starts.get())
        assertTrue(fakeResponder.isRunning())

        val packet = providerRef.get()!!.invoke()
        assertNotNull(packet)
        assertEquals(LanSyncCoordinator.ROLE_PEER, packet!!.role)
        assertEquals("tv", packet.deviceType)
        assertEquals("Living-TV", packet.name)
        assertEquals(9978, packet.httpPort)
        assertTrue(packet.authRequired)
        assertEquals(testGroupHash, packet.groupHash)

        // When server is stopped or port invalid, provider returns null.
        serverRunning.set(false)
        assertNull(providerRef.get()!!.invoke())
        serverRunning.set(true)
        serverPort.set(0)
        assertNull(providerRef.get()!!.invoke())
        serverPort.set(9978)
        assertNotNull(providerRef.get()!!.invoke())

        // Disable via settings -> responder stops immediately.
        optionsRef.set(LanSyncSettings.Options(enabled = false, relayUrl = "", token = testToken))
        manager.onSettingsChanged()
        assertEquals(1, stops.get())
        assertFalse(fakeResponder.isRunning())

        // Re-enable while still foreground -> responder restarts.
        optionsRef.set(LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken))
        manager.onSettingsChanged()
        assertEquals(2, starts.get())
        assertTrue(fakeResponder.isRunning())

        // Background -> responder stops.
        manager.onAppBackground()
        assertEquals(2, stops.get())
        assertFalse(fakeResponder.isRunning())
    }

    @Test
    fun dhcpRelayIpChangeUpdatesCachedRelayUrlAndContinuesWithRelayMode() {
        val now = AtomicLong(600_000L)
        val oldRelayUrl = "http://192.168.1.10:9979"
        val newRelayUrl = "http://192.168.1.12:9979"
        val cachedRelay = AtomicReference(oldRelayUrl)
        val relayEntry = sampleEntry("site@@@dhcp", rev = 6000L, device = "node-bedroom")
        val relay = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken).apply {
            seed(relayEntry)
        }
        val localStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken, allowP2pFallback = true),
            nodeId = "node-living",
            cachedRelayProvider = { cachedRelay.get() },
            updateCachedRelay = { cachedRelay.set(it) },
            localStore = localStore,
            journal = journal,
            clientFactory = { _, _ -> RoutingRemoteClient(mapOf(newRelayUrl to relay)) },
            scanner = { _, _, _ ->
                listOf(
                    LanSyncDiscovery.DiscoveredNode(
                        baseUrl = newRelayUrl,
                        nodeId = "node-relay",
                        role = LanSyncCoordinator.ROLE_RELAY,
                        name = "Home-PC",
                        deviceType = "relay",
                        authRequired = true,
                        groupHash = testGroupHash,
                        seenAtMs = now.get()
                    )
                )
            },
            clock = { now.get() }
        )

        val latch = CountDownLatch(1)
        val resRef = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res ->
            resRef.set(res)
            latch.countDown()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        val res = resRef.get()!!
        assertTrue(res.success)
        assertEquals(LanSyncCoordinator.Mode.RELAY, res.mode)
        assertEquals(1, res.updated)
        assertEquals(newRelayUrl, cachedRelay.get())
    }

    @Test
    fun scanLanRunsOffCallerThreadCachesDiscoveredNodesAndHandlesEmptyToken() {
        val now = AtomicLong(700_000L)
        val callerThread = Thread.currentThread()
        val scannerThreadRef = AtomicReference<Thread?>()
        val discovered = LanSyncDiscovery.DiscoveredNode(
            baseUrl = "http://192.168.1.15:9979",
            nodeId = "node-relay",
            role = LanSyncCoordinator.ROLE_RELAY,
            name = "Home-PC",
            deviceType = "relay",
            authRequired = true,
            groupHash = testGroupHash,
            seenAtMs = now.get()
        )

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = false, relayUrl = "", token = ""),
            nodeId = "node-tv",
            localStore = InMemoryLocalStore(),
            journal = InMemoryJournalStore(),
            scanner = { _, groupHash, timeoutMs ->
                scannerThreadRef.set(Thread.currentThread())
                assertEquals("", groupHash)
                assertEquals(LanSyncDiscovery.DEFAULT_SCAN_TIMEOUT_MS, timeoutMs)
                listOf(discovered)
            },
            clock = { now.get() }
        )

        val latch = CountDownLatch(1)
        val foundRef = AtomicReference<List<LanSyncDiscovery.DiscoveredNode>?>()
        manager.scanLan { list ->
            foundRef.set(list)
            latch.countDown()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertNotNull(scannerThreadRef.get())
        assertTrue(scannerThreadRef.get() !== callerThread)
        assertEquals(listOf(discovered), foundRef.get())
    }

    @Test
    fun syncNowReturnsBusyWhileRunningAndCancelDoesNotRecordErrorOrBackoff() {
        val now = AtomicLong(800_000L)
        val errors = CopyOnWriteArrayList<String>()
        val policy = LanSyncSchedulePolicy()
        val entered = CountDownLatch(1)
        val firstDone = CountDownLatch(1)
        val firstResult = AtomicReference<LanSyncManager.SyncResult?>()

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "http://192.168.1.10:9979", token = testToken),
            nodeId = "node-tv",
            recordError = { code, _ -> errors.add(code) },
            localStore = InMemoryLocalStore(),
            journal = InMemoryJournalStore(),
            clientFactory = { _, _ ->
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String): LanSyncProtocol.NodeInfo {
                        entered.countDown()
                        try {
                            Thread.sleep(5_000L)
                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_SYNC_CANCELED, cause = e)
                        }
                        throw IOException("should have been canceled")
                    }

                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String) =
                        throw IOException("unexpected")

                    override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String) =
                        throw IOException("unexpected")
                }
            },
            clock = { now.get() },
            policy = policy
        )

        manager.syncNow { res ->
            firstResult.set(res)
            firstDone.countDown()
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        // Concurrent manual syncNow returns SYNC_BUSY immediately.
        val busyLatch = CountDownLatch(1)
        val busyResult = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res ->
            busyResult.set(res)
            busyLatch.countDown()
        }
        assertTrue(busyLatch.await(5, TimeUnit.SECONDS))
        assertFalse(busyResult.get()!!.success)
        assertEquals(LanSyncManager.CODE_SYNC_BUSY, busyResult.get()!!.errorCode)

        // Cancel aborts in-flight sync without polluting error status or backoff.
        manager.cancel()
        assertTrue(firstDone.await(5, TimeUnit.SECONDS))
        assertFalse(firstResult.get()!!.success)
        assertEquals(LanSyncCoordinator.CODE_SYNC_CANCELED, firstResult.get()!!.errorCode)
        assertTrue(errors.isEmpty())
        assertTrue(policy.canAutoSync(now.get()))
        assertFalse(manager.isRunning())
    }

    @Test
    fun inboundInfoAndChangesSinceObserveUnobservedLocalRoomEntries() {
        val now = AtomicLong(900_000L)
        val entry = sampleEntry("site@@@local-fresh", rev = 9000L, device = "")
        val localStore = InMemoryLocalStore().apply { put(entry) }
        val journal = InMemoryJournalStore()

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken),
            nodeId = "node-tv",
            localStore = localStore,
            journal = journal,
            deviceTypeProvider = { 0 },
            deviceNameProvider = { "Bedroom-TV" },
            clock = { now.get() }
        )

        val handler = manager.asServerHandler()
        assertTrue(handler.isEnabled())
        assertTrue(handler.verifyToken(testToken))
        assertFalse(handler.verifyToken("wrong-token"))

        val info = handler.info()
        assertEquals("node-tv", info.nodeId)
        assertEquals(LanSyncCoordinator.ROLE_PEER, info.role)
        assertEquals("Bedroom-TV", info.name)
        assertEquals("tv", info.deviceType)
        assertEquals(1L, info.latestSeq)
        assertTrue(info.authRequired)
        assertEquals(testGroupHash, info.groupHash)

        val page = handler.changesSince(0L, 200)
        assertEquals(1, page.changes.size)
        assertEquals("site@@@local-fresh", page.changes[0].entry.key)
        assertEquals(1L, page.nextSeq)
        assertFalse(page.hasMore)
    }

    @Test
    fun cancelWhileQueuedBeforeWorkerStartsReleasesRunningAndDeliversCanceled() {
        val now = AtomicLong(1_000_000L)
        val relayUrl = "http://192.168.1.10:9979"
        val relay = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken)
        val queuedTasks = ConcurrentLinkedQueue<Runnable>()
        val manualWorker = Executor { task -> queuedTasks.add(task) }

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = relayUrl, token = testToken),
            nodeId = "node-tv",
            localStore = InMemoryLocalStore(),
            journal = InMemoryJournalStore(),
            clientFactory = { _, _ -> RoutingRemoteClient(mapOf(relayUrl to relay)) },
            clock = { now.get() },
            workerExecutor = manualWorker
        )

        val firstResult = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res -> firstResult.set(res) }
        assertTrue(manager.isRunning())
        assertEquals(1, queuedTasks.size)

        // Cancel BEFORE the worker thread starts executing the queued task.
        manager.cancel()

        // Now let the worker drain the queued task.
        queuedTasks.poll()!!.run()
        assertFalse("running must not stay wedged after pre-start cancel", manager.isRunning())
        assertNotNull(firstResult.get())
        assertFalse(firstResult.get()!!.success)
        assertEquals(LanSyncCoordinator.CODE_SYNC_CANCELED, firstResult.get()!!.errorCode)

        // A subsequent syncNow must execute cleanly and succeed.
        val secondResult = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res -> secondResult.set(res) }
        assertEquals(1, queuedTasks.size)
        queuedTasks.poll()!!.run()
        assertFalse(manager.isRunning())
        assertNotNull(secondResult.get())
        assertTrue(secondResult.get()!!.success)
        assertEquals(LanSyncCoordinator.Mode.RELAY, secondResult.get()!!.mode)
    }

    @Test
    fun sameKeyInboundTombstonePreventsOlderOutboundUpsertFromResurrectingRow() {
        val now = AtomicLong(1_100_000L)
        val relayUrl = "http://192.168.1.10:9979"
        val olderUpsert = sampleEntry("site@@@same-key", rev = 3000L, position = 300_000L, device = "node-old")
        val newerTombstone = LanHistoryEntry(
            scope = testScope,
            key = "site@@@same-key",
            revision = 4000L,
            device = "node-phone",
            deleted = true,
            value = JsonObject()
        )
        val relay = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken).apply {
            seed(olderUpsert)
        }
        val localStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val enteredPull = CountDownLatch(1)
        val releasePull = CountDownLatch(1)
        val blockFirstPull = AtomicBoolean(true)

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = relayUrl, token = testToken),
            nodeId = "node-tv",
            localStore = localStore,
            journal = journal,
            clientFactory = { _, _ ->
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String) = relay.info()
                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String): LanSyncProtocol.ChangesPage {
                        if (blockFirstPull.compareAndSet(true, false)) {
                            enteredPull.countDown()
                            assertTrue(releasePull.await(5, TimeUnit.SECONDS))
                        }
                        return relay.pull(since, limit, token)
                    }

                    override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String) =
                        relay.push(request, token)
                }
            },
            clock = { now.get() }
        )

        val syncDone = CountDownLatch(1)
        val resRef = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res ->
            resRef.set(res)
            syncDone.countDown()
        }
        assertTrue(enteredPull.await(5, TimeUnit.SECONDS))

        // While outbound pull is in flight, inbound push delivers a NEWER tombstone for the exact same key.
        val pushRes = manager.asServerHandler().receivePush(
            LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-phone", listOf(newerTombstone))
        )
        assertEquals(1, pushRes.accepted)

        releasePull.countDown()
        assertTrue(syncDone.await(5, TimeUnit.SECONDS))
        assertTrue(resRef.get()!!.success)
        assertEquals(0, resRef.get()!!.updated)

        // Row must NOT be resurrected in Room, and journal must retain the newer tombstone without observed entry.
        assertNull(localStore.snapshot().entries[olderUpsert.id()])
        val state = journal.read()
        val stored = state.changes[olderUpsert.id()]
        assertNotNull(stored)
        assertTrue(stored!!.entry.deleted)
        assertEquals(4000L, stored.entry.revision)
        assertEquals("node-phone", stored.originNodeId)
        assertNull(state.observed[olderUpsert.id()])

        // Next sync with relay must propagate the newer tombstone to relay.
        val secondDone = CountDownLatch(1)
        val secondRes = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res ->
            secondRes.set(res)
            secondDone.countDown()
        }
        assertTrue(secondDone.await(5, TimeUnit.SECONDS))
        assertTrue(secondRes.get()!!.success)
        assertEquals(1, secondRes.get()!!.pushed)
    }

    @Test
    fun sameKeyInboundUpsertAllowsNewerOutboundUpsertToApplyWhileProtectingLaterLocalEdit() {
        val now = AtomicLong(1_200_000L)
        val relayUrl = "http://192.168.1.10:9979"
        val inboundOlder = sampleEntry("site@@@ep-race", rev = 2000L, position = 200_000L, device = "node-phone")
        val outboundNewer = sampleEntry("site@@@ep-race", rev = 3000L, position = 300_000L, device = "node-other")
        val relay = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken).apply {
            seed(outboundNewer)
        }
        val localStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val enteredPull = CountDownLatch(1)
        val releasePull = CountDownLatch(1)
        val blockFirstPull = AtomicBoolean(true)

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = relayUrl, token = testToken),
            nodeId = "node-tv",
            localStore = localStore,
            journal = journal,
            clientFactory = { _, _ ->
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String) = relay.info()
                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String): LanSyncProtocol.ChangesPage {
                        if (blockFirstPull.compareAndSet(true, false)) {
                            enteredPull.countDown()
                            assertTrue(releasePull.await(5, TimeUnit.SECONDS))
                        }
                        return relay.pull(since, limit, token)
                    }

                    override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String) =
                        relay.push(request, token)
                }
            },
            clock = { now.get() }
        )

        val syncDone = CountDownLatch(1)
        val resRef = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res ->
            resRef.set(res)
            syncDone.countDown()
        }
        assertTrue(enteredPull.await(5, TimeUnit.SECONDS))

        // Inbound push writes pos=200_000 while outbound is pulling newer pos=300_000.
        assertEquals(
            1,
            manager.asServerHandler().receivePush(
                LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-phone", listOf(inboundOlder))
            ).accepted
        )
        assertEquals(200_000L, localStore.snapshot().entries[inboundOlder.id()]!!.value.get("position").asLong)

        releasePull.countDown()
        assertTrue(syncDone.await(5, TimeUnit.SECONDS))
        val res = resRef.get()!!
        assertTrue(res.success)
        assertEquals(1, res.updated)
        assertEquals(0, res.skipped)

        // Room MUST reflect the newer pulled pos=300_000 rather than staying stuck at pos=200_000.
        assertEquals(300_000L, localStore.snapshot().entries[outboundNewer.id()]!!.value.get("position").asLong)
        val state = journal.read()
        assertEquals(3000L, state.changes[outboundNewer.id()]!!.entry.revision)
        assertEquals("node-relay", state.changes[outboundNewer.id()]!!.originNodeId)
        assertEquals(outboundNewer.fingerprint(), state.observed[outboundNewer.id()])

        // Also verify: if a real local player edit happens AFTER inbound wrote Room, outbound STILL skips overwriting it!
        val localEditEntry = sampleEntry("site@@@local-guard", rev = 2100L, position = 250_000L, device = "")
        val inboundFirst = sampleEntry("site@@@local-guard", rev = 2000L, position = 200_000L, device = "node-phone")
        val outboundHigh = sampleEntry("site@@@local-guard", rev = 3500L, position = 350_000L, device = "node-other")
        relay.seed(outboundHigh)
        val enteredPull2 = CountDownLatch(1)
        val releasePull2 = CountDownLatch(1)
        val blockPull2 = AtomicBoolean(true)
        val manager2 = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = relayUrl, token = testToken),
            nodeId = "node-tv",
            localStore = localStore,
            journal = journal,
            clientFactory = { _, _ ->
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String) = relay.info()
                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String): LanSyncProtocol.ChangesPage {
                        if (blockPull2.compareAndSet(true, false)) {
                            enteredPull2.countDown()
                            assertTrue(releasePull2.await(5, TimeUnit.SECONDS))
                        }
                        return relay.pull(since, limit, token)
                    }

                    override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String) =
                        relay.push(request, token)
                }
            },
            clock = { now.get() }
        )
        val syncDone2 = CountDownLatch(1)
        val resRef2 = AtomicReference<LanSyncManager.SyncResult?>()
        manager2.syncNow { r ->
            resRef2.set(r)
            syncDone2.countDown()
        }
        assertTrue(enteredPull2.await(5, TimeUnit.SECONDS))
        assertEquals(
            1,
            manager2.asServerHandler().receivePush(
                LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-phone", listOf(inboundFirst))
            ).accepted
        )
        // Now local player overwrites Room AFTER inbound wrote Room.
        localStore.put(localEditEntry)
        releasePull2.countDown()
        assertTrue(syncDone2.await(5, TimeUnit.SECONDS))
        assertTrue(resRef2.get()!!.success)
        assertEquals(1, resRef2.get()!!.skipped)
        assertEquals(250_000L, localStore.snapshot().entries[localEditEntry.id()]!!.value.get("position").asLong)
    }

    @Test
    fun inboundInfoImmediatelyAfterOutboundApplyDoesNotSynthesizeFakeLocalEditOrEchoPush() {
        val now = AtomicLong(1_300_000L)
        val relayUrl = "http://192.168.1.10:9979"
        val pulledEntry = sampleEntry("site@@@atomic-apply", rev = 2000L, position = 250_000L, device = "node-bedroom")
        val relay = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken).apply {
            seed(pulledEntry)
        }
        val baseStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val managerRef = AtomicReference<LanSyncManager?>()
        val gapProbeRan = AtomicBoolean(false)

        // Wrap delegate.apply() so applied.after.entries triggers inbound info()/changesSince() synchronously
        // when LanSyncCoordinator calls state.acknowledge() — strictly AFTER apply() released journalLock
        // and strictly BEFORE LanSyncCoordinator's subsequent journal.write(state)!
        val gapProbingStore = object : LanSyncCoordinator.LocalStore {
            override fun snapshot(): LanSyncCoordinator.Snapshot = baseStore.snapshot()

            override fun apply(
                winners: List<LanHistoryEntry>,
                before: LanSyncCoordinator.Snapshot
            ): LanSyncCoordinator.Applied {
                val applied = baseStore.apply(winners, before)
                val lookupCount = AtomicInteger(0)
                val probingEntries = object : AbstractMap<String, LanHistoryEntry>() {
                    override val entries: Set<Map.Entry<String, LanHistoryEntry>>
                        get() = applied.after.entries.entries

                    override fun get(key: String): LanHistoryEntry? {
                        // Lookup #1 occurs inside applyWinnersAtomicallyLocked (holding journalLock);
                        // lookup #2 occurs inside LanSyncCoordinator.state.acknowledge() AFTER journalLock is released!
                        if (lookupCount.incrementAndGet() == 2 && gapProbeRan.compareAndSet(false, true)) {
                            val handler = managerRef.get()!!.asServerHandler()
                            val info = handler.info()
                            assertEquals(1L, info.latestSeq)
                            val page = handler.changesSince(0L, 200)
                            assertEquals(1, page.changes.size)
                        }
                        return applied.after.entries[key]
                    }
                }
                return applied.copy(after = LanSyncCoordinator.Snapshot(probingEntries, applied.after.fingerprints))
            }
        }

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = relayUrl, token = testToken),
            nodeId = "node-living",
            localStore = gapProbingStore,
            journal = journal,
            clientFactory = { _, _ -> RoutingRemoteClient(mapOf(relayUrl to relay)) },
            clock = { now.get() }
        )
        managerRef.set(manager)

        val firstDone = CountDownLatch(1)
        val firstRes = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res ->
            firstRes.set(res)
            firstDone.countDown()
        }
        assertTrue(firstDone.await(5, TimeUnit.SECONDS))
        assertTrue("Expected inbound info/changesSince probe to run in apply->write gap", gapProbeRan.get())
        assertTrue(firstRes.get()!!.success)
        assertEquals(1, firstRes.get()!!.updated)

        // Must preserve remote origin & original revision — NOT synthesized as local edit with rev=now!
        val stored = journal.read().changes[pulledEntry.id()]!!
        assertEquals("node-relay", stored.originNodeId)
        assertEquals(2000L, stored.entry.revision)
        assertEquals("node-bedroom", stored.entry.device)

        // Subsequent sync with relay must push 0 entries (no echo loop).
        val secondDone = CountDownLatch(1)
        val secondRes = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res ->
            secondRes.set(res)
            secondDone.countDown()
        }
        assertTrue(secondDone.await(5, TimeUnit.SECONDS))
        assertTrue(secondRes.get()!!.success)
        assertEquals(0, secondRes.get()!!.pushed)
    }

    @Test
    fun twoInboundPushesAroundOutboundSnapshotDoNotDefeatReobservationGuard() {
        val now = AtomicLong(1_400_000L)
        val inbound1 = sampleEntry("site@@@double-in", rev = 2000L, position = 200_000L, device = "node-phone")
        val inbound2 = sampleEntry("site@@@double-in", rev = 2500L, position = 250_000L, device = "node-phone")
        val baseStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken),
            nodeId = "node-tv",
            localStore = baseStore,
            journal = journal,
            clock = { now.get() }
        )
        val handler = manager.asServerHandler()

        // Drive exact interleaving: outbound read() -> inbound #1 -> outbound snapshot() -> inbound #2 -> observeLocal -> write().
        manager.runWithOutboundSessionForTest(journal, baseStore, "node-tv") { sessionJournal, sessionStore ->
            val state = sessionJournal.read()

            assertEquals(
                1,
                handler.receivePush(
                    LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-phone", listOf(inbound1))
                ).accepted
            )

            val before = sessionStore.snapshot()
            assertEquals(200_000L, before.entries[inbound1.id()]!!.value.get("position").asLong)

            assertEquals(
                1,
                handler.receivePush(
                    LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-phone", listOf(inbound2))
                ).accepted
            )

            // Outbound observes before (pos=200_000) against stale state with high clock (1_400_000 > 2500).
            val mutated = state.observeLocal(before.entries, "node-tv", now.get())
            assertEquals(1, mutated)
            sessionJournal.write(state)
        }

        // Inbound #2 (pos=250_000, rev=2500, origin=node-phone) must NOT be clobbered by stale pos=200_000!
        val stored = journal.read().changes[inbound2.id()]!!
        assertEquals(2500L, stored.entry.revision)
        assertEquals(250_000L, stored.entry.value.get("position").asLong)
        assertEquals("node-phone", stored.originNodeId)
        assertEquals(250_000L, baseStore.snapshot().entries[inbound2.id()]!!.value.get("position").asLong)
    }

    @Test
    fun abaTwoInboundPushesPreserveRestoredObservedWithoutFakeLocalEdit() {
        val now = AtomicLong(1_450_000L)
        // Case A1: fp1 -> tombstone -> restore fp1
        val initialA1 = sampleEntry("site@@@aba-tomb", rev = 1000L, position = 100_000L, device = "node-seed")
        val tombA1 = initialA1.tombstone(2000L, "node-phone")
        val restoredA1 = initialA1.changed(3000L, "node-phone")
        assertEquals(initialA1.fingerprint(), restoredA1.fingerprint())

        // Case A2: fp1 -> fp2 -> restore fp1
        val initialA2 = sampleEntry("site@@@aba-val", rev = 1000L, position = 100_000L, device = "node-seed")
        val midA2 = sampleEntry("site@@@aba-val", rev = 2000L, position = 200_000L, device = "node-phone")
        val restoredA2 = initialA2.changed(3000L, "node-phone")
        assertEquals(initialA2.fingerprint(), restoredA2.fingerprint())

        val baseStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken),
            nodeId = "node-tv",
            localStore = baseStore,
            journal = journal,
            clock = { now.get() }
        )
        val handler = manager.asServerHandler()

        // Seed both entries via inbound push so baseObserved[K1]=fp1 and baseObserved[K2]=fp1.
        assertEquals(
            2,
            handler.receivePush(
                LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-seed", listOf(initialA1, initialA2))
            ).accepted
        )

        manager.runWithOutboundSessionForTest(journal, baseStore, "node-tv") { sessionJournal, sessionStore ->
            val state = sessionJournal.read()

            // Inbound #1: tombstone K1 and update K2 to fp2.
            assertEquals(
                2,
                handler.receivePush(
                    LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-phone", listOf(tombA1, midA2))
                ).accepted
            )

            // Outbound takes snapshot seeing K1 absent and K2 == fp2.
            val before = sessionStore.snapshot()
            assertNull(before.entries[initialA1.id()])
            assertEquals(midA2.fingerprint(), before.entries[initialA2.id()]!!.fingerprint())

            // Inbound #2: restore both K1 and K2 back to fp1 (rev=3000), creating an ABA on observed!
            assertEquals(
                2,
                handler.receivePush(
                    LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-phone", listOf(restoredA1, restoredA2))
                ).accepted
            )

            // Outbound observes stale snapshot against baseState and writes.
            assertEquals(2, state.observeLocal(before.entries, "node-tv", now.get()))
            sessionJournal.write(state)
        }

        val after = journal.read()
        val seqAfterMerge = after.latestSeq
        assertEquals(restoredA1.fingerprint(), after.observed[initialA1.id()])
        assertEquals(restoredA2.fingerprint(), after.observed[initialA2.id()])
        assertEquals("node-phone", after.changes[initialA1.id()]!!.originNodeId)
        assertEquals(3000L, after.changes[initialA1.id()]!!.entry.revision)
        assertEquals("node-phone", after.changes[initialA2.id()]!!.originNodeId)
        assertEquals(3000L, after.changes[initialA2.id()]!!.entry.revision)

        // Subsequent info() / observeLocal() must NOT synthesize a fake local edit or bump latestSeq!
        val info = handler.info()
        assertEquals(seqAfterMerge, info.latestSeq)
        assertEquals("node-phone", journal.read().changes[initialA1.id()]!!.originNodeId)
        assertEquals("node-phone", journal.read().changes[initialA2.id()]!!.originNodeId)
    }

    @Test
    fun localEditBeatingConcurrentInboundPushUpdatesObservedWithoutDuplicateRevision() {
        val now = AtomicLong(1_460_000L)
        val inboundOlder = sampleEntry("site@@@local-beats-in", rev = 2000L, position = 200_000L, device = "node-phone")
        val localNewer = sampleEntry("site@@@local-beats-in", rev = 3000L, position = 300_000L, device = "")
        val baseStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken),
            nodeId = "node-tv",
            localStore = baseStore,
            journal = journal,
            clock = { now.get() }
        )
        val handler = manager.asServerHandler()

        manager.runWithOutboundSessionForTest(journal, baseStore, "node-tv") { sessionJournal, sessionStore ->
            val state = sessionJournal.read()

            // Inbound writes pos=200_000 (diskFp = fp(200_000)) between read() (baseFp = null) and snapshot().
            assertEquals(
                1,
                handler.receivePush(
                    LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-phone", listOf(inboundOlder))
                ).accepted
            )

            // Local edit advances Room to pos=300_000 before snapshot().
            baseStore.put(localNewer)
            val before = sessionStore.snapshot()
            assertEquals(1, state.observeLocal(before.entries, "node-tv", now.get()))
            sessionJournal.write(state)
        }

        val after = journal.read()
        val seqAfterMerge = after.latestSeq
        assertEquals(300_000L, after.changes[localNewer.id()]!!.entry.value.get("position").asLong)
        assertEquals("node-tv", after.changes[localNewer.id()]!!.originNodeId)
        assertEquals(localNewer.fingerprint(), after.observed[localNewer.id()])

        // Subsequent observation must see observed == Room and create 0 duplicate local revisions.
        val info = handler.info()
        assertEquals(seqAfterMerge, info.latestSeq)
    }

    @Test
    fun preSnapshotInboundRoomRowFingerprintIsClearedSoNewerPulledWinnerAppliesToRoom() {
        val now = AtomicLong(1_470_000L)
        val inboundPreSnap = sampleEntry("site@@@pre-snap-fp", rev = 2000L, position = 200_000L, device = "node-phone")
        val localPreSnap = sampleEntry("site@@@pre-snap-fp", rev = 3000L, position = 300_000L, device = "")
        val remoteNewer = sampleEntry("site@@@pre-snap-fp", rev = 5000L, position = 500_000L, device = "node-bedroom")
        val baseStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken),
            nodeId = "node-tv",
            localStore = baseStore,
            journal = journal,
            clock = { now.get() }
        )
        val handler = manager.asServerHandler()

        manager.runWithOutboundSessionForTest(journal, baseStore, "node-tv") { sessionJournal, sessionStore ->
            val state = sessionJournal.read()

            // Inbound push writes pos=200_000 (recording pre-snapshot inbound rowFp R200) between read() and snapshot().
            assertEquals(
                1,
                handler.receivePush(
                    LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-phone", listOf(inboundPreSnap))
                ).accepted
            )

            // Local player advances Room to pos=300_000 (rowFp R300) BEFORE snapshot().
            baseStore.put(localPreSnap)
            val before = sessionStore.snapshot()
            assertEquals(localPreSnap.fingerprint(), before.fingerprints[localPreSnap.id()])
            assertEquals(1, state.observeLocal(before.entries, "node-tv", now.get()))
            sessionJournal.write(state)

            // Now outbound pulls strictly newer pos=500_000 (rev=5000) and applies against before (R300).
            val applied = sessionStore.apply(listOf(remoteNewer), before)
            assertEquals(1, applied.updated)
            assertEquals(0, applied.skipped)
            assertTrue(remoteNewer.id() in applied.settled)
        }

        // Room and journal MUST both hold pos=500_000 rather than permanently skipping it!
        assertEquals(500_000L, baseStore.snapshot().entries[remoteNewer.id()]!!.value.get("position").asLong)
        val after = journal.read()
        assertEquals(5000L, after.changes[remoteNewer.id()]!!.entry.revision)
        assertEquals(500_000L, after.changes[remoteNewer.id()]!!.entry.value.get("position").asLong)
        assertEquals(remoteNewer.fingerprint(), after.observed[remoteNewer.id()])
    }

    @Test
    fun losingLocalEditDoesNotClobberObservedWhenConcurrentInboundRestoresBaseFingerprint() {
        val now = AtomicLong(1500L)
        val initialFp1 = sampleEntry("site@@@losing-edit", rev = 1000L, position = 100_000L, device = "node-seed")
        val localFp2 = sampleEntry("site@@@losing-edit", rev = 1500L, position = 200_000L, device = "")
        val inboundRestoredFp1 = initialFp1.changed(3000L, "node-phone")
        assertEquals(initialFp1.fingerprint(), inboundRestoredFp1.fingerprint())

        val baseStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken),
            nodeId = "node-tv",
            localStore = baseStore,
            journal = journal,
            clock = { now.get() }
        )
        val handler = manager.asServerHandler()

        // Seed initial entry so baseObserved[K] = fp1 and baseChanges[K] has rev=1000.
        assertEquals(
            1,
            handler.receivePush(
                LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-seed", listOf(initialFp1))
            ).accepted
        )

        manager.runWithOutboundSessionForTest(journal, baseStore, "node-tv") { sessionJournal, sessionStore ->
            val state = sessionJournal.read()

            // Local edit puts fp2 in Room; outbound snapshots & observes outChange(rev=1500, fp2).
            baseStore.put(localFp2)
            val before = sessionStore.snapshot()
            assertEquals(1, state.observeLocal(before.entries, "node-tv", now.get()))
            assertEquals(localFp2.fingerprint(), state.observed[initialFp1.id()])

            // Before outbound writes, concurrent inbound applies higher-rev (3000) entry with fp1 (== baseFp!).
            assertEquals(
                1,
                handler.receivePush(
                    LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-phone", listOf(inboundRestoredFp1))
                ).accepted
            )

            // Outbound writes: outChange(1500) loses to diskChange(3000), and mergedObserved[K] MUST stay fp1!
            sessionJournal.write(state)
        }

        val after = journal.read()
        val seqAfterMerge = after.latestSeq
        assertEquals(inboundRestoredFp1.fingerprint(), after.observed[initialFp1.id()])
        assertEquals(3000L, after.changes[initialFp1.id()]!!.entry.revision)
        assertEquals("node-phone", after.changes[initialFp1.id()]!!.originNodeId)

        // Subsequent info() must see Room(fp1) == observed(fp1) and produce 0 fake local edits.
        assertEquals(seqAfterMerge, handler.info().latestSeq)
    }

    @Test
    fun losingFirstTimeLocalRowDoesNotWriteGhostObservedAgainstConcurrentInboundTombstone() {
        val now = AtomicLong(1500L)
        val firstTimeLocal = sampleEntry("site@@@losing-first", rev = 1500L, position = 100_000L, device = "")
        val inboundTombstone = firstTimeLocal.tombstone(3000L, "node-phone")
        val baseStore = InMemoryLocalStore().apply { put(firstTimeLocal) }
        val journal = InMemoryJournalStore()
        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken),
            nodeId = "node-tv",
            localStore = baseStore,
            journal = journal,
            clock = { now.get() }
        )
        val handler = manager.asServerHandler()

        manager.runWithOutboundSessionForTest(journal, baseStore, "node-tv") { sessionJournal, sessionStore ->
            // baseObserved[K] == null, baseChanges[K] == null.
            val state = sessionJournal.read()
            val before = sessionStore.snapshot()
            // First-time local row gets revision = createTime = 1500 and state.observed[K] = fp1.
            assertEquals(1, state.observeLocal(before.entries, "node-tv", now.get()))
            assertEquals(1500L, state.changes[firstTimeLocal.id()]!!.entry.revision)
            assertEquals(firstTimeLocal.fingerprint(), state.observed[firstTimeLocal.id()])

            // Before outbound writes, concurrent inbound applies tombstone(rev=3000), deleting K from Room
            // and leaving disk.observed[K] == null (== baseFp!).
            assertEquals(
                1,
                handler.receivePush(
                    LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-phone", listOf(inboundTombstone))
                ).accepted
            )
            assertNull(baseStore.snapshot().entries[firstTimeLocal.id()])

            // Outbound writes: outChange(1500) loses to tombstone(3000), and mergedObserved[K] MUST stay null!
            sessionJournal.write(state)
        }

        val after = journal.read()
        val seqAfterMerge = after.latestSeq
        assertNull(after.observed[firstTimeLocal.id()])
        assertTrue(after.changes[firstTimeLocal.id()]!!.entry.deleted)
        assertEquals(3000L, after.changes[firstTimeLocal.id()]!!.entry.revision)
        assertEquals("node-phone", after.changes[firstTimeLocal.id()]!!.originNodeId)

        // Subsequent info() must see Room(absent) == observed(null) and produce 0 spurious mutations.
        assertEquals(seqAfterMerge, handler.info().latestSeq)
    }

    @Test
    fun manualSyncNowBypassesFreshEmptyDiscoveryCacheAndPhase2ScanUsesNewlyFoundRelay() {
        val now = AtomicLong(1_500_000L)
        val relayUrl = "http://192.168.1.40:9979"
        val relayEntry = sampleEntry("site@@@late-relay", rev = 7000L, device = "node-other")
        val relay = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken).apply {
            seed(relayEntry)
        }
        val relayAvailable = AtomicBoolean(false)
        val cachedRelay = AtomicReference("")
        val scanCount = AtomicInteger(0)

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken, allowP2pFallback = true),
            nodeId = "node-tv",
            cachedRelayProvider = { cachedRelay.get() },
            updateCachedRelay = { cachedRelay.set(it) },
            localStore = InMemoryLocalStore(),
            journal = InMemoryJournalStore(),
            clientFactory = { _, _ -> RoutingRemoteClient(mapOf(relayUrl to relay)) },
            scanner = { _, _, _ ->
                scanCount.incrementAndGet()
                if (!relayAvailable.get()) {
                    emptyList()
                } else {
                    listOf(
                        LanSyncDiscovery.DiscoveredNode(
                            baseUrl = relayUrl,
                            nodeId = "node-relay",
                            role = LanSyncCoordinator.ROLE_RELAY,
                            name = "Home-PC",
                            deviceType = "relay",
                            authRequired = true,
                            groupHash = testGroupHash,
                            seenAtMs = now.get()
                        )
                    )
                }
            },
            clock = { now.get() }
        )

        // Pass 1: Empty discovery scan sets fresh lastScanAtMs.
        val firstDone = CountDownLatch(1)
        val firstRes = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res ->
            firstRes.set(res)
            firstDone.countDown()
        }
        assertTrue(firstDone.await(5, TimeUnit.SECONDS))
        assertFalse(firstRes.get()!!.success)
        assertEquals(LanSyncCoordinator.CODE_NO_REACHABLE_TARGET, firstRes.get()!!.errorCode)
        assertEquals(1, scanCount.get())

        // 5 seconds later (well inside 5-minute TTL and 30s cooldown), relay starts up.
        // Manual syncNow MUST bypass the fresh empty discovery cache and find it immediately.
        now.addAndGet(5_000L)
        relayAvailable.set(true)
        val secondDone = CountDownLatch(1)
        val secondRes = AtomicReference<LanSyncManager.SyncResult?>()
        manager.syncNow { res ->
            secondRes.set(res)
            secondDone.countDown()
        }
        assertTrue(secondDone.await(5, TimeUnit.SECONDS))
        assertTrue(secondRes.get()!!.success)
        assertEquals(LanSyncCoordinator.Mode.RELAY, secondRes.get()!!.mode)
        assertEquals(1, secondRes.get()!!.updated)
        assertEquals(relayUrl, cachedRelay.get())
        assertEquals(2, scanCount.get())

        // Also verify Phase-2 scan during auto-sync relay cooldown adopts a newly discovered live relay.
        val policy2 = LanSyncSchedulePolicy().apply { markRelayUnreachable(now.get()) }
        val phase2Outcomes = CopyOnWriteArrayList<LanSyncCoordinator.SyncOutcome>()
        val manager2 = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken, allowP2pFallback = true),
            nodeId = "node-tv-2",
            recordSuccess = { outcome, _ -> phase2Outcomes.add(outcome) },
            localStore = InMemoryLocalStore(),
            journal = InMemoryJournalStore(),
            clientFactory = { _, _ -> RoutingRemoteClient(mapOf(relayUrl to relay)) },
            scanner = { _, _, _ ->
                listOf(
                    LanSyncDiscovery.DiscoveredNode(
                        baseUrl = relayUrl,
                        nodeId = "node-relay",
                        role = LanSyncCoordinator.ROLE_RELAY,
                        name = "Home-PC",
                        deviceType = "relay",
                        authRequired = true,
                        groupHash = testGroupHash,
                        seenAtMs = now.get()
                    )
                )
            },
            clock = { now.get() },
            policy = policy2
        )
        manager2.onHistoryScreenResumed()
        waitIdle(manager2)
        assertEquals(1, phase2Outcomes.size)
        assertEquals(LanSyncCoordinator.Mode.RELAY, phase2Outcomes[0].mode)
        assertFalse(policy2.isRelayInCooldown(now.get()))
    }

    @Test
    fun supersededOrCanceledScheduledAutoSyncDoesNotClobberNewerTimerOrFire() {
        val now = AtomicLong(1_600_000L)
        val relayUrl = "http://192.168.1.10:9979"
        val relay = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken)
        val infoCalls = AtomicInteger(0)

        data class ScheduledEntry(val delayMs: Long, val task: Runnable, val canceled: AtomicBoolean)
        val scheduled = CopyOnWriteArrayList<ScheduledEntry>()

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = relayUrl, token = testToken),
            nodeId = "node-tv",
            localStore = InMemoryLocalStore(),
            journal = InMemoryJournalStore(),
            clientFactory = { _, _ ->
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String): LanSyncProtocol.NodeInfo {
                        infoCalls.incrementAndGet()
                        return relay.info()
                    }

                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String) =
                        relay.pull(since, limit, token)

                    override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String) =
                        relay.push(request, token)
                }
            },
            clock = { now.get() },
            scheduleDelayed = { delayMs, runnable ->
                val flag = AtomicBoolean(false)
                scheduled.add(ScheduledEntry(delayMs, runnable, flag))
                val cancelAction: () -> Unit = { flag.set(true) }
                cancelAction
            }
        )

        manager.onPlaybackSaved(false) // 2000ms
        manager.onPlaybackSaved(true)  // 1500ms, supersedes task 0
        assertEquals(2, scheduled.size)
        assertTrue(scheduled[0].canceled.get())
        assertFalse(scheduled[1].canceled.get())

        // Simulate stale task 0 executing concurrently AFTER task 1 was scheduled.
        scheduled[0].task.run()
        waitIdle(manager)
        assertEquals("Superseded runnable must not dispatch sync", 0, infoCalls.get())

        // Cancel must still cancel task 1 (proving stale task 0 did not clobber scheduledAutoCancel).
        manager.cancel()
        assertTrue("Newer timer handle must remain intact and get canceled", scheduled[1].canceled.get())

        // Simulate canceled task 1 executing after cancel().
        scheduled[1].task.run()
        waitIdle(manager)
        assertEquals("Canceled runnable must not dispatch sync", 0, infoCalls.get())

        // A freshly scheduled task still fires cleanly.
        manager.onHistoryDeleted()
        assertEquals(3, scheduled.size)
        assertEquals(1500L, scheduled[2].delayMs)
        scheduled[2].task.run()
        waitIdle(manager)
        assertEquals(1, infoCalls.get())
    }

    @Test
    fun defaultSingletonHandlerSafelyReportsDisabledWithoutAndroidApp() {
        val handler = LanSyncManager.get().asServerHandler()
        assertFalse(handler.isEnabled())
        assertFalse(handler.verifyToken("anything"))
    }

    private fun createManager(
        options: LanSyncSettings.Options = LanSyncSettings.Options(enabled = true, token = testToken),
        optionsProvider: () -> LanSyncSettings.Options = { options },
        nodeId: String = "node-self",
        cachedRelayProvider: () -> String = { "" },
        updateCachedRelay: (String) -> Unit = {},
        recordSuccess: (LanSyncCoordinator.SyncOutcome, Long) -> Unit = { _, _ -> },
        recordError: (String, Long) -> Unit = { _, _ -> },
        localStore: LanSyncCoordinator.LocalStore,
        journal: LanSyncJournal.Store,
        clientFactory: (Long, Long) -> LanSyncCoordinator.RemoteClient = { _, _ ->
            object : LanSyncCoordinator.RemoteClient {
                override fun info(baseUrl: String) = throw IOException("no remote")
                override fun pull(baseUrl: String, since: Long, limit: Int, token: String) = throw IOException("no remote")
                override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String) = throw IOException("no remote")
            }
        },
        scanner: (String, String, Long) -> List<LanSyncDiscovery.DiscoveredNode> = { _, _, _ -> emptyList() },
        responderFactory: (Int, () -> LanSyncProtocol.DiscoveryPacket?) -> LanSyncManager.ResponderHandle = { _, _ ->
            object : LanSyncManager.ResponderHandle {
                override fun isRunning(): Boolean = false
                override fun start(): Boolean = false
                override fun stop() {}
            }
        },
        isLanConnected: () -> Boolean = { true },
        isNetworkConnected: () -> Boolean = isLanConnected,
        isServerRunning: () -> Boolean = { true },
        serverPort: () -> Int = { 9978 },
        deviceTypeProvider: () -> Int = { 0 },
        deviceNameProvider: () -> String = { "Test-Device" },
        onHistoryRefreshed: () -> Unit = {},
        clock: () -> Long = { System.currentTimeMillis() },
        policy: LanSyncSchedulePolicy = LanSyncSchedulePolicy(),
        workerExecutor: Executor? = null,
        scheduleDelayed: ((Long, Runnable) -> (() -> Unit))? = null,
        localExecutor: Executor? = null
    ): LanSyncManager = LanSyncManager(
        optionsProvider = optionsProvider,
        nodeIdProvider = { nodeId },
        cachedRelayProvider = cachedRelayProvider,
        updateCachedRelay = updateCachedRelay,
        recordSuccess = recordSuccess,
        recordError = recordError,
        localStoreProvider = { localStore },
        journalStoreProvider = { journal },
        clientFactory = clientFactory,
        scanner = scanner,
        responderFactory = responderFactory,
        isLanConnected = isLanConnected,
        isNetworkConnected = isNetworkConnected,
        isServerRunning = isServerRunning,
        serverPort = serverPort,
        deviceTypeProvider = deviceTypeProvider,
        deviceNameProvider = deviceNameProvider,
        onHistoryRefreshed = onHistoryRefreshed,
        clock = clock,
        postMain = { it.run() },
        runResponderTask = { it.run() },
        policy = policy,
        workerExecutor = workerExecutor,
        scheduleDelayed = scheduleDelayed,
        localExecutor = localExecutor
    )

    @Test
    fun wanDdnsRelayAutoSyncsOverCellularWithWanTimeoutsAndForwardsInfoToken() {
        val localStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val wanRelayUrl = "https://home.ddns.example:9979"
        val wanRelay = FakeRemoteNode("relay-wan", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken)
        wanRelay.seed(sampleEntry("wan-ep-1", rev = 2000L, position = 90_000L))

        val recordedTimeouts = CopyOnWriteArrayList<Pair<Long, Long>>()
        val recordedInfoTokens = CopyOnWriteArrayList<String>()
        val scanCalls = AtomicInteger(0)

        val manager = createManager(
            optionsProvider = { LanSyncSettings.Options(true, wanRelayUrl, testToken, true) },
            cachedRelayProvider = { "http://192.168.1.10:9979" },
            localStore = localStore,
            journal = journal,
            isLanConnected = { false }, // Phone on 5G cellular
            isNetworkConnected = { true },
            scanner = { _, _, _ ->
                scanCalls.incrementAndGet()
                emptyList()
            },
            clientFactory = { connectMs, readMs ->
                recordedTimeouts.add(connectMs to readMs)
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String): LanSyncProtocol.NodeInfo = throw AssertionError("Must pass token")
                    override fun info(baseUrl: String, token: String): LanSyncProtocol.NodeInfo {
                        recordedInfoTokens.add(token)
                        if (baseUrl != wanRelayUrl) throw IOException("unexpected $baseUrl")
                        return wanRelay.info()
                    }
                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String) = wanRelay.pull(since, limit, token)
                    override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String) = wanRelay.push(request, token)
                }
            },
            workerExecutor = Executor { it.run() }
        )

        manager.onAppForeground()
        waitIdle(manager)

        assertEquals(0, scanCalls.get())
        assertEquals(listOf(LanSyncTransport.WAN_CONNECT_TIMEOUT_MS to LanSyncTransport.WAN_READ_TIMEOUT_MS), recordedTimeouts)
        assertEquals(listOf(testToken), recordedInfoTokens)
        assertEquals(1, localStore.snapshot().entries.size)
    }

    @Test
    fun rateLimitedWanRelayFailsFastWithoutP2pFallback() {
        val localStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val wanRelayUrl = "http://[240e:3b4:1234::1]:9979"
        val scanCalls = AtomicInteger(0)
        var captured: LanSyncManager.SyncResult? = null

        val manager = createManager(
            optionsProvider = { LanSyncSettings.Options(true, wanRelayUrl, testToken, true) },
            localStore = localStore,
            journal = journal,
            isLanConnected = { true },
            isNetworkConnected = { true },
            scanner = { _, _, _ ->
                scanCalls.incrementAndGet()
                emptyList()
            },
            clientFactory = { _, _ ->
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String): LanSyncProtocol.NodeInfo =
                        throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_RATE_LIMITED)
                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String) =
                        throw AssertionError("Must not pull after 429")
                    override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String) =
                        throw AssertionError("Must not push after 429")
                }
            },
            workerExecutor = Executor { it.run() }
        )

        manager.syncNow { captured = it }
        waitIdle(manager)

        assertNotNull(captured)
        assertFalse(captured!!.success)
        assertEquals(LanSyncCoordinator.CODE_RATE_LIMITED, captured!!.errorCode)
        assertEquals(0, scanCalls.get())
    }

    @Test
    fun offlineLocalEditsAndDeletesJournalImmediatelyAtEditTimeWithoutClobberingNewerRemoteOnReconnect() {
        val now = AtomicLong(1_000_000L)
        val isLan = AtomicBoolean(true)
        val relayUrl = "http://192.168.1.10:9979"
        val relay = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken)
        val localStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val initialEdit = sampleEntry("site@@@show1", rev = 900_000L, position = 100L, device = "node-phone")
        val initialDelete = sampleEntry("site@@@show2", rev = 900_000L, position = 50L, device = "node-phone")
        localStore.put(initialEdit)
        localStore.put(initialDelete)

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = relayUrl, token = testToken),
            nodeId = "node-phone",
            localStore = localStore,
            journal = journal,
            clientFactory = { _, _ -> RoutingRemoteClient(mapOf(relayUrl to relay)) },
            isLanConnected = { isLan.get() },
            clock = { now.get() },
            workerExecutor = Executor { it.run() },
            scheduleDelayed = { _, _ -> {} },
            localExecutor = Executor { it.run() }
        )

        // Baseline online sync uploads show1 and show2.
        manager.syncNow {}
        waitIdle(manager)
        assertTrue(relay.hasEntry(initialEdit.id()))
        assertTrue(relay.hasEntry(initialDelete.id()))

        // Phone goes offline / cellular (isLan = false) AND enters backoff!
        isLan.set(false)
        now.set(1_100_000L)
        // User edits show1 offline at t=1_100_000L and deletes show2 offline at t=1_105_000L.
        localStore.put(sampleEntry("site@@@show1", rev = 1_100_000L, position = 200L, device = ""))
        manager.onPlaybackSaved(exit = true)
        now.set(1_105_000L)
        localStore.remove(initialDelete.id())
        manager.onHistoryDeleted()

        // Both changes MUST be stamped in journal IMMEDIATELY at edit time even while offline!
        val offlineState = journal.read()
        val offlineEditChange = offlineState.changes[initialEdit.id()]!!
        val offlineDeleteChange = offlineState.changes[initialDelete.id()]!!
        assertEquals(1_100_000L, offlineEditChange.entry.revision)
        assertEquals(200L, offlineEditChange.entry.value.get("position").asLong)
        assertEquals(1_105_000L, offlineDeleteChange.entry.revision)
        assertTrue(offlineDeleteChange.entry.deleted)

        // Later at t=1_500_000L, TV updates show1 on relay to a NEWER position (800L, rev=1_500_000L).
        relay.seed(sampleEntry("site@@@show1", rev = 1_500_000L, position = 800L, device = "node-tv"))

        // Phone reconnects much later at t=2_000_000L and syncs.
        now.set(2_000_000L)
        isLan.set(true)
        manager.onAppForeground()
        waitIdle(manager)

        // Because the offline edit was stamped at t=1_100_000L (NOT t=2_000_000L!), TV's newer progress (800L) wins,
        // while the offline deletion of show2 propagates cleanly to relay!
        assertEquals(800L, localStore.snapshot().entries[initialEdit.id()]!!.value.get("position").asLong)
        assertTrue(relay.pull(0L, 200, testToken).changes.any { it.entry.id() == initialDelete.id() && it.entry.deleted })
    }

    @Test
    fun onVodConfigLoadedReconcilesPreviouslySyncedEntriesOfflineAndNotifiesHistoryRefresh() {
        val now = AtomicLong(2_000_000L)
        val scopeExtra = "b".repeat(64)
        val isLan = AtomicBoolean(true)
        val relayUrl = "http://192.168.1.10:9979"
        val extraEntry = LanHistoryEntry(
            scope = scopeExtra,
            key = "siteB@@@movie1",
            revision = 1_900_000L,
            device = "node-tv",
            deleted = false,
            value = JsonObject().apply {
                addProperty("vodName", "新订阅电影")
                addProperty("createTime", 1_900_000L)
                addProperty("position", 420_000L)
                addProperty("duration", 5_400_000L)
            }
        )
        val relay = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken).apply {
            seed(extraEntry)
        }
        val activeScopes = LinkedHashSet<String>(listOf(testScope))
        val localEntries = LinkedHashMap<String, LanHistoryEntry>()
        val scopedStore = object : LanSyncCoordinator.LocalStore {
            override fun snapshot(): LanSyncCoordinator.Snapshot {
                val copy = LinkedHashMap(localEntries)
                val fps = copy.mapValues { it.value.fingerprint() }
                return LanSyncCoordinator.Snapshot(copy, fps, activeScopes.toSet())
            }

            override fun apply(
                winners: List<LanHistoryEntry>,
                before: LanSyncCoordinator.Snapshot
            ): LanSyncCoordinator.Applied {
                val settled = LinkedHashSet<String>()
                val unmapped = LinkedHashSet<String>()
                var updated = 0
                var skipped = 0
                for (w in winners) {
                    if (w.scope !in activeScopes) {
                        skipped++
                        unmapped.add(w.id())
                        continue
                    }
                    localEntries[w.id()] = w
                    settled.add(w.id())
                    updated++
                }
                return LanSyncCoordinator.Applied(snapshot(), settled, updated, 0, skipped, unmapped, emptySet())
            }
        }
        val journal = InMemoryJournalStore()
        val refreshCount = AtomicInteger(0)

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = relayUrl, token = testToken),
            nodeId = "node-phone",
            localStore = scopedStore,
            journal = journal,
            clientFactory = { _, _ -> RoutingRemoteClient(mapOf(relayUrl to relay)) },
            isLanConnected = { isLan.get() },
            onHistoryRefreshed = { refreshCount.incrementAndGet() },
            clock = { now.get() },
            workerExecutor = Executor { it.run() },
            localExecutor = Executor { it.run() }
        )

        // Pull while scopeExtra is NOT added yet -> stored in journal, skipped locally, 0 refreshes.
        manager.syncNow {}
        waitIdle(manager)
        assertTrue(journal.read().changes.containsKey(extraEntry.id()))
        assertFalse(localEntries.containsKey(extraEntry.id()))
        assertEquals(0, refreshCount.get())

        // User goes offline and adds scopeExtra subscription -> onVodConfigLoaded() immediately reconciles into Room!
        isLan.set(false)
        activeScopes.add(scopeExtra)
        manager.onVodConfigLoaded()
        waitIdle(manager)

        assertTrue(localEntries.containsKey(extraEntry.id()))
        assertEquals(420_000L, localEntries[extraEntry.id()]!!.value.get("position").asLong)
        assertEquals(1, refreshCount.get())
    }

    @Test
    fun concurrentLocalSpeedChangeDuringPullAutoReconcilesAndPreservesSpeed() {
        val now = AtomicLong(3_000_000L)
        val relayUrl = "http://192.168.1.10:9979"
        val initial = sampleEntry("site@@@ep1", rev = 1000L, position = 100L, device = "node-tv")
        val remoteAdvance = sampleEntry("site@@@ep1", rev = 2000L, position = 700L, device = "node-phone")
        val relay = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken).apply {
            seed(remoteAdvance)
        }
        val localRow = AtomicReference(initial)
        val localSpeed = AtomicReference(1.0f)
        val localStore = object : LanSyncCoordinator.LocalStore {
            override fun snapshot(): LanSyncCoordinator.Snapshot {
                val entry = localRow.get()
                val id = entry.id()
                return LanSyncCoordinator.Snapshot(
                    entries = mapOf(id to entry),
                    fingerprints = mapOf(id to "${entry.fingerprint()}|speed=${localSpeed.get()}"),
                    activeScopes = setOf(testScope)
                )
            }

            override fun apply(
                winners: List<LanHistoryEntry>,
                before: LanSyncCoordinator.Snapshot
            ): LanSyncCoordinator.Applied {
                val settled = LinkedHashSet<String>()
                val conflict = LinkedHashSet<String>()
                var updated = 0
                var skipped = 0
                for (w in winners) {
                    val id = w.id()
                    val currentFp = "${localRow.get().fingerprint()}|speed=${localSpeed.get()}"
                    if (before.fingerprints[id] != currentFp) {
                        skipped++
                        conflict.add(id)
                        continue
                    }
                    localRow.set(w)
                    settled.add(id)
                    updated++
                }
                return LanSyncCoordinator.Applied(snapshot(), settled, updated, 0, skipped, emptySet(), conflict)
            }
        }
        val journal = InMemoryJournalStore().apply {
            write(LanSyncJournal.State.empty().apply {
                observeLocal(mapOf(initial.id() to initial), "node-tv", 1000L, setOf(testScope))
            })
        }
        val mutatedSpeed = AtomicBoolean(false)
        val refreshCount = AtomicInteger(0)

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = relayUrl, token = testToken),
            nodeId = "node-tv",
            localStore = localStore,
            journal = journal,
            clientFactory = { _, _ ->
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String) = relay.info()
                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String): LanSyncProtocol.ChangesPage {
                        if (mutatedSpeed.compareAndSet(false, true)) {
                            localSpeed.set(2.0f)
                        }
                        return relay.pull(since, limit, token)
                    }
                    override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String) =
                        relay.push(request, token)
                }
            },
            onHistoryRefreshed = { refreshCount.incrementAndGet() },
            clock = { now.get() },
            workerExecutor = Executor { it.run() },
            localExecutor = Executor { it.run() }
        )

        manager.syncNow {}
        waitIdle(manager)

        // Automatic conflict reconciliation merged remote position=700L while preserving local speed=2.0f!
        assertEquals(700L, localRow.get().value.get("position").asLong)
        assertEquals(2.0f, localSpeed.get(), 0.001f)
        assertTrue(refreshCount.get() >= 1)
    }

    @Test
    fun inboundReceivePushCanonicalizesLegacyRelease6Keys() {
        val now = AtomicLong(4_000_000L)
        val localStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, token = testToken),
            nodeId = "node-tv",
            localStore = localStore,
            journal = journal,
            clock = { now.get() }
        )

        val legacyEntry = sampleEntry("site@@@vod99@@@1", rev = 3000L, position = 333L, device = "node-legacy")
        val canonicalEntry = legacyEntry.copy(key = "site@@@vod99")
        val res = manager.asServerHandler().receivePush(
            LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-legacy", listOf(legacyEntry))
        )
        assertEquals(1, res.accepted)
        assertTrue(localStore.snapshot().entries.containsKey(canonicalEntry.id()))
        assertFalse(localStore.snapshot().entries.containsKey(legacyEntry.id()))
        assertEquals("site@@@vod99", journal.read().changes[canonicalEntry.id()]!!.entry.key)
    }

    @Test
    fun isLanTransportRejectsCellularWithVpnAndVpnOnlyAndAcceptsWifiOrEthernet() {
        assertFalse(LanSyncManager.isLanTransport(hasWifi = false, hasEthernet = false, hasCellular = true, hasVpn = true))
        assertFalse(LanSyncManager.isLanTransport(hasWifi = false, hasEthernet = false, hasCellular = false, hasVpn = true))
        assertFalse(LanSyncManager.isLanTransport(hasWifi = false, hasEthernet = false, hasCellular = true, hasVpn = false))
        assertFalse(LanSyncManager.isLanTransport(hasWifi = false, hasEthernet = false, hasCellular = false, hasVpn = false))
        assertTrue(LanSyncManager.isLanTransport(hasWifi = true, hasEthernet = false, hasCellular = false, hasVpn = true))
        assertTrue(LanSyncManager.isLanTransport(hasWifi = true, hasEthernet = false, hasCellular = true, hasVpn = false))
        assertTrue(LanSyncManager.isLanTransport(hasWifi = false, hasEthernet = true, hasCellular = false, hasVpn = false))
    }

    @Test
    fun autoP2pFallbackEvictsDeadCachedPeerAndForcesImmediateUdpRescan() {
        val now = AtomicLong(5_000_000L)
        val deadPeerUrl = "http://192.168.1.31:9978"
        val livePeerUrl = "http://192.168.1.32:9978"
        val livePeer = FakeRemoteNode("node-live", "Bedroom-TV", LanSyncCoordinator.ROLE_PEER, testToken).apply {
            seed(sampleEntry("site@@@fresh", rev = 5000L, position = 400L, device = "node-live"))
        }
        val scanCalls = AtomicInteger(0)
        val localStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val outcomes = CopyOnWriteArrayList<LanSyncCoordinator.SyncOutcome>()

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken, allowP2pFallback = true),
            nodeId = "node-living",
            recordSuccess = { outcome, _ -> outcomes.add(outcome) },
            localStore = localStore,
            journal = journal,
            scanner = { _, _, _ ->
                val count = scanCalls.incrementAndGet()
                if (count == 1) {
                    // First scan finds peer at old IP (.31).
                    listOf(
                        LanSyncDiscovery.DiscoveredNode(
                            baseUrl = deadPeerUrl,
                            nodeId = "node-live",
                            role = LanSyncCoordinator.ROLE_PEER,
                            name = "Bedroom-TV",
                            deviceType = "tv",
                            authRequired = true,
                            groupHash = testGroupHash,
                            seenAtMs = now.get()
                        )
                    )
                } else {
                    // Forced rescan discovers peer's new DHCP IP (.32)!
                    listOf(
                        LanSyncDiscovery.DiscoveredNode(
                            baseUrl = livePeerUrl,
                            nodeId = "node-live",
                            role = LanSyncCoordinator.ROLE_PEER,
                            name = "Bedroom-TV",
                            deviceType = "tv",
                            authRequired = true,
                            groupHash = testGroupHash,
                            seenAtMs = now.get()
                        )
                    )
                }
            },
            clientFactory = { _, _ -> RoutingRemoteClient(mapOf(livePeerUrl to livePeer)) },
            clock = { now.get() },
            workerExecutor = Executor { it.run() }
        )

        // Seed cache with deadPeerUrl via scanLan (simulating an earlier discovery within the 5-minute TTL).
        val seeded = CountDownLatch(1)
        manager.scanLan { seeded.countDown() }
        assertTrue(seeded.await(5, TimeUnit.SECONDS))
        assertEquals(1, scanCalls.get())

        // 10 seconds later (well inside the 5-minute cache TTL), auto-sync runs: deadPeerUrl fails,
        // so auto P2P fallback MUST evict deadPeerUrl and force an immediate UDP rescan finding livePeerUrl!
        now.addAndGet(10_000L)
        manager.onHistoryScreenResumed()
        waitIdle(manager)

        assertEquals(2, scanCalls.get())
        assertEquals(1, outcomes.size)
        assertEquals(LanSyncCoordinator.Mode.P2P, outcomes[0].mode)
        assertEquals(1, outcomes[0].updated)
    }

    @Test
    fun relayCooldownDoesNotSuppressRelayWhenP2pFallbackIsDisabled() {
        val now = AtomicLong(6_000_000L)
        val relayUrl = "http://192.168.1.10:9979"
        val relayOnline = AtomicBoolean(false)
        val relayAttempts = AtomicInteger(0)
        val relayNode = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken)
        val policy = LanSyncSchedulePolicy()
        val outcomes = CopyOnWriteArrayList<LanSyncCoordinator.SyncOutcome>()

        val manager = createManager(
            options = LanSyncSettings.Options(
                enabled = true,
                relayUrl = relayUrl,
                token = testToken,
                allowP2pFallback = false
            ),
            nodeId = "node-tv",
            recordSuccess = { outcome, _ -> outcomes.add(outcome) },
            localStore = InMemoryLocalStore(),
            journal = InMemoryJournalStore(),
            clientFactory = { _, _ ->
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String): LanSyncProtocol.NodeInfo {
                        relayAttempts.incrementAndGet()
                        if (!relayOnline.get()) throw IOException("offline")
                        return relayNode.info()
                    }
                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String) =
                        relayNode.pull(since, limit, token)
                    override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String) =
                        relayNode.push(request, token)
                }
            },
            clock = { now.get() },
            policy = policy,
            workerExecutor = Executor { it.run() }
        )

        // Pass 1 fails -> marks relay cooldown (30s) and backoff (15s).
        manager.onHistoryScreenResumed()
        waitIdle(manager)
        assertEquals(1, relayAttempts.get())
        assertTrue(policy.isRelayInCooldown(now.get() + 16_000L))

        // At +16s (after 15s backoff expires, STILL inside 30s relay cooldown!), relay is back online.
        // Because allowP2pFallback == false, auto-sync MUST still probe the relay instead of failing blindly!
        now.addAndGet(16_000L)
        relayOnline.set(true)
        manager.onHistoryScreenResumed()
        waitIdle(manager)

        assertEquals(2, relayAttempts.get())
        assertEquals(1, outcomes.size)
        assertEquals(LanSyncCoordinator.Mode.RELAY, outcomes[0].mode)
    }

    @Test
    fun statusListenersReceiveRunningAndTerminalNotificationsOnSyncAndSettingsChange() {
        val now = AtomicLong(7_000_000L)
        val relayUrl = "http://192.168.1.10:9979"
        val relay = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken)
        val observedStates = CopyOnWriteArrayList<Boolean>()

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = relayUrl, token = testToken),
            nodeId = "node-tv",
            localStore = InMemoryLocalStore(),
            journal = InMemoryJournalStore(),
            clientFactory = { _, _ -> RoutingRemoteClient(mapOf(relayUrl to relay)) },
            clock = { now.get() }
        )
        val listener = Runnable { observedStates.add(manager.isRunning()) }
        manager.addStatusListener(listener)

        val done = CountDownLatch(1)
        manager.syncNow { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        waitIdle(manager)

        assertTrue("Listener must see running=true and terminal running=false", observedStates.size >= 2)
        assertTrue(observedStates.first())
        assertFalse(observedStates.last())

        // Removing listener stops further notifications.
        val countBeforeRemove = observedStates.size
        manager.removeStatusListener(listener)
        manager.onSettingsChanged()
        assertEquals(countBeforeRemove, observedStates.size)
    }

    @Test
    fun localJournalTasksCoalesceAndOnlineBackgroundSyncAdvancesCursorWithoutClampingBackwards() {
        val now = AtomicLong(8_000_000L)
        val isLan = AtomicBoolean(false)
        val relayUrl = "http://192.168.1.10:9979"
        val relay = FakeRemoteNode("node-relay", "Home-PC", LanSyncCoordinator.ROLE_RELAY, testToken)
        val localStore = InMemoryLocalStore()
        val journal = InMemoryJournalStore()
        val queuedLocalTasks = ConcurrentLinkedQueue<Runnable>()

        val manager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = relayUrl, token = testToken),
            nodeId = "node-phone",
            localStore = localStore,
            journal = journal,
            clientFactory = { _, _ -> RoutingRemoteClient(mapOf(relayUrl to relay)) },
            isLanConnected = { isLan.get() },
            clock = { now.get() },
            workerExecutor = Executor { it.run() },
            scheduleDelayed = { _, _ -> {} },
            localExecutor = Executor { queuedLocalTasks.add(it) }
        )

        // Burst of 5 offline playback saves coalesces into a single localJournalExecutor task!
        repeat(5) { idx ->
            now.addAndGet(100L)
            localStore.put(sampleEntry("site@@@burst", rev = now.get(), position = (idx + 1) * 100L, device = ""))
            manager.onPlaybackSaved(exit = false)
        }
        assertEquals("Burst local edits must coalesce to 1 queued task", 1, queuedLocalTasks.size)
        queuedLocalTasks.poll()!!.run()
        assertEquals(500L, journal.read().changes.values.single().entry.value.get("position").asLong)

        // When online and idle, onAppBackground dispatches sync directly without queuing a redundant localJournalExecutor task
        // and advances lastPushedLocalSeq cleanly without clamping backwards!
        isLan.set(true)
        now.addAndGet(1000L)
        localStore.put(sampleEntry("site@@@bg", rev = now.get(), position = 900L, device = ""))
        manager.onAppBackground()
        waitIdle(manager)

        assertTrue("Online immediate onAppBackground must not queue redundant local task", queuedLocalTasks.isEmpty())
        val afterState = journal.read()
        val relayCursor = afterState.peers["node-relay"]!!
        assertEquals("lastPushedLocalSeq must not clamp backwards", afterState.latestSeq, relayCursor.lastPushedLocalSeq)

        // Verify MergingJournalStore with atomic observeLocalAndPersist AND concurrent external seq=3:
        // 1) Concurrent seq=3 arriving AFTER observeLocalAndPersist (before an apply-only pre-push write
        //    where state.peers has not changed) MUST keep clamping lastPushedLocalSeq to 2 so seq=3 is NEVER lost.
        // 2) Atomic observeLocalAndPersist via TransactionalStore.runAtomic with no subsequent concurrent writes
        //    advances lastPushedLocalSeq cleanly without clamping backwards.
        val backing = InMemoryJournalStore()
        val store = InMemoryLocalStore()
        val sessionNow = AtomicLong(8_500_000L)
        val sessionManager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = relayUrl, token = testToken),
            nodeId = "node-phone",
            localStore = store,
            journal = backing,
            clientFactory = { _, _ -> RoutingRemoteClient(mapOf(relayUrl to relay)) },
            isLanConnected = { true },
            clock = { sessionNow.get() },
            workerExecutor = Executor { it.run() },
            scheduleDelayed = { _, _ -> {} }
        )
        store.put(sampleEntry("site@@@one", rev = 8_500_000L, position = 10L, device = ""))
        val seed = backing.read()
        val seedSnap = store.snapshot()
        assertEquals(1, seed.observeLocal(seedSnap.entries, "node-phone", 8_500_000L, seedSnap.activeScopes))
        seed.peers["node-relay"] = LanSyncJournal.PeerCursor("ep-1", 0L, 0L)
        backing.write(seed)

        sessionNow.set(9_000_000L)
        store.put(sampleEntry("site@@@two", rev = 9_000_000L, position = 20L, device = ""))
        sessionManager.runWithOutboundSessionForTest(backing, store, "node-phone") { session, lockedStore ->
            val state = (session as LanSyncJournal.TransactionalStore).runAtomic {
                val readState = session.read()
                val before = lockedStore.snapshot()
                assertEquals(1, readState.observeLocal(before.entries, "node-phone", 9_000_000L, before.activeScopes))
                session.write(readState)
                readState
            }
            assertEquals(2L, state.latestSeq)
            assertEquals(2L, backing.read().latestSeq)

            // Concurrent external write (seq=3) lands AFTER observeLocalAndPersist (e.g. while pulling/computing toPush).
            sessionNow.set(9_100_000L)
            val concurrentEntry = sampleEntry("site@@@concurrent-3", rev = 9_100_000L, position = 30L, device = "node-peer")
            val pushResp = sessionManager.asServerHandler().receivePush(
                LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-peer", listOf(concurrentEntry))
            )
            assertEquals(1, pushResp.accepted)
            assertEquals(3L, pushResp.latestSeq)

            // Apply-only pre-push write (state.peers unchanged) merges seq=3 into state,
            // and MUST NOT disarm minInboundSeqForSession!
            session.write(state)
            assertEquals(3L, state.latestSeq)

            // Post-push write advancing lastPushedLocalSeq to state.latestSeq (3) after only pushing seq=1..2
            // MUST clamp lastPushedLocalSeq back to 2 so seq=3 is never skipped!
            state.peers["node-relay"] = LanSyncJournal.PeerCursor("ep-1", 0L, state.latestSeq)
            session.write(state)
            assertEquals(
                "Concurrent seq=3 arriving before apply-only pre-push write must clamp lastPushedLocalSeq to 2",
                2L,
                backing.read().peers["node-relay"]!!.lastPushedLocalSeq
            )
        }

        // Next session: observeLocalAndPersist under runAtomic with no subsequent concurrent writes advances cleanly to seq=4.
        sessionNow.set(9_200_000L)
        store.put(sampleEntry("site@@@four", rev = 9_200_000L, position = 40L, device = ""))
        sessionManager.runWithOutboundSessionForTest(backing, store, "node-phone") { session, lockedStore ->
            val state = (session as LanSyncJournal.TransactionalStore).runAtomic {
                val readState = session.read()
                val before = lockedStore.snapshot()
                assertEquals(1, readState.observeLocal(before.entries, "node-phone", 9_200_000L, before.activeScopes))
                session.write(readState)
                readState
            }
            assertEquals(4L, state.latestSeq)
            state.peers["node-relay"] = LanSyncJournal.PeerCursor("ep-1", 0L, state.latestSeq)
            session.write(state)
            assertEquals(
                "Atomic observeLocalAndPersist without later concurrent writes must not clamp lastPushedLocalSeq backwards",
                4L,
                backing.read().peers["node-relay"]!!.lastPushedLocalSeq
            )
        }
    }

    @Test
    fun httpsLocalRelayIsClassifiedAsLanUsesLanTimeoutsAndCachesInSettings() {
        val now = AtomicLong(9_000_000L)
        val httpsLanRelayUrl = "https://192.168.1.40:9979"
        val relay = FakeRemoteNode("relay-https-lan", "Home-TLS", LanSyncCoordinator.ROLE_RELAY, testToken)
        val cachedRelay = AtomicReference("")
        val recordedTimeouts = CopyOnWriteArrayList<Pair<Long, Long>>()
        val isLan = AtomicBoolean(false)
        val infoCalls = AtomicInteger(0)

        // 1) Configured HTTPS LAN IP relay must be treated as LAN (skipped on cellular, NOT misclassified as WAN!).
        val configuredManager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = httpsLanRelayUrl, token = testToken),
            nodeId = "node-phone",
            localStore = InMemoryLocalStore(),
            journal = InMemoryJournalStore(),
            isLanConnected = { isLan.get() },
            isNetworkConnected = { true },
            clientFactory = { connectMs, readMs ->
                recordedTimeouts.add(connectMs to readMs)
                object : LanSyncCoordinator.RemoteClient {
                    override fun info(baseUrl: String): LanSyncProtocol.NodeInfo {
                        infoCalls.incrementAndGet()
                        return relay.info()
                    }
                    override fun pull(baseUrl: String, since: Long, limit: Int, token: String) = relay.pull(since, limit, token)
                    override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String) = relay.push(request, token)
                }
            },
            clock = { now.get() },
            workerExecutor = Executor { it.run() }
        )

        configuredManager.onAppForeground()
        waitIdle(configuredManager)
        assertEquals("HTTPS LAN IP relay must not auto-sync over cellular", 0, infoCalls.get())

        isLan.set(true)
        now.addAndGet(10_000L)
        configuredManager.onAppForeground()
        waitIdle(configuredManager)
        assertEquals(1, infoCalls.get())
        assertEquals(
            listOf(LanSyncTransport.DEFAULT_CONNECT_TIMEOUT_MS to LanSyncTransport.DEFAULT_READ_TIMEOUT_MS),
            recordedTimeouts
        )

        // 2) Auto-discovered HTTPS LAN relay (including port 443 without :443) caches cleanly via updateCachedRelay.
        val httpsPort443Url = "https://192.168.1.41"
        val discoveredManager = createManager(
            options = LanSyncSettings.Options(enabled = true, relayUrl = "", token = testToken),
            nodeId = "node-phone",
            cachedRelayProvider = { cachedRelay.get() },
            updateCachedRelay = { cachedRelay.set(it) },
            localStore = InMemoryLocalStore(),
            journal = InMemoryJournalStore(),
            scanner = { _, _, _ ->
                listOf(
                    LanSyncDiscovery.DiscoveredNode(
                        baseUrl = httpsPort443Url,
                        nodeId = "relay-https-lan",
                        role = LanSyncCoordinator.ROLE_RELAY,
                        name = "Home-TLS",
                        deviceType = "relay",
                        authRequired = true,
                        groupHash = testGroupHash,
                        seenAtMs = now.get()
                    )
                )
            },
            clientFactory = { _, _ -> RoutingRemoteClient(mapOf(httpsPort443Url to relay)) },
            clock = { now.get() },
            workerExecutor = Executor { it.run() }
        )
        discoveredManager.syncNow {}
        waitIdle(discoveredManager)
        assertEquals(httpsPort443Url, cachedRelay.get())
    }

    private fun waitIdle(manager: LanSyncManager) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (manager.isRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        // Drain worker queue with a small wait for any pending follow-up pass.
        Thread.sleep(50)
        while (manager.isRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertFalse("Manager stayed busy too long", manager.isRunning())
    }

    private fun sampleEntry(
        key: String,
        rev: Long = 1000L,
        position: Long = 120_000L,
        duration: Long = 2_400_000L,
        device: String = "node-origin"
    ): LanHistoryEntry = LanHistoryEntry(
        scope = testScope,
        key = key,
        revision = rev,
        device = device,
        deleted = false,
        value = JsonObject().apply {
            addProperty("vodName", "Show $key")
            addProperty("vodRemarks", "EP01")
            addProperty("createTime", rev)
            addProperty("position", position)
            addProperty("duration", duration)
        }
    )

    private class InMemoryLocalStore : LanSyncCoordinator.LocalStore {
        private val rows = LinkedHashMap<String, LanHistoryEntry>()

        @Synchronized
        fun put(entry: LanHistoryEntry) {
            rows[entry.id()] = entry
        }

        @Synchronized
        fun remove(id: String) {
            rows.remove(id)
        }

        @Synchronized
        override fun snapshot(): LanSyncCoordinator.Snapshot {
            val entries = HashMap<String, LanHistoryEntry>(rows.size)
            val fingerprints = HashMap<String, String>(rows.size)
            for ((id, entry) in rows) {
                entries[id] = entry
                fingerprints[id] = entry.fingerprint()
            }
            return LanSyncCoordinator.Snapshot(entries, fingerprints)
        }

        @Synchronized
        override fun apply(
            winners: List<LanHistoryEntry>,
            before: LanSyncCoordinator.Snapshot
        ): LanSyncCoordinator.Applied {
            val settled = HashSet<String>()
            var updated = 0
            var deleted = 0
            var skipped = 0
            for (winner in winners) {
                val id = winner.id()
                val currentFp = rows[id]?.fingerprint()
                if (before.fingerprints[id] != currentFp) {
                    skipped++
                    continue
                }
                if (winner.deleted) {
                    if (rows.remove(id) != null) deleted++
                } else {
                    rows[id] = winner
                    updated++
                }
                settled.add(id)
            }
            return LanSyncCoordinator.Applied(snapshot(), settled, updated, deleted, skipped)
        }
    }

    private class InMemoryJournalStore : LanSyncJournal.Store {
        private var encoded: String? = null

        @Synchronized
        override fun read(): LanSyncJournal.State =
            encoded?.let { LanSyncJournal.State.decode(it) } ?: LanSyncJournal.State.empty()

        @Synchronized
        override fun write(state: LanSyncJournal.State) {
            encoded = state.encode()
        }
    }

    private class FakeRemoteNode(
        val nodeId: String,
        val name: String,
        val role: String,
        val token: String
    ) {
        private val state = LanSyncJournal.State.empty()

        @Synchronized
        fun seed(entry: LanHistoryEntry) {
            state.applyRemoteWinning(listOf(entry), "seed")
        }

        @Synchronized
        fun hasEntry(id: String): Boolean = state.changes.containsKey(id)

        @Synchronized
        fun info(): LanSyncProtocol.NodeInfo = LanSyncProtocol.NodeInfo(
            protocol = LanSyncProtocol.PROTOCOL,
            nodeId = nodeId,
            role = role,
            name = name,
            deviceType = if (role == LanSyncCoordinator.ROLE_RELAY) "relay" else "tv",
            epoch = state.epoch,
            latestSeq = state.latestSeq,
            authRequired = true,
            groupHash = LanSyncProtocol.groupHash(token)
        )

        @Synchronized
        fun pull(since: Long, limit: Int, candidateToken: String): LanSyncProtocol.ChangesPage {
            if (!LanSyncProtocol.tokenMatches(token, candidateToken)) {
                throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_UNAUTHORIZED)
            }
            return state.changesSince(since, limit, nodeId)
        }

        @Synchronized
        fun push(request: LanSyncProtocol.PushRequest, candidateToken: String): LanSyncProtocol.PushResponse {
            if (!LanSyncProtocol.tokenMatches(token, candidateToken)) {
                throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_UNAUTHORIZED)
            }
            val winners = state.applyRemoteWinning(request.entries, request.fromNodeId)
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
        private val nodes: Map<String, FakeRemoteNode>
    ) : LanSyncCoordinator.RemoteClient {
        override fun info(baseUrl: String): LanSyncProtocol.NodeInfo =
            (nodes[baseUrl] ?: throw IOException("unreachable $baseUrl")).info()

        override fun pull(baseUrl: String, since: Long, limit: Int, token: String): LanSyncProtocol.ChangesPage =
            (nodes[baseUrl] ?: throw IOException("unreachable $baseUrl")).pull(since, limit, token)

        override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String): LanSyncProtocol.PushResponse =
            (nodes[baseUrl] ?: throw IOException("unreachable $baseUrl")).push(request, token)
    }

    private class LoopbackLanSyncServer(
        handler: LanSyncProcess.Handler
    ) : NanoHTTPD("127.0.0.1", 0) {
        private val process = LanSyncProcess(handler)

        override fun serve(session: IHTTPSession): Response {
            val url = session.uri.trim()
            return if (process.isRequest(session, url)) {
                process.doResponse(session, url, emptyMap())
            } else {
                newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "NOT_FOUND")
            }
        }
    }
}
