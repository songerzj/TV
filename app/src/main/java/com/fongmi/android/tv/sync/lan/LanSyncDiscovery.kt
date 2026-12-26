package com.fongmi.android.tv.sync.lan

import com.fongmi.android.tv.diagnostics.DiagnosticManager
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * UDP LAN discovery client and foreground responder for relays and P2P peers.
 *
 * Always derives discovered HTTP base URLs from the actual UDP sender IP and rejects non-local peers.
 */
object LanSyncDiscovery {
    const val DEFAULT_SCAN_TIMEOUT_MS = 2000L
    const val DEFAULT_PROBE_TIMEOUT_MS = 1500L

    private const val MAX_PACKET_BYTES = 4096
    private const val RECEIVE_POLL_TIMEOUT_MS = 200L
    private const val RESPONDER_SO_TIMEOUT_MS = 250
    private const val STOP_JOIN_TIMEOUT_MS = 2000L
    private const val MAX_CONSECUTIVE_IO_ERRORS = 50
    private const val LIMITED_BROADCAST_HOST = "255.255.255.255"

    data class DiscoveredNode(
        val baseUrl: String,
        val nodeId: String,
        val role: String,
        val name: String,
        val deviceType: String,
        val authRequired: Boolean,
        val groupHash: String,
        val seenAtMs: Long
    )

    @JvmStatic
    @JvmOverloads
    fun scan(
        selfNodeId: String,
        groupHash: String,
        timeoutMs: Long = DEFAULT_SCAN_TIMEOUT_MS,
        port: Int = LanSyncProtocol.DEFAULT_DISCOVERY_PORT
    ): List<DiscoveredNode> = scanTargets(
        targets = collectBroadcastTargets(),
        selfNodeId = selfNodeId,
        groupHash = groupHash,
        timeoutMs = timeoutMs,
        port = port
    )

    internal fun scanTargets(
        targets: Collection<InetAddress>,
        selfNodeId: String,
        groupHash: String,
        timeoutMs: Long,
        port: Int,
        socketFactory: () -> DatagramSocket = { DatagramSocket() }
    ): List<DiscoveredNode> {
        if (selfNodeId.isBlank() || timeoutMs <= 0L || port !in 1..65535 || targets.isEmpty()) {
            return emptyList()
        }
        if (Thread.currentThread().isInterrupted) return emptyList()
        val allowedTargets = targets.filter { isAllowedScanTarget(it) }
        if (allowedTargets.isEmpty()) {
            return emptyList()
        }
        val probeBytes = try {
            LanSyncProtocol.DiscoveryPacket.discover(selfNodeId, groupHash)
                .encode()
                .toByteArray(Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            return emptyList()
        }

        val discovered = LinkedHashMap<String, DiscoveredNode>()
        try {
            socketFactory().use { socket ->
                try {
                    socket.broadcast = true
                } catch (_: SocketException) {
                }
                for (target in allowedTargets) {
                    try {
                        socket.send(DatagramPacket(probeBytes, probeBytes.size, target, port))
                    } catch (_: IOException) {
                        // Ignore per-interface broadcast failures and continue with other targets.
                    }
                }

                val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                val buffer = ByteArray(MAX_PACKET_BYTES)
                val packet = DatagramPacket(buffer, buffer.size)

                while (!Thread.currentThread().isInterrupted) {
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                    if (remainingMs <= 0L) break
                    socket.soTimeout = remainingMs.coerceIn(1L, RECEIVE_POLL_TIMEOUT_MS).toInt()
                    packet.length = buffer.size
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: IOException) {
                        break
                    }

                    val senderHost = packet.address?.hostAddress ?: continue
                    if (!DiagnosticManager.isLocalPeer(senderHost)) continue
                    val announce = decodePacket(packet) ?: continue
                    if (announce.type != LanSyncProtocol.DiscoveryPacket.TYPE_ANNOUNCE) continue
                    if (announce.nodeId == selfNodeId) continue

                    val node = DiscoveredNode(
                        baseUrl = formatBaseUrl(senderHost, announce.httpPort, announce.scheme),
                        nodeId = announce.nodeId,
                        role = announce.role,
                        name = announce.name,
                        deviceType = announce.deviceType,
                        authRequired = announce.authRequired,
                        groupHash = announce.groupHash,
                        seenAtMs = System.currentTimeMillis()
                    )
                    discovered[node.nodeId] = node
                }
            }
        } catch (_: IOException) {
            // Return any nodes discovered before the socket error.
        } catch (_: SecurityException) {
            return emptyList()
        }

        return discovered.values.sortedWith(
            compareBy<DiscoveredNode>(
                { !it.role.equals(LanSyncCoordinator.ROLE_RELAY, ignoreCase = true) },
                { it.name.lowercase(Locale.ROOT) },
                { it.nodeId }
            )
        )
    }

