package com.fongmi.android.tv.sync.lan

import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * Bounded HTTP/HTTPS transport for incremental playback history sync.
 *
 * Validates every target URL against [LanSyncSettings.normalizeRelayUrl] (or strict
 * [LanSyncSettings.normalizeLanPeerUrl] when [allowWan] is false) before dialing,
 * disables HTTP/HTTPS redirects and system proxies, and bounds all response reads in memory.
 */
class LanSyncTransport @JvmOverloads constructor(
    connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    readTimeoutMs: Long = DEFAULT_READ_TIMEOUT_MS,
    private val allowWan: Boolean = true
) : LanSyncCoordinator.RemoteClient {

    private val client: OkHttpClient = BASE_CLIENT.newBuilder()
        .connectTimeout(connectTimeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        .writeTimeout(readTimeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        .build()

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var canceled: Boolean = false

    fun cancel() {
        canceled = true
        activeCall?.cancel()
    }

    @Throws(IOException::class)
    override fun info(baseUrl: String): LanSyncProtocol.NodeInfo = info(baseUrl, "")

    @Throws(IOException::class)
    override fun info(baseUrl: String, token: String): LanSyncProtocol.NodeInfo {
        checkNotCanceled()
        val base = validateBaseUrl(baseUrl)
        val endpoint = buildEndpoint(base, LanSyncProtocol.PATH_INFO)
        val builder = newRequestBuilder(endpoint).get()
        if (token.isNotBlank()) {
            attachToken(builder, token)
        }
        val bodyText = executeAndReadBody(builder.build(), MAX_METADATA_RESPONSE_BYTES)
        return try {
            LanSyncProtocol.NodeInfo.decode(bodyText)
        } catch (e: RuntimeException) {
            throw LanSyncCoordinator.Failure(
                LanSyncCoordinator.CODE_PROTOCOL_MISMATCH,
                e.message ?: LanSyncCoordinator.CODE_PROTOCOL_MISMATCH,
                e
            )
        }
    }

    @Throws(IOException::class)
    override fun pull(
        baseUrl: String,
        since: Long,
        limit: Int,
        token: String
    ): LanSyncProtocol.ChangesPage {
        checkNotCanceled()
        val base = validateBaseUrl(baseUrl)
        val endpoint = buildEndpoint(base, LanSyncProtocol.PATH_CHANGES).newBuilder()
            .addQueryParameter("since", since.toString())
            .addQueryParameter("limit", limit.toString())
            .build()
        val builder = newRequestBuilder(endpoint).get()
        attachToken(builder, token)
        val bodyText = executeAndReadBody(builder.build(), LanSyncProtocol.MAX_DOCUMENT_BYTES)
        return try {
            LanSyncProtocol.ChangesPage.decode(bodyText)
        } catch (e: RuntimeException) {
            throw LanSyncCoordinator.Failure(
                LanSyncCoordinator.CODE_PROTOCOL_MISMATCH,
                e.message ?: LanSyncCoordinator.CODE_PROTOCOL_MISMATCH,
                e
            )
        }
    }

    @Throws(IOException::class)
    override fun push(
        baseUrl: String,
        request: LanSyncProtocol.PushRequest,
        token: String
    ): LanSyncProtocol.PushResponse {
        checkNotCanceled()
        val base = validateBaseUrl(baseUrl)
        val endpoint = buildEndpoint(base, LanSyncProtocol.PATH_CHANGES)
        val payloadBytes = request.encode().toByteArray(Charsets.UTF_8)
        val builder = newRequestBuilder(endpoint)
            .post(payloadBytes.toRequestBody(JSON_MEDIA_TYPE))
        attachToken(builder, token)
        val bodyText = executeAndReadBody(builder.build(), MAX_METADATA_RESPONSE_BYTES)
        return try {
            LanSyncProtocol.PushResponse.decode(bodyText)
        } catch (e: RuntimeException) {
            throw LanSyncCoordinator.Failure(
                LanSyncCoordinator.CODE_PROTOCOL_MISMATCH,
                e.message ?: LanSyncCoordinator.CODE_PROTOCOL_MISMATCH,
                e
            )
        }
    }

    private fun newRequestBuilder(endpoint: HttpUrl): Request.Builder = Request.Builder()
        .url(endpoint)
        .header("Cache-Control", "no-cache")
        .header("Accept", "application/json")
        // HTTP/1.0 relays close after each response and may omit Connection: close; declaring
        // Connection: close prevents OkHttp from pooling a closed socket with retryOnConnectionFailure(false).
        .header("Connection", "close")

    private fun buildEndpoint(base: HttpUrl, apiPath: String): HttpUrl {
        val prefix = base.encodedPath.trimEnd('/')
        return base.newBuilder()
            .encodedPath(prefix + apiPath)
            .build()
    }

    private fun validateBaseUrl(baseUrl: String): HttpUrl {
        val normalized = try {
            if (allowWan) {
                LanSyncSettings.normalizeRelayUrl(baseUrl)
            } else {
                LanSyncSettings.normalizeLanPeerUrl(baseUrl)
            }
        } catch (e: IllegalArgumentException) {
            throw LanSyncCoordinator.Failure(CODE_INVALID_TARGET_URL, CODE_INVALID_TARGET_URL, e)
        }
        if (normalized.isEmpty()) {
            throw LanSyncCoordinator.Failure(CODE_INVALID_TARGET_URL)
        }
        return normalized.toHttpUrlOrNull()
            ?: throw LanSyncCoordinator.Failure(CODE_INVALID_TARGET_URL)
    }

    private fun attachToken(builder: Request.Builder, token: String) {
        try {
            builder.header(LanSyncProtocol.HEADER_TOKEN, token)
        } catch (e: IllegalArgumentException) {
            throw LanSyncCoordinator.Failure(
                LanSyncCoordinator.CODE_UNAUTHORIZED,
                "INVALID_TOKEN_HEADER",
                e
            )
        }
    }

    private fun executeAndReadBody(request: Request, maxBytes: Int): String {
        checkNotCanceled()
        val call = client.newCall(request)
        activeCall = call
        if (canceled || Thread.currentThread().isInterrupted) {
            call.cancel()
            activeCall = null
            throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_SYNC_CANCELED)
        }
        try {
            call.execute().use { response ->
                val code = response.code
                if (code == 401) {
                    throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_UNAUTHORIZED)
                }
                if (code == 429) {
                    throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_RATE_LIMITED)
                }
                if (code !in 200..299) {
                    throw LanSyncCoordinator.Failure("HTTP_$code")
                }
                val body = response.body
                val declaredLength = body.contentLength()
                if (declaredLength > maxBytes.toLong()) {
                    throw LanSyncCoordinator.Failure(
                        LanSyncCoordinator.CODE_PROTOCOL_MISMATCH,
                        "RESPONSE_TOO_LARGE"
                    )
                }
                return readBoundedUtf8(body.byteStream(), maxBytes)
            }
        } catch (e: LanSyncCoordinator.Failure) {
            throw e
        } catch (e: IOException) {
            if (canceled || call.isCanceled() || Thread.currentThread().isInterrupted) {
                throw LanSyncCoordinator.Failure(
                    LanSyncCoordinator.CODE_SYNC_CANCELED,
                    LanSyncCoordinator.CODE_SYNC_CANCELED,
                    e
                )
            }
            throw e
        } finally {
            activeCall = null
        }
    }

    private fun readBoundedUtf8(input: InputStream, maxBytes: Int): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(READ_BUFFER_SIZE)
        input.use { stream ->
            while (true) {
                checkNotCanceled()
                val read = stream.read(buffer)
                if (read == -1) break
                if (output.size() + read > maxBytes) {
                    throw LanSyncCoordinator.Failure(
                        LanSyncCoordinator.CODE_PROTOCOL_MISMATCH,
                        "RESPONSE_TOO_LARGE"
                    )
                }
                output.write(buffer, 0, read)
            }
        }
        return try {
            StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(output.toByteArray()))
                .toString()
        } catch (e: CharacterCodingException) {
            throw LanSyncCoordinator.Failure(
                LanSyncCoordinator.CODE_PROTOCOL_MISMATCH,
                "INVALID_UTF8",
                e
            )
        }
    }

    private fun checkNotCanceled() {
        if (canceled || Thread.currentThread().isInterrupted) {
            throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_SYNC_CANCELED)
        }
    }

    private object DirectSocketFactory : SocketFactory() {
        override fun createSocket(): Socket = Socket(Proxy.NO_PROXY)

        override fun createSocket(host: String, port: Int): Socket =
            connect(InetSocketAddress(host, port))

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            connect(InetSocketAddress(host, port), InetSocketAddress(localHost, localPort))

        override fun createSocket(host: InetAddress, port: Int): Socket =
            connect(InetSocketAddress(host, port))

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            connect(InetSocketAddress(address, port), InetSocketAddress(localAddress, localPort))

        private fun connect(remote: InetSocketAddress, local: InetSocketAddress? = null): Socket {
            val socket = Socket(Proxy.NO_PROXY)
            try {
                if (local != null) socket.bind(local)
                socket.connect(remote)
                return socket
            } catch (e: IOException) {
                try {
                    socket.close()
                } catch (_: IOException) {
                }
                throw e
            }
        }
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 1500L
        const val DEFAULT_READ_TIMEOUT_MS = 4000L
        const val WAN_CONNECT_TIMEOUT_MS = 6000L
        const val WAN_READ_TIMEOUT_MS = 12000L
        const val CODE_INVALID_TARGET_URL = "INVALID_TARGET_URL"

        private const val MAX_METADATA_RESPONSE_BYTES = 16 * 1024
        private const val READ_BUFFER_SIZE = 8192
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val BASE_CLIENT: OkHttpClient = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .socketFactory(DirectSocketFactory)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }
}
