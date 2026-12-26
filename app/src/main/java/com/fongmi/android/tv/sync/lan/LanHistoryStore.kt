package com.fongmi.android.tv.sync.lan

import com.fongmi.android.tv.bean.Config
import com.fongmi.android.tv.bean.History
import com.fongmi.android.tv.db.AppDatabase
import com.fongmi.android.tv.sync.SyncDocument
import com.github.catvod.utils.Json
import com.google.gson.Gson
import com.google.gson.JsonObject

/** Pure-JVM mapping between Room [History] rows and portable [LanHistoryEntry] records. */
object LanHistoryMapper {
    private val GSON = Gson()
    private val BASE_FIELDS = arrayOf(
        "vodName",
        "vodPic",
        "vodFlag",
        "vodRemarks",
        "createTime",
        "position",
        "duration",
        "opening",
        "ending",
        "openingSource",
        "endingSource"
    )

    private val CANONICAL_CID_REGEX = Regex("(?:0|[1-9][0-9]*)")

    @JvmStatic
    fun canonicalKey(rawKey: String): String {
        val parts = rawKey.split(AppDatabase.SYMBOL)
        if (parts.size >= 3) {
            val tail = parts.last()
            if (CANONICAL_CID_REGEX.matches(tail) && tail.toIntOrNull() != null) {
                return parts.dropLast(1).joinToString(AppDatabase.SYMBOL)
            }
        }
        return rawKey
    }

    @JvmStatic
    fun canonicalKeyForRow(rawKey: String, cid: Int): String {
        if (cid >= 0) {
            val cidSuffix = "${AppDatabase.SYMBOL}$cid"
            if (rawKey.endsWith(cidSuffix)) {
                val stripped = rawKey.substring(0, rawKey.length - cidSuffix.length)
                if (stripped.contains(AppDatabase.SYMBOL)) {
                    return stripped
                }
            }
        }
        return canonicalKey(rawKey)
    }

    @JvmStatic
    fun localKey(syncKey: String, cid: Int): String =
        formatLocalKey(canonicalKey(syncKey), cid)

    internal fun formatLocalKey(canonicalSyncKey: String, cid: Int): String =
        "$canonicalSyncKey${AppDatabase.SYMBOL}$cid"

    @JvmStatic
    fun toEntry(history: History, scope: String): LanHistoryEntry {
        val full = GSON.toJsonTree(history).asJsonObject
        val value = JsonObject()
        for (name in BASE_FIELDS) {
            if (!full.has(name)) continue
            val element = full.get(name)
            if (element == null || element.isJsonNull) continue
            if (name == "vodPic") {
                if (!element.isJsonPrimitive || !element.asJsonPrimitive.isString) continue
                if (!LanHistoryEntry.isPortableVodPic(element.asString)) continue
            }
            value.add(name, Json.copy(element))
        }
        val mediaRef = history.mediaRef
        if (LanHistoryEntry.isPortableMediaRef(mediaRef)) {
            value.addProperty("mediaRef", mediaRef)
        }
        val mediaSeason = history.mediaSeason
        if (mediaSeason != null && mediaSeason >= 0) {
            value.addProperty("mediaSeason", mediaSeason)
        }
        val mediaEpisode = history.mediaEpisode
        if (mediaEpisode != null && mediaEpisode >= 0) {
            value.addProperty("mediaEpisode", mediaEpisode)
        }
        value.addProperty("episodeLabelGenerated", history.isEpisodeLabelGenerated)

        val revision = history.createTime.coerceIn(1L, Long.MAX_VALUE - 1L)
        val key: String = canonicalKeyForRow(history.key ?: "", history.cid)
        return LanHistoryEntry(
            scope = scope,
            key = key,
            revision = revision,
            device = "",
            deleted = false,
            value = value
        )
    }

