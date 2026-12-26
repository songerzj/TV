package com.fongmi.android.tv.sync.lan

import com.fongmi.android.tv.server.Nano
import com.fongmi.android.tv.server.process.LanSyncProcess
import com.fongmi.android.tv.sync.SyncDocument
import com.google.gson.JsonObject
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response.Status
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.lang.reflect.Proxy
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Proxy as NetProxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LanSyncTransportAndProcessTest {

    private val testToken = "secret123456"
    private val testGroupHash = LanSyncProtocol.groupHash(testToken)
    private val testScope = SyncDocument.scope(0, "https://example.com/sub.json")

    private fun sampleEntry(key: String = "site@@@100", rev: Long = 1000L): LanHistoryEntry {
        val value = JsonObject().apply {
            addProperty("vodName", "测试剧集")
            addProperty("createTime", rev)
            addProperty("position", 120L)
            addProperty("duration", 3600L)
        }
        return LanHistoryEntry(testScope, key, rev, "node-a", false, value)
    }

    @Test
    fun transportRejectsNonLocalHostAndDoesNotFollowRedirects() {
        val server = MockWebServer()
        val other = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        other.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val baseUrl = "http://127.0.0.1:${server.port}"
            val redirectTarget = "http://127.0.0.1:${other.port}/steal"
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", redirectTarget))
            server.enqueue(MockResponse().setResponseCode(401).setBody("{\"error\":\"UNAUTHORIZED\"}"))
            server.enqueue(MockResponse().setResponseCode(503).setBody("{\"error\":\"DISABLED\"}"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("not-json"))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Length", (LanSyncProtocol.MAX_DOCUMENT_BYTES + 1).toString())
                    .setBody("{}")
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setChunkedBody("{\"pad\":\"" + "x".repeat(20 * 1024) + "\"}", 4096)
            )

            val transport = LanSyncTransport()
            val lanOnlyTransport = LanSyncTransport(allowWan = false)

            for (badUrl in listOf(
                "",
                "   ",
                "ftp://192.168.1.10:9979",
                "http://0.0.0.0:9979",
                "http://[::]:9979",
                "http://user:pass@192.168.1.10:9979",
                "http://192.168.1.10:9979/../extra",
                "http://192.168.1.10:9979?a=1",
                "http://192.168.1.10:9979#frag"
            )) {
                val invalid = assertThrows(badUrl, LanSyncCoordinator.Failure::class.java) {
                    transport.info(badUrl)
                }
                assertEquals(badUrl, "INVALID_TARGET_URL", invalid.code)
            }

            for (nonLanUrl in listOf(
                "http://8.8.8.8:9979",
                "http://localhost:9979",
                "https://192.168.1.10:9979",
                "http://[240e:3b4:1234::1]:9979",
                "http://192.168.1.10:9979/extra"
            )) {
                val invalid = assertThrows(nonLanUrl, LanSyncCoordinator.Failure::class.java) {
                    lanOnlyTransport.info(nonLanUrl)
                }
                assertEquals(nonLanUrl, "INVALID_TARGET_URL", invalid.code)
            }

            val redirectErr = assertThrows(LanSyncCoordinator.Failure::class.java) {
                transport.pull(baseUrl, 0L, 200, testToken)
            }
            assertEquals("HTTP_302", redirectErr.code)
            assertEquals(1, server.requestCount)
            assertEquals(0, other.requestCount)
            val recordedRedirectReq = server.takeRequest(2, TimeUnit.SECONDS)
            assertEquals("/lan-sync/v1/history/changes?since=0&limit=200", recordedRedirectReq?.path)
            assertEquals(testToken, recordedRedirectReq?.getHeader(LanSyncProtocol.HEADER_TOKEN))

            val unauthErr = assertThrows(LanSyncCoordinator.Failure::class.java) {
                transport.pull(baseUrl, 0L, 200, testToken)
            }
            assertEquals(LanSyncCoordinator.CODE_UNAUTHORIZED, unauthErr.code)
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))

            val disabledErr = assertThrows(LanSyncCoordinator.Failure::class.java) {
                transport.info(baseUrl)
            }
            assertEquals("HTTP_503", disabledErr.code)
            val recordedInfoReq = server.takeRequest(2, TimeUnit.SECONDS)
            assertEquals(LanSyncProtocol.PATH_INFO, recordedInfoReq?.path)
            assertNull(recordedInfoReq?.getHeader(LanSyncProtocol.HEADER_TOKEN))

            val mismatchErr = assertThrows(LanSyncCoordinator.Failure::class.java) {
                transport.info(baseUrl)
            }
            assertEquals(LanSyncCoordinator.CODE_PROTOCOL_MISMATCH, mismatchErr.code)
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))

            val oversizedErr = assertThrows(LanSyncCoordinator.Failure::class.java) {
                transport.pull(baseUrl, 0L, 200, testToken)
            }
            assertEquals(LanSyncCoordinator.CODE_PROTOCOL_MISMATCH, oversizedErr.code)
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))

            val chunkedOversizedErr = assertThrows(LanSyncCoordinator.Failure::class.java) {
                transport.info(baseUrl)
            }
            assertEquals(LanSyncCoordinator.CODE_PROTOCOL_MISMATCH, chunkedOversizedErr.code)
        } finally {
            server.shutdown()
            other.shutdown()
        }
    }

    @Test
    fun transportCancelAndThreadInterruptionThrowSyncCanceled() {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val baseUrl = "http://127.0.0.1:${server.port}"
            server.enqueue(
                MockResponse()
                    .setHeadersDelay(3, TimeUnit.SECONDS)
                    .setResponseCode(200)
                    .setBody("{}")
            )
            val transport = LanSyncTransport(connectTimeoutMs = 1500L, readTimeoutMs = 5000L)
            val future = worker.submit<String> {
                try {
                    transport.info(baseUrl)
                    "UNEXPECTED_SUCCESS"
                } catch (e: LanSyncCoordinator.Failure) {
                    e.code
                }
            }
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            transport.cancel()
            assertEquals(LanSyncCoordinator.CODE_SYNC_CANCELED, future.get(3, TimeUnit.SECONDS))

            // Once canceled, subsequent calls fail immediately without hitting server.
            val afterCancel = assertThrows(LanSyncCoordinator.Failure::class.java) {
                transport.info(baseUrl)
            }
            assertEquals(LanSyncCoordinator.CODE_SYNC_CANCELED, afterCancel.code)
            assertEquals(1, server.requestCount)

            // Interrupted calling thread fails before opening socket.
            val freshTransport = LanSyncTransport()
            Thread.currentThread().interrupt()
            try {
                val interrupted = assertThrows(LanSyncCoordinator.Failure::class.java) {
                    freshTransport.info(baseUrl)
                }
                assertEquals(LanSyncCoordinator.CODE_SYNC_CANCELED, interrupted.code)
            } finally {
                Thread.interrupted()
            }
            assertEquals(1, server.requestCount)
        } finally {
            worker.shutdownNow()
            server.shutdown()
        }
    }

    @Test
    fun lanSyncProcessEnforcesSecurityGuardsHeadersAndBoundsDirectly() {
        val handler = InMemoryHandler("node-tv", "Living-TV", testToken)
        val process = LanSyncProcess(handler)

        assertTrue(process.isRequest(fakeSession(Method.GET), "/lan-sync/v1/info"))
        assertTrue(process.isRequest(fakeSession(Method.GET), "/lan-sync/v1/history/changes"))
        assertFalse(process.isRequest(fakeSession(Method.GET), "/lan-sync/v1/other"))
        assertFalse(process.isRequest(fakeSession(Method.GET), "/device"))

        // 1. Non-LAN peer -> 403 before enabled/auth checks
        val forbidden = process.doResponse(
            fakeSession(Method.GET, remoteIp = "8.8.8.8", input = throwingStream()),
            "/lan-sync/v1/info",
            emptyMap()
        )
        assertEquals(Status.FORBIDDEN, forbidden.status)
        assertEquals("no-store", forbidden.getHeader("Cache-Control"))
        assertEquals("nosniff", forbidden.getHeader("X-Content-Type-Options"))
        assertEquals("close", forbidden.getHeader("Connection"))
        assertTrue(forbidden.data.readBytes().toString(Charsets.UTF_8).contains("FORBIDDEN"))

        // 2. Disabled handler (and default no-arg constructor) -> 503
        handler.enabled = false
        val disabled = process.doResponse(
            fakeSession(Method.GET, input = throwingStream()),
            "/lan-sync/v1/info",
            emptyMap()
        )
        assertEquals(Status.SERVICE_UNAVAILABLE, disabled.status)
        assertTrue(disabled.data.readBytes().toString(Charsets.UTF_8).contains("DISABLED"))
        assertEquals(
            Status.SERVICE_UNAVAILABLE,
            LanSyncProcess().doResponse(fakeSession(Method.GET), "/lan-sync/v1/info", emptyMap()).status
        )
        handler.enabled = true

        // 3. Method checks -> 405
        val badInfoMethod = process.doResponse(
            fakeSession(Method.POST, input = throwingStream()),
            "/lan-sync/v1/info",
            emptyMap()
        )
        assertEquals(Status.METHOD_NOT_ALLOWED, badInfoMethod.status)
        assertEquals("GET", badInfoMethod.getHeader("Allow"))

        for (method in listOf(Method.PUT, Method.DELETE, Method.OPTIONS)) {
            val badChangesMethod = process.doResponse(
                fakeSession(method, input = throwingStream()),
                "/lan-sync/v1/history/changes",
                emptyMap()
            )
            assertEquals(Status.METHOD_NOT_ALLOWED, badChangesMethod.status)
            assertEquals("GET, POST", badChangesMethod.getHeader("Allow"))
        }

        // 4. Token auth on /history/changes (case-insensitive header lookup)
        val missingAuth = process.doResponse(
            fakeSession(Method.GET, headers = emptyMap(), input = throwingStream()),
            "/lan-sync/v1/history/changes",
            emptyMap()
        )
        assertEquals(Status.UNAUTHORIZED, missingAuth.status)

        val mixedCaseAuth = process.doResponse(
            fakeSession(Method.GET, headers = mapOf("X-Lan-Sync-Token" to testToken)),
            "/lan-sync/v1/history/changes",
            emptyMap()
        )
        assertEquals(Status.OK, mixedCaseAuth.status)

        // 5. GET query parameter validation
        for (badParams in listOf(
            mapOf("since" to listOf("-1")),
            mapOf("since" to listOf("abc")),
            mapOf("since" to listOf("")),
            mapOf("since" to listOf("0", "1")),
            mapOf("limit" to listOf("0")),
            mapOf("limit" to listOf("-5")),
            mapOf("limit" to listOf("501")),
            mapOf("limit" to listOf("10", "20")),
            mapOf("limit" to listOf("1.5"))
        )) {
            val res = process.doResponse(
                fakeSession(
                    Method.GET,
                    headers = mapOf("x-lan-sync-token" to testToken),
                    parameters = badParams
                ),
                "/lan-sync/v1/history/changes",
                emptyMap()
            )
            assertEquals("Expected 400 for $badParams", Status.BAD_REQUEST, res.status)
        }

        // 6. POST Content-Type, Transfer-Encoding, Content-Length, and body bounds
        val basePostHeaders = mapOf(
            "x-lan-sync-token" to testToken,
            "content-type" to "application/json; charset=utf-8"
        )
        assertEquals(
            Status.UNSUPPORTED_MEDIA_TYPE,
            process.doResponse(
                fakeSession(
                    Method.POST,
                    headers = mapOf("x-lan-sync-token" to testToken, "content-type" to "text/plain", "content-length" to "2"),
                    input = throwingStream()
                ),
                "/lan-sync/v1/history/changes",
                emptyMap()
            ).status
        )
        assertEquals(
            Status.BAD_REQUEST,
            process.doResponse(
                fakeSession(
                    Method.POST,
                    headers = basePostHeaders + mapOf("transfer-encoding" to "chunked", "content-length" to "2"),
                    input = throwingStream()
                ),
                "/lan-sync/v1/history/changes",
                emptyMap()
            ).status
        )
        for (badLen in listOf(null, "", "0", "-1", "+10", "abc", "12.5", "10, 10")) {
            val headers = if (badLen == null) basePostHeaders else basePostHeaders + ("content-length" to badLen)
            val res = process.doResponse(
                fakeSession(Method.POST, headers = headers, input = throwingStream()),
                "/lan-sync/v1/history/changes",
                emptyMap()
            )
            assertEquals("Expected 400 for Content-Length=$badLen", Status.BAD_REQUEST, res.status)
        }

        // Content-Length > 1 MiB -> 413 WITHOUT reading body (throwingStream proves stream is untouched).
        val oversized = process.doResponse(
            fakeSession(
                Method.POST,
                headers = basePostHeaders + ("content-length" to (LanSyncProtocol.MAX_POST_BYTES + 1).toString()),
                input = throwingStream()
            ),
            "/lan-sync/v1/history/changes",
            emptyMap()
        )
        assertEquals(Status.PAYLOAD_TOO_LARGE, oversized.status)

        // Truncated body -> 400
        val truncated = process.doResponse(
            fakeSession(
                Method.POST,
                headers = basePostHeaders + ("content-length" to "100"),
                input = ByteArrayInputStream("{\"protocol\":1}".toByteArray())
            ),
            "/lan-sync/v1/history/changes",
            emptyMap()
        )
        assertEquals(Status.BAD_REQUEST, truncated.status)

        // Malformed UTF-8 and invalid JSON -> 400
        val badUtf8 = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0xFD.toByte())
        assertEquals(
            Status.BAD_REQUEST,
            process.doResponse(
                fakeSession(
                    Method.POST,
                    headers = basePostHeaders + ("content-length" to badUtf8.size.toString()),
                    input = ByteArrayInputStream(badUtf8)
                ),
                "/lan-sync/v1/history/changes",
                emptyMap()
            ).status
        )
        val badJson = "{\"protocol\":2,\"fromNodeId\":\"a\",\"entries\":[]}".toByteArray()
        assertEquals(
            Status.BAD_REQUEST,
            process.doResponse(
                fakeSession(
                    Method.POST,
                    headers = basePostHeaders + ("content-length" to badJson.size.toString()),
                    input = ByteArrayInputStream(badJson)
                ),
                "/lan-sync/v1/history/changes",
                emptyMap()
            ).status
        )
    }

    @Test
    fun lanSyncProcessEnforcesLanPeerAuthBoundsAndServesIncrementalPullPush() {
        val handler = InMemoryHandler("node-tv", "Living-TV", testToken)
        val process = LanSyncProcess(handler)
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response =
                process.doResponse(session, session.uri.trim(), emptyMap())
        }
        val rawClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .writeTimeout(4, TimeUnit.SECONDS)
            .build()
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
        val baseUrl = "http://127.0.0.1:${server.listeningPort}"
        val transport = LanSyncTransport()
        try {
            val info = transport.info(baseUrl)
            assertTrue(info.authRequired)
            assertEquals("node-tv", info.nodeId)
            assertEquals("Living-TV", info.name)
            assertEquals(testGroupHash, info.groupHash)

            val unauth = assertThrows(LanSyncCoordinator.Failure::class.java) {
                transport.pull(baseUrl, 0L, 200, "wrong-token")
            }
            assertEquals(LanSyncCoordinator.CODE_UNAUTHORIZED, unauth.code)

            // Raw OkHttp POST > 1 MiB -> HTTP 413 without server accepting it.
            val oversizedBody = ByteArray(LanSyncProtocol.MAX_POST_BYTES + 1) { 'a'.code.toByte() }
            val oversizedReq = Request.Builder()
                .url("$baseUrl${LanSyncProtocol.PATH_CHANGES}")
                .header(LanSyncProtocol.HEADER_TOKEN, testToken)
                .post(oversizedBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            rawClient.newCall(oversizedReq).execute().use { oversizedResponse ->
                assertEquals(413, oversizedResponse.code)
            }

            // Valid round-trip push then pull via LanSyncTransport.
            val entry = sampleEntry()
            val pushRes = transport.push(
                baseUrl,
                LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-a", listOf(entry)),
                testToken
            )
            assertEquals(1, pushRes.accepted)
            assertEquals(0, pushRes.ignored)
            assertEquals(1L, pushRes.latestSeq)

            val page = transport.pull(baseUrl, 0L, 200, testToken)
            assertEquals(1, page.changes.size)
            assertEquals(entry.key, page.changes[0].entry.key)
            assertEquals(1L, page.nextSeq)
            assertFalse(page.hasMore)

            val nextPage = transport.pull(baseUrl, page.nextSeq, 200, testToken)
            assertTrue(nextPage.changes.isEmpty())
            assertEquals(1L, nextPage.nextSeq)
            assertFalse(nextPage.hasMore)
        } finally {
            server.stop()
            rawClient.dispatcher.executorService.shutdownNow()
            rawClient.connectionPool.evictAll()
        }
    }

    @Test
    fun nanoRoutesLanSyncBeforeParseBodyUsingDefaultHandlerProvider() {
        val previousProvider = LanSyncProcess.defaultHandlerProvider
        val handler = InMemoryHandler("node-nano", "Nano-TV", testToken)
        LanSyncProcess.defaultHandlerProvider = { handler }
        val nano = Nano(0)
        nano.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
        val transport = LanSyncTransport()
        try {
            val baseUrl = "http://127.0.0.1:${nano.listeningPort}"
            val info = transport.info(baseUrl)
            assertEquals("node-nano", info.nodeId)

            val entry = sampleEntry(key = "site@@@nano", rev = 2000L)
            val pushRes = transport.push(
                baseUrl,
                LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-phone", listOf(entry)),
                testToken
            )
            assertEquals(1, pushRes.accepted)

            val page = transport.pull(baseUrl, 0L, 200, testToken)
            assertEquals(1, page.changes.size)
            assertEquals("site@@@nano", page.changes[0].entry.key)
        } finally {
            nano.stop()
            LanSyncProcess.defaultHandlerProvider = previousProvider
        }
    }

    @Test
    fun udpDiscoveryResponderRepliesToLocalDiscoverProbeAndHandlesEdgeCases() {
        val responder = LanSyncDiscovery.Responder(0) {
            LanSyncProtocol.DiscoveryPacket(
                "tv-lan-sync",
                1,
                "announce",
                "node-tv",
                "peer",
                "Living-TV",
                "tv",
                9978,
                true,
                testGroupHash
            )
        }
        assertTrue(responder.start())
        try {
            assertTrue(responder.boundPort() > 0)

            // Send garbage packet first; responder must ignore it and keep serving.
            DatagramSocket().use { noise ->
                val garbage = "not-json".toByteArray(Charsets.UTF_8)
                noise.send(DatagramPacket(garbage, garbage.size, InetAddress.getByName("127.0.0.1"), responder.boundPort()))
            }

            val ann = LanSyncDiscovery.probeUnicast(
                "127.0.0.1",
                responder.boundPort(),
                "node-phone",
                testGroupHash,
                1500L
            )
            assertNotNull(ann)
            assertEquals("Living-TV", ann!!.name)
            assertEquals(9978, ann.httpPort)
            assertTrue(ann.authRequired)
            assertEquals(testGroupHash, ann.groupHash)

            // Self-probe must be ignored.
            val selfAnn = LanSyncDiscovery.probeUnicast(
                "127.0.0.1",
                responder.boundPort(),
                "node-tv",
                testGroupHash,
                250L
            )
            assertNull(selfAnn)

            // Non-local hosts must be rejected without dialing.
            assertNull(LanSyncDiscovery.probeUnicast("8.8.8.8", responder.boundPort(), "node-phone", testGroupHash, 250L))
            assertNull(LanSyncDiscovery.probeUnicast("localhost", responder.boundPort(), "node-phone", testGroupHash, 250L))

            // Verify scanTargets deduplicates, ignores self, builds baseUrl from sender IP, and sorts relays first.
            val scanned = LanSyncDiscovery.scanTargets(
                targets = listOf(InetAddress.getByName("127.0.0.1")),
                selfNodeId = "node-phone",
                groupHash = testGroupHash,
                timeoutMs = 350L,
                port = responder.boundPort()
            )
            assertEquals(1, scanned.size)
            assertEquals("http://127.0.0.1:9978", scanned[0].baseUrl)
            assertEquals("node-tv", scanned[0].nodeId)
            assertEquals("peer", scanned[0].role)
        } finally {
            responder.stop()
        }

        // Busy port degrades gracefully without crashing.
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { occupied ->
            val conflict = LanSyncDiscovery.Responder(occupied.localPort) { null }
            assertFalse(conflict.start())
            assertEquals(0, conflict.boundPort())
            conflict.stop()
        }

        // IPv6 host bracketing
        assertEquals("http://[fd00::1]:9979", LanSyncDiscovery.formatBaseUrl("FD00::1", 9979))
        assertEquals("http://192.168.1.5:9978", LanSyncDiscovery.formatBaseUrl("192.168.1.5", 9978))

        // Multi-node scan: deduplicates by nodeId (keeping latest), ignores self, sorts relays first then name.
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { fakeMultiResponder ->
            fakeMultiResponder.soTimeout = 1000
            val multiThread = Thread {
                val buf = ByteArray(2048)
                val req = DatagramPacket(buf, buf.size)
                try {
                    fakeMultiResponder.receive(req)
                    val replies = listOf(
                        LanSyncProtocol.DiscoveryPacket.announce("node-z", "peer", "Zeta-TV", "tv", 9978, true, testGroupHash),
                        LanSyncProtocol.DiscoveryPacket.announce("node-a", "peer", "Alpha-Old", "mobile", 9978, true, testGroupHash),
                        LanSyncProtocol.DiscoveryPacket.announce("node-self", "peer", "Self-Device", "mobile", 9978, true, testGroupHash),
                        LanSyncProtocol.DiscoveryPacket.announce("node-r", "relay", "Home-Relay", "relay", 9979, true, testGroupHash),
                        LanSyncProtocol.DiscoveryPacket.announce("node-a", "peer", "Alpha-New", "mobile", 9981, true, testGroupHash)
                    )
                    for (reply in replies) {
                        val bytes = reply.encode().toByteArray(Charsets.UTF_8)
                        fakeMultiResponder.send(DatagramPacket(bytes, bytes.size, req.address, req.port))
                    }
                } catch (_: IOException) {
                }
            }
            multiThread.start()
            try {
                val nodes = LanSyncDiscovery.scanTargets(
                    targets = listOf(InetAddress.getByName("127.0.0.1")),
                    selfNodeId = "node-self",
                    groupHash = testGroupHash,
                    timeoutMs = 350L,
                    port = fakeMultiResponder.localPort
                )
                assertEquals(listOf("node-r", "node-a", "node-z"), nodes.map { it.nodeId })
                assertEquals("http://127.0.0.1:9979", nodes[0].baseUrl)
                assertEquals("Alpha-New", nodes[1].name)
                assertEquals("http://127.0.0.1:9981", nodes[1].baseUrl)
            } finally {
                multiThread.join(1500L)
            }
        }
    }

    @Test
    fun coordinatorSyncsEndToEndOverRealLoopbackNanoAndTransport() {
        val remoteHandler = InMemoryHandler("node-tv", "Living-TV", testToken)
        val remoteExisting = sampleEntry(key = "site@@@remote", rev = 1500L)
        remoteHandler.receivePush(LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-tv", listOf(remoteExisting)))

        val process = LanSyncProcess(remoteHandler)
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response =
                process.doResponse(session, session.uri.trim(), emptyMap())
        }
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
        val baseUrl = "http://127.0.0.1:${server.listeningPort}"
        try {
            val localEntries = LinkedHashMap<String, LanHistoryEntry>()
            val localOnly = sampleEntry(key = "site@@@local", rev = 2000L)
            localEntries[localOnly.id()] = localOnly

            val localStore = object : LanSyncCoordinator.LocalStore {
                override fun snapshot(): LanSyncCoordinator.Snapshot {
                    val fps = localEntries.mapValues { it.value.fingerprint() }
                    return LanSyncCoordinator.Snapshot(LinkedHashMap(localEntries), fps)
                }

                override fun apply(
                    winners: List<LanHistoryEntry>,
                    before: LanSyncCoordinator.Snapshot
                ): LanSyncCoordinator.Applied {
                    val settled = HashSet<String>()
                    var updated = 0
                    var deleted = 0
                    for (entry in winners) {
                        val id = entry.id()
                        if (entry.deleted) {
                            if (localEntries.remove(id) != null) deleted++
                        } else {
                            localEntries[id] = entry
                            updated++
                        }
                        settled.add(id)
                    }
                    return LanSyncCoordinator.Applied(snapshot(), settled, updated, deleted, 0)
                }
            }
            var journalState = LanSyncJournal.State.empty()
            val journalStore = object : LanSyncJournal.Store {
                override fun read(): LanSyncJournal.State = LanSyncJournal.State.decode(journalState.encode())
                override fun write(state: LanSyncJournal.State) {
                    journalState = LanSyncJournal.State.decode(state.encode())
                }
            }

            val outcome = LanSyncCoordinator.syncTarget(
                store = localStore,
                journal = journalStore,
                client = LanSyncTransport(),
                target = LanSyncCoordinator.Target(baseUrl, LanSyncCoordinator.ROLE_PEER),
                selfNodeId = "node-phone",
                token = testToken,
                now = 3000L
            )
            assertEquals(LanSyncCoordinator.Mode.P2P, outcome.mode)
            assertEquals("node-tv", outcome.targetNodeId)
            assertEquals(1, outcome.updated)
            assertEquals(1, outcome.pushed)
            assertTrue(localEntries.containsKey(remoteExisting.id()))
            assertEquals(2, remoteHandler.changesSince(0L, 200).changes.size)
        } finally {
            server.stop()
        }
    }

    @Test
    fun transportBypassesDefaultProxySelector() {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val previousSelector = ProxySelector.getDefault()
        val selectCalls = AtomicInteger(0)
        val blockingSelector = object : ProxySelector() {
            override fun select(uri: URI?): MutableList<NetProxy> {
                selectCalls.incrementAndGet()
                throw AssertionError("LanSyncTransport must not consult default ProxySelector for $uri")
            }

            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
                throw AssertionError("Unexpected proxy connectFailed for $uri")
            }
        }
        try {
            ProxySelector.setDefault(blockingSelector)
            val expectedInfo = LanSyncProtocol.NodeInfo(
                protocol = LanSyncProtocol.PROTOCOL,
                nodeId = "node-direct",
                role = LanSyncCoordinator.ROLE_RELAY,
                name = "Direct-Relay",
                deviceType = "relay",
                epoch = "ep-1",
                latestSeq = 0L,
                authRequired = true,
                groupHash = testGroupHash
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody(expectedInfo.encode()))

            val info = LanSyncTransport().info("http://127.0.0.1:${server.port}")
            assertEquals("node-direct", info.nodeId)
            assertEquals("Direct-Relay", info.name)
            assertEquals(0, selectCalls.get())
            assertEquals(1, server.requestCount)
        } finally {
            ProxySelector.setDefault(previousSelector)
            server.shutdown()
        }
    }

    @Test
    fun discoveryResponderCleansUpAndRecoversAfterFatalSocketErrors() {
        val bindAttempts = AtomicInteger(0)
        val faultySocket = object : DatagramSocket(0, InetAddress.getByName("127.0.0.1")) {
            override fun receive(p: DatagramPacket?) {
                throw IOException("Simulated fatal UDP receive error")
            }
        }
        val responder = LanSyncDiscovery.Responder(
            port = 0,
            provider = {
                LanSyncProtocol.DiscoveryPacket.announce(
                    nodeId = "node-recover",
                    role = LanSyncCoordinator.ROLE_PEER,
                    name = "Recovered-TV",
                    deviceType = "tv",
                    httpPort = 9978,
                    authRequired = true,
                    groupHash = testGroupHash
                )
            },
            socketBinder = { requestedPort ->
                if (bindAttempts.incrementAndGet() == 1) {
                    faultySocket
                } else {
                    LanSyncDiscovery.defaultBindSocket(requestedPort)
                }
            }
        )
        try {
            assertTrue(responder.start())
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while ((responder.isRunning() || !faultySocket.isClosed) && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertTrue("Faulty socket must be closed on fatal serveLoop exit", faultySocket.isClosed)
            assertFalse("isRunning() must reset after fatal exit", responder.isRunning())
            assertEquals(0, responder.boundPort())

            // Must cleanly recover on subsequent start()
            assertTrue(responder.start())
            assertTrue(responder.isRunning())
            assertTrue(responder.boundPort() > 0)

            val ann = LanSyncDiscovery.probeUnicast(
                "127.0.0.1",
                responder.boundPort(),
                "node-phone",
                testGroupHash,
                1500L
            )
            assertNotNull(ann)
            assertEquals("Recovered-TV", ann!!.name)
        } finally {
            responder.stop()
            if (!faultySocket.isClosed) faultySocket.close()
        }
    }

    @Test
    fun discoveryResponderSupportsRapidStopStartRebindOnFixedPort() {
        val fixedPort = DatagramSocket(0).use { it.localPort }
        val responder = LanSyncDiscovery.Responder(fixedPort) {
            LanSyncProtocol.DiscoveryPacket.announce(
                nodeId = "node-fixed",
                role = LanSyncCoordinator.ROLE_PEER,
                name = "Fixed-TV",
                deviceType = "tv",
                httpPort = 9978,
                authRequired = true,
                groupHash = testGroupHash
            )
        }
        try {
            for (cycle in 1..20) {
                assertTrue("Expected start() to succeed on cycle $cycle", responder.start())
                assertTrue(responder.isRunning())
                assertEquals(fixedPort, responder.boundPort())
                responder.stop()
                assertFalse(responder.isRunning())
                assertEquals(0, responder.boundPort())
            }
            assertTrue(responder.start())
            assertEquals(fixedPort, responder.boundPort())
            val ann = LanSyncDiscovery.probeUnicast(
                "127.0.0.1",
                fixedPort,
                "node-phone",
                testGroupHash,
                1500L
            )
            assertNotNull(ann)
            assertEquals("Fixed-TV", ann!!.name)
        } finally {
            responder.stop()
        }
    }

    @Test
    fun discoveryScanTargetsSkipsNonLocalTargetsAndAllowsLoopbackAndLimitedBroadcast() {
        assertTrue(LanSyncDiscovery.isAllowedScanTarget(InetAddress.getByName("127.0.0.1")))
        assertTrue(LanSyncDiscovery.isAllowedScanTarget(InetAddress.getByName("192.168.1.255")))
        assertTrue(LanSyncDiscovery.isAllowedScanTarget(InetAddress.getByName("10.0.0.255")))
        assertTrue(LanSyncDiscovery.isAllowedScanTarget(InetAddress.getByName("255.255.255.255")))
        assertFalse(LanSyncDiscovery.isAllowedScanTarget(InetAddress.getByName("8.8.8.8")))
        assertFalse(LanSyncDiscovery.isAllowedScanTarget(InetAddress.getByName("0.0.0.0")))
        assertFalse(LanSyncDiscovery.isAllowedScanTarget(InetAddress.getByName("1.1.1.255")))

        // Only non-local targets -> returns immediately without opening a socket.
        val blockedResult = LanSyncDiscovery.scanTargets(
            targets = listOf(
                InetAddress.getByName("8.8.8.8"),
                InetAddress.getByName("0.0.0.0")
            ),
            selfNodeId = "node-self",
            groupHash = testGroupHash,
            timeoutMs = 500L,
            port = LanSyncProtocol.DEFAULT_DISCOVERY_PORT,
            socketFactory = { throw AssertionError("Socket must not be opened for non-local targets") }
        )
        assertTrue(blockedResult.isEmpty())

        // Mixed targets -> sends only to 127.0.0.1 and 255.255.255.255, skipping 8.8.8.8 and 0.0.0.0.
        val sentHosts = ArrayList<String>()
        LanSyncDiscovery.scanTargets(
            targets = listOf(
                InetAddress.getByName("8.8.8.8"),
                InetAddress.getByName("0.0.0.0"),
                InetAddress.getByName("127.0.0.1"),
                InetAddress.getByName("255.255.255.255")
            ),
            selfNodeId = "node-self",
            groupHash = testGroupHash,
            timeoutMs = 30L,
            port = LanSyncProtocol.DEFAULT_DISCOVERY_PORT,
            socketFactory = {
                object : DatagramSocket(0, InetAddress.getByName("127.0.0.1")) {
                    override fun send(p: DatagramPacket) {
                        sentHosts.add(p.address.hostAddress ?: "")
                    }

                    override fun receive(p: DatagramPacket) {
                        throw SocketTimeoutException("done")
                    }
                }
            }
        )
        assertEquals(listOf("127.0.0.1", "255.255.255.255"), sentHosts)
    }

    @Test
    fun discoveryScanTargetsUnwindsPromptlyOnThreadInterrupt() {
        val observedTimeouts = ArrayList<Int>()
        val started = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(1)
        val worker = Thread {
            try {
                LanSyncDiscovery.scanTargets(
                    targets = listOf(InetAddress.getByName("127.0.0.1")),
                    selfNodeId = "node-self",
                    groupHash = testGroupHash,
                    timeoutMs = 5_000L,
                    port = LanSyncProtocol.DEFAULT_DISCOVERY_PORT,
                    socketFactory = {
                        object : DatagramSocket(0, InetAddress.getByName("127.0.0.1")) {
                            override fun send(p: DatagramPacket) {
                            }

                            override fun setSoTimeout(timeout: Int) {
                                observedTimeouts.add(timeout)
                                super.setSoTimeout(timeout)
                                started.countDown()
                            }
                        }
                    }
                )
            } finally {
                done.countDown()
            }
        }
        worker.start()
        assertTrue(started.await(2, TimeUnit.SECONDS))
        val interruptStartNs = System.nanoTime()
        worker.interrupt()
        assertTrue("scanTargets should exit promptly after interrupt", done.await(1500, TimeUnit.MILLISECONDS))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - interruptStartNs)
        assertTrue("elapsed=$elapsedMs ms should be well below 5000ms scan timeout", elapsedMs < 1000L)
        assertTrue(observedTimeouts.isNotEmpty())
        assertTrue("socket timeouts must be capped <= 200ms: $observedTimeouts", observedTimeouts.all { it in 1..200 })
    }

    private class InMemoryHandler(
        private val nodeId: String,
        private val name: String,
        private val token: String
    ) : LanSyncProcess.Handler {
        @Volatile
        var enabled: Boolean = true
        private val state = LanSyncJournal.State.empty()

        override fun isEnabled(): Boolean = enabled

        @Synchronized
        override fun info(): LanSyncProtocol.NodeInfo = LanSyncProtocol.NodeInfo(
            protocol = LanSyncProtocol.PROTOCOL,
            nodeId = nodeId,
            role = LanSyncCoordinator.ROLE_PEER,
            name = name,
            deviceType = "tv",
            epoch = state.epoch,
            latestSeq = state.latestSeq,
            authRequired = true,
            groupHash = LanSyncProtocol.groupHash(token)
        )

        override fun verifyToken(candidate: String?): Boolean =
            LanSyncProtocol.tokenMatches(token, candidate)

        @Synchronized
        override fun changesSince(since: Long, limit: Int): LanSyncProtocol.ChangesPage =
            state.changesSince(since, limit, nodeId)

        @Synchronized
        override fun receivePush(request: LanSyncProtocol.PushRequest): LanSyncProtocol.PushResponse {
            val winners = state.applyRemoteWinning(request.entries, request.fromNodeId)
            val accepted = winners.size
            val ignored = request.entries.size - accepted
            return LanSyncProtocol.PushResponse(
                protocol = LanSyncProtocol.PROTOCOL,
                nodeId = nodeId,
                epoch = state.epoch,
                accepted = accepted,
                ignored = ignored,
                latestSeq = state.latestSeq
            )
        }
    }

    private fun throwingStream(): InputStream = object : InputStream() {
        override fun read(): Int {
            throw AssertionError("Request body must not be read")
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            throw AssertionError("Request body must not be read")
        }
    }

    private fun fakeSession(
        method: Method,
        remoteIp: String = "192.168.1.20",
        headers: Map<String, String> = emptyMap(),
        parameters: Map<String, List<String>> = emptyMap(),
        input: InputStream = ByteArrayInputStream(ByteArray(0))
    ): IHTTPSession = Proxy.newProxyInstance(
        IHTTPSession::class.java.classLoader,
        arrayOf(IHTTPSession::class.java)
    ) { _, invoked, _ ->
        when (invoked.name) {
            "getMethod" -> method
            "getRemoteIpAddress" -> remoteIp
            "getHeaders" -> headers
            "getParameters" -> parameters
            "getInputStream" -> input
            else -> throw AssertionError("Unexpected session access: ${invoked.name}")
        }
    } as IHTTPSession

    @Test
    fun transportSendsInfoTokenPreservesBasePathMaps429AndSupportsIpv6Loopback() {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val baseWithPrefix = "http://127.0.0.1:${server.port}/tv-sync"
            val infoJson = LanSyncProtocol.NodeInfo(
                protocol = LanSyncProtocol.PROTOCOL,
                nodeId = "relay-wan",
                role = LanSyncCoordinator.ROLE_RELAY,
                name = "Home-Relay",
                deviceType = "relay",
                epoch = "e1",
                latestSeq = 0L,
                authRequired = true,
                groupHash = LanSyncProtocol.groupHash(testToken)
            ).encode()
            val pageJson = LanSyncProtocol.ChangesPage(
                protocol = LanSyncProtocol.PROTOCOL,
                nodeId = "relay-wan",
                epoch = "e1",
                latestSeq = 0L,
                nextSeq = 0L,
                hasMore = false,
                changes = emptyList()
            ).encode()
            val pushJson = LanSyncProtocol.PushResponse(
                protocol = LanSyncProtocol.PROTOCOL,
                nodeId = "relay-wan",
                epoch = "e1",
                accepted = 0,
                ignored = 0,
                latestSeq = 0L
            ).encode()

            server.enqueue(MockResponse().setResponseCode(200).setBody(infoJson))
            server.enqueue(MockResponse().setResponseCode(200).setBody(pageJson))
            server.enqueue(MockResponse().setResponseCode(200).setBody(pushJson))
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "30").setBody("{\"error\":\"TOO_MANY_REQUESTS\"}"))

            val transport = LanSyncTransport()

            val info = transport.info(baseWithPrefix, testToken)
            assertEquals("relay-wan", info.nodeId)
            val infoReq = server.takeRequest(2, TimeUnit.SECONDS)
            assertEquals("/tv-sync/lan-sync/v1/info", infoReq?.path)
            assertEquals(testToken, infoReq?.getHeader(LanSyncProtocol.HEADER_TOKEN))

            transport.pull(baseWithPrefix, 0L, 50, testToken)
            val pullReq = server.takeRequest(2, TimeUnit.SECONDS)
            assertEquals("/tv-sync/lan-sync/v1/history/changes?since=0&limit=50", pullReq?.path)

            transport.push(baseWithPrefix, LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "phone-1", emptyList()), testToken)
            val pushReq = server.takeRequest(2, TimeUnit.SECONDS)
            assertEquals("/tv-sync/lan-sync/v1/history/changes", pushReq?.path)

            val rateLimited = assertThrows(LanSyncCoordinator.Failure::class.java) {
                transport.info(baseWithPrefix, testToken)
            }
            assertEquals(LanSyncCoordinator.CODE_RATE_LIMITED, rateLimited.code)
        } finally {
            server.shutdown()
        }

        // Verify IPv6 literal transport [::1] when host supports IPv6 loopback.
        val ipv6Server = MockWebServer()
        val startedV6 = try {
            ipv6Server.start(InetAddress.getByName("::1"), 0)
            true
        } catch (_: Exception) {
            false
        }
        if (startedV6) {
            try {
                val infoJson = LanSyncProtocol.NodeInfo(
                    protocol = LanSyncProtocol.PROTOCOL,
                    nodeId = "relay-v6",
                    role = LanSyncCoordinator.ROLE_RELAY,
                    name = "Home-V6",
                    deviceType = "relay",
                    epoch = "e1",
                    latestSeq = 0L,
                    authRequired = true,
                    groupHash = LanSyncProtocol.groupHash(testToken)
                ).encode()
                ipv6Server.enqueue(MockResponse().setResponseCode(200).setBody(infoJson))
                val info = LanSyncTransport().info("http://[::1]:${ipv6Server.port}", testToken)
                assertEquals("relay-v6", info.nodeId)
                assertEquals(testToken, ipv6Server.takeRequest(2, TimeUnit.SECONDS)?.getHeader(LanSyncProtocol.HEADER_TOKEN))
            } finally {
                ipv6Server.shutdown()
            }
        }
    }

    @Test
    fun transportSurvivesSequentialRequestsAgainstHttp10ServerClosingWithoutConnectionHeader() {
        val infoJson = LanSyncProtocol.NodeInfo(
            protocol = LanSyncProtocol.PROTOCOL,
            nodeId = "relay-http10",
            role = LanSyncCoordinator.ROLE_RELAY,
            name = "Home-PC",
            deviceType = "relay",
            epoch = "ep-http10",
            latestSeq = 1L,
            authRequired = true,
            groupHash = testGroupHash
        ).encode()
        val pageJson = LanSyncProtocol.ChangesPage(
            protocol = LanSyncProtocol.PROTOCOL,
            nodeId = "relay-http10",
            epoch = "ep-http10",
            latestSeq = 1L,
            nextSeq = 1L,
            hasMore = false,
            changes = emptyList()
        ).encode()
        val pushJson = LanSyncProtocol.PushResponse(
            protocol = LanSyncProtocol.PROTOCOL,
            nodeId = "relay-http10",
            epoch = "ep-http10",
            accepted = 1,
            ignored = 0,
            latestSeq = 2L
        ).encode()
        val responses = listOf(infoJson, pageJson, pushJson)
        val observedConnections = CopyOnWriteArrayList<String>()
        val acceptedCount = AtomicInteger(0)

        ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { serverSocket ->
            serverSocket.soTimeout = 3000
            val serverThread = Thread {
                for (body in responses) {
                    val socket = try {
                        serverSocket.accept()
                    } catch (_: IOException) {
                        break
                    }
                    acceptedCount.incrementAndGet()
                    socket.use { client ->
                        client.soTimeout = 2000
                        val input = BufferedInputStream(client.getInputStream())
                        val headerBytes = ArrayList<Byte>()
                        var prev3 = -1
                        var prev2 = -1
                        var prev1 = -1
                        while (true) {
                            val b = input.read()
                            if (b == -1) break
                            headerBytes.add(b.toByte())
                            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                                break
                            }
                            prev3 = prev2
                            prev2 = prev1
                            prev1 = b
                        }
                        val headerText = String(headerBytes.toByteArray(), Charsets.ISO_8859_1)
                        var contentLength = 0
                        var connHeader = ""
                        for (line in headerText.split("\r\n").drop(1)) {
                            val idx = line.indexOf(':')
                            if (idx <= 0) continue
                            val name = line.substring(0, idx).trim().lowercase()
                            val value = line.substring(idx + 1).trim()
                            if (name == "content-length") {
                                contentLength = value.toIntOrNull() ?: 0
                            } else if (name == "connection") {
                                connHeader = value.lowercase()
                            }
                        }
                        observedConnections.add(connHeader)
                        var remaining = contentLength
                        val sink = ByteArray(1024)
                        while (remaining > 0) {
                            val read = input.read(sink, 0, minOf(sink.size, remaining))
                            if (read == -1) break
                            remaining -= read
                        }
                        // Simulate Python BaseHTTPRequestHandler default HTTP/1.0 response:
                        // Content-Length present, NO Connection header, and immediate TCP close.
                        val bodyBytes = body.toByteArray(Charsets.UTF_8)
                        val wireResponse = buildString {
                            append("HTTP/1.0 200 OK\r\n")
                            append("Content-Type: application/json; charset=utf-8\r\n")
                            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
                            append("\r\n")
                        }.toByteArray(Charsets.ISO_8859_1)
                        client.getOutputStream().write(wireResponse)
                        client.getOutputStream().write(bodyBytes)
                        client.getOutputStream().flush()
                    }
                }
            }
            serverThread.start()
            try {
                val baseUrl = "http://127.0.0.1:${serverSocket.localPort}"
                val transport = LanSyncTransport()

                val info = transport.info(baseUrl, testToken)
                assertEquals("relay-http10", info.nodeId)

                val page = transport.pull(baseUrl, 0L, 200, testToken)
                assertEquals(1L, page.latestSeq)

                val pushed = transport.push(
                    baseUrl,
                    LanSyncProtocol.PushRequest(LanSyncProtocol.PROTOCOL, "node-a", listOf(sampleEntry())),
                    testToken
                )
                assertEquals(1, pushed.accepted)
                assertEquals(2L, pushed.latestSeq)
            } finally {
                serverSocket.close()
                serverThread.join(3000L)
            }
            assertEquals(3, acceptedCount.get())
            assertEquals(listOf("close", "close", "close"), observedConnections)
        }
    }

    @Test
    fun discoveryFormatsAndScansHttpsAnnounceSchemeAlongsideHttp() {
        assertEquals("https://192.168.1.5:9979", LanSyncDiscovery.formatBaseUrl("192.168.1.5", 9979, "https"))
        assertEquals("https://[fd00::1]:9979", LanSyncDiscovery.formatBaseUrl("FD00::1", 9979, "https"))
        assertEquals("https://192.168.1.5", LanSyncDiscovery.formatBaseUrl("192.168.1.5", 443, "https"))
        assertEquals("https://[fd00::1]", LanSyncDiscovery.formatBaseUrl("FD00::1", 443, "https"))
        assertEquals("https://192.168.1.5", LanSyncSettings.normalizeRelayUrl(LanSyncDiscovery.formatBaseUrl("192.168.1.5", 443, "https")))
        assertEquals("http://192.168.1.5:80", LanSyncDiscovery.formatBaseUrl("192.168.1.5", 80, "http"))
        assertEquals("http://192.168.1.5:80", LanSyncSettings.normalizeRelayUrl(LanSyncDiscovery.formatBaseUrl("192.168.1.5", 80, "http")))
        assertEquals("http://192.168.1.5:9978", LanSyncDiscovery.formatBaseUrl("192.168.1.5", 9978, "http"))

        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { fakeResponder ->
            fakeResponder.soTimeout = 1000
            val thread = Thread {
                val buf = ByteArray(2048)
                val req = DatagramPacket(buf, buf.size)
                try {
                    fakeResponder.receive(req)
                    val replies = listOf(
                        LanSyncProtocol.DiscoveryPacket.announce(
                            nodeId = "relay-tls-443",
                            role = "relay",
                            name = "TLS-443-Relay",
                            deviceType = "relay",
                            httpPort = 443,
                            authRequired = true,
                            groupHash = testGroupHash,
                            scheme = "https"
                        ),
                        LanSyncProtocol.DiscoveryPacket.announce(
                            nodeId = "relay-tls",
                            role = "relay",
                            name = "TLS-Relay",
                            deviceType = "relay",
                            httpPort = 9979,
                            authRequired = true,
                            groupHash = testGroupHash,
                            scheme = "https"
                        ),
                        LanSyncProtocol.DiscoveryPacket.announce(
                            nodeId = "peer-http",
                            role = "peer",
                            name = "Plain-TV",
                            deviceType = "tv",
                            httpPort = 9978,
                            authRequired = true,
                            groupHash = testGroupHash
                        )
                    )
                    for (reply in replies) {
                        val bytes = reply.encode().toByteArray(Charsets.UTF_8)
                        fakeResponder.send(DatagramPacket(bytes, bytes.size, req.address, req.port))
                    }
                } catch (_: IOException) {
                }
            }
            thread.start()
            try {
                val nodes = LanSyncDiscovery.scanTargets(
                    targets = listOf(InetAddress.getByName("127.0.0.1")),
                    selfNodeId = "node-self",
                    groupHash = testGroupHash,
                    timeoutMs = 350L,
                    port = fakeResponder.localPort
                )
                assertEquals(listOf("relay-tls-443", "relay-tls", "peer-http"), nodes.map { it.nodeId })
                assertEquals("https://127.0.0.1", nodes[0].baseUrl)
                assertEquals("https://127.0.0.1:9979", nodes[1].baseUrl)
                assertEquals("http://127.0.0.1:9978", nodes[2].baseUrl)
            } finally {
                thread.join(1500L)
            }
        }
    }
}
