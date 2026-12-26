package com.fongmi.android.tv.sync.lan

import com.fongmi.android.tv.bean.DiscoverMediaKey
import com.fongmi.android.tv.sync.SyncDocument
import com.github.catvod.utils.Json
import com.google.gson.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Validated LAN history sync record with strict 15-field parity against the Python relay. */
class LanHistoryEntry(
    val scope: String,
    val key: String,
    val revision: Long,
    val device: String,
    val deleted: Boolean,
    value: JsonObject = JsonObject()
) {
    val kind: String = KIND
    private val normalizedValue: JsonObject
    internal val canonicalValue: String
    internal val canonicalValueBytes: Int

    val value: JsonObject
        get() = Json.copy(normalizedValue)

    init {
        if (!isValidScope(scope)) throw IllegalArgumentException("INVALID_HISTORY_SCOPE")
        if (key.isEmpty() || key.length > MAX_KEY_LENGTH) throw IllegalArgumentException("INVALID_SYNC_KEY")
        if (revision < 0L || revision >= Long.MAX_VALUE) throw IllegalArgumentException("INVALID_SYNC_REVISION")
        if (device.length > MAX_DEVICE_LENGTH) throw IllegalArgumentException("INVALID_SYNC_DEVICE")

        val clean = JsonObject()
        if (deleted) {
            if (value.entrySet().isNotEmpty()) throw IllegalArgumentException("INVALID_SYNC_TOMBSTONE")
        } else {
            for ((fieldName, _) in value.entrySet()) {
                if (fieldName !in ALLOWED_FIELDS) throw IllegalArgumentException("UNSUPPORTED_SYNC_FIELD")
            }
            for (fieldName in REQUIRED_INT_FIELDS) {
                clean.addProperty(fieldName, LanSyncJson.requireExactLong(value.get(fieldName), "INVALID_SYNC_NUMBER"))
            }
            for (fieldName in OPTIONAL_INT_FIELDS) {
                if (value.has(fieldName)) {
                    clean.addProperty(fieldName, LanSyncJson.requireExactLong(value.get(fieldName), "INVALID_SYNC_NUMBER"))
                }
            }
            for (fieldName in OPTIONAL_NONNEG_INT_FIELDS) {
                if (value.has(fieldName)) {
                    clean.addProperty(
                        fieldName,
                        LanSyncJson.requireExactIntInRange(value.get(fieldName), 0, Int.MAX_VALUE, "INVALID_SYNC_NUMBER")
                    )
                }
            }
            for (fieldName in OPTIONAL_BOOL_FIELDS) {
                if (value.has(fieldName)) {
                    clean.addProperty(fieldName, LanSyncJson.requireBoolean(value.get(fieldName), "INVALID_SYNC_BOOLEAN"))
                }
            }
            for (fieldName in OPTIONAL_STR_FIELDS) {
                if (value.has(fieldName)) {
                    val text = LanSyncJson.requireString(value.get(fieldName), "INVALID_SYNC_STRING")
                    if (fieldName == "vodPic" && !isPortableVodPic(text)) {
                        throw IllegalArgumentException("INVALID_VOD_PIC")
                    }
                    if (fieldName == "mediaRef" && !isPortableMediaRef(text)) {
                        throw IllegalArgumentException("INVALID_MEDIA_REF")
                    }
                    clean.addProperty(fieldName, text)
                }
            }
        }
        val canonical = SyncDocument.canonical(clean)
        val byteSize = canonical.toByteArray(Charsets.UTF_8).size
        if (byteSize > MAX_RECORD_BYTES) throw IllegalArgumentException("SYNC_RECORD_TOO_LARGE")
        normalizedValue = clean
        canonicalValue = canonical
        canonicalValueBytes = byteSize
    }

    fun id(): String = SyncDocument.hash("$kind\n$scope\n$key")

    fun fingerprint(): String = SyncDocument.hash(canonicalValue)

    fun copy(
        scope: String = this.scope,
        key: String = this.key,
        revision: Long = this.revision,
        device: String = this.device,
        deleted: Boolean = this.deleted,
        value: JsonObject = this.value
    ): LanHistoryEntry = LanHistoryEntry(scope, key, revision, device, deleted, value)

    fun changed(revision: Long, device: String): LanHistoryEntry =
        LanHistoryEntry(scope, key, revision, device, false, normalizedValue)

    fun tombstone(revision: Long, device: String): LanHistoryEntry =
        LanHistoryEntry(scope, key, revision, device, true, JsonObject())

    fun toJson(): JsonObject = JsonObject().apply {
        addProperty("kind", kind)
        addProperty("scope", scope)
        addProperty("key", key)
        addProperty("revision", revision)
        addProperty("device", device)
        addProperty("deleted", deleted)
        add("value", Json.copy(normalizedValue))
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LanHistoryEntry) return false
        return kind == other.kind &&
            scope == other.scope &&
            key == other.key &&
            revision == other.revision &&
            device == other.device &&
            deleted == other.deleted &&
            canonicalValue == other.canonicalValue
    }

    override fun hashCode(): Int {
        var result = kind.hashCode()
        result = 31 * result + scope.hashCode()
        result = 31 * result + key.hashCode()
        result = 31 * result + revision.hashCode()
        result = 31 * result + device.hashCode()
        result = 31 * result + deleted.hashCode()
        result = 31 * result + canonicalValue.hashCode()
        return result
    }

    override fun toString(): String = toJson().toString()

    companion object {
        const val KIND = "history"
        const val MAX_KEY_LENGTH = 8192
        const val MAX_DEVICE_LENGTH = 128
        const val MAX_RECORD_BYTES = 64 * 1024

        private val REQUIRED_INT_FIELDS = setOf("createTime", "position", "duration")
        private val OPTIONAL_INT_FIELDS = setOf("opening", "ending")
        private val OPTIONAL_NONNEG_INT_FIELDS = setOf("mediaSeason", "mediaEpisode")
        private val OPTIONAL_BOOL_FIELDS = setOf("episodeLabelGenerated")
        private val OPTIONAL_STR_FIELDS = setOf(
            "vodName",
            "vodPic",
            "vodFlag",
            "vodRemarks",
            "openingSource",
            "endingSource",
            "mediaRef"
        )
        val ALLOWED_FIELDS: Set<String> =
            REQUIRED_INT_FIELDS +
                OPTIONAL_INT_FIELDS +
                OPTIONAL_NONNEG_INT_FIELDS +
                OPTIONAL_BOOL_FIELDS +
                OPTIONAL_STR_FIELDS

        private val MEDIA_REF_REGEX = Regex("tmdb:(?:movie|tv):[1-9][0-9]*")
        private val SENSITIVE_QUERY_PARAM_REGEX =
            Regex("(?i)(?:token|password|passwd|secret|auth|key|signature)")

        fun fromJson(obj: JsonObject): LanHistoryEntry {
            val kind = LanSyncJson.requireString(obj.get("kind"), "UNSUPPORTED_SYNC_KIND")
            if (kind != KIND) throw IllegalArgumentException("UNSUPPORTED_SYNC_KIND")
            val scope = LanSyncJson.requireString(obj.get("scope"), "INVALID_HISTORY_SCOPE")
            val key = LanSyncJson.requireString(obj.get("key"), "INVALID_SYNC_KEY")
            val revision = LanSyncJson.requireExactLong(obj.get("revision"), "INVALID_SYNC_REVISION")
            val device = LanSyncJson.requireString(obj.get("device"), "INVALID_SYNC_DEVICE")
            val deleted = LanSyncJson.requireBoolean(obj.get("deleted"), "INVALID_SYNC_DELETED")
            val value = LanSyncJson.requireObject(obj.get("value"), "INVALID_SYNC_VALUE")
            return LanHistoryEntry(scope, key, revision, device, deleted, value)
        }

        fun compare(a: LanHistoryEntry, b: LanHistoryEntry): Int {
            var order = a.revision.compareTo(b.revision)
            if (order == 0) order = compareCodePoints(a.device, b.device)
            if (order == 0) order = a.deleted.compareTo(b.deleted)
            if (order == 0) order = compareCodePoints(a.canonicalValue, b.canonicalValue)
            return order
        }

        fun isPortableMediaRef(value: String?): Boolean {
            if (value == null) return false
            val parsed = DiscoverMediaKey.parse(value) ?: return false
            return parsed.toString() == value && MEDIA_REF_REGEX.matches(value)
        }

        private fun isPythonSpace(ch: Char): Boolean =
            ch == '\u0085' || Character.isWhitespace(ch) || Character.isSpaceChar(ch)

        fun isPortableVodPic(value: String?): Boolean {
            if (value.isNullOrEmpty()) return false
            if (isPythonSpace(value.first()) || isPythonSpace(value.last())) return false
            if (value.any { ch -> ch.code < 0x20 || ch.code in 0x7F..0x9F }) return false
            val schemeEnd = value.indexOf("://")
            if (schemeEnd <= 0) return false
            val authorityStart = schemeEnd + 3
            var authorityEnd = value.length
            for (i in authorityStart until value.length) {
                val ch = value[i]
                if (ch == '/' || ch == '?' || ch == '#') {
                    authorityEnd = i
                    break
                }
            }
            val authority = value.substring(authorityStart, authorityEnd)
            if (authority.isEmpty() || '@' in authority || '\\' in authority || authority.any(::isPythonSpace)) {
                return false
            }
            if (!SyncDocument.portableSubscription(value)) return false
            val url = value.toHttpUrlOrNull() ?: return false
            for (key in url.queryParameterNames) {
                if (SENSITIVE_QUERY_PARAM_REGEX.containsMatchIn(key)) return false
            }
            return true
        }

        private fun isValidScope(scope: String): Boolean =
            scope.length == 64 && scope.all { it in '0'..'9' || it in 'a'..'f' }

        private fun compareCodePoints(a: String, b: String): Int {
            var i = 0
            var j = 0
            while (i < a.length && j < b.length) {
                val cpA = a.codePointAt(i)
                val cpB = b.codePointAt(j)
                if (cpA != cpB) return cpA.compareTo(cpB)
                i += Character.charCount(cpA)
                j += Character.charCount(cpB)
            }
            return (a.length - i).compareTo(b.length - j)
        }
    }
}