    @JvmStatic
    fun mergeIntoLocal(entry: LanHistoryEntry, local: History?, cid: Int): History {
        if (entry.deleted) {
            throw IllegalArgumentException("CANNOT_MERGE_TOMBSTONE")
        }
        val value = entry.value
        val localRemarks = local?.vodRemarks ?: ""
        val localFlag = local?.vodFlag ?: ""
        val incomingRemarks = if (value.has("vodRemarks")) value.get("vodRemarks").asString else null
        val incomingFlag = if (value.has("vodFlag")) value.get("vodFlag").asString else null
        val remarksChanged = local != null && incomingRemarks != null && incomingRemarks != localRemarks
        val flagChanged = local != null && incomingFlag != null && incomingFlag != localFlag
        val episodeChanged = remarksChanged || flagChanged

        // Preserve local-only fields (speed, scale, revSort, revPlay) by copying the existing row.
        val merged = local?.copy() ?: History()
        merged.vodName = if (value.has("vodName")) value.get("vodName").asString else (local?.vodName ?: "")
        merged.vodPic = if (value.has("vodPic")) value.get("vodPic").asString else (local?.vodPic ?: "")
        merged.vodFlag = incomingFlag ?: (local?.vodFlag ?: "")
        merged.vodRemarks = incomingRemarks ?: (local?.vodRemarks ?: "")
        merged.createTime = value.get("createTime").asLong
        merged.position = value.get("position").asLong
        merged.duration = value.get("duration").asLong
        if (value.has("opening")) merged.opening = value.get("opening").asLong
        if (value.has("ending")) merged.ending = value.get("ending").asLong
        if (value.has("openingSource")) merged.openingSource = value.get("openingSource").asString
        if (value.has("endingSource")) merged.endingSource = value.get("endingSource").asString

        merged.key = formatLocalKey(entry.key, cid)
        merged.cid = cid
        // Preserve local episode URL for same-episode position seeks; clear when episode changed or newly imported.
        merged.episodeUrl = if (local == null || episodeChanged) "" else local.episodeUrl

        val incomingMediaRef = if (value.has("mediaRef")) value.get("mediaRef").asString else null
        merged.mediaRef = when {
            LanHistoryEntry.isPortableMediaRef(incomingMediaRef) -> incomingMediaRef
            local != null && LanHistoryEntry.isPortableMediaRef(local.mediaRef) -> local.mediaRef
            else -> null
        }

        val hasSeason = value.has("mediaSeason")
        val hasEpisode = value.has("mediaEpisode")
        val incomingSeason = if (hasSeason) value.get("mediaSeason").asInt else null
        val incomingEpisode = if (hasEpisode) value.get("mediaEpisode").asInt else null
        val seasonChanged = local != null && hasSeason && incomingSeason != local.mediaSeason
        val episodeNumChanged = local != null && hasEpisode && incomingEpisode != local.mediaEpisode
        merged.mediaSeason = when {
            hasSeason -> incomingSeason
            episodeChanged || episodeNumChanged -> null
            else -> local?.mediaSeason
        }
        merged.mediaEpisode = when {
            hasEpisode -> incomingEpisode
            episodeChanged || seasonChanged -> null
            else -> local?.mediaEpisode
        }

        merged.isEpisodeLabelGenerated = when {
            value.has("episodeLabelGenerated") -> value.get("episodeLabelGenerated").asBoolean
            remarksChanged -> false
            else -> local?.isEpisodeLabelGenerated ?: false
        }
        return merged
    }

    internal fun rowFingerprint(history: History): String =
        SyncDocument.hash(SyncDocument.canonical(GSON.toJsonTree(history)))
}

