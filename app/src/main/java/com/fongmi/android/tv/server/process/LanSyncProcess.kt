package com.fongmi.android.tv.server.process

import com.fongmi.android.tv.diagnostics.DiagnosticManager
import com.fongmi.android.tv.server.impl.Process
import com.fongmi.android.tv.sync.lan.LanSyncManager
import com.fongmi.android.tv.sync.lan.LanSyncProtocol
import com.google.gson.JsonObject
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.Response.Status
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Embedded NanoHTTPD endpoint serving LAN-only P2P incremental history sync.
 *
 * Registered in [com.fongmi.android.tv.server.Nano] before generic POST body parsing so
 * peer, auth, media-type, and Content-Length guards run before reading request bytes.
 */
class LanSyncProcess(
    private val handlerProvider: () -> Handler
) : Process {

    constructor(handler: Handler) : this({ handler })

    constructor() : this({ defaultHandlerProvider() })

    interface Handler {
        fun isEnabled(): Boolean
        fun info(): LanSyncProtocol.NodeInfo
        fun verifyToken(candidate: String?): Boolean
        fun changesSince(since: Long, limit: Int): LanSyncProtocol.ChangesPage
        fun receivePush(request: LanSyncProtocol.PushRequest): LanSyncProtocol.PushResponse
    }

    object DisabledHandler : Handler {
        override fun isEnabled(): Boolean = false

        override fun info(): LanSyncProtocol.NodeInfo = throw IllegalStateException("DISABLED")

        override fun verifyToken(candidate: String?): Boolean = false

        override fun changesSince(since: Long, limit: Int): LanSyncProtocol.ChangesPage =
            throw IllegalStateException("DISABLED")

        override fun receivePush(request: LanSyncProtocol.PushRequest): LanSyncProtocol.PushResponse =
            throw IllegalStateException("DISABLED")
    }

    override fun isRequest(session: IHTTPSession, url: String): Boolean =
        url == LanSyncProtocol.PATH_INFO || url == LanSyncProtocol.PATH_CHANGES

    override fun doResponse(session: IHTTPSession, url: String, files: Map<String, String>): Response {
        // 1. Strict local/private peer check before touching handler state or request body.
        if (!DiagnosticManager.isLocalPeer(session.remoteIpAddress)) {
            return errorResponse(Status.FORBIDDEN, "FORBIDDEN")
        }

        // 2. Enabled check.
        val handler = handlerProvider()
        if (!handler.isEnabled()) {
            return errorResponse(Status.SERVICE_UNAVAILABLE, "DISABLED")
        }

        // 3. Route and HTTP method check.
        return when (url) {
            LanSyncProtocol.PATH_INFO -> handleInfo(session, handler)
            LanSyncProtocol.PATH_CHANGES -> handleChanges(session, handler)
            else -> errorResponse(Status.NOT_FOUND, "NOT_FOUND")
        }
    }

    private fun handleInfo(session: IHTTPSession, handler: Handler): Response {
        if (session.method != Method.GET) {
            return errorResponse(
                Status.METHOD_NOT_ALLOWED,
                "METHOD_NOT_ALLOWED",
                mapOf("Allow" to "GET")
            )
        }
        return runHandler(handler) {
            jsonResponse(Status.OK, handler.info().encode())
        }
    }

    private fun handleChanges(session: IHTTPSession, handler: Handler): Response {
        val method = session.method
        if (method != Method.GET && method != Method.POST) {
            return errorResponse(
                Status.METHOD_NOT_ALLOWED,
                "METHOD_NOT_ALLOWED",
                mapOf("Allow" to "GET, POST")
            )
        }

        // 4. Constant-time token verification via handler (case-insensitive header lookup).
        val token = findHeader(session.headers, LanSyncProtocol.HEADER_TOKEN)
        if (!handler.verifyToken(token)) {
            return errorResponse(Status.UNAUTHORIZED, "UNAUTHORIZED")
        }

        return when (method) {
            Method.GET -> handlePull(session, handler)
            Method.POST -> handlePush(session, handler)
            else -> errorResponse(Status.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED")
        }
    }

    private fun handlePull(session: IHTTPSession, handler: Handler): Response {
        val params = session.parameters ?: emptyMap()
        val since = parseSingleParam(params, "since", 0L) { raw ->
            parseStrictNonNegativeLong(raw)
        } ?: return errorResponse(Status.BAD_REQUEST, "INVALID_SINCE")

        val limit = parseSingleParam(params, "limit", LanSyncProtocol.DEFAULT_CHANGES_LIMIT) { raw ->
            val value = parseStrictNonNegativeLong(raw) ?: return@parseSingleParam null
            if (value !in 1L..LanSyncProtocol.MAX_CHANGES_LIMIT.toLong()) null else value.toInt()
        } ?: return errorResponse(Status.BAD_REQUEST, "INVALID_LIMIT")

        return runHandler(handler) {
            val page = handler.changesSince(since = since, limit = limit)
            jsonResponse(Status.OK, page.encode())
        }
    }

    private fun handlePush(session: IHTTPSession, handler: Handler): Response {
        val headers = session.headers ?: emptyMap()
        val mediaType = findHeader(headers, "Content-Type")
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase(Locale.ROOT)
        if (mediaType != "application/json") {
            return errorResponse(Status.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE")
        }

        if (hasHeader(headers, "Transfer-Encoding")) {
            return errorResponse(Status.BAD_REQUEST, "TRANSFER_ENCODING_NOT_SUPPORTED")
        }

        val rawContentLength = findHeader(headers, "Content-Length")?.trim()
            ?: return errorResponse(Status.BAD_REQUEST, "INVALID_CONTENT_LENGTH")
        val contentLength = parseStrictPositiveLong(rawContentLength)
            ?: return errorResponse(Status.BAD_REQUEST, "INVALID_CONTENT_LENGTH")
        if (contentLength > LanSyncProtocol.MAX_POST_BYTES.toLong()) {
            return errorResponse(Status.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE")
        }

        val bodyBytes = readExactBytes(session.inputStream, contentLength.toInt())
            ?: return errorResponse(Status.BAD_REQUEST, "INCOMPLETE_BODY")
        val bodyText = decodeStrictUtf8(bodyBytes)
            ?: return errorResponse(Status.BAD_REQUEST, "INVALID_JSON")

        val pushRequest = try {
            LanSyncProtocol.PushRequest.decode(bodyText)
        } catch (e: IllegalArgumentException) {
            return errorResponse(Status.BAD_REQUEST, e.message ?: "INVALID_PAYLOAD")
        }

        return runHandler(handler) {
            val result = handler.receivePush(pushRequest)
            jsonResponse(Status.OK, result.encode())
        }
    }

    private inline fun runHandler(handler: Handler, block: () -> Response): Response {
        return try {
            block()
        } catch (e: IllegalArgumentException) {
            errorResponse(Status.BAD_REQUEST, e.message ?: "BAD_REQUEST")
        } catch (_: IllegalStateException) {
            if (!handler.isEnabled()) {
                errorResponse(Status.SERVICE_UNAVAILABLE, "DISABLED")
            } else {
                errorResponse(Status.INTERNAL_ERROR, "INTERNAL_ERROR")
            }
        } catch (_: Exception) {
            errorResponse(Status.INTERNAL_ERROR, "INTERNAL_ERROR")
        }
    }

    private inline fun <T : Any> parseSingleParam(
        params: Map<String, List<String>>,
        name: String,
        defaultValue: T,
        parser: (String) -> T?
    ): T? {
        if (!params.containsKey(name)) return defaultValue
        val values = params[name] ?: return null
        if (values.size != 1) return null
        return parser(values[0].trim())
    }

    private fun parseStrictNonNegativeLong(raw: String): Long? {
        if (!ASCII_DIGITS_REGEX.matches(raw)) return null
        return raw.toLongOrNull()
    }

    private fun parseStrictPositiveLong(raw: String): Long? {
        val parsed = parseStrictNonNegativeLong(raw) ?: return null
        return if (parsed > 0L) parsed else null
    }

    private fun readExactBytes(input: InputStream?, size: Int): ByteArray? {
        if (input == null) return null
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val read = try {
                input.read(bytes, offset, size - offset)
            } catch (_: IOException) {
                return null
            }
            if (read <= 0) return null
            offset += read
        }
        return bytes
    }

    private fun decodeStrictUtf8(bytes: ByteArray): String? = try {
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }

    private fun findHeader(headers: Map<String, String>?, name: String): String? {
        if (headers == null) return null
        headers[name.lowercase(Locale.ROOT)]?.let { return it }
        for ((key, value) in headers) {
            if (key.equals(name, ignoreCase = true)) return value
        }
        return null
    }

    private fun hasHeader(headers: Map<String, String>, name: String): Boolean {
        if (headers.containsKey(name.lowercase(Locale.ROOT))) return true
        for (key in headers.keys) {
            if (key.equals(name, ignoreCase = true)) return true
        }
        return false
    }

    private fun jsonResponse(
        status: Status,
        body: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): Response = NanoHTTPD.newFixedLengthResponse(status, CONTENT_TYPE_JSON, body).apply {
        addHeader("Cache-Control", "no-store")
        addHeader("X-Content-Type-Options", "nosniff")
        addHeader("Connection", "close")
        for ((key, value) in extraHeaders) {
            addHeader(key, value)
        }
    }

    private fun errorResponse(
        status: Status,
        code: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): Response {
        val obj = JsonObject().apply { addProperty("error", code) }
        return jsonResponse(status, obj.toString(), extraHeaders)
    }

    companion object {
        private const val CONTENT_TYPE_JSON = "application/json; charset=utf-8"
        private val ASCII_DIGITS_REGEX = Regex("^[0-9]+$")

        @Volatile
        var defaultHandlerProvider: () -> Handler = { LanSyncManager.get().asServerHandler() }
    }
}
