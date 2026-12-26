package com.fongmi.android.tv.sync.lan

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.fongmi.android.tv.App
import com.fongmi.android.tv.diagnostics.DiagnosticManager
import com.fongmi.android.tv.sync.SyncDocument
import java.net.IDN
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale
import java.util.UUID

/** Standalone preferences for LAN & WAN/IPv6 incremental history sync; never written into sync payloads. */
object LanSyncSettings {
    private const val PREFS_NAME = "lan-sync"
    private const val WEBDAV_PREFS_NAME = "webdav-sync"
    private const val KEY_WEBDAV_DEVICE = "device"

    private const val KEY_ENABLED = "enabled"
    private const val KEY_RELAY_URL = "relay_url"
    private const val KEY_TOKEN = "token"
    private const val KEY_ALLOW_P2P_FALLBACK = "allow_p2p_fallback"
    private const val KEY_NODE_ID = "node_id"
    private const val KEY_CACHED_RELAY_URL = "cached_relay_url"

    private const val KEY_LAST_TIME = "last_time"
    private const val KEY_LAST_MODE = "last_mode"
    private const val KEY_LAST_TARGET = "last_target"
    private const val KEY_LAST_UPDATED = "last_updated"
    private const val KEY_LAST_DELETED = "last_deleted"
    private const val KEY_LAST_SKIPPED = "last_skipped"
    private const val KEY_LAST_ERROR = "last_error"

    const val CODE_INVALID_TOKEN = "INVALID_TOKEN"

    private const val MAX_NODE_ID_LENGTH = 128
    private const val MAX_HOSTNAME_LENGTH = 253
    private val IPV6_CHARS_REGEX = Regex("[0-9a-fA-F:.]+")
    private val NUMERIC_DOTTED_REGEX = Regex("[0-9.]+")
    private val DNS_LABEL_REGEX = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    private val SAFE_PATH_SEGMENT_REGEX = Regex("[A-Za-z0-9._~-]+")

    data class Options(
        val enabled: Boolean = false,
        val relayUrl: String = "",
        val token: String = "",
        val allowP2pFallback: Boolean = true
    ) {
        /** Returns true when sync is enabled with a valid ASCII token and a valid (or blank) relay URL. */
        fun isValid(): Boolean {
            if (!enabled) return false
            if (!isValidToken(token)) return false
            return try {
                normalizeRelayUrl(relayUrl)
                true
            } catch (_: IllegalArgumentException) {
                false
            }
        }

        fun groupHash(): String = LanSyncProtocol.groupHash(token.trim())

        fun fingerprint(): String {
            val canonicalRelay = try {
                normalizeRelayUrl(relayUrl)
            } catch (_: IllegalArgumentException) {
                relayUrl.trim()
            }
            return SyncDocument.hash("$enabled\u0000$canonicalRelay\u0000${token.trim()}\u0000$allowP2pFallback")
        }

        override fun toString(): String {
            val maskedToken = if (token.isBlank()) "<empty>" else "***"
            return "Options(enabled=$enabled, relayUrl=$relayUrl, token=$maskedToken, allowP2pFallback=$allowP2pFallback)"
        }
    }

    data class LastStatus(
        val timeMs: Long = 0L,
        val mode: String = "",
        val targetName: String = "",
        val updated: Int = 0,
        val deleted: Int = 0,
        val skipped: Int = 0,
        val errorCode: String = ""
    ) {
        companion object {
            @JvmField
            val EMPTY = LastStatus()
        }
    }

    private fun preferences(): SharedPreferences =
        App.get().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun webdavPreferences(): SharedPreferences =
        App.get().getSharedPreferences(WEBDAV_PREFS_NAME, Context.MODE_PRIVATE)

    @JvmStatic
    fun isValidToken(raw: String?): Boolean {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        return trimmed.all { it in ' '..'~' }
    }

    /**
     * Normalizes a user-configured relay URL.
     *
     * Supports LAN IPv4/IPv6, global IPv6/IPv4, DDNS hostnames, http/https schemes,
     * and optional clean reverse-proxy base paths.
     */
    @JvmStatic
    fun normalizeRelayUrl(raw: String?): String = normalizeUrl(raw, allowWan = true)

    /**
     * Normalizes a strict LAN-only P2P peer URL (http only, local IP literal only, no base path).
     */
    @JvmStatic
    fun normalizeLanPeerUrl(raw: String?): String = normalizeUrl(raw, allowWan = false)