    @JvmStatic
    @JvmOverloads
    fun probeUnicast(
        host: String,
        port: Int,
        selfNodeId: String,
        groupHash: String,
        timeoutMs: Long = DEFAULT_PROBE_TIMEOUT_MS
    ): LanSyncProtocol.DiscoveryPacket? {
        val bareHost = stripHostBrackets(host)
        if (bareHost.isEmpty() || !DiagnosticManager.isLocalPeer(bareHost)) return null
        if (port !in 1..65535 || selfNodeId.isBlank() || timeoutMs <= 0L) return null
        if (Thread.currentThread().isInterrupted) return null

        val probeBytes = try {
            LanSyncProtocol.DiscoveryPacket.discover(selfNodeId, groupHash)
                .encode()
                .toByteArray(Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            return null
        }

        return try {
            val targetAddress = InetAddress.getByName(bareHost)
            DatagramSocket().use { socket ->
                socket.send(DatagramPacket(probeBytes, probeBytes.size, targetAddress, port))
                val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                val buffer = ByteArray(MAX_PACKET_BYTES)
                val packet = DatagramPacket(buffer, buffer.size)

                while (!Thread.currentThread().isInterrupted) {
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                    if (remainingMs <= 0L) break
                    socket.soTimeout = remainingMs.coerceIn(1L, RECEIVE_POLL_TIMEOUT_MS).toInt()
                    packet.length = buffer.size
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: IOException) {
                        return null
                    }

                    val senderHost = packet.address?.hostAddress ?: continue
                    if (!DiagnosticManager.isLocalPeer(senderHost)) continue
                    if (packet.address != targetAddress || packet.port != port) continue
                    val announce = decodePacket(packet) ?: continue
                    if (announce.type != LanSyncProtocol.DiscoveryPacket.TYPE_ANNOUNCE) continue
                    if (announce.nodeId == selfNodeId) continue
                    return announce
                }
                null
            }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    class Responder internal constructor(
        private val port: Int,
        private val provider: () -> LanSyncProtocol.DiscoveryPacket?,
        private val socketBinder: (Int) -> DatagramSocket?
    ) {
        @JvmOverloads
        constructor(
            port: Int = LanSyncProtocol.DEFAULT_DISCOVERY_PORT,
            provider: () -> LanSyncProtocol.DiscoveryPacket?
        ) : this(port, provider, ::defaultBindSocket)

        private val lock = Any()
        private val running = AtomicBoolean(false)

        @Volatile
        private var socket: DatagramSocket? = null

        @Volatile
        private var worker: Thread? = null

        @Volatile
        private var actualPort: Int = 0

        fun boundPort(): Int = actualPort

        fun isRunning(): Boolean = running.get() && socket?.isClosed == false

        /** Starts listening for local UDP discovery probes; returns false if binding fails. */
        fun start(): Boolean {
            synchronized(lock) {
                val existing = socket
                if (running.get() && existing != null && !existing.isClosed) {
                    return true
                }
                if (port !in 0..65535) {
                    return false
                }
                val boundSocket = socketBinder(port) ?: return false
                socket = boundSocket
                actualPort = boundSocket.localPort
                running.set(true)
                val thread = Thread({ serveLoop(boundSocket) }, "lan-sync-discovery-responder").apply {
                    isDaemon = true
                }
                worker = thread
                thread.start()
                return true
            }
        }

        fun stop() {
            val activeWorker: Thread?
            synchronized(lock) {
                running.set(false)
                val activeSocket = socket
                socket = null
                activeWorker = worker
                worker = null
                actualPort = 0
                try {
                    activeSocket?.close()
                } catch (_: Exception) {
                }
            }
            if (activeWorker != null && activeWorker !== Thread.currentThread() && activeWorker.isAlive) {
                try {
                    activeWorker.join(STOP_JOIN_TIMEOUT_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }

        private fun serveLoop(sock: DatagramSocket) {
            val buffer = ByteArray(MAX_PACKET_BYTES)
            val packet = DatagramPacket(buffer, buffer.size)
            var consecutiveErrors = 0
            try {
                while (running.get() && !sock.isClosed) {
                    packet.length = buffer.size
                    try {
                        sock.receive(packet)
                        consecutiveErrors = 0
                    } catch (_: SocketTimeoutException) {
                        consecutiveErrors = 0
                        continue
                    } catch (_: IOException) {
                        if (!running.get() || sock.isClosed) break
                        consecutiveErrors++
                        if (consecutiveErrors > MAX_CONSECUTIVE_IO_ERRORS) break
                        continue
                    }
                    handleDatagram(sock, packet)
                }
            } finally {
                try {
                    sock.close()
                } catch (_: Exception) {
                }
                synchronized(lock) {
                    if (socket === sock) {
                        running.set(false)
                        socket = null
                        worker = null
                        actualPort = 0
                    }
                }
            }
        }

        private fun handleDatagram(sock: DatagramSocket, packet: DatagramPacket) {
            val senderAddress = packet.address ?: return
            val senderHost = senderAddress.hostAddress ?: return
            if (!DiagnosticManager.isLocalPeer(senderHost)) return
            if (packet.port !in 1..65535) return

            val discover = decodePacket(packet) ?: return
            if (discover.type != LanSyncProtocol.DiscoveryPacket.TYPE_DISCOVER) return

            val announce = try {
                provider()
            } catch (_: RuntimeException) {
                null
            } ?: return
            if (announce.type != LanSyncProtocol.DiscoveryPacket.TYPE_ANNOUNCE) return

            val senderNodeId = discover.fromNodeId.ifEmpty { discover.nodeId }
            if (senderNodeId == announce.nodeId) return

            val replyBytes = announce.encode().toByteArray(Charsets.UTF_8)
            val reply = DatagramPacket(replyBytes, replyBytes.size, senderAddress, packet.port)
            try {
                sock.send(reply)
            } catch (_: IOException) {
                // Ignore transient send errors to unreachable peers.
            }
        }
    }

    internal fun formatBaseUrl(hostAddress: String, httpPort: Int, scheme: String = "http"): String {
        val normalizedScheme = scheme.lowercase(Locale.ROOT)
        val canonicalHost = if (':' in hostAddress) {
            "[${hostAddress.lowercase(Locale.ROOT)}]"
        } else {
            hostAddress
        }
        return if (normalizedScheme == "https" && httpPort == 443) {
            "$normalizedScheme://$canonicalHost"
        } else {
            "$normalizedScheme://$canonicalHost:$httpPort"
        }
    }

    internal fun isAllowedScanTarget(address: InetAddress?): Boolean {
        val host = address?.hostAddress ?: return false
        return host == LIMITED_BROADCAST_HOST || DiagnosticManager.isLocalPeer(host)
    }

    internal fun defaultBindSocket(requestedPort: Int): DatagramSocket? {
        var candidate: DatagramSocket? = null
        return try {
            candidate = DatagramSocket(null)
            candidate.reuseAddress = true
            try {
                candidate.broadcast = true
            } catch (_: SocketException) {
            }
            candidate.bind(InetSocketAddress(requestedPort))
            candidate.soTimeout = RESPONDER_SO_TIMEOUT_MS
            candidate
        } catch (_: IOException) {
            try {
                candidate?.close()
            } catch (_: Exception) {
            }
            null
        } catch (_: SecurityException) {
            try {
                candidate?.close()
            } catch (_: Exception) {
            }
            null
        }
    }

    private fun collectBroadcastTargets(): Set<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    val usable = try {
                        iface.isUp && !iface.isLoopback && !iface.isPointToPoint
                    } catch (_: SocketException) {
                        false
                    }
                    if (!usable) continue
                    for (ifaceAddr in iface.interfaceAddresses) {
                        val localHost = ifaceAddr.address?.hostAddress ?: continue
                        if (!DiagnosticManager.isLocalPeer(localHost)) continue
                        val broadcast = ifaceAddr.broadcast
                        if (broadcast is Inet4Address && DiagnosticManager.isLocalPeer(broadcast.hostAddress)) {
                            targets.add(broadcast)
                        }
                    }
                }
            }
        } catch (_: SocketException) {
        } catch (_: SecurityException) {
        }
        try {
            targets.add(InetAddress.getByName(LIMITED_BROADCAST_HOST))
        } catch (_: IOException) {
        }
        return targets
    }

    private fun decodePacket(packet: DatagramPacket): LanSyncProtocol.DiscoveryPacket? {
        if (packet.length <= 0) return null
        val text = try {
            StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(packet.data, packet.offset, packet.length))
                .toString()
        } catch (_: CharacterCodingException) {
            return null
        }
        return try {
            LanSyncProtocol.DiscoveryPacket.decode(text)
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun stripHostBrackets(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length > 2) {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed
        }
    }
}