/** Room-backed transactional history store with optimistic concurrency and cross-cid collision guards. */
class LanHistoryStore internal constructor(
    private val backend: Backend,
    private val allowed: () -> Boolean
) : LanSyncCoordinator.LocalStore {

    constructor(db: AppDatabase, allowed: () -> Boolean) : this(RoomBackend(db), allowed)

    internal interface Backend {
        fun runInTransaction(block: () -> Unit)
        fun findVodConfigs(): List<Config>
        fun findAllHistories(): List<History>
        fun insertOrUpdateHistory(history: History)
        fun deleteHistory(cid: Int, key: String)
    }

    private class RoomBackend(private val db: AppDatabase) : Backend {
        override fun runInTransaction(block: () -> Unit) {
            db.runInTransaction(block)
        }

        override fun findVodConfigs(): List<Config> = db.getConfigDao().findByType(VOD_CONFIG_TYPE)

        override fun findAllHistories(): List<History> = db.getHistoryDao().findAll()

        override fun insertOrUpdateHistory(history: History) {
            db.getHistoryDao().insertOrUpdate(history)
        }

        override fun deleteHistory(cid: Int, key: String) {
            db.getHistoryDao().delete(cid, key)
        }
    }

    private data class Row(
        val entry: LanHistoryEntry,
        val fingerprint: String,
        val history: History,
        val histories: List<History>
    )

    private class LoadedState(
        val rows: Map<String, Row>,
        val vodConfigByScope: Map<String, Config>,
        val historyByKey: MutableMap<String, History>
    )

    private class SyncCanceledMarker : RuntimeException()

    override fun snapshot(): LanSyncCoordinator.Snapshot {
        var result: LanSyncCoordinator.Snapshot? = null
        backend.runInTransaction {
            result = buildSnapshot(loadState())
        }
        return result ?: LanSyncCoordinator.Snapshot(emptyMap(), emptyMap(), emptySet())
    }

    override fun apply(
        winners: List<LanHistoryEntry>,
        before: LanSyncCoordinator.Snapshot
    ): LanSyncCoordinator.Applied {
        val deduplicated = deduplicateWinners(winners)
        val ordered = deduplicated.filter { it.deleted } + deduplicated.filter { !it.deleted }
        val settled = HashSet<String>()
        val unmappedSkipped = HashSet<String>()
        val conflictSkipped = HashSet<String>()
        var updated = 0
        var deleted = 0
        var skipped = 0
        var committed: LanSyncCoordinator.Snapshot? = null

        try {
            backend.runInTransaction {
                if (!allowed()) throw SyncCanceledMarker()
                val current = loadState()
                for (entry in ordered) {
                    if (!allowed()) throw SyncCanceledMarker()
                    val id = entry.id()
                    val row = current.rows[id]
                    if (before.fingerprints[id] != row?.fingerprint) {
                        skipped++
                        conflictSkipped.add(id)
                        continue
                    }
                    if (row != null &&
                        !entry.deleted &&
                        entry.fingerprint() == row.entry.fingerprint() &&
                        row.histories.size == 1 &&
                        row.history.key == LanHistoryMapper.formatLocalKey(entry.key, row.history.cid)
                    ) {
                        settled.add(id)
                        continue
                    }
                    val action = writeEntry(entry, row, current)
                    if (action < 0) {
                        skipped++
                        if (action == WRITE_SKIP_UNMAPPED_SCOPE) {
                            unmappedSkipped.add(id)
                        }
                        continue
                    }
                    settled.add(id)
                    if (action > 0) {
                        if (entry.deleted) deleted++ else updated++
                    }
                }
                // Capture before releasing the DB lock: a player write after commit must remain a new edit.
                committed = buildSnapshot(loadState())
            }
        } catch (_: SyncCanceledMarker) {
            throw LanSyncCoordinator.Failure(LanSyncCoordinator.CODE_SYNC_CANCELED)
        }

        val after = committed ?: LanSyncCoordinator.Snapshot(emptyMap(), emptyMap(), emptySet())
        return LanSyncCoordinator.Applied(
            after = after,
            settled = settled,
            updated = updated,
            deleted = deleted,
            skipped = skipped,
            unmappedSkipped = unmappedSkipped,
            conflictSkipped = conflictSkipped
        )
    }

    private fun writeEntry(entry: LanHistoryEntry, currentRow: Row?, state: LoadedState): Int {
        if (entry.deleted) {
            if (currentRow == null) return WRITE_NOOP
            for (history in currentRow.histories) {
                backend.deleteHistory(history.cid, history.key)
                val existingByKey = state.historyByKey[history.key]
                if (existingByKey != null && existingByKey.cid == history.cid) {
                    state.historyByKey.remove(history.key)
                }
            }
            return WRITE_CHANGED
        }
        val targetCid = currentRow?.history?.cid ?: (state.vodConfigByScope[entry.scope]?.id ?: return WRITE_SKIP_UNMAPPED_SCOPE)
        val targetKey = LanHistoryMapper.formatLocalKey(entry.key, targetCid)
        val existingByKey = state.historyByKey[targetKey]
        if (existingByKey != null && existingByKey.cid != targetCid) {
            return WRITE_SKIP_COLLISION
        }
        val merged = LanHistoryMapper.mergeIntoLocal(entry, currentRow?.history, targetCid)
        backend.insertOrUpdateHistory(merged)
        state.historyByKey[merged.key] = merged
        if (currentRow != null) {
            for (stale in currentRow.histories) {
                if (stale.cid == targetCid && stale.key != merged.key) {
                    backend.deleteHistory(stale.cid, stale.key)
                    val mapped = state.historyByKey[stale.key]
                    if (mapped != null && mapped.cid == stale.cid) {
                        state.historyByKey.remove(stale.key)
                    }
                }
            }
        }
        return WRITE_CHANGED
    }

    private fun loadState(): LoadedState {
        val vodConfigById = HashMap<Int, Config>()
        val vodConfigByScope = LinkedHashMap<String, Config>()
        for (config in backend.findVodConfigs()) {
            if (config.type != VOD_CONFIG_TYPE) continue
            val url = config.url
            if (url.isNullOrBlank()) continue
            vodConfigById[config.id] = config
            val scope = SyncDocument.scope(VOD_CONFIG_TYPE, url)
            if (!vodConfigByScope.containsKey(scope)) {
                vodConfigByScope[scope] = config
            }
        }

        val grouped = HashMap<String, MutableList<Pair<LanHistoryEntry, History>>>()
        val historyByKey = HashMap<String, History>()
        for (history in backend.findAllHistories()) {
            val key: String? = history.key
            if (!key.isNullOrEmpty()) {
                historyByKey[key] = history
            }
            val config = vodConfigById[history.cid] ?: continue
            val url = config.url
            if (url.isNullOrBlank()) continue
            if (key.isNullOrEmpty() || key.length > LanHistoryEntry.MAX_KEY_LENGTH) continue
            val scope = SyncDocument.scope(VOD_CONFIG_TYPE, url)
            val entry = try {
                LanHistoryMapper.toEntry(history, scope)
            } catch (_: IllegalArgumentException) {
                continue
            }
            grouped.getOrPut(entry.id()) { ArrayList(1) }.add(entry to history)
        }

        val rows = HashMap<String, Row>(grouped.size)
        for ((id, candidates) in grouped) {
            var best = candidates[0]
            for (i in 1 until candidates.size) {
                val candidate = candidates[i]
                val cmp = LanHistoryEntry.compare(candidate.first, best.first)
                if (cmp > 0) {
                    best = candidate
                } else if (cmp == 0) {
                    val candMatchesLocal = candidate.second.key == LanHistoryMapper.formatLocalKey(candidate.first.key, candidate.second.cid)
                    val bestMatchesLocal = best.second.key == LanHistoryMapper.formatLocalKey(best.first.key, best.second.cid)
                    if (candMatchesLocal && !bestMatchesLocal) {
                        best = candidate
                    }
                }
            }
            val allHistories = candidates.map { it.second }
            val fingerprint = if (allHistories.size == 1) {
                LanHistoryMapper.rowFingerprint(best.second)
            } else {
                SyncDocument.hash(
                    allHistories
                        .sortedWith(compareBy<History> { it.cid }.thenBy { it.key })
                        .joinToString("\n") { "${it.cid}\u0000${it.key}\u0000${LanHistoryMapper.rowFingerprint(it)}" }
                )
            }
            rows[id] = Row(best.first, fingerprint, best.second, allHistories)
        }
        return LoadedState(rows, vodConfigByScope, historyByKey)
    }

    private fun deduplicateWinners(winners: List<LanHistoryEntry>): List<LanHistoryEntry> {
        if (winners.size <= 1) return winners
        val bestById = LinkedHashMap<String, LanHistoryEntry>(winners.size)
        for (entry in winners) {
            val id = entry.id()
            val previous = bestById[id]
            if (previous == null || LanHistoryEntry.compare(entry, previous) > 0) {
                bestById[id] = entry
            }
        }
        return ArrayList(bestById.values)
    }

    private fun buildSnapshot(state: LoadedState): LanSyncCoordinator.Snapshot {
        val entries = HashMap<String, LanHistoryEntry>(state.rows.size)
        val fingerprints = HashMap<String, String>(state.rows.size)
        for ((id, row) in state.rows) {
            entries[id] = row.entry
            fingerprints[id] = row.fingerprint
        }
        return LanSyncCoordinator.Snapshot(entries, fingerprints, state.vodConfigByScope.keys.toSet())
    }

    companion object {
        private const val VOD_CONFIG_TYPE = 0
        private const val WRITE_NOOP = 0
        private const val WRITE_CHANGED = 1
        private const val WRITE_SKIP_UNMAPPED_SCOPE = -1
        private const val WRITE_SKIP_COLLISION = -2
    }
}