    /**
     * Returns true iff [url] is an HTTP or HTTPS URL targeting a local/private IP literal (no DNS lookup).
     */
    @JvmStatic
    fun isLocalRelayUrl(url: String?): Boolean {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        return try {
            val normalized = normalizeRelayUrl(trimmed)
            val uri = URI(normalized)
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
            if (scheme != "http" && scheme != "https") return false
            val rawHost = uri.host ?: return false
            val bareHost = if (rawHost.startsWith("[") && rawHost.endsWith("]")) {
                rawHost.substring(1, rawHost.length - 1)
            } else {
                rawHost
            }
            DiagnosticManager.isLocalPeer(bareHost)
        } catch (_: Exception) {
            false
        }
    }

    private fun normalizeUrl(raw: String?, allowWan: Boolean): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        if (trimmed.any { it.code < 0x20 || it.code == 0x7F || it.isWhitespace() }) {
            throw IllegalArgumentException("INVALID_RELAY_URL")
        }
        val withScheme = if ("://" in trimmed) trimmed else "http://$trimmed"
        val uri = try {
            URI(withScheme)
        } catch (e: URISyntaxException) {
            throw IllegalArgumentException("INVALID_RELAY_URL", e)
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: throw IllegalArgumentException("INVALID_RELAY_URL")
        val validScheme = if (allowWan) (scheme == "http" || scheme == "https") else (scheme == "http")
        if (!validScheme) {
            throw IllegalArgumentException("INVALID_RELAY_URL")
        }
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
            throw IllegalArgumentException("INVALID_RELAY_URL")
        }
        val rawAuthority = uri.rawAuthority ?: throw IllegalArgumentException("INVALID_RELAY_URL")
        if (rawAuthority.endsWith(":")) {
            throw IllegalArgumentException("INVALID_RELAY_URL")
        }
        val rawHost = uri.host ?: throw IllegalArgumentException("INVALID_RELAY_URL")
        val isBracketed = rawHost.startsWith("[") && rawHost.endsWith("]")
        val bareHost = if (isBracketed) rawHost.substring(1, rawHost.length - 1) else rawHost
        if (isBracketed && ':' !in bareHost) {
            throw IllegalArgumentException("INVALID_RELAY_URL")
        }
        if (bareHost.isEmpty()) {
            throw IllegalArgumentException("INVALID_RELAY_URL")
        }

        val canonicalHost = if (allowWan) {
            canonicalizeRelayHost(bareHost, isBracketed)
        } else {
            if (!DiagnosticManager.isLocalPeer(bareHost)) {
                throw IllegalArgumentException("INVALID_RELAY_URL")
            }
            if (':' in bareHost) "[${bareHost.lowercase(Locale.ROOT)}]" else bareHost
        }

