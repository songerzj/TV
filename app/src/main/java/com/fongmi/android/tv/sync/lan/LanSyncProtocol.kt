package com.fongmi.android.tv.sync.lan

import com.fongmi.android.tv.sync.SyncDocument
import com.github.catvod.utils.Json
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.security.MessageDigest

internal object LanSyncJson {
    private val EXACT_INT_REGEX = Regex("^-?(?:0|[1-9][0-9]*)$")

    fun parseObject(
        text: String,
        maxBytes: Int = -1,
        tooLargeCode: String = "PAYLOAD_TOO_LARGE"
    ): JsonObject {
        if (maxBytes > 0 && text.toByteArray(Charsets.UTF_8).size > maxBytes) {
            throw IllegalArgumentException(tooLargeCode)
        }
        val element = try {
            Json.strict(text)
        } catch (e: RuntimeException) {
            throw IllegalArgumentException("INVALID_JSON", e)
        }
        if (!element.isJsonObject) throw IllegalArgumentException("INVALID_JSON")
        return element.asJsonObject
    }

    fun requireString(element: JsonElement?, errorCode: String): String {
        if (element == null || !element.isJsonPrimitive || !element.asJsonPrimitive.isString) {
            throw IllegalArgumentException(errorCode)
        }
        return element.asString
    }

    fun requireBoolean(element: JsonElement?, errorCode: String): Boolean {
        if (element == null || !element.isJsonPrimitive || !element.asJsonPrimitive.isBoolean) {
            throw IllegalArgumentException(errorCode)
        }
        return element.asBoolean
    }

    fun requireExactLong(element: JsonElement?, errorCode: String): Long {
        if (element == null || !element.isJsonPrimitive || !element.asJsonPrimitive.isNumber) {
            throw IllegalArgumentException(errorCode)
        }
        val number = element.asNumber
        return when (number) {
            is Byte, is Short, is Int, is Long -> number.toLong()
            is Double, is Float -> throw IllegalArgumentException(errorCode)
            else -> {
                val raw = number.toString()
                if (!EXACT_INT_REGEX.matches(raw)) throw IllegalArgumentException(errorCode)
                raw.toLongOrNull() ?: throw IllegalArgumentException(errorCode)
            }
        }
    }

    fun requireExactIntInRange(element: JsonElement?, min: Int, max: Int, errorCode: String): Int {
        val value = requireExactLong(element, errorCode)
        if (value < min.toLong() || value > max.toLong()) {
            throw IllegalArgumentException(errorCode)
        }
        return value.toInt()
    }

    fun requireArray(element: JsonElement?, errorCode: String): JsonArray {
        if (element == null || !element.isJsonArray) throw IllegalArgumentException(errorCode)
        return element.asJsonArray
    }

    fun requireObject(element: JsonElement?, errorCode: String): JsonObject {
        if (element == null || !element.isJsonObject) throw IllegalArgumentException(errorCode)
        return element.asJsonObject
    }
}

object LanSyncProtocol {
    const val PROTOCOL = 1
    const val DEFAULT_RELAY_PORT = 9979
    const val DEFAULT_DISCOVERY_PORT = 9980
    const val MAX_RECORDS = 20_000
    const val MAX_DOCUMENT_BYTES = 8 * 1024 * 1024
    const val MAX_POST_BYTES = 1024 * 1024
    const val MAX_BATCH = 500
    const val DEFAULT_CHANGES_LIMIT = 200
    const val MAX_CHANGES_LIMIT = 500
    const val HEADER_TOKEN = "X-Lan-Sync-Token"
    const val DISCOVERY_MAGIC = "tv-lan-sync"
    const val PATH_INFO = "/lan-sync/v1/info"
    const val PATH_CHANGES = "/lan-sync/v1/history/changes"

    private const val MAX_INFO_BYTES = 16 * 1024
    private const val MAX_DISCOVERY_BYTES = 4096
    private const val MAX_ID_LENGTH = 128
    private const val MAX_ROLE_LENGTH = 64
    private const val MAX_NAME_LENGTH = 256
    private const val MAX_GROUP_HASH_LENGTH = 64

    @JvmStatic
    fun groupHash(token: String): String {
        if (token.isBlank()) return ""
        return SyncDocument.hash("tv-lan-sync-group\n$token").substring(0, 16)
    }

    @JvmStatic
    fun tokenMatches(expected: String, candidate: String?): Boolean {
        if (expected.isBlank() || candidate.isNullOrEmpty()) return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            candidate.toByteArray(Charsets.UTF_8)
        )
    }

    data class NodeInfo(
        val protocol: Int,
        val nodeId: String,
        val role: String,
        val name: String,
        val deviceType: String,
        val epoch: String,
        val latestSeq: Long,
        val authRequired: Boolean,
        val groupHash: String
    ) {
        init {
            if (protocol < 0) throw IllegalArgumentException("UNSUPPORTED_PROTOCOL")
            if (nodeId.isEmpty() || nodeId.length > MAX_ID_LENGTH) throw IllegalArgumentException("INVALID_NODE_ID")
            if (role.isEmpty() || role.length > MAX_ROLE_LENGTH) throw IllegalArgumentException("INVALID_ROLE")
            if (name.length > MAX_NAME_LENGTH) throw IllegalArgumentException("INVALID_NAME")
            if (deviceType.length > MAX_ROLE_LENGTH) throw IllegalArgumentException("INVALID_DEVICE_TYPE")
            if (epoch.isEmpty() || epoch.length > MAX_ID_LENGTH) throw IllegalArgumentException("INVALID_EPOCH")
            if (latestSeq < 0L) throw IllegalArgumentException("INVALID_SYNC_SEQ")
            if (groupHash.length > MAX_GROUP_HASH_LENGTH) throw IllegalArgumentException("INVALID_GROUP_HASH")
        }

        fun toJson(): JsonObject = JsonObject().apply {
            addProperty("protocol", protocol)
            addProperty("nodeId", nodeId)
            addProperty("role", role)
            addProperty("name", name)
            addProperty("deviceType", deviceType)
            addProperty("epoch", epoch)
            addProperty("latestSeq", latestSeq)
            addProperty("authRequired", authRequired)
            addProperty("groupHash", groupHash)
        }

        fun encode(): String = toJson().toString()

        companion object {
            fun fromJson(obj: JsonObject): NodeInfo = NodeInfo(
                protocol = LanSyncJson.requireExactIntInRange(obj.get("protocol"), 0, Int.MAX_VALUE, "UNSUPPORTED_PROTOCOL"),
                nodeId = LanSyncJson.requireString(obj.get("nodeId"), "INVALID_NODE_ID"),
                role = LanSyncJson.requireString(obj.get("role"), "INVALID_ROLE"),
                name = LanSyncJson.requireString(obj.get("name"), "INVALID_NAME"),
                deviceType = LanSyncJson.requireString(obj.get("deviceType"), "INVALID_DEVICE_TYPE"),
                epoch = LanSyncJson.requireString(obj.get("epoch"), "INVALID_EPOCH"),
                latestSeq = LanSyncJson.requireExactLong(obj.get("latestSeq"), "INVALID_SYNC_SEQ"),
                authRequired = LanSyncJson.requireBoolean(obj.get("authRequired"), "INVALID_AUTH_REQUIRED"),
                groupHash = LanSyncJson.requireString(obj.get("groupHash"), "INVALID_GROUP_HASH")
            )

            fun decode(text: String): NodeInfo = fromJson(LanSyncJson.parseObject(text, MAX_INFO_BYTES))
        }
    }

    data class SequencedChange(
        val seq: Long,
        val entry: LanHistoryEntry
    ) {
        init {
            if (seq < 1L) throw IllegalArgumentException("INVALID_SYNC_SEQ")
        }

        fun toJson(): JsonObject = JsonObject().apply {
            addProperty("seq", seq)
            add("entry", entry.toJson())
        }

        fun encode(): String = toJson().toString()

        companion object {
            fun fromJson(obj: JsonObject): SequencedChange {
                val seq = LanSyncJson.requireExactLong(obj.get("seq"), "INVALID_SYNC_SEQ")
                val entryObj = LanSyncJson.requireObject(obj.get("entry"), "INVALID_SYNC_RECORD")
                return SequencedChange(seq, LanHistoryEntry.fromJson(entryObj))
            }

            fun decode(text: String): SequencedChange = fromJson(LanSyncJson.parseObject(text, MAX_POST_BYTES))
        }
    }

    data class ChangesPage(
        val protocol: Int,
        val nodeId: String,
        val epoch: String,
        val latestSeq: Long,
        val nextSeq: Long,
        val hasMore: Boolean,
        val changes: List<SequencedChange>
    ) {
        init {
            if (protocol != PROTOCOL) throw IllegalArgumentException("UNSUPPORTED_PROTOCOL")
            if (nodeId.length > MAX_ID_LENGTH) throw IllegalArgumentException("INVALID_NODE_ID")
            if (epoch.isEmpty() || epoch.length > MAX_ID_LENGTH) throw IllegalArgumentException("INVALID_EPOCH")
            if (latestSeq < 0L || nextSeq < 0L) throw IllegalArgumentException("INVALID_SYNC_SEQ")
            if (changes.size > MAX_BATCH) throw IllegalArgumentException("SYNC_BATCH_TOO_LARGE")
        }

        fun toJson(): JsonObject = JsonObject().apply {
            addProperty("protocol", protocol)
            addProperty("nodeId", nodeId)
            addProperty("epoch", epoch)
            addProperty("latestSeq", latestSeq)
            addProperty("nextSeq", nextSeq)
            addProperty("hasMore", hasMore)
            val rows = JsonArray()
            for (change in changes) rows.add(change.toJson())
            add("changes", rows)
        }

        fun encode(): String = toJson().toString()

        companion object {
            fun fromJson(obj: JsonObject): ChangesPage {
                val protocol = LanSyncJson.requireExactIntInRange(obj.get("protocol"), 0, Int.MAX_VALUE, "UNSUPPORTED_PROTOCOL")
                val nodeId = LanSyncJson.requireString(obj.get("nodeId"), "INVALID_NODE_ID")
                val epoch = LanSyncJson.requireString(obj.get("epoch"), "INVALID_EPOCH")
                val latestSeq = LanSyncJson.requireExactLong(obj.get("latestSeq"), "INVALID_SYNC_SEQ")
                val nextSeq = LanSyncJson.requireExactLong(obj.get("nextSeq"), "INVALID_SYNC_SEQ")
                val hasMore = LanSyncJson.requireBoolean(obj.get("hasMore"), "INVALID_HAS_MORE")
                val rows = LanSyncJson.requireArray(obj.get("changes"), "INVALID_SYNC_CHANGES")
                if (rows.size() > MAX_BATCH) throw IllegalArgumentException("SYNC_BATCH_TOO_LARGE")
                val list = ArrayList<SequencedChange>(rows.size())
                for (item in rows) {
                    list.add(SequencedChange.fromJson(LanSyncJson.requireObject(item, "INVALID_SYNC_RECORD")))
                }
                return ChangesPage(protocol, nodeId, epoch, latestSeq, nextSeq, hasMore, list)
            }

            fun decode(text: String): ChangesPage = fromJson(
                LanSyncJson.parseObject(text, MAX_DOCUMENT_BYTES, "SYNC_DOCUMENT_TOO_LARGE")
            )
        }
    }

    data class PushRequest(
        val protocol: Int,
        val fromNodeId: String,
        val entries: List<LanHistoryEntry>
    ) {
        init {
            if (protocol != PROTOCOL) throw IllegalArgumentException("UNSUPPORTED_PROTOCOL")
            if (fromNodeId.isEmpty() || fromNodeId.length > MAX_ID_LENGTH) throw IllegalArgumentException("INVALID_FROM_NODE_ID")
            if (entries.size > MAX_BATCH) throw IllegalArgumentException("SYNC_BATCH_TOO_LARGE")
        }

        fun toJson(): JsonObject = JsonObject().apply {
            addProperty("protocol", protocol)
            addProperty("fromNodeId", fromNodeId)
            val rows = JsonArray()
            for (entry in entries) rows.add(entry.toJson())
            add("entries", rows)
        }

        fun encode(): String = toJson().toString()

        companion object {
            fun fromJson(obj: JsonObject): PushRequest {
                val protocol = LanSyncJson.requireExactIntInRange(obj.get("protocol"), 0, Int.MAX_VALUE, "UNSUPPORTED_PROTOCOL")
                val fromNodeId = LanSyncJson.requireString(obj.get("fromNodeId"), "INVALID_FROM_NODE_ID")
                val rows = LanSyncJson.requireArray(obj.get("entries"), "INVALID_SYNC_ENTRIES")
                if (rows.size() > MAX_BATCH) throw IllegalArgumentException("SYNC_BATCH_TOO_LARGE")
                val list = ArrayList<LanHistoryEntry>(rows.size())
                for (item in rows) {
                    list.add(LanHistoryEntry.fromJson(LanSyncJson.requireObject(item, "INVALID_SYNC_RECORD")))
                }
                return PushRequest(protocol, fromNodeId, list)
            }

            fun decode(text: String): PushRequest = fromJson(LanSyncJson.parseObject(text, MAX_POST_BYTES))
        }
    }

    data class PushResponse(
        val protocol: Int,
        val nodeId: String,
        val epoch: String,
        val accepted: Int,
        val ignored: Int,
        val latestSeq: Long
    ) {
        init {
            if (protocol != PROTOCOL) throw IllegalArgumentException("UNSUPPORTED_PROTOCOL")
            if (nodeId.isEmpty() || nodeId.length > MAX_ID_LENGTH) throw IllegalArgumentException("INVALID_NODE_ID")
            if (epoch.isEmpty() || epoch.length > MAX_ID_LENGTH) throw IllegalArgumentException("INVALID_EPOCH")
            if (accepted < 0 || ignored < 0 || latestSeq < 0L) throw IllegalArgumentException("INVALID_PUSH_RESPONSE")
        }

        fun toJson(): JsonObject = JsonObject().apply {
            addProperty("protocol", protocol)
            addProperty("nodeId", nodeId)
            addProperty("epoch", epoch)
            addProperty("accepted", accepted)
            addProperty("ignored", ignored)
            addProperty("latestSeq", latestSeq)
        }

        fun encode(): String = toJson().toString()

        companion object {
            fun fromJson(obj: JsonObject): PushResponse = PushResponse(
                protocol = LanSyncJson.requireExactIntInRange(obj.get("protocol"), 0, Int.MAX_VALUE, "UNSUPPORTED_PROTOCOL"),
                nodeId = LanSyncJson.requireString(obj.get("nodeId"), "INVALID_NODE_ID"),
                epoch = LanSyncJson.requireString(obj.get("epoch"), "INVALID_EPOCH"),
                accepted = LanSyncJson.requireExactIntInRange(obj.get("accepted"), 0, Int.MAX_VALUE, "INVALID_PUSH_RESPONSE"),
                ignored = LanSyncJson.requireExactIntInRange(obj.get("ignored"), 0, Int.MAX_VALUE, "INVALID_PUSH_RESPONSE"),
                latestSeq = LanSyncJson.requireExactLong(obj.get("latestSeq"), "INVALID_PUSH_RESPONSE")
            )

            fun decode(text: String): PushResponse = fromJson(LanSyncJson.parseObject(text, MAX_INFO_BYTES))
        }
    }

    data class DiscoveryPacket(
        val magic: String = DISCOVERY_MAGIC,
        val protocol: Int = PROTOCOL,
        val type: String,
        val nodeId: String = "",
        val role: String = "",
        val name: String = "",
        val deviceType: String = "",
        val httpPort: Int = 0,
        val authRequired: Boolean = true,
        val groupHash: String = "",
        val fromNodeId: String = "",
        val scheme: String = "http"
    ) {
        init {
            if (magic != DISCOVERY_MAGIC) throw IllegalArgumentException("INVALID_DISCOVERY_MAGIC")
            if (protocol != PROTOCOL) throw IllegalArgumentException("UNSUPPORTED_PROTOCOL")
            if (groupHash.length > MAX_GROUP_HASH_LENGTH) throw IllegalArgumentException("INVALID_GROUP_HASH")
            when (type) {
                TYPE_DISCOVER -> {
                    val sender = fromNodeId.ifEmpty { nodeId }
                    if (sender.isEmpty() || sender.length > MAX_ID_LENGTH) {
                        throw IllegalArgumentException("INVALID_FROM_NODE_ID")
                    }
                }
                TYPE_ANNOUNCE -> {
                    if (nodeId.isEmpty() || nodeId.length > MAX_ID_LENGTH) throw IllegalArgumentException("INVALID_NODE_ID")
                    if (role.isEmpty() || role.length > MAX_ROLE_LENGTH) throw IllegalArgumentException("INVALID_ROLE")
                    if (name.length > MAX_NAME_LENGTH) throw IllegalArgumentException("INVALID_NAME")
                    if (deviceType.length > MAX_ROLE_LENGTH) throw IllegalArgumentException("INVALID_DEVICE_TYPE")
                    if (httpPort !in 1..65535) throw IllegalArgumentException("INVALID_HTTP_PORT")
                    if (scheme != "http" && scheme != "https") throw IllegalArgumentException("INVALID_SCHEME")
                }
                else -> throw IllegalArgumentException("INVALID_DISCOVERY_TYPE")
            }
        }

        fun toJson(): JsonObject = when (type) {
            TYPE_DISCOVER -> JsonObject().apply {
                addProperty("magic", magic)
                addProperty("protocol", protocol)
                addProperty("type", type)
                addProperty("fromNodeId", fromNodeId.ifEmpty { nodeId })
                addProperty("groupHash", groupHash)
            }
            TYPE_ANNOUNCE -> JsonObject().apply {
                addProperty("magic", magic)
                addProperty("protocol", protocol)
                addProperty("type", type)
                addProperty("nodeId", nodeId)
                addProperty("role", role)
                addProperty("name", name)
                addProperty("deviceType", deviceType)
                addProperty("httpPort", httpPort)
                addProperty("authRequired", authRequired)
                addProperty("groupHash", groupHash)
                if (scheme != "http") {
                    addProperty("scheme", scheme)
                }
            }
            else -> throw IllegalArgumentException("INVALID_DISCOVERY_TYPE")
        }

        fun encode(): String = SyncDocument.canonical(toJson())

        companion object {
            const val TYPE_DISCOVER = "discover"
            const val TYPE_ANNOUNCE = "announce"

            fun discover(fromNodeId: String, groupHash: String): DiscoveryPacket = DiscoveryPacket(
                magic = DISCOVERY_MAGIC,
                protocol = PROTOCOL,
                type = TYPE_DISCOVER,
                groupHash = groupHash,
                fromNodeId = fromNodeId
            )

            fun announce(
                nodeId: String,
                role: String,
                name: String,
                deviceType: String,
                httpPort: Int,
                authRequired: Boolean = true,
                groupHash: String,
                scheme: String = "http"
            ): DiscoveryPacket = DiscoveryPacket(
                magic = DISCOVERY_MAGIC,
                protocol = PROTOCOL,
                type = TYPE_ANNOUNCE,
                nodeId = nodeId,
                role = role,
                name = name,
                deviceType = deviceType,
                httpPort = httpPort,
                authRequired = authRequired,
                groupHash = groupHash,
                scheme = scheme
            )

            fun fromJson(obj: JsonObject): DiscoveryPacket {
                val magic = LanSyncJson.requireString(obj.get("magic"), "INVALID_DISCOVERY_MAGIC")
                val protocol = LanSyncJson.requireExactIntInRange(obj.get("protocol"), 0, Int.MAX_VALUE, "UNSUPPORTED_PROTOCOL")
                val type = LanSyncJson.requireString(obj.get("type"), "INVALID_DISCOVERY_TYPE")
                return when (type) {
                    TYPE_DISCOVER -> {
                        val fromNodeId = LanSyncJson.requireString(obj.get("fromNodeId"), "INVALID_FROM_NODE_ID")
                        val groupHash = if (obj.has("groupHash")) {
                            LanSyncJson.requireString(obj.get("groupHash"), "INVALID_GROUP_HASH")
                        } else {
                            ""
                        }
                        DiscoveryPacket(
                            magic = magic,
                            protocol = protocol,
                            type = type,
                            groupHash = groupHash,
                            fromNodeId = fromNodeId
                        )
                    }
                    TYPE_ANNOUNCE -> DiscoveryPacket(
                        magic = magic,
                        protocol = protocol,
                        type = type,
                        nodeId = LanSyncJson.requireString(obj.get("nodeId"), "INVALID_NODE_ID"),
                        role = LanSyncJson.requireString(obj.get("role"), "INVALID_ROLE"),
                        name = LanSyncJson.requireString(obj.get("name"), "INVALID_NAME"),
                        deviceType = LanSyncJson.requireString(obj.get("deviceType"), "INVALID_DEVICE_TYPE"),
                        httpPort = LanSyncJson.requireExactIntInRange(obj.get("httpPort"), 1, 65535, "INVALID_HTTP_PORT"),
                        authRequired = LanSyncJson.requireBoolean(obj.get("authRequired"), "INVALID_AUTH_REQUIRED"),
                        groupHash = LanSyncJson.requireString(obj.get("groupHash"), "INVALID_GROUP_HASH"),
                        scheme = if (obj.has("scheme")) {
                            LanSyncJson.requireString(obj.get("scheme"), "INVALID_SCHEME")
                        } else {
                            "http"
                        }
                    )
                    else -> throw IllegalArgumentException("INVALID_DISCOVERY_TYPE")
                }
            }

            fun decode(text: String): DiscoveryPacket = fromJson(
                LanSyncJson.parseObject(text, MAX_DISCOVERY_BYTES)
            )
        }
    }
}