        val normalizedPath = normalizeBasePath(uri.rawPath ?: "", allowWan = allowWan)
        val explicitPort = uri.port
        if (explicitPort != -1 && explicitPort !in 1..65535) {
            throw IllegalArgumentException("INVALID_RELAY_URL")
        }
        val portSuffix = when {
            scheme == "https" && (explicitPort == -1 || explicitPort == 443) -> ""
            scheme == "https" -> ":$explicitPort"
            explicitPort == -1 -> ":${LanSyncProtocol.DEFAULT_RELAY_PORT}"
            else -> ":$explicitPort"
        }
        return "$scheme://$canonicalHost$portSuffix$normalizedPath"
    }

    private fun canonicalizeRelayHost(bareHost: String, isBracketed: Boolean): String {
        if (isBracketed || ':' in bareHost) {
            if (!isBracketed || !IPV6_CHARS_REGEX.matches(bareHost)) {
                throw IllegalArgumentException("INVALID_RELAY_URL")
            }
            val parsed = try {
                InetAddress.getByName(bareHost)
            } catch (e: Exception) {
                throw IllegalArgumentException("INVALID_RELAY_URL", e)
            }
            if (parsed.isAnyLocalAddress) {
                throw IllegalArgumentException("INVALID_RELAY_URL")
            }
            return "[${bareHost.lowercase(Locale.ROOT)}]"
        }
        if (NUMERIC_DOTTED_REGEX.matches(bareHost)) {
            if (!isValidIpv4Literal(bareHost)) {
                throw IllegalArgumentException("INVALID_RELAY_URL")
            }
            val parsed = try {
                InetAddress.getByName(bareHost)
            } catch (e: Exception) {
                throw IllegalArgumentException("INVALID_RELAY_URL", e)
            }
            if (parsed.isAnyLocalAddress) {
                throw IllegalArgumentException("INVALID_RELAY_URL")
            }
            return bareHost
        }
        val asciiHost = try {
            IDN.toASCII(bareHost, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("INVALID_RELAY_URL", e)
        }
        if (asciiHost.isEmpty() || asciiHost.length > MAX_HOSTNAME_LENGTH) {
            throw IllegalArgumentException("INVALID_RELAY_URL")
        }
        if (asciiHost.startsWith(".") || asciiHost.endsWith(".")) {
            throw IllegalArgumentException("INVALID_RELAY_URL")
        }
        val labels = asciiHost.split('.')
        if (labels.any { it.isEmpty() || !DNS_LABEL_REGEX.matches(it) }) {
            throw IllegalArgumentException("INVALID_RELAY_URL")
        }
        if (labels.all { label -> label.all { it.isDigit() } }) {
            throw IllegalArgumentException("INVALID_RELAY_URL")
        }
        return asciiHost
    }

    private fun isValidIpv4Literal(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            if (part.isEmpty() || part.length > 3) return false
            if (part.length > 1 && part.startsWith("0")) return false
            val num = part.toIntOrNull() ?: return false
            num in 0..255
        }
    }

    private fun normalizeBasePath(rawPath: String, allowWan: Boolean): String {
        if (rawPath.isEmpty() || rawPath == "/") return ""
        if (!allowWan) {
            throw IllegalArgumentException("INVALID_RELAY_URL")
        }
        if (rawPath.contains("//") || rawPath.contains('\\') || rawPath.contains('%')) {
            throw IllegalArgumentException("INVALID_RELAY_URL")
        }
        val trimmed = rawPath.trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val segments = trimmed.removePrefix("/").split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." || !SAFE_PATH_SEGMENT_REGEX.matches(it) }) {
            throw IllegalArgumentException("INVALID_RELAY_URL")
        }
        val normalized = "/" + segments.joinToString("/")
        if (normalized == "/lan-sync/v1") return ""
        if (normalized.endsWith("/lan-sync/v1")) {
            return normalized.removeSuffix("/lan-sync/v1")
        }
        return normalized
    }

    @JvmStatic
    @Synchronized
    fun get(): Options = readOptions(preferences())

    @JvmStatic
    @Synchronized
    fun save(options: Options) {
        saveOptions(preferences(), options)
    }

    @JvmStatic
    @Synchronized
    fun nodeId(): String = resolveNodeId(preferences(), webdavPreferences())

    @JvmStatic
    @Synchronized
    fun lastStatus(): LastStatus = readLastStatus(preferences())

    @JvmStatic
    @Synchronized
    fun recordSuccess(outcome: LanSyncCoordinator.SyncOutcome, now: Long) {
        writeSuccess(preferences(), outcome, now)
    }

    @JvmStatic
    @Synchronized
    fun recordError(code: String, now: Long) {
        writeError(preferences(), code, now)
    }

    @JvmStatic
    @Synchronized
    fun cachedRelayUrl(): String = readCachedRelayUrl(preferences())

    @JvmStatic
    @Synchronized
    fun updateCachedRelayUrl(url: String) {
        writeCachedRelayUrl(preferences(), url)
    }

    @JvmStatic
    @Synchronized
    fun clearStatus() {
        clearStatus(preferences())
    }

    internal fun readOptions(prefs: SharedPreferences): Options {
        val storedRelay = prefs.getString(KEY_RELAY_URL, "").orEmpty()
        val safeRelay = try {
            normalizeRelayUrl(storedRelay)
        } catch (_: IllegalArgumentException) {
            ""
        }
        return Options(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            relayUrl = safeRelay,
            token = prefs.getString(KEY_TOKEN, "").orEmpty().trim(),
            allowP2pFallback = prefs.getBoolean(KEY_ALLOW_P2P_FALLBACK, true)
        )
    }

    internal fun saveOptions(prefs: SharedPreferences, options: Options) {
        val trimmedToken = options.token.trim()
        if (options.enabled && trimmedToken.isEmpty()) {
            throw IllegalArgumentException("TOKEN_REQUIRED")
        }
        if (trimmedToken.isNotEmpty() && !isValidToken(trimmedToken)) {
            throw IllegalArgumentException(CODE_INVALID_TOKEN)
        }
        val normalizedRelayUrl = normalizeRelayUrl(options.relayUrl)
        val previous = readOptions(prefs)
        val nextGroupHash = LanSyncProtocol.groupHash(trimmedToken)
        commitOrThrow(prefs, "SETTINGS_SAVE_FAILED") {
            putBoolean(KEY_ENABLED, options.enabled)
            putString(KEY_RELAY_URL, normalizedRelayUrl)
            putString(KEY_TOKEN, trimmedToken)
            putBoolean(KEY_ALLOW_P2P_FALLBACK, options.allowP2pFallback)
            if (previous.groupHash() != nextGroupHash || previous.relayUrl != normalizedRelayUrl) {
                remove(KEY_CACHED_RELAY_URL)
                removeStatusKeys(this)
            } else if (!options.enabled && previous.enabled) {
                removeStatusKeys(this)
            }
        }
    }

    internal fun resolveNodeId(lanPrefs: SharedPreferences, webdavPrefs: SharedPreferences): String {
        val existing = lanPrefs.getString(KEY_NODE_ID, "").orEmpty().trim()
        if (existing.isNotEmpty() && existing.length <= MAX_NODE_ID_LENGTH) {
            return existing
        }
        val webdavDevice = webdavPrefs.getString(KEY_WEBDAV_DEVICE, "").orEmpty().trim()
        if (webdavDevice.isNotEmpty() && webdavDevice.length <= MAX_NODE_ID_LENGTH) {
            commitOrThrow(lanPrefs, "DEVICE_ID_SAVE_FAILED") {
                putString(KEY_NODE_ID, webdavDevice)
            }
            return webdavDevice
        }
        val generated = UUID.randomUUID().toString()
        commitOrThrow(lanPrefs, "DEVICE_ID_SAVE_FAILED") {
            putString(KEY_NODE_ID, generated)
        }
        return generated
    }

    internal fun readLastStatus(prefs: SharedPreferences): LastStatus = LastStatus(
        timeMs = prefs.getLong(KEY_LAST_TIME, 0L),
        mode = prefs.getString(KEY_LAST_MODE, "").orEmpty(),
        targetName = prefs.getString(KEY_LAST_TARGET, "").orEmpty(),
        updated = prefs.getInt(KEY_LAST_UPDATED, 0),
        deleted = prefs.getInt(KEY_LAST_DELETED, 0),
        skipped = prefs.getInt(KEY_LAST_SKIPPED, 0),
        errorCode = prefs.getString(KEY_LAST_ERROR, "").orEmpty()
    )

    internal fun writeSuccess(
        prefs: SharedPreferences,
        outcome: LanSyncCoordinator.SyncOutcome,
        now: Long
    ) {
        prefs.edit {
            putLong(KEY_LAST_TIME, now)
            putString(KEY_LAST_MODE, outcome.mode.name)
            putString(KEY_LAST_TARGET, outcome.targetName)
            putInt(KEY_LAST_UPDATED, outcome.updated)
            putInt(KEY_LAST_DELETED, outcome.deleted)
            putInt(KEY_LAST_SKIPPED, outcome.skipped)
            putString(KEY_LAST_ERROR, "")
        }
    }

    internal fun writeError(prefs: SharedPreferences, code: String, now: Long) {
        prefs.edit {
            putLong(KEY_LAST_TIME, now)
            putString(KEY_LAST_MODE, "")
            putString(KEY_LAST_TARGET, "")
            putInt(KEY_LAST_UPDATED, 0)
            putInt(KEY_LAST_DELETED, 0)
            putInt(KEY_LAST_SKIPPED, 0)
            putString(KEY_LAST_ERROR, code)
        }
    }

    internal fun clearStatus(prefs: SharedPreferences) {
        prefs.edit { removeStatusKeys(this) }
    }

    private fun normalizeLocalRelayUrl(raw: String?): String {
        val normalized = normalizeRelayUrl(raw)
        if (normalized.isEmpty()) return ""
        if (!isLocalRelayUrl(normalized)) {
            throw IllegalArgumentException("INVALID_RELAY_URL")
        }
        return normalized
    }

    internal fun readCachedRelayUrl(prefs: SharedPreferences): String {
        val stored = prefs.getString(KEY_CACHED_RELAY_URL, "").orEmpty()
        if (stored.isBlank()) return ""
        return try {
            normalizeLocalRelayUrl(stored)
        } catch (_: IllegalArgumentException) {
            ""
        }
    }

    internal fun writeCachedRelayUrl(prefs: SharedPreferences, url: String) {
        val normalized = normalizeLocalRelayUrl(url)
        prefs.edit {
            if (normalized.isEmpty()) {
                remove(KEY_CACHED_RELAY_URL)
            } else {
                putString(KEY_CACHED_RELAY_URL, normalized)
            }
        }
    }

    private inline fun commitOrThrow(
        prefs: SharedPreferences,
        errorCode: String,
        action: SharedPreferences.Editor.() -> Unit
    ) {
        val edit = prefs.edit()
        edit.action()
        if (!edit.commit()) {
            throw IllegalStateException(errorCode)
        }
    }

    private fun removeStatusKeys(edit: SharedPreferences.Editor) {
        edit.remove(KEY_LAST_TIME)
            .remove(KEY_LAST_MODE)
            .remove(KEY_LAST_TARGET)
            .remove(KEY_LAST_UPDATED)
            .remove(KEY_LAST_DELETED)
            .remove(KEY_LAST_SKIPPED)
            .remove(KEY_LAST_ERROR)
    }
}
