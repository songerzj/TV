package com.fongmi.android.tv.sync.lan

import android.content.SharedPreferences
import com.fongmi.android.tv.R
import com.fongmi.android.tv.bean.Config
import com.fongmi.android.tv.bean.Episode
import com.fongmi.android.tv.bean.Flag
import com.fongmi.android.tv.bean.History
import com.fongmi.android.tv.playback.vod.VodPlaybackController
import com.fongmi.android.tv.playback.vod.VodPlaybackHost
import com.fongmi.android.tv.playback.vod.VodPlaybackState
import com.fongmi.android.tv.sync.SyncDocument
import com.fongmi.android.tv.ui.dialog.LanSyncDialog
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.Collections

class LanHistoryStoreTest {

    private val scopeA = SyncDocument.scope(0, "https://example.com/sub.json")
    private val scopeB = SyncDocument.scope(0, "https://example.com/other.json")

    @Test
    fun normalizeRelayUrlAcceptsLanWanIpv6DdnsHttpsAndRejectsInvalidInputs() {
        assertEquals("", LanSyncSettings.normalizeRelayUrl("   "))
        assertEquals("http://192.168.1.10:9979", LanSyncSettings.normalizeRelayUrl("192.168.1.10"))
        assertEquals("http://192.168.1.10:9981", LanSyncSettings.normalizeRelayUrl("http://192.168.1.10:9981/"))
        assertEquals("http://8.8.8.8:9979", LanSyncSettings.normalizeRelayUrl("http://8.8.8.8:9979"))
        assertEquals("https://192.168.1.10:9979", LanSyncSettings.normalizeRelayUrl("https://192.168.1.10:9979"))
        assertEquals("http://home.ddns.example:9979", LanSyncSettings.normalizeRelayUrl("Home.DDNS.Example"))
        assertEquals("http://home.ddns.example:19979", LanSyncSettings.normalizeRelayUrl("http://home.ddns.example:19979/"))
        assertEquals("https://home.ddns.example", LanSyncSettings.normalizeRelayUrl("https://home.ddns.example"))
        assertEquals("https://home.ddns.example", LanSyncSettings.normalizeRelayUrl("https://home.ddns.example:443/"))
        assertEquals("https://home.ddns.example:9979", LanSyncSettings.normalizeRelayUrl("https://home.ddns.example:9979/"))
        assertEquals("https://home.ddns.example/tv-sync", LanSyncSettings.normalizeRelayUrl("https://home.ddns.example/tv-sync/"))
        assertEquals("http://home.ddns.example:9979", LanSyncSettings.normalizeRelayUrl("http://home.ddns.example:9979/lan-sync/v1/"))
        assertEquals("https://home.ddns.example/tv-sync", LanSyncSettings.normalizeRelayUrl("https://home.ddns.example/tv-sync/lan-sync/v1"))
        assertEquals("http://[240e:3b4:1234::1]:9979", LanSyncSettings.normalizeRelayUrl("[240E:3B4:1234::1]"))
        assertEquals("https://[240e:3b4:1234::1]:9979", LanSyncSettings.normalizeRelayUrl("https://[240e:3b4:1234::1]:9979/"))
        assertEquals("https://[240e:3b4:1234::1]", LanSyncSettings.normalizeRelayUrl("https://[240e:3b4:1234::1]"))
        assertThrows(IllegalArgumentException::class.java) { LanSyncSettings.normalizeRelayUrl("http://u:p@192.168.1.10:9979") }

        // Local vs WAN classification
        assertTrue(LanSyncSettings.isLocalRelayUrl("http://192.168.1.10:9979"))
        assertTrue(LanSyncSettings.isLocalRelayUrl("http://[fd00::1]:9979"))
        assertTrue(LanSyncSettings.isLocalRelayUrl("https://192.168.1.10:9979"))
        assertTrue(LanSyncSettings.isLocalRelayUrl("https://[fd00::1]"))
        assertFalse(LanSyncSettings.isLocalRelayUrl("http://home.ddns.example:9979"))
        assertFalse(LanSyncSettings.isLocalRelayUrl("https://home.ddns.example:9979"))
        assertFalse(LanSyncSettings.isLocalRelayUrl("http://[240e:3b4:1234::1]:9979"))
        assertFalse(LanSyncSettings.isLocalRelayUrl("http://8.8.8.8:9979"))
        assertFalse(LanSyncSettings.isLocalRelayUrl("https://8.8.8.8:9979"))

        // Strict LAN-only P2P peer normalization still rejects WAN, domains, HTTPS, and base paths.
        assertEquals("http://192.168.1.10:9979", LanSyncSettings.normalizeLanPeerUrl("192.168.1.10"))
        for (nonLan in listOf(
            "http://8.8.8.8:9979",
            "https://192.168.1.10:9979",
            "http://home.ddns.example:9979",
            "http://[240e:3b4:1234::1]:9979",
            "http://192.168.1.10:9979/tv-sync"
        )) {
            assertThrows(nonLan, IllegalArgumentException::class.java) {
                LanSyncSettings.normalizeLanPeerUrl(nonLan)
            }
        }
    }

    @Test
    fun normalizeRelayUrlHandlesIpv6EdgeCasesAndRejectsInvalidSchemesPortsPaths() {
        assertEquals("", LanSyncSettings.normalizeRelayUrl(""))
        assertEquals("http://127.0.0.1:9979", LanSyncSettings.normalizeRelayUrl(" 127.0.0.1 "))
        assertEquals("http://10.0.0.5:8080", LanSyncSettings.normalizeRelayUrl("HTTP://10.0.0.5:8080/"))
        assertEquals("http://172.16.1.2:9979", LanSyncSettings.normalizeRelayUrl("172.16.1.2/"))
        assertEquals("http://169.254.1.9:9979", LanSyncSettings.normalizeRelayUrl("169.254.1.9"))
        assertEquals("http://[::1]:9979", LanSyncSettings.normalizeRelayUrl("[::1]"))
        assertEquals("http://[::1]:9981", LanSyncSettings.normalizeRelayUrl("http://[::1]:9981/"))
        assertEquals("http://[fd00::1]:9979", LanSyncSettings.normalizeRelayUrl("http://[FD00::1]"))
        assertEquals("http://[fe80::1]:9979", LanSyncSettings.normalizeRelayUrl("[fe80::1]:9979"))
        assertEquals("http://[::ffff:192.168.1.10]:9979", LanSyncSettings.normalizeRelayUrl("[::ffff:192.168.1.10]"))

        for (bad in listOf(
            "/",
            "http://",
            "ftp://192.168.1.10:9979",
            "ws://192.168.1.10:9979",
            "http://0.0.0.0:9979",
            "http://[::]:9979",
            "http://[::ffff:0.0.0.0]:9979",
            "http://999.1.1.1:9979",
            "http://192.168.1:9979",
            "http://home..example.com:9979",
            "http://-bad.example.com:9979",
            "http://home.example.com.:9979",
            "http://[240e::1%25eth0]:9979",
            "http://192.168.1.10:0",
            "http://192.168.1.10:65536",
            "http://192.168.1.10:",
            "http://[::1]:",
            "http://192.168.1.10:9979//",
            "http://192.168.1.10:9979/../secret",
            "http://192.168.1.10:9979/%2e%2e/secret",
            "http://192.168.1.10:9979?a=1",
            "http://192.168.1.10:9979?",
            "http://192.168.1.10:9979#frag",
            "http://192.168.1.10:9979#",
            "http://@192.168.1.10:9979",
            "http://192.168.1.10\n:9979",
            "http://192.168.1.10:9979\u0000",
            "http://192.168.1.10 :9979"
        )) {
            val error = assertThrows(bad, IllegalArgumentException::class.java) {
                LanSyncSettings.normalizeRelayUrl(bad)
            }
            assertEquals(bad, "INVALID_RELAY_URL", error.message)
        }
    }

    @Test
    fun optionsValidationGroupHashAndFingerprintWorkPureJvm() {
        val validWithRelay = LanSyncSettings.Options(true, "192.168.1.10", " ab3k9xqp4mtz ", true)
        val canonicalEquivalent = LanSyncSettings.Options(true, "http://192.168.1.10:9979/", "ab3k9xqp4mtz", true)
        assertTrue(validWithRelay.isValid())
        assertEquals(LanSyncProtocol.groupHash("ab3k9xqp4mtz"), validWithRelay.groupHash())
        assertEquals(validWithRelay.fingerprint(), canonicalEquivalent.fingerprint())

        val validAutoDiscover = LanSyncSettings.Options(true, "", "ab3k9xqp4mtz", false)
        assertTrue(validAutoDiscover.isValid())
        assertNotEquals(validWithRelay.fingerprint(), validAutoDiscover.fingerprint())

        assertTrue(LanSyncSettings.Options(true, "https://home.ddns.example:9979", "ab3k9xqp4mtz", true).isValid())
        assertFalse(LanSyncSettings.Options(false, "", "ab3k9xqp4mtz", true).isValid())
        assertFalse(LanSyncSettings.Options(true, "192.168.1.10", "   ", true).isValid())
        assertFalse(LanSyncSettings.Options(true, "ftp://home.ddns.example:9979", "ab3k9xqp4mtz", true).isValid())
    }

    @Test
    fun settingsPersistenceValidatesCommitsReusesWebDavNodeIdAndTracksStatus() {
        val lanPrefs = FakeSharedPreferences()
        val webdavPrefs = FakeSharedPreferences()

        // Defaults on fresh prefs
        val initial = LanSyncSettings.readOptions(lanPrefs)
        assertFalse(initial.enabled)
        assertEquals("", initial.relayUrl)
        assertEquals("", initial.token)
        assertTrue(initial.allowP2pFallback)

        // Saving enabled without token throws TOKEN_REQUIRED
        val tokenErr = assertThrows(IllegalArgumentException::class.java) {
            LanSyncSettings.saveOptions(lanPrefs, LanSyncSettings.Options(true, "192.168.1.10", "  ", true))
        }
        assertEquals("TOKEN_REQUIRED", tokenErr.message)

        // Saving invalid relay URL throws INVALID_RELAY_URL
        val urlErr = assertThrows(IllegalArgumentException::class.java) {
            LanSyncSettings.saveOptions(lanPrefs, LanSyncSettings.Options(true, "ftp://192.168.1.10:9979", "secret123", true))
        }
        assertEquals("INVALID_RELAY_URL", urlErr.message)

        // Saving disabled with blank token succeeds
        LanSyncSettings.saveOptions(lanPrefs, LanSyncSettings.Options(false, "", "", false))
        assertEquals(LanSyncSettings.Options(false, "", "", false), LanSyncSettings.readOptions(lanPrefs))

        // Saving enabled normalizes relayUrl and trims token
        LanSyncSettings.saveOptions(lanPrefs, LanSyncSettings.Options(true, "192.168.1.10/", " secret123 ", true))
        val saved = LanSyncSettings.readOptions(lanPrefs)
        assertEquals(LanSyncSettings.Options(true, "http://192.168.1.10:9979", "secret123", true), saved)

        // Commit failure throws SETTINGS_SAVE_FAILED
        lanPrefs.failCommits = true
        val saveErr = assertThrows(IllegalStateException::class.java) {
            LanSyncSettings.saveOptions(lanPrefs, saved.copy(allowP2pFallback = false))
        }
        assertEquals("SETTINGS_SAVE_FAILED", saveErr.message)
        lanPrefs.failCommits = false

        // Status recording and clearing
        val outcome = LanSyncCoordinator.SyncOutcome(
            mode = LanSyncCoordinator.Mode.RELAY,
            targetNodeId = "relay-1",
            targetName = "Home-PC",
            updated = 3,
            deleted = 1,
            skipped = 2,
            pushed = 4
        )
        LanSyncSettings.writeSuccess(lanPrefs, outcome, 123456L)
        assertEquals(
            LanSyncSettings.LastStatus(123456L, "RELAY", "Home-PC", 3, 1, 2, ""),
            LanSyncSettings.readLastStatus(lanPrefs)
        )

        LanSyncSettings.writeError(lanPrefs, "AUTH_MISMATCH", 200000L)
        assertEquals(
            LanSyncSettings.LastStatus(200000L, "", "", 0, 0, 0, "AUTH_MISMATCH"),
            LanSyncSettings.readLastStatus(lanPrefs)
        )

        // Cached relay URL validates & clears on blank or token/group change
        LanSyncSettings.writeCachedRelayUrl(lanPrefs, "192.168.1.20")
        assertEquals("http://192.168.1.20:9979", LanSyncSettings.readCachedRelayUrl(lanPrefs))
        assertThrows(IllegalArgumentException::class.java) {
            LanSyncSettings.writeCachedRelayUrl(lanPrefs, "http://8.8.8.8:9979")
        }
        LanSyncSettings.saveOptions(lanPrefs, saved.copy(token = "different-secret"))
        assertEquals("", LanSyncSettings.readCachedRelayUrl(lanPrefs))
        assertEquals(LanSyncSettings.LastStatus.EMPTY, LanSyncSettings.readLastStatus(lanPrefs))

        LanSyncSettings.writeCachedRelayUrl(lanPrefs, "192.168.1.21:9981/")
        assertEquals("http://192.168.1.21:9981", LanSyncSettings.readCachedRelayUrl(lanPrefs))
        LanSyncSettings.writeCachedRelayUrl(lanPrefs, "   ")
        assertEquals("", LanSyncSettings.readCachedRelayUrl(lanPrefs))

        LanSyncSettings.writeSuccess(lanPrefs, outcome, 300000L)
        LanSyncSettings.clearStatus(lanPrefs)
        assertEquals(LanSyncSettings.LastStatus.EMPTY, LanSyncSettings.readLastStatus(lanPrefs))

        // nodeId reuses existing webdav-sync device UUID and stays stable afterwards
        webdavPrefs.edit().putString("device", "webdav-uuid-1234").commit()
        val adopted = LanSyncSettings.resolveNodeId(lanPrefs, webdavPrefs)
        assertEquals("webdav-uuid-1234", adopted)
        webdavPrefs.edit().putString("device", "webdav-uuid-changed").commit()
        assertEquals("webdav-uuid-1234", LanSyncSettings.resolveNodeId(lanPrefs, webdavPrefs))

        // nodeId generates and persists a stable UUID when webdav-sync has none
        val freshLan = FakeSharedPreferences()
        val freshWebdav = FakeSharedPreferences()
        val generated = LanSyncSettings.resolveNodeId(freshLan, freshWebdav)
        assertTrue(generated.isNotEmpty())
        assertEquals(generated, LanSyncSettings.resolveNodeId(freshLan, freshWebdav))
        freshWebdav.edit().putString("device", "later-webdav-id").commit()
        assertEquals(generated, LanSyncSettings.resolveNodeId(freshLan, freshWebdav))

        // nodeId throws DEVICE_ID_SAVE_FAILED when commit fails
        val brokenLan = FakeSharedPreferences().apply { failCommits = true }
        val idErr = assertThrows(IllegalStateException::class.java) {
            LanSyncSettings.resolveNodeId(brokenLan, FakeSharedPreferences())
        }
        assertEquals("DEVICE_ID_SAVE_FAILED", idErr.message)
    }

    @Test
    fun exportStripsDeviceLocalMediaRefAndNonPortablePoster() {
        val h = History().apply {
            key = "s@@@1"; vodName = "剧"; vodPic = "https://a:b@img.test/p.jpg"; vodFlag = "f1"; vodRemarks = "第1集"
            createTime = 100L; position = 50L; duration = 1000L; mediaRef = "source:1:s:1"; mediaSeason = 1; mediaEpisode = 1
        }
        val entry = LanHistoryMapper.toEntry(h, scopeA)
        assertFalse(entry.value.has("mediaRef"))
        assertFalse(entry.value.has("vodPic"))
        assertEquals(1, entry.value.get("mediaEpisode").asInt)
        assertEquals(1, entry.value.get("mediaSeason").asInt)
        assertEquals(100L, entry.revision)
        assertEquals("", entry.device)
        assertFalse(entry.deleted)
    }

    @Test
    fun exportIncludesPortableLibraryFieldsZeroSeasonAndClampsRevision() {
        val h = History().apply {
            key = "s@@@2"
            vodName = "测试剧"
            vodPic = "https://img.test/poster.jpg?w=300"
            vodFlag = "线路1"
            vodRemarks = "SP1"
            createTime = 0L
            position = 200L
            duration = 2000L
            opening = 90_000L
            ending = 120_000L
            openingSource = "manual"
            endingSource = "auto"
            mediaRef = "tmdb:tv:12345"
            mediaSeason = 0
            mediaEpisode = 0
            isEpisodeLabelGenerated = true
        }
        val entry = LanHistoryMapper.toEntry(h, scopeA)
        assertEquals(1L, entry.revision)
        assertEquals("https://img.test/poster.jpg?w=300", entry.value.get("vodPic").asString)
        assertEquals("tmdb:tv:12345", entry.value.get("mediaRef").asString)
        assertEquals(0, entry.value.get("mediaSeason").asInt)
        assertEquals(0, entry.value.get("mediaEpisode").asInt)
        assertTrue(entry.value.get("episodeLabelGenerated").asBoolean)
        assertEquals(90_000L, entry.value.get("opening").asLong)
        assertEquals(120_000L, entry.value.get("ending").asLong)
        assertEquals("manual", entry.value.get("openingSource").asString)
        assertEquals("auto", entry.value.get("endingSource").asString)

        val negativeCoords = History().apply {
            key = "s@@@3"
            createTime = 50L
            position = 10L
            duration = 100L
            mediaSeason = -1
            mediaEpisode = -2
            vodPic = "https://img.test/p.jpg?token=secret"
        }
        val negEntry = LanHistoryMapper.toEntry(negativeCoords, scopeA)
        assertFalse(negEntry.value.has("mediaSeason"))
        assertFalse(negEntry.value.has("mediaEpisode"))
        assertFalse(negEntry.value.has("vodPic"))
    }

    @Test
    fun mobileEpisodeAdvanceClearsStaleTvMediaSeasonAndEpisodeWhileKeepingPortableMediaRef() {
        val local = History().apply {
            key = "s@@@1"; cid = 2; vodName = "剧"; vodFlag = "f1"; vodRemarks = "第03集"
            position = 300L; duration = 1000L; speed = 1.5f; scale = 2; episodeUrl = "http://old"
            mediaRef = "tmdb:tv:12345"; mediaSeason = 1; mediaEpisode = 3
            isRevSort = true; isRevPlay = true; isEpisodeLabelGenerated = true
        }
        val mobileAdvance = LanHistoryEntry(
            scopeA, "s@@@1", 500L, "phone", false,
            JsonObject().apply {
                addProperty("vodName", "剧")
                addProperty("vodFlag", "f1")
                addProperty("vodRemarks", "第05集")
                addProperty("createTime", 500L)
                addProperty("position", 120L)
                addProperty("duration", 1000L)
            }
        )
        val merged = LanHistoryMapper.mergeIntoLocal(mobileAdvance, local, 2)
        assertEquals("tmdb:tv:12345", merged.mediaRef)
        assertNull(merged.mediaSeason)
        assertNull(merged.mediaEpisode)
        assertFalse(merged.isEpisodeLabelGenerated)
        assertEquals(1.5f, merged.speed, 0.001f)
        assertEquals(2, merged.scale)
        assertTrue(merged.isRevSort)
        assertTrue(merged.isRevPlay)
        assertEquals("", merged.episodeUrl)
    }

    @Test
    fun mobileSameEpisodePositionSeekPreservesLocalTvMediaSeasonAndEpisode() {
        val local = History().apply {
            key = "s@@@1"; cid = 2; vodName = "剧"; vodFlag = "f1"; vodRemarks = "第03集"
            position = 300L; duration = 1000L; mediaRef = "tmdb:tv:12345"; mediaSeason = 1; mediaEpisode = 3
            isEpisodeLabelGenerated = true
        }
        val mobileSeek = LanHistoryEntry(
            scopeA, "s@@@1", 500L, "phone", false,
            JsonObject().apply {
                addProperty("vodName", "剧")
                addProperty("vodFlag", "f1")
                addProperty("vodRemarks", "第03集")
                addProperty("createTime", 500L)
                addProperty("position", 700L)
                addProperty("duration", 1000L)
            }
        )
        val merged = LanHistoryMapper.mergeIntoLocal(mobileSeek, local, 2)
        assertEquals("tmdb:tv:12345", merged.mediaRef)
        assertEquals(1, merged.mediaSeason)
        assertEquals(3, merged.mediaEpisode)
        assertTrue(merged.isEpisodeLabelGenerated)
        assertEquals(700L, merged.position)
        assertEquals("", merged.episodeUrl)
    }

    @Test
    fun mergeHandlesFlagChangeNonPortableLocalMediaRefAndExplicitIncomingLibraryFields() {
        // Flag change with same remarks still clears stale mediaSeason/mediaEpisode
        val local = History().apply {
            key = "s@@@1"; cid = 2; vodName = "剧"; vodFlag = "线路1"; vodRemarks = "第03集"
            position = 300L; duration = 1000L; mediaRef = "source:2:s:1"; mediaSeason = 1; mediaEpisode = 3
            isEpisodeLabelGenerated = true
        }
        val flagSwitch = LanHistoryEntry(
            scopeA, "s@@@1", 500L, "phone", false,
            JsonObject().apply {
                addProperty("vodName", "剧")
                addProperty("vodFlag", "线路2")
                addProperty("vodRemarks", "第03集")
                addProperty("createTime", 500L)
                addProperty("position", 100L)
                addProperty("duration", 1000L)
            }
        )
        val switched = LanHistoryMapper.mergeIntoLocal(flagSwitch, local, 2)
        assertEquals("", switched.mediaRef) // Non-portable local mediaRef cleared to null (getter returns "")
        assertNull(switched.mediaSeason)
        assertNull(switched.mediaEpisode)
        assertTrue(switched.isEpisodeLabelGenerated) // vodRemarks unchanged

        // Explicit incoming TV Library fields apply cleanly even on new local row (local == null)
        val tvEntry = LanHistoryEntry(
            scopeA, "s@@@9", 900L, "living-tv", false,
            JsonObject().apply {
                addProperty("vodName", "新剧")
                addProperty("vodFlag", "f1")
                addProperty("vodRemarks", "第02集")
                addProperty("createTime", 900L)
                addProperty("position", 450L)
                addProperty("duration", 2400L)
                addProperty("mediaRef", "tmdb:tv:99999")
                addProperty("mediaSeason", 2)
                addProperty("mediaEpisode", 2)
                addProperty("episodeLabelGenerated", true)
            }
        )
        val created = LanHistoryMapper.mergeIntoLocal(tvEntry, null, 7)
        assertEquals("s@@@9@@@7", created.key)
        assertEquals(7, created.cid)
        assertEquals("tmdb:tv:99999", created.mediaRef)
        assertEquals(2, created.mediaSeason)
        assertEquals(2, created.mediaEpisode)
        assertTrue(created.isEpisodeLabelGenerated)
        assertEquals(1f, created.speed, 0.001f)
        assertEquals(-1, created.scale)
        assertEquals("", created.episodeUrl)

        // Tombstone cannot be merged into local History
        assertThrows(IllegalArgumentException::class.java) {
            LanHistoryMapper.mergeIntoLocal(tvEntry.tombstone(1000L, "tv"), created, 7)
        }
    }

    @Test
    fun storeSnapshotOnlyIncludesVodConfigsAndApplyEnforcesGuardsAndLockCapture() {
        val backend = FakeHistoryBackend()
        backend.configs.add(config(id = 1, type = 0, url = "https://example.com/sub.json", time = 100L))
        backend.configs.add(config(id = 2, type = 0, url = "https://example.com/other.json", time = 200L))
        backend.configs.add(config(id = 3, type = 1, url = "https://example.com/live.m3u", time = 300L))

        val existing = History().apply {
            key = "s@@@1"; cid = 1; vodName = "剧A"; vodFlag = "f1"; vodRemarks = "第01集"
            createTime = 100L; position = 50L; duration = 1000L; episodeUrl = "http://ep1"
            mediaRef = "tmdb:tv:12345"; mediaSeason = 1; mediaEpisode = 1
        }
        // Legacy polluted primary key "s@@@collide@@@1" owned by cid=2 collides with scopeA's targetKey("s@@@collide", 1).
        val otherCidCollision = History().apply {
            key = "s@@@collide@@@1"; cid = 2; vodName = "订阅B的剧"; vodFlag = "f1"; vodRemarks = "第01集"
            createTime = 100L; position = 80L; duration = 1000L
        }
        val liveOrphan = History().apply {
            key = "live@@@1"; cid = 3; vodName = "非点播"; createTime = 100L; position = 10L; duration = 100L
        }
        val missingCidOrphan = History().apply {
            key = "orphan@@@1"; cid = 99; vodName = "孤儿"; createTime = 100L; position = 10L; duration = 100L
        }
        backend.insertOrUpdateHistory(existing)
        backend.insertOrUpdateHistory(otherCidCollision)
        backend.insertOrUpdateHistory(liveOrphan)
        backend.insertOrUpdateHistory(missingCidOrphan)

        var isAllowed = true
        val store = LanHistoryStore(backend) { isAllowed }

        // Snapshot includes only type==0 VOD rows
        val before = store.snapshot()
        assertEquals(2, before.entries.size)
        assertEquals(setOf(scopeA, scopeB), before.activeScopes)
        val id1 = LanHistoryMapper.toEntry(existing, scopeA).id()
        val idCollideB = LanHistoryMapper.toEntry(otherCidCollision, scopeB).id()
        assertTrue(before.entries.containsKey(id1))
        assertTrue(before.entries.containsKey(idCollideB))

        // Concurrent modification between snapshot and apply must cause skip
        val concurrentTarget = History().apply {
            key = "s@@@concurrent@@@1"; cid = 1; vodName = "并发剧"; vodFlag = "f1"; vodRemarks = "第01集"
            createTime = 100L; position = 200L; duration = 1000L; speed = 1.0f
        }
        backend.insertOrUpdateHistory(concurrentTarget)
        val snap2 = store.snapshot()
        val idConcurrent = LanHistoryMapper.toEntry(concurrentTarget, scopeA).id()

        // Mutate local-only field (speed) mid-flight to prove full-row fingerprint detection!
        backend.histories["s@@@concurrent@@@1"] = concurrentTarget.copy().apply { speed = 2.0f }

        // Prepare winners:
        // 1) update existing s@@@1 (migrates legacy key "s@@@1" to "s@@@1@@@1" and cleans up stale row)
        val updateExisting = LanHistoryEntry(
            scopeA, "s@@@1", 500L, "phone", false,
            JsonObject().apply {
                addProperty("vodName", "剧A")
                addProperty("vodFlag", "f1")
                addProperty("vodRemarks", "第02集")
                addProperty("createTime", 500L)
                addProperty("position", 120L)
                addProperty("duration", 1000L)
            }
        )
        // 2) insert new s@@@new (written under "s@@@new@@@1")
        val insertNew = LanHistoryEntry(
            scopeA, "s@@@new", 600L, "phone", false,
            JsonObject().apply {
                addProperty("vodName", "新剧")
                addProperty("createTime", 600L)
                addProperty("position", 300L)
                addProperty("duration", 1500L)
            }
        )
        // 3) update concurrently modified s@@@concurrent -> must skip!
        val updateConcurrent = LanHistoryEntry(
            scopeA, "s@@@concurrent", 700L, "phone", false,
            JsonObject().apply {
                addProperty("vodName", "并发剧")
                addProperty("vodFlag", "f1")
                addProperty("vodRemarks", "第01集")
                addProperty("createTime", 700L)
                addProperty("position", 500L)
                addProperty("duration", 1000L)
            }
        )
        // 4) cross-cid primary-key collision (scopeA wants targetKey "s@@@collide@@@1" owned by cid=2!) -> must skip!
        val collideEntry = LanHistoryEntry(
            scopeA, "s@@@collide", 800L, "phone", false,
            JsonObject().apply {
                addProperty("vodName", "冲突剧")
                addProperty("createTime", 800L)
                addProperty("position", 10L)
                addProperty("duration", 100L)
            }
        )
        // 5) unknown scope -> must skip!
        val unknownScopeEntry = LanHistoryEntry(
            SyncDocument.scope(0, "https://unknown.example/sub.json"), "s@@@u", 800L, "phone", false,
            JsonObject().apply {
                addProperty("vodName", "未知源")
                addProperty("createTime", 800L)
                addProperty("position", 10L)
                addProperty("duration", 100L)
            }
        )
        // 6) delete already absent row -> settled, deleted == 0
        val deleteMissing = LanHistoryEntry(scopeA, "s@@@missing", 900L, "phone", true, JsonObject())

        // Inject a post-transaction mutation right after block() completes (simulating a player write right after DB lock release)
        backend.afterTransactionOnce = {
            backend.histories["s@@@1@@@1"] = backend.histories["s@@@1@@@1"]!!.copy().apply { position = 999L }
        }

        val applied = store.apply(
            listOf(updateExisting, insertNew, updateConcurrent, collideEntry, unknownScopeEntry, deleteMissing),
            snap2
        )

        assertEquals(2, applied.updated)
        assertEquals(0, applied.deleted)
        assertEquals(3, applied.skipped)
        assertTrue(updateExisting.id() in applied.settled)
        assertTrue(insertNew.id() in applied.settled)
        assertTrue(deleteMissing.id() in applied.settled)
        assertFalse(idConcurrent in applied.settled)
        assertFalse(collideEntry.id() in applied.settled)
        assertFalse(unknownScopeEntry.id() in applied.settled)
        assertEquals(setOf(unknownScopeEntry.id()), applied.unmappedSkipped)
        assertEquals(setOf(idConcurrent), applied.conflictSkipped)

        // Legacy non-suffixed key "s@@@1" was cleaned up on canonical write.
        assertNull(backend.histories["s@@@1"])
        // Post-commit snapshot was captured BEFORE lock release (position == 120L, not 999L!)
        assertEquals(120L, applied.after.entries[id1]!!.value.get("position").asLong)
        // Whereas DB now has the post-lock player write 999L!
        assertEquals(999L, backend.histories["s@@@1@@@1"]!!.position)
        // TV library safety verified in DB
        assertEquals("tmdb:tv:12345", backend.histories["s@@@1@@@1"]!!.mediaRef)
        assertNull(backend.histories["s@@@1@@@1"]!!.mediaSeason)
        assertNull(backend.histories["s@@@1@@@1"]!!.mediaEpisode)
        assertEquals("", backend.histories["s@@@1@@@1"]!!.episodeUrl)
        // Concurrent edit survived
        assertEquals(200L, backend.histories["s@@@concurrent@@@1"]!!.position)
        assertEquals(2.0f, backend.histories["s@@@concurrent@@@1"]!!.speed, 0.001f)
        // Collision target owned by cid=2 untouched
        assertEquals(2, backend.histories["s@@@collide@@@1"]!!.cid)
        assertEquals("订阅B的剧", backend.histories["s@@@collide@@@1"]!!.vodName)

        // Delete existing row works cleanly
        val snap3 = store.snapshot()
        val deleteNew = insertNew.tombstone(1000L, "phone")
        val delApplied = store.apply(listOf(deleteNew), snap3)
        assertEquals(0, delApplied.updated)
        assertEquals(1, delApplied.deleted)
        assertEquals(0, delApplied.skipped)
        assertTrue(deleteNew.id() in delApplied.settled)
        assertNull(backend.histories["s@@@new@@@1"])

        // Identical fingerprint on canonical localKey skips redundant DB write (preserving local episodeUrl)
        backend.histories["s@@@1@@@1"] = backend.histories["s@@@1@@@1"]!!.copy().apply { episodeUrl = "http://kept" }
        val snap4 = store.snapshot()
        val sameEntry = snap4.entries[id1]!!.changed(2000L, "other")
        val beforeWrites = backend.writeCount
        val noopApplied = store.apply(listOf(sameEntry), snap4)
        assertEquals(0, noopApplied.updated)
        assertEquals(0, noopApplied.deleted)
        assertEquals(0, noopApplied.skipped)
        assertTrue(id1 in noopApplied.settled)
        assertEquals(beforeWrites, backend.writeCount)
        assertEquals("http://kept", backend.histories["s@@@1@@@1"]!!.episodeUrl)

        // allowed() == false aborts with CODE_SYNC_CANCELED and writes nothing
        isAllowed = false
        val canceledErr = assertThrows(LanSyncCoordinator.Failure::class.java) {
            store.apply(listOf(insertNew), snap4)
        }
        assertEquals(LanSyncCoordinator.CODE_SYNC_CANCELED, canceledErr.code)
        assertNull(backend.histories["s@@@new@@@1"])
    }

    @Test
    fun storeSeparatesMultiScopeLocalKeysAndGuardsLegacyCrossCidCollision() {
        val backend = FakeHistoryBackend()
        backend.configs.add(config(id = 1, type = 0, url = "https://example.com/sub.json", time = 100L))
        backend.configs.add(config(id = 2, type = 0, url = "https://example.com/other.json", time = 200L))
        val store = LanHistoryStore(backend) { true }
        val before = store.snapshot()

        // Same canonical key across two VOD subscriptions now maps to distinct localKeys (cid=1 vs cid=2) without colliding.
        val e1 = LanHistoryEntry(
            scopeA, "shared@@@1", 500L, "phone", false,
            JsonObject().apply {
                addProperty("vodName", "源A")
                addProperty("createTime", 500L)
                addProperty("position", 10L)
                addProperty("duration", 100L)
            }
        )
        val e2 = LanHistoryEntry(
            scopeB, "shared@@@1", 600L, "phone", false,
            JsonObject().apply {
                addProperty("vodName", "源B")
                addProperty("createTime", 600L)
                addProperty("position", 20L)
                addProperty("duration", 200L)
            }
        )
        val applied = store.apply(listOf(e1, e2), before)
        assertEquals(2, applied.updated)
        assertEquals(0, applied.skipped)
        assertTrue(e1.id() in applied.settled)
        assertTrue(e2.id() in applied.settled)
        assertEquals(1, backend.histories["shared@@@1@@@1"]!!.cid)
        assertEquals("源A", backend.histories["shared@@@1@@@1"]!!.vodName)
        assertEquals(2, backend.histories["shared@@@1@@@2"]!!.cid)
        assertEquals("源B", backend.histories["shared@@@1@@@2"]!!.vodName)

        // Legacy polluted row "legacy@@@1@@@2" owned by cid=1 still guards cross-cid PK collision for scopeB (cid=2),
        // and same-batch tombstone for scopeA + upsert for scopeB hands off cleanly regardless of input order.
        val pollutedA = History().apply {
            key = "legacy@@@1@@@2"; cid = 1; vodName = "污染A"; createTime = 400L; position = 5L; duration = 100L
        }
        backend.insertOrUpdateHistory(pollutedA)
        val legacyB = LanHistoryEntry(
            scopeB, "legacy@@@1", 650L, "phone", false,
            JsonObject().apply {
                addProperty("vodName", "正常B")
                addProperty("createTime", 650L)
                addProperty("position", 25L)
                addProperty("duration", 200L)
            }
        )
        val snapBlocked = store.snapshot()
        val blocked = store.apply(listOf(legacyB), snapBlocked)
        assertEquals(0, blocked.updated)
        assertEquals(1, blocked.skipped)
        assertFalse(legacyB.id() in blocked.settled)
        assertEquals(1, backend.histories["legacy@@@1@@@2"]!!.cid)

        val delPollutedA = LanHistoryMapper.toEntry(pollutedA, scopeA).tombstone(700L, "phone")
        val handoff = store.apply(listOf(legacyB, delPollutedA), snapBlocked)
        assertEquals(1, handoff.deleted)
        assertEquals(1, handoff.updated)
        assertEquals(0, handoff.skipped)
        assertTrue(delPollutedA.id() in handoff.settled)
        assertTrue(legacyB.id() in handoff.settled)
        assertEquals(2, backend.histories["legacy@@@1@@@2"]!!.cid)
        assertEquals("正常B", backend.histories["legacy@@@1@@@2"]!!.vodName)
    }

    @Test
    fun partialSeasonChangeClearsStaleLocalEpisodeNumber() {
        val local = History().apply {
            key = "s@@@1"; cid = 1; vodName = "剧"; vodFlag = "f1"; vodRemarks = "第03集"
            createTime = 100L; position = 300L; duration = 1000L
            mediaRef = "tmdb:tv:12345"; mediaSeason = 1; mediaEpisode = 3
        }
        val seasonOnly = LanHistoryEntry(
            scopeA, "s@@@1", 500L, "tv-2", false,
            JsonObject().apply {
                addProperty("vodName", "剧")
                addProperty("vodFlag", "f1")
                addProperty("vodRemarks", "第03集")
                addProperty("createTime", 500L)
                addProperty("position", 10L)
                addProperty("duration", 1000L)
                addProperty("mediaSeason", 2)
            }
        )
        val merged = LanHistoryMapper.mergeIntoLocal(seasonOnly, local, 1)
        assertEquals(2, merged.mediaSeason)
        assertNull(merged.mediaEpisode)
    }

    @Test
    fun coordinatorAndHistoryStoreConvergeWithoutEchoOnMobileTvLibraryHandoff() {
        val token = "ab3k9xqp4mtz"
        val tvBackend = FakeHistoryBackend().apply {
            configs.add(config(id = 1, type = 0, url = "https://example.com/sub.json", time = 100L))
            insertOrUpdateHistory(History().apply {
                key = "s@@@1@@@1"; cid = 1; vodName = "测试剧"; vodFlag = "f1"; vodRemarks = "第03集"
                createTime = 100L; position = 300L; duration = 1000L
                mediaRef = "tmdb:tv:12345"; mediaSeason = 1; mediaEpisode = 3
            })
        }
        val tvStore = LanHistoryStore(tvBackend) { true }
        val tvJournal = InMemoryJournalStore()
        val relayState = LanSyncJournal.State.empty()
        val relayClient = InMemoryRelayClient("relay-1", token, relayState)
        val target = LanSyncCoordinator.Target("http://192.168.1.10:9979", LanSyncCoordinator.ROLE_RELAY)

        // Round 1: TV pushes its TMDB-tagged history to relay under canonical key "s@@@1"
        val r1 = LanSyncCoordinator.syncTarget(tvStore, tvJournal, relayClient, target, "tv-node", token, 200L)
        assertEquals(1, r1.pushed)
        assertEquals(0, r1.updated)
        assertEquals("s@@@1", relayState.changes.values.single().entry.key)

        // Mobile seeks same episode without sending mediaRef/mediaSeason/mediaEpisode
        val mobileSeek = LanHistoryEntry(
            scopeA, "s@@@1", 500L, "phone-node", false,
            JsonObject().apply {
                addProperty("vodName", "测试剧")
                addProperty("vodFlag", "f1")
                addProperty("vodRemarks", "第03集")
                addProperty("createTime", 500L)
                addProperty("position", 700L)
                addProperty("duration", 1000L)
            }
        )
        relayState.applyRemoteWinning(listOf(mobileSeek), "phone-node", 500L)

        // Round 2: TV pulls mobile seek -> position updates to 700, TV library coords preserved!
        val r2 = LanSyncCoordinator.syncTarget(tvStore, tvJournal, relayClient, target, "tv-node", token, 600L)
        assertEquals(1, r2.updated)
        assertEquals(0, r2.pushed)
        val afterSeek = tvBackend.histories["s@@@1@@@1"]!!
        assertEquals(700L, afterSeek.position)
        assertEquals("tmdb:tv:12345", afterSeek.mediaRef)
        assertEquals(1, afterSeek.mediaSeason)
        assertEquals(3, afterSeek.mediaEpisode)

        // Round 3: No-op round performs zero pull/push and zero local churn (no echo loop!)
        relayClient.resetCounters()
        val r3 = LanSyncCoordinator.syncTarget(tvStore, tvJournal, relayClient, target, "tv-node", token, 700L)
        assertEquals(0, r3.updated + r3.deleted + r3.pushed)
        assertEquals(0, relayClient.pullCalls)
        assertEquals(0, relayClient.pushCalls)

        // Mobile advances episode to 第05集 without mediaSeason/mediaEpisode
        val mobileAdvance = LanHistoryEntry(
            scopeA, "s@@@1", 900L, "phone-node", false,
            JsonObject().apply {
                addProperty("vodName", "测试剧")
                addProperty("vodFlag", "f1")
                addProperty("vodRemarks", "第05集")
                addProperty("createTime", 900L)
                addProperty("position", 50L)
                addProperty("duration", 1000L)
            }
        )
        relayState.applyRemoteWinning(listOf(mobileAdvance), "phone-node", 900L)

        // Round 4: TV pulls episode advance -> keeps portable mediaRef, clears stale season/episode!
        val r4 = LanSyncCoordinator.syncTarget(tvStore, tvJournal, relayClient, target, "tv-node", token, 1000L)
        assertEquals(1, r4.updated)
        assertEquals(0, r4.pushed)
        val afterAdvance = tvBackend.histories["s@@@1@@@1"]!!
        assertEquals("第05集", afterAdvance.vodRemarks)
        assertEquals(50L, afterAdvance.position)
        assertEquals("tmdb:tv:12345", afterAdvance.mediaRef)
        assertNull(afterAdvance.mediaSeason)
        assertNull(afterAdvance.mediaEpisode)
    }

    @Test
    fun tvLibraryToMobileEpisodeAdvanceClearsStaleCoordinatesOnRoundTrip() {
        // 1. TV Library watches S1E3 ("第03集") and syncs to Mobile.
        val tvHistory = History().apply {
            key = "site@@@show1@@@1"
            cid = 1
            vodName = "测试剧集"
            vodFlag = "线路1"
            vodRemarks = "第03集"
            episodeUrl = "ep3-tv-url"
            createTime = 1000L
            position = 600_000L
            duration = 2_400_000L
            mediaRef = "tmdb:tv:12345"
            mediaSeason = 1
            mediaEpisode = 3
        }
        val tvEntry = LanHistoryMapper.toEntry(tvHistory, scopeA)
        val mobileHistory = LanHistoryMapper.mergeIntoLocal(tvEntry, local = null, cid = 2)
        assertEquals("tmdb:tv:12345", mobileHistory.mediaRef)
        assertEquals(1, mobileHistory.mediaSeason)
        assertEquals(3, mobileHistory.mediaEpisode)
        assertEquals("第03集", mobileHistory.vodRemarks)

        // Wire a Mobile VodPlaybackController over mobileHistory.
        val ep3 = Episode.create("第03集", "ep3-mobile-url")
        val ep5 = Episode.create("第05集", "ep5-mobile-url")
        val flag = Flag.create("线路1").apply {
            episodes.add(ep3)
            episodes.add(ep5)
            toggle(true, ep3)
        }
        val mobileState = VodPlaybackState().apply {
            history = mobileHistory
            flags = Collections.singletonList(flag)
        }
        val mobileHost = Proxy.newProxyInstance(
            VodPlaybackHost::class.java.classLoader,
            arrayOf(VodPlaybackHost::class.java)
        ) { _, method, _ ->
            when (method.returnType) {
                String::class.java -> ""
                Boolean::class.javaPrimitiveType -> false
                Long::class.javaPrimitiveType -> 0L
                Int::class.javaPrimitiveType -> 0
                else -> null
            }
        } as VodPlaybackHost
        val mobileController = VodPlaybackController(mobileHost, mobileState)

        // 2. Same-episode open + seek on Mobile preserves mediaSeason=1 and mediaEpisode=3.
        mobileController.selectEpisode(ep3)
        mobileHistory.position = 900_000L
        mobileHistory.createTime = 2000L
        val sameEpisodeRoundTrip = LanHistoryMapper.mergeIntoLocal(
            LanHistoryMapper.toEntry(mobileHistory, scopeA),
            local = tvHistory,
            cid = 1
        )
        assertEquals("tmdb:tv:12345", sameEpisodeRoundTrip.mediaRef)
        assertEquals(1, sameEpisodeRoundTrip.mediaSeason)
        assertEquals(3, sameEpisodeRoundTrip.mediaEpisode)
        assertEquals("第03集", sameEpisodeRoundTrip.vodRemarks)
        assertEquals(900_000L, sameEpisodeRoundTrip.position)

        // 3. Episode advance to Episode 5 within Season 1 on Mobile clears stale mediaEpisode while preserving mediaSeason and mediaRef.
        mobileController.selectEpisode(ep5)
        assertEquals("tmdb:tv:12345", mobileHistory.mediaRef)
        assertEquals(1, mobileHistory.mediaSeason)
        assertNull(mobileHistory.mediaEpisode)
        assertEquals("第05集", mobileHistory.vodRemarks)
        mobileHistory.position = 120_000L
        mobileHistory.duration = 2_400_000L
        mobileHistory.createTime = 3000L

        // 4. Mobile syncs back to TV -> TV preserves mediaRef and mediaSeason, clears stale mediaEpisode, and shows 第05集.
        val mobileAdvanceEntry = LanHistoryMapper.toEntry(mobileHistory, scopeA)
        assertEquals(1, mobileAdvanceEntry.value.get("mediaSeason").asInt)
        assertFalse(mobileAdvanceEntry.value.has("mediaEpisode"))
        assertEquals("tmdb:tv:12345", mobileAdvanceEntry.value.get("mediaRef").asString)

        val tvAfterRoundTrip = LanHistoryMapper.mergeIntoLocal(
            mobileAdvanceEntry,
            local = sameEpisodeRoundTrip,
            cid = 1
        )
        assertEquals("第05集", tvAfterRoundTrip.vodRemarks)
        assertEquals(120_000L, tvAfterRoundTrip.position)
        assertEquals("tmdb:tv:12345", tvAfterRoundTrip.mediaRef)
        assertEquals(1, tvAfterRoundTrip.mediaSeason)
        assertNull(tvAfterRoundTrip.mediaEpisode)

        // 5. Advancing to a Special episode clears mediaSeason as well so round-trip does not pin Season 1.
        val special = Episode.create("特别篇1", "sp1-mobile-url")
        flag.episodes.add(special)
        mobileController.selectEpisode(special)
        assertNull(mobileHistory.mediaSeason)
        assertNull(mobileHistory.mediaEpisode)
        mobileHistory.createTime = 4000L
        val tvAfterSpecial = LanHistoryMapper.mergeIntoLocal(
            LanHistoryMapper.toEntry(mobileHistory, scopeA),
            local = tvAfterRoundTrip,
            cid = 1
        )
        assertNull(tvAfterSpecial.mediaSeason)
        assertNull(tvAfterSpecial.mediaEpisode)
    }

    @Test
    fun settingsClearCachedRelayOnRelayUrlChangeEnforceAsciiTokensMaskToStringAndCommitAdoptedNodeId() {
        val lanPrefs = FakeSharedPreferences()
        val webdavPrefs = FakeSharedPreferences()

        // Finding 11: Options.toString() masks plaintext token.
        val withSecret = LanSyncSettings.Options(true, "http://192.168.1.10:9979", "topSecretToken99", true)
        assertFalse(withSecret.toString().contains("topSecretToken99"))
        assertTrue(withSecret.toString().contains("token=***"))
        val emptyToken = LanSyncSettings.Options(false, "", "   ", true)
        assertTrue(emptyToken.toString().contains("token=<empty>"))

        // Finding 8: Non-printable-ASCII tokens are rejected by isValidToken, isValid, and saveOptions.
        for (badToken in listOf("密码123", "abc\ndef", "abc\tdef", "abc\u007fdef", "emoji😀")) {
            assertFalse(badToken, LanSyncSettings.isValidToken(badToken))
            assertFalse(badToken, LanSyncSettings.Options(true, "", badToken, true).isValid())
            val enabledErr = assertThrows(badToken, IllegalArgumentException::class.java) {
                LanSyncSettings.saveOptions(lanPrefs, LanSyncSettings.Options(true, "", badToken, true))
            }
            assertEquals(LanSyncSettings.CODE_INVALID_TOKEN, enabledErr.message)
            val disabledErr = assertThrows(badToken, IllegalArgumentException::class.java) {
                LanSyncSettings.saveOptions(lanPrefs, LanSyncSettings.Options(false, "", badToken, true))
            }
            assertEquals(LanSyncSettings.CODE_INVALID_TOKEN, disabledErr.message)
        }
        assertTrue(LanSyncSettings.isValidToken("ab3k9xqp4mtz"))
        assertTrue(LanSyncSettings.isValidToken(" Pass!@#123 "))

        // Finding 2: Editing relayUrl clears KEY_CACHED_RELAY_URL even when token/groupHash is unchanged.
        LanSyncSettings.saveOptions(lanPrefs, LanSyncSettings.Options(true, "192.168.1.10", "secret123456", true))
        LanSyncSettings.writeCachedRelayUrl(lanPrefs, "http://192.168.1.25:9979")
        assertEquals("http://192.168.1.25:9979", LanSyncSettings.readCachedRelayUrl(lanPrefs))
        LanSyncSettings.saveOptions(lanPrefs, LanSyncSettings.Options(true, "192.168.1.30", "secret123456", true))
        assertEquals("", LanSyncSettings.readCachedRelayUrl(lanPrefs))

        // Clearing relayUrl back to auto-discover also clears cachedRelayUrl.
        LanSyncSettings.writeCachedRelayUrl(lanPrefs, "http://192.168.1.25:9979")
        LanSyncSettings.saveOptions(lanPrefs, LanSyncSettings.Options(true, "", "secret123456", true))
        assertEquals("", LanSyncSettings.readCachedRelayUrl(lanPrefs))

        // Finding 15b: Adopting webdav-sync UUID commits synchronously and throws DEVICE_ID_SAVE_FAILED on failure.
        webdavPrefs.edit().putString("device", "webdav-adopted-uuid").commit()
        val brokenLan = FakeSharedPreferences().apply { failCommits = true }
        val adoptErr = assertThrows(IllegalStateException::class.java) {
            LanSyncSettings.resolveNodeId(brokenLan, webdavPrefs)
        }
        assertEquals("DEVICE_ID_SAVE_FAILED", adoptErr.message)
    }

    @Test
    fun dialogStatusSummaryChecksDisabledBeforeRunningAndMapsInvalidToken() {
        val getStr: (Int, Array<out Any>) -> String = { resId, args ->
            if (args.isEmpty()) "res:$resId" else "res:$resId:${args.joinToString(",")}"
        }
        val fmtTime: (Long) -> CharSequence = { "12-24 10:00" }

        // Finding 5: Disabled options must show Off even while a canceled sync run is still unwinding.
        assertEquals(
            "res:${R.string.lan_sync_status_off}",
            LanSyncDialog.formatStatusSummary(
                running = true,
                options = LanSyncSettings.Options(enabled = false, token = "secret123456"),
                last = LanSyncSettings.LastStatus.EMPTY,
                getString = getStr,
                formatTime = fmtTime
            )
        )
        assertEquals(
            "res:${R.string.lan_sync_running}",
            LanSyncDialog.formatStatusSummary(
                running = true,
                options = LanSyncSettings.Options(enabled = true, token = "secret123456"),
                last = LanSyncSettings.LastStatus.EMPTY,
                getString = getStr,
                formatTime = fmtTime
            )
        )
        assertEquals(R.string.lan_sync_invalid_token, LanSyncDialog.errorTextRes(LanSyncSettings.CODE_INVALID_TOKEN))
    }

    @Test
    fun canonicalKeyAndLocalKeyNormalizeCrossDeviceCidSuffixes() {
        assertEquals("site@@@vod", LanHistoryMapper.canonicalKey("site@@@vod@@@1"))
        assertEquals("site@@@vod", LanHistoryMapper.canonicalKey("site@@@vod@@@0"))
        assertEquals("site@@@a@@@b", LanHistoryMapper.canonicalKey("site@@@a@@@b@@@12"))
        assertEquals("site@@@vod", LanHistoryMapper.canonicalKey("site@@@vod"))
        assertEquals("site@@@vod@@@-1", LanHistoryMapper.canonicalKey("site@@@vod@@@-1"))
        assertEquals("site@@@vod@@@abc", LanHistoryMapper.canonicalKey("site@@@vod@@@abc"))
        assertEquals("onlyone", LanHistoryMapper.canonicalKey("onlyone"))

        assertEquals("site@@@vod@@@2", LanHistoryMapper.localKey("site@@@vod", 2))
        assertEquals("site@@@vod@@@2", LanHistoryMapper.localKey("site@@@vod@@@1", 2))
    }

    @Test
    fun crossDeviceCidRoundTripSyncsHistoryBetweenDifferentConfigIds() {
        val token = "ab3k9xqp4mtz"
        val relayState = LanSyncJournal.State.empty()
        val relayClient = InMemoryRelayClient("relay-1", token, relayState)
        val target = LanSyncCoordinator.Target("http://192.168.1.10:9979", LanSyncCoordinator.ROLE_RELAY)

        // Device A has scopeA under cid=1 with Room key "site@@@vod@@@1".
        val backendA = FakeHistoryBackend().apply {
            configs.add(config(id = 1, type = 0, url = "https://example.com/sub.json", time = 100L))
            insertOrUpdateHistory(History().apply {
                key = "site@@@vod@@@1"; cid = 1; vodName = "跨设备剧"; vodFlag = "线路1"; vodRemarks = "第01集"
                createTime = 1000L; position = 120_000L; duration = 2_400_000L
            })
        }
        val storeA = LanHistoryStore(backendA) { true }
        val journalA = InMemoryJournalStore()

        // Device B has the exact same VOD URL under cid=5.
        val backendB = FakeHistoryBackend().apply {
            configs.add(config(id = 5, type = 0, url = "https://example.com/sub.json", time = 100L))
        }
        val storeB = LanHistoryStore(backendB) { true }
        val journalB = InMemoryJournalStore()

        // A pushes canonical key "site@@@vod" -> B pulls and writes local key "site@@@vod@@@5" with cid=5.
        val pushA = LanSyncCoordinator.syncTarget(storeA, journalA, relayClient, target, "node-a", token, 1100L)
        assertEquals(1, pushA.pushed)
        assertEquals("site@@@vod", relayState.changes.values.single().entry.key)

        val pullB = LanSyncCoordinator.syncTarget(storeB, journalB, relayClient, target, "node-b", token, 1200L)
        assertEquals(1, pullB.updated)
        assertEquals(0, pullB.pushed)
        assertNull(backendB.histories["site@@@vod@@@1"])
        val rowB = backendB.histories["site@@@vod@@@5"]!!
        assertEquals(5, rowB.cid)
        assertEquals(120_000L, rowB.position)

        // B advances progress locally on "site@@@vod@@@5" -> pushes -> A updates "site@@@vod@@@1" with no duplicate rows!
        backendB.insertOrUpdateHistory(rowB.copy().apply { position = 900_000L; createTime = 2000L })
        val pushB = LanSyncCoordinator.syncTarget(storeB, journalB, relayClient, target, "node-b", token, 2100L)
        assertEquals(1, pushB.pushed)

        val pullA = LanSyncCoordinator.syncTarget(storeA, journalA, relayClient, target, "node-a", token, 2200L)
        assertEquals(1, pullA.updated)
        assertEquals(1, backendA.histories.size)
        val rowA = backendA.histories["site@@@vod@@@1"]!!
        assertEquals(1, rowA.cid)
        assertEquals(900_000L, rowA.position)
    }

    @Test
    fun mergePreservesEpisodeUrlOnSameEpisodeAndDefaultsStringsOnNewRow() {
        val local = History().apply {
            key = "s@@@1@@@2"; cid = 2; vodName = "剧"; vodFlag = "f1"; vodRemarks = "第03集"
            episodeUrl = "https://stream.example/ep3.m3u8"
            position = 300L; duration = 1000L
        }
        val sameEpisodeSeek = LanHistoryEntry(
            scopeA, "s@@@1", 500L, "phone", false,
            JsonObject().apply {
                addProperty("vodName", "剧")
                addProperty("vodFlag", "f1")
                addProperty("vodRemarks", "第03集")
                addProperty("createTime", 500L)
                addProperty("position", 750L)
                addProperty("duration", 1000L)
            }
        )
        val mergedSame = LanHistoryMapper.mergeIntoLocal(sameEpisodeSeek, local, 2)
        assertEquals("https://stream.example/ep3.m3u8", mergedSame.episodeUrl)
        assertEquals(750L, mergedSame.position)

        // Changing vodRemarks or vodFlag clears episodeUrl.
        val remarksChanged = LanHistoryEntry(
            scopeA, "s@@@1", 600L, "phone", false,
            JsonObject().apply {
                addProperty("vodName", "剧")
                addProperty("vodFlag", "f1")
                addProperty("vodRemarks", "第04集")
                addProperty("createTime", 600L)
                addProperty("position", 50L)
                addProperty("duration", 1000L)
            }
        )
        assertEquals("", LanHistoryMapper.mergeIntoLocal(remarksChanged, local, 2).episodeUrl)

        val flagChanged = LanHistoryEntry(
            scopeA, "s@@@1", 650L, "phone", false,
            JsonObject().apply {
                addProperty("vodName", "剧")
                addProperty("vodFlag", "f2")
                addProperty("vodRemarks", "第03集")
                addProperty("createTime", 650L)
                addProperty("position", 50L)
                addProperty("duration", 1000L)
            }
        )
        assertEquals("", LanHistoryMapper.mergeIntoLocal(flagChanged, local, 2).episodeUrl)

        // Minimal incoming entry on local == null guarantees non-null vodName/vodPic/vodFlag/vodRemarks/episodeUrl.
        val minimal = LanHistoryEntry(
            scopeA, "s@@@minimal", 700L, "phone", false,
            JsonObject().apply {
                addProperty("createTime", 700L)
                addProperty("position", 10L)
                addProperty("duration", 100L)
            }
        )
        val created = LanHistoryMapper.mergeIntoLocal(minimal, null, 3)
        assertEquals("s@@@minimal@@@3", created.key)
        assertEquals("", created.vodName)
        assertEquals("", created.vodPic)
        assertEquals("", created.vodFlag)
        assertEquals("", created.vodRemarks)
        assertEquals("", created.episodeUrl)
    }

    @Test
    fun loadStateSkipsOversizedRowAndDeduplicatesLegacyDuplicateRows() {
        val backend = FakeHistoryBackend()
        backend.configs.add(config(id = 2, type = 0, url = "https://example.com/sub.json", time = 100L))

        // 1) Oversized >64 KiB row must be skipped without aborting snapshot of valid rows.
        val oversized = History().apply {
            key = "s@@@huge@@@2"; cid = 2; vodName = "剧".repeat(25_000)
            createTime = 100L; position = 10L; duration = 100L
        }
        val valid = History().apply {
            key = "s@@@good@@@2"; cid = 2; vodName = "正常剧"
            createTime = 200L; position = 50L; duration = 1000L
        }
        // 2) Duplicate legacy rows mapping to canonical "s@@@dup" under cid=2: polluted "s@@@dup@@@1" vs canonical "s@@@dup@@@2".
        val legacyPolluted = History().apply {
            key = "s@@@dup@@@1"; cid = 2; vodName = "旧污染行"
            createTime = 300L; position = 100L; duration = 1000L
        }
        val canonicalRow = History().apply {
            key = "s@@@dup@@@2"; cid = 2; vodName = "规范行"
            createTime = 300L; position = 100L; duration = 1000L
        }
        backend.insertOrUpdateHistory(oversized)
        backend.insertOrUpdateHistory(valid)
        backend.insertOrUpdateHistory(legacyPolluted)
        backend.insertOrUpdateHistory(canonicalRow)

        val store = LanHistoryStore(backend) { true }
        val snap = store.snapshot()
        assertEquals(2, snap.entries.size)
        val goodId = LanHistoryMapper.toEntry(valid, scopeA).id()
        val dupId = LanHistoryMapper.toEntry(canonicalRow, scopeA).id()
        assertTrue(snap.entries.containsKey(goodId))
        assertTrue(snap.entries.containsKey(dupId))
        // Tie-breaker prefers canonical localKey when LWW comparison ties or canonical is newer.
        assertEquals("规范行", snap.entries[dupId]!!.value.get("vodName").asString)

        // Live write cleans up stale duplicate row "s@@@dup@@@1" while updating "s@@@dup@@@2".
        val incomingUpdate = LanHistoryEntry(
            scopeA, "s@@@dup", 500L, "phone", false,
            JsonObject().apply {
                addProperty("vodName", "更新后")
                addProperty("createTime", 500L)
                addProperty("position", 400L)
                addProperty("duration", 1000L)
            }
        )
        val updated = store.apply(listOf(incomingUpdate), snap)
        assertEquals(1, updated.updated)
        assertNull(backend.histories["s@@@dup@@@1"])
        assertEquals(400L, backend.histories["s@@@dup@@@2"]!!.position)

        // Tombstone deletes ALL duplicate rows under that canonical key.
        backend.insertOrUpdateHistory(legacyPolluted)
        val snapBeforeDelete = store.snapshot()
        val tomb = incomingUpdate.tombstone(600L, "phone")
        val deleted = store.apply(listOf(tomb), snapBeforeDelete)
        assertEquals(1, deleted.deleted)
        assertNull(backend.histories["s@@@dup@@@1"])
        assertNull(backend.histories["s@@@dup@@@2"])
    }

    @Test
    fun unmappedScopeReconcilesWhenVodConfigAddedAndMultiSubscriptionAdvancesSeq() {
        val token = "ab3k9xqp4mtz"
        val relayState = LanSyncJournal.State.empty()
        val relayClient = InMemoryRelayClient("relay-1", token, relayState)
        val target = LanSyncCoordinator.Target("http://192.168.1.10:9979", LanSyncCoordinator.ROLE_RELAY)

        // Relay holds history for BOTH scopeA and scopeB.
        val entryA = LanHistoryEntry(
            scopeA, "siteA@@@1", 1000L, "node-a", false,
            JsonObject().apply {
                addProperty("vodName", "源A剧")
                addProperty("createTime", 1000L)
                addProperty("position", 300L)
                addProperty("duration", 1000L)
            }
        )
        val entryB = LanHistoryEntry(
            scopeB, "siteB@@@2", 1100L, "node-a", false,
            JsonObject().apply {
                addProperty("vodName", "源B剧")
                addProperty("createTime", 1100L)
                addProperty("position", 600L)
                addProperty("duration", 1200L)
            }
        )
        relayState.applyRemoteWinning(listOf(entryA, entryB), "node-a", 1100L)

        // Device B initially has ONLY scopeA (not scopeB yet).
        val backendB = FakeHistoryBackend().apply {
            configs.add(config(id = 1, type = 0, url = "https://example.com/sub.json", time = 100L))
        }
        val storeB = LanHistoryStore(backendB) { true }
        val journalB = InMemoryJournalStore()

        val r1 = LanSyncCoordinator.syncTarget(storeB, journalB, relayClient, target, "node-b", token, 1200L)
        assertEquals(1, r1.updated)
        assertEquals(1, r1.skipped)
        assertEquals(0, r1.conflictSkipped)
        assertNotNull(backendB.histories["siteA@@@1@@@1"])
        assertNull(backendB.histories["siteB@@@2@@@2"])

        // Multi-subscription relay: lastPulledSeq STILL advances to 2 so next sync does 0 pulls (no infinite re-pull loop)!
        assertEquals(2L, journalB.read().peers["relay-1"]!!.lastPulledSeq)
        assertTrue(journalB.read().changes.containsKey(entryB.id()))
        relayClient.resetCounters()
        val r2 = LanSyncCoordinator.syncTarget(storeB, journalB, relayClient, target, "node-b", token, 1300L)
        assertEquals(0, relayClient.pullCalls)
        assertEquals(0, r2.updated)

        // Later, user adds scopeB VOD subscription -> reconcilePendingEntries imports prior synced entryB into Room offline!
        backendB.configs.add(config(id = 2, type = 0, url = "https://example.com/other.json", time = 200L))
        val reconciled = LanSyncCoordinator.reconcilePendingEntries(storeB, journalB, "node-b", 1400L)
        assertEquals(1, reconciled.updated)
        assertEquals(0, reconciled.skipped)
        val importedB = backendB.histories["siteB@@@2@@@2"]!!
        assertEquals(2, importedB.cid)
        assertEquals(600L, importedB.position)
        assertEquals("源B剧", importedB.vodName)
    }

    @Test
    fun concurrentLocalSpeedUpdateIsNotLostAndReconcilesPreservingSpeed() {
        val token = "ab3k9xqp4mtz"
        val relayState = LanSyncJournal.State.empty()
        val target = LanSyncCoordinator.Target("http://192.168.1.10:9979", LanSyncCoordinator.ROLE_RELAY)

        val backend = FakeHistoryBackend().apply {
            configs.add(config(id = 1, type = 0, url = "https://example.com/sub.json", time = 100L))
            insertOrUpdateHistory(History().apply {
                key = "s@@@1@@@1"; cid = 1; vodName = "并发剧"; vodFlag = "f1"; vodRemarks = "第01集"
                createTime = 100L; position = 100L; duration = 1000L; speed = 1.0f; scale = 0
            })
        }
        val store = LanHistoryStore(backend) { true }
        val journal = InMemoryJournalStore()
        val relayClient = InMemoryRelayClient("relay-1", token, relayState)

        // Initial baseline sync.
        LanSyncCoordinator.syncTarget(store, journal, relayClient, target, "tv-node", token, 200L)

        // Remote advances position to 500.
        val remoteAdvance = LanHistoryEntry(
            scopeA, "s@@@1", 500L, "phone-node", false,
            JsonObject().apply {
                addProperty("vodName", "并发剧")
                addProperty("vodFlag", "f1")
                addProperty("vodRemarks", "第01集")
                addProperty("createTime", 500L)
                addProperty("position", 500L)
                addProperty("duration", 1000L)
            }
        )
        relayState.applyRemoteWinning(listOf(remoteAdvance), "phone-node", 500L)

        // Simulate user changing ONLY local-only speed/scale mid-pull.
        var mutatedMidPull = false
        val racingClient = object : LanSyncCoordinator.RemoteClient {
            override fun info(baseUrl: String) = relayClient.info(baseUrl)
            override fun pull(baseUrl: String, since: Long, limit: Int, token: String): LanSyncProtocol.ChangesPage {
                if (!mutatedMidPull) {
                    mutatedMidPull = true
                    backend.histories["s@@@1@@@1"] = backend.histories["s@@@1@@@1"]!!.copy().apply {
                        speed = 2.0f
                        scale = 3
                    }
                }
                return relayClient.pull(baseUrl, since, limit, token)
            }
            override fun push(baseUrl: String, request: LanSyncProtocol.PushRequest, token: String) =
                relayClient.push(baseUrl, request, token)
        }

        // First sync skips due to concurrent local-only mutation, preserving speed=2.0f and reporting conflictSkipped=1.
        val r1 = LanSyncCoordinator.syncTarget(store, journal, racingClient, target, "tv-node", token, 600L)
        assertEquals(0, r1.updated)
        assertEquals(1, r1.skipped)
        assertEquals(1, r1.conflictSkipped)
        assertEquals(100L, backend.histories["s@@@1@@@1"]!!.position)
        assertEquals(2.0f, backend.histories["s@@@1@@@1"]!!.speed, 0.001f)
        assertEquals(3, backend.histories["s@@@1@@@1"]!!.scale)

        // Immediate local reconciliation merges remote progress (500) while preserving local speed=2.0f and scale=3!
        val reconciled = LanSyncCoordinator.reconcilePendingEntries(store, journal, "tv-node", 700L)
        assertEquals(1, reconciled.updated)
        assertEquals(0, reconciled.skipped)
        val merged = backend.histories["s@@@1@@@1"]!!
        assertEquals(500L, merged.position)
        assertEquals(2.0f, merged.speed, 0.001f)
        assertEquals(3, merged.scale)
    }

    @Test
    fun deletingVodConfigDoesNotEmitTombstonesWhileSingleHistoryDeleteDoes() {
        val token = "ab3k9xqp4mtz"
        val relayState = LanSyncJournal.State.empty()
        val relayClient = InMemoryRelayClient("relay-1", token, relayState)
        val target = LanSyncCoordinator.Target("http://192.168.1.10:9979", LanSyncCoordinator.ROLE_RELAY)

        val backend = FakeHistoryBackend().apply {
            configs.add(config(id = 1, type = 0, url = "https://example.com/sub.json", time = 100L))
            configs.add(config(id = 2, type = 0, url = "https://example.com/other.json", time = 200L))
            insertOrUpdateHistory(History().apply {
                key = "sA@@@1@@@1"; cid = 1; vodName = "源A剧1"
                createTime = 100L; position = 100L; duration = 1000L
            })
            insertOrUpdateHistory(History().apply {
                key = "sA@@@2@@@1"; cid = 1; vodName = "源A剧2"
                createTime = 110L; position = 200L; duration = 1000L
            })
            insertOrUpdateHistory(History().apply {
                key = "sB@@@1@@@2"; cid = 2; vodName = "源B剧1"
                createTime = 120L; position = 300L; duration = 1000L
            })
        }
        val store = LanHistoryStore(backend) { true }
        val journal = InMemoryJournalStore()

        val idA1 = LanHistoryMapper.toEntry(backend.histories["sA@@@1@@@1"]!!, scopeA).id()
        val idA2 = LanHistoryMapper.toEntry(backend.histories["sA@@@2@@@1"]!!, scopeA).id()
        val idB1 = LanHistoryMapper.toEntry(backend.histories["sB@@@1@@@2"]!!, scopeB).id()

        // Baseline sync uploads all 3 records to relay.
        assertEquals(3, LanSyncCoordinator.syncTarget(store, journal, relayClient, target, "node-a", token, 200L).pushed)

        // 1) Deleting a single history row while its VOD config (scopeA) is still active MUST emit a tombstone.
        backend.deleteHistory(1, "sA@@@1@@@1")
        val afterSingleDelete = LanSyncCoordinator.syncTarget(store, journal, relayClient, target, "node-a", token, 300L)
        assertEquals(1, afterSingleDelete.pushed)
        assertTrue(relayState.changes[idA1]!!.entry.deleted)
        assertFalse(relayState.changes[idA2]!!.entry.deleted)

        // 2) Deleting the entire VOD Config for scopeB (config + histories removed together) must NOT emit tombstones!
        backend.configs.removeIf { it.id == 2 }
        backend.histories.remove("sB@@@1@@@2")
        val afterConfigDelete = LanSyncCoordinator.syncTarget(store, journal, relayClient, target, "node-a", token, 400L)
        assertEquals(0, afterConfigDelete.pushed)
        assertFalse("Deleting VOD config must not tombstone other devices", relayState.changes[idB1]!!.entry.deleted)
        assertFalse("Local journal must not tombstone removed VOD config", journal.read().changes[idB1]!!.entry.deleted)
        assertFalse("Removed scope entry is dropped from observed", journal.read().observed.containsKey(idB1))

        // 3) Re-adding the VOD Config for scopeB restores the history immediately from journal!
        backend.configs.add(config(id = 7, type = 0, url = "https://example.com/other.json", time = 500L))
        val restored = LanSyncCoordinator.reconcilePendingEntries(store, journal, "node-a", 600L)
        assertEquals(1, restored.updated)
        val restoredRow = backend.histories["sB@@@1@@@7"]!!
        assertEquals(7, restoredRow.cid)
        assertEquals(300L, restoredRow.position)
    }

    @Test
    fun dialogBuildOptionsForSaveAllowsDisablingWithInvalidOrBlankDrafts() {
        val prefs = FakeSharedPreferences()
        val previous = LanSyncSettings.Options(
            enabled = true,
            relayUrl = "http://192.168.1.10:9979",
            token = "validSecret123",
            allowP2pFallback = true
        )

        // Turning OFF with invalid URL and invalid non-ASCII token must succeed cleanly (falls back to previous valid values).
        val disabledWithBadDrafts = LanSyncDialog.buildOptionsForSave(
            enabled = false,
            draftRelayUrl = "ftp://invalid url",
            draftToken = "密码中文",
            allowP2pFallback = false,
            previous = previous
        )
        assertFalse(disabledWithBadDrafts.enabled)
        assertEquals("http://192.168.1.10:9979", disabledWithBadDrafts.relayUrl)
        assertEquals("validSecret123", disabledWithBadDrafts.token)
        assertFalse(disabledWithBadDrafts.allowP2pFallback)
        LanSyncSettings.saveOptions(prefs, disabledWithBadDrafts)
        assertFalse(LanSyncSettings.readOptions(prefs).enabled)

        // Turning OFF with blank token and invalid URL when previous was also corrupt falls back safely to empty strings.
        val disabledFallbackEmpty = LanSyncDialog.buildOptionsForSave(
            enabled = false,
            draftRelayUrl = "not://valid",
            draftToken = "",
            allowP2pFallback = true,
            previous = LanSyncSettings.Options(false, "ftp://bad", "bad\ntoken", true)
        )
        assertFalse(disabledFallbackEmpty.enabled)
        assertEquals("", disabledFallbackEmpty.relayUrl)
        assertEquals("", disabledFallbackEmpty.token)
        LanSyncSettings.saveOptions(prefs, disabledFallbackEmpty)
        assertFalse(LanSyncSettings.readOptions(prefs).enabled)

        // Turning ON still passes draft inputs straight through so LanSyncSettings.saveOptions validates strictly.
        val enabledBadDraft = LanSyncDialog.buildOptionsForSave(
            enabled = true,
            draftRelayUrl = "ftp://invalid",
            draftToken = "",
            allowP2pFallback = true,
            previous = previous
        )
        assertThrows(IllegalArgumentException::class.java) {
            LanSyncSettings.saveOptions(prefs, enabledBadDraft)
        }
    }

    @Test
    fun canonicalKeyRejectsNonCanonicalNumericSuffixesAndPreservesVodIdWithDelimiterDigits() {
        // Reject +1, 01, negative, and int overflow in heuristic canonicalKey.
        assertEquals("site@@@vod@@@+1", LanHistoryMapper.canonicalKey("site@@@vod@@@+1"))
        assertEquals("site@@@vod@@@01", LanHistoryMapper.canonicalKey("site@@@vod@@@01"))
        assertEquals("site@@@vod@@@-1", LanHistoryMapper.canonicalKey("site@@@vod@@@-1"))
        assertEquals("site@@@vod@@@99999999999999999999", LanHistoryMapper.canonicalKey("site@@@vod@@@99999999999999999999"))

        // canonicalKeyForRow strips exact row cid suffix once without corrupting vodIds ending in @@@<digits> or 2-part keys.
        assertEquals("siteA@@@show@@@2024", LanHistoryMapper.canonicalKeyForRow("siteA@@@show@@@2024@@@2", 2))
        assertEquals("siteA@@@2", LanHistoryMapper.canonicalKeyForRow("siteA@@@2", 2))
        assertEquals("siteA@@@vod", LanHistoryMapper.canonicalKeyForRow("siteA@@@vod@@@1", 2))

        // Full toEntry -> mergeIntoLocal -> LanHistoryStore round-trip preserves vodId="show@@@2024" across different cids!
        val backendA = FakeHistoryBackend().apply {
            configs.add(config(id = 2, type = 0, url = "https://example.com/sub.json", time = 100L))
            insertOrUpdateHistory(History().apply {
                key = "siteA@@@show@@@2024@@@2"; cid = 2; vodName = "2024剧"; createTime = 1000L; position = 300L; duration = 1000L
            })
        }
        val entry = LanHistoryMapper.toEntry(backendA.histories["siteA@@@show@@@2024@@@2"]!!, scopeA)
        assertEquals("siteA@@@show@@@2024", entry.key)

        val mergedForCid5 = LanHistoryMapper.mergeIntoLocal(entry, null, 5)
        assertEquals("siteA@@@show@@@2024@@@5", mergedForCid5.key)
        assertEquals(5, mergedForCid5.cid)

        val backendB = FakeHistoryBackend().apply {
            configs.add(config(id = 5, type = 0, url = "https://example.com/sub.json", time = 100L))
        }
        val storeB = LanHistoryStore(backendB) { true }
        val applied = storeB.apply(listOf(entry.changed(1000L, "node-a")), storeB.snapshot())
        assertEquals(1, applied.updated)
        assertNotNull(backendB.histories["siteA@@@show@@@2024@@@5"])
        assertNull(backendB.histories["siteA@@@show@@@5"])
    }

    @Test
    fun release6JournalMigrationAppliesWinningTombstoneAndCleansDuplicateLegacyRoomRows() {
        // Case A: Legacy Release 6 journal has older live row (key="site@@@tomb@@@1", in Room + observed)
        // AND newer tombstone (key="site@@@tomb@@@2", not in observed). Migration MUST delete Room row without resurrecting it!
        val liveLegacy = History().apply {
            key = "site@@@tomb@@@1"; cid = 2; vodName = "已删剧"; vodFlag = "f1"; vodRemarks = "第01集"
            createTime = 100L; position = 100L; duration = 1000L
        }
        val liveLegacyEntry = LanHistoryMapper.toEntry(liveLegacy, scopeA).copy(key = "site@@@tomb@@@1")
        val winningTombstone = LanHistoryEntry(scopeA, "site@@@tomb@@@2", 500L, "phone", true, JsonObject())
        // Case C: Historical already-deleted Release 6 tombstone absent from observed & Room must NOT be queued in pendingApply!
        val historicalTombstone = LanHistoryEntry(scopeA, "site@@@hist-tomb@@@1", 400L, "phone", true, JsonObject())

        // Case B: Legacy Release 6 journal has TWO live entries collapsing to canonical "site@@@dup",
        // both present in Room under cid=2 and both in observed (in reverse order to prove order-independence).
        val dupOlderRow = History().apply {
            key = "site@@@dup@@@1"; cid = 2; vodName = "旧副本"; vodFlag = "f1"; vodRemarks = "第01集"
            createTime = 100L; position = 100L; duration = 1000L
        }
        val dupNewerRow = History().apply {
            key = "site@@@dup@@@2"; cid = 2; vodName = "新副本"; vodFlag = "f1"; vodRemarks = "第03集"
            createTime = 300L; position = 600L; duration = 1000L
        }
        val dupOlderEntry = LanHistoryMapper.toEntry(dupOlderRow, scopeA).copy(key = "site@@@dup@@@1")
        val dupNewerEntry = LanHistoryMapper.toEntry(dupNewerRow, scopeA).copy(key = "site@@@dup@@@2")

        // Construct unmigrated Release 6 journal JSON (NO "canonicalKeys" field!).
        val r6Json = JsonObject().apply {
            addProperty("schema", LanSyncJournal.STATE_SCHEMA)
            addProperty("version", LanSyncJournal.STATE_VERSION)
            addProperty("epoch", "ep-r6")
            addProperty("latestSeq", 5L)
            addProperty("clock", 500L)
            add("changes", com.google.gson.JsonArray().apply {
                add(JsonObject().apply { addProperty("seq", 1L); addProperty("originNodeId", "tv"); add("entry", liveLegacyEntry.toJson()) })
                add(JsonObject().apply { addProperty("seq", 2L); addProperty("originNodeId", "phone"); add("entry", winningTombstone.toJson()) })
                add(JsonObject().apply { addProperty("seq", 3L); addProperty("originNodeId", "tv"); add("entry", dupOlderEntry.toJson()) })
                add(JsonObject().apply { addProperty("seq", 4L); addProperty("originNodeId", "phone"); add("entry", dupNewerEntry.toJson()) })
                add(JsonObject().apply { addProperty("seq", 5L); addProperty("originNodeId", "phone"); add("entry", historicalTombstone.toJson()) })
            })
            add("observed", JsonObject().apply {
                addProperty(liveLegacyEntry.id(), liveLegacyEntry.fingerprint())
                // Put dupNewer BEFORE dupOlder to confirm highest-LWW observed selection is order-independent.
                addProperty(dupNewerEntry.id(), dupNewerEntry.fingerprint())
                addProperty(dupOlderEntry.id(), dupOlderEntry.fingerprint())
            })
            add("peers", JsonObject())
        }.toString()

        val backend = FakeHistoryBackend().apply {
            configs.add(config(id = 2, type = 0, url = "https://example.com/sub.json", time = 100L))
            insertOrUpdateHistory(liveLegacy)
            insertOrUpdateHistory(dupOlderRow)
            insertOrUpdateHistory(dupNewerRow)
        }
        val store = LanHistoryStore(backend) { true }
        var rawStateText = r6Json
        val journal = object : LanSyncJournal.Store {
            override fun read(): LanSyncJournal.State = LanSyncJournal.State.decode(rawStateText)
            override fun write(state: LanSyncJournal.State) {
                rawStateText = state.encode()
            }
        }

        val tombCanonicalId = winningTombstone.copy(key = "site@@@tomb").id()
        val histTombCanonicalId = historicalTombstone.copy(key = "site@@@hist-tomb").id()
        val decodedBefore = journal.read()
        assertTrue(
            "Migrated tombstone colliding with live observed row must be queued in pendingApply",
            tombCanonicalId in decodedBefore.pendingApply
        )
        assertFalse(
            "Migrated historical tombstone absent from observed must NOT be queued in pendingApply",
            histTombCanonicalId in decodedBefore.pendingApply
        )

        val applied = LanSyncCoordinator.reconcilePendingEntries(store, journal, "tv", 600L)
        assertEquals(1, applied.deleted)
        assertEquals(1, applied.updated)
        assertNull("Winning tombstone must delete legacy Room row", backend.histories["site@@@tomb@@@1"])
        assertNull("Stale duplicate legacy Room row must be cleaned up", backend.histories["site@@@dup@@@1"])
        assertEquals(600L, backend.histories["site@@@dup@@@2"]!!.position)

        val finalState = journal.read()
        assertTrue("Tombstone must NOT be resurrected by legacy Room row", finalState.changes[tombCanonicalId]!!.entry.deleted)
        assertFalse(finalState.observed.containsKey(tombCanonicalId))
        assertTrue(finalState.pendingApply.isEmpty())
    }

    @Test
    fun cachedRelayUrlSupportsHttpsLocalIpsAndDialogSelectsNormalizedHttps443Relay() {
        val prefs = FakeSharedPreferences()
        LanSyncSettings.writeCachedRelayUrl(prefs, "https://192.168.1.25:9979/")
        assertEquals("https://192.168.1.25:9979", LanSyncSettings.readCachedRelayUrl(prefs))

        LanSyncSettings.writeCachedRelayUrl(prefs, "https://192.168.1.25:443")
        assertEquals("https://192.168.1.25", LanSyncSettings.readCachedRelayUrl(prefs))

        LanSyncSettings.writeCachedRelayUrl(prefs, "https://[FD00::1]:443")
        assertEquals("https://[fd00::1]", LanSyncSettings.readCachedRelayUrl(prefs))

        assertThrows(IllegalArgumentException::class.java) {
            LanSyncSettings.writeCachedRelayUrl(prefs, "https://home.ddns.example:9979")
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanSyncSettings.writeCachedRelayUrl(prefs, "https://8.8.8.8:9979")
        }

        val nodes = listOf(
            LanSyncDiscovery.DiscoveredNode(
                baseUrl = "http://192.168.1.10:9978",
                nodeId = "peer-1",
                role = LanSyncCoordinator.ROLE_PEER,
                name = "TV",
                deviceType = "tv",
                authRequired = true,
                groupHash = "abcd",
                seenAtMs = 1L
            ),
            LanSyncDiscovery.DiscoveredNode(
                baseUrl = "https://192.168.1.25:443",
                nodeId = "relay-1",
                role = LanSyncCoordinator.ROLE_RELAY,
                name = "TLS-Relay",
                deviceType = "relay",
                authRequired = true,
                groupHash = "abcd",
                seenAtMs = 2L
            )
        )
        assertEquals(1, LanSyncDialog.findSelectedRelayIndex(nodes, LanSyncSettings.normalizeRelayUrl("https://192.168.1.25")))
        assertEquals(1, LanSyncDialog.findSelectedRelayIndex(nodes, LanSyncSettings.normalizeRelayUrl("https://192.168.1.25:443")))
    }

    @Test
    fun dialogLifecycleStatusListenerSelfRemovesOnDeadContextAndSafeDismissGuardsDetachedWindow() {
        val manager = LanSyncManager(
            optionsProvider = { LanSyncSettings.Options() },
            nodeIdProvider = { "node-test" },
            cachedRelayProvider = { "" },
            updateCachedRelay = {},
            recordSuccess = { _, _ -> },
            recordError = { _, _ -> },
            localStoreProvider = { LanHistoryStore(FakeHistoryBackend()) { true } },
            journalStoreProvider = { InMemoryJournalStore() },
            clientFactory = { _, _ -> throw AssertionError("unexpected") },
            scanner = { _, _, _ -> emptyList() },
            responderFactory = { _, _ ->
                object : LanSyncManager.ResponderHandle {
                    override fun isRunning() = false
                    override fun start() = false
                    override fun stop() {}
                }
            },
            isLanConnected = { false },
            isServerRunning = { false },
            serverPort = { 0 },
            deviceTypeProvider = { 0 },
            deviceNameProvider = { "Test" },
            onHistoryRefreshed = {},
            clock = { 1000L },
            postMain = { it.run() },
            runResponderTask = { it.run() },
            policy = LanSyncSchedulePolicy()
        )

        var alive = true
        var aliveCallbacks = 0
        val listener = LanSyncDialog.createLifecycleStatusListener(
            manager = manager,
            isAlive = { alive }
        ) {
            aliveCallbacks++
        }
        manager.addStatusListener(listener)
        manager.onSettingsChanged()
        assertEquals(1, aliveCallbacks)

        // Once Activity/context dies, the next status notification self-removes the listener!
        alive = false
        manager.onSettingsChanged()
        assertEquals(1, aliveCallbacks)

        // Even if isAlive were flipped back, listener was already removed from manager so it is never called again.
        alive = true
        manager.onSettingsChanged()
        assertEquals(1, aliveCallbacks)

        // Finishing Activity (isFinishing=true, isDestroyed=false) is not alive for UI updates,
        // yet safe dismiss MUST still execute during teardown to avoid leaking the nested picker dialog.
        assertFalse(LanSyncDialog.isActivityContextAlive(isFinishing = true, isDestroyed = false))
        assertTrue(LanSyncDialog.isActivityContextAlive(isFinishing = false, isDestroyed = false))
        assertFalse(LanSyncDialog.isActivityContextAlive(isFinishing = false, isDestroyed = true))

        var dismissCalls = 0
        // Skips when not showing or when context is already destroyed.
        LanSyncDialog.dismissDialogSafely(isShowing = false, isDestroyed = false) { dismissCalls++ }
        LanSyncDialog.dismissDialogSafely(isShowing = true, isDestroyed = true) { dismissCalls++ }
        assertEquals(0, dismissCalls)

        // Still executes when Activity is finishing (isFinishing=true, isDestroyed=false).
        LanSyncDialog.dismissDialogSafely(isShowing = true, isDestroyed = false) { dismissCalls++ }
        assertEquals(1, dismissCalls)

        // Swallows IllegalArgumentException from detached windows.
        LanSyncDialog.dismissDialogSafely(isShowing = true, isDestroyed = false) {
            dismissCalls++
            throw IllegalArgumentException("View not attached to window manager")
        }
        assertEquals(2, dismissCalls)
    }

    private fun config(id: Int, type: Int, url: String, time: Long): Config = Config().apply {
        setId(id)
        setType(type)
        setUrl(url)
        setTime(time)
    }

    private class FakeHistoryBackend : LanHistoryStore.Backend {
        val configs = ArrayList<Config>()
        val histories = LinkedHashMap<String, History>()
        var writeCount = 0
        var afterTransactionOnce: (() -> Unit)? = null

        override fun runInTransaction(block: () -> Unit) {
            val backup = LinkedHashMap<String, History>(histories.size)
            for ((k, v) in histories) backup[k] = v.copy()
            try {
                block()
            } catch (t: Throwable) {
                histories.clear()
                histories.putAll(backup)
                throw t
            }
            val hook = afterTransactionOnce
            afterTransactionOnce = null
            hook?.invoke()
        }

        override fun findVodConfigs(): List<Config> =
            configs.filter { it.type == 0 }.sortedByDescending { it.time }

        override fun findAllHistories(): List<History> =
            histories.values.map { it.copy() }

        override fun insertOrUpdateHistory(history: History) {
            writeCount++
            histories[history.key] = history.copy()
        }

        override fun deleteHistory(cid: Int, key: String) {
            val existing = histories[key]
            if (existing != null && existing.cid == cid) {
                writeCount++
                histories.remove(key)
            }
        }
    }

    private class InMemoryJournalStore : LanSyncJournal.Store {
        private var state = LanSyncJournal.State.empty()
        override fun read(): LanSyncJournal.State = LanSyncJournal.State.decode(state.encode())
        override fun write(state: LanSyncJournal.State) {
            this.state = LanSyncJournal.State.decode(state.encode())
        }
    }

    private class InMemoryRelayClient(
        private val nodeId: String,
        private val token: String,
        private val state: LanSyncJournal.State
    ) : LanSyncCoordinator.RemoteClient {
        var pullCalls = 0
        var pushCalls = 0

        fun resetCounters() {
            pullCalls = 0
            pushCalls = 0
        }

        override fun info(baseUrl: String): LanSyncProtocol.NodeInfo = LanSyncProtocol.NodeInfo(
            protocol = LanSyncProtocol.PROTOCOL,
            nodeId = nodeId,
            role = LanSyncCoordinator.ROLE_RELAY,
            name = "Relay",
            deviceType = "relay",
            epoch = state.epoch,
            latestSeq = state.latestSeq,
            authRequired = true,
            groupHash = LanSyncProtocol.groupHash(token)
        )

        override fun pull(baseUrl: String, since: Long, limit: Int, token: String): LanSyncProtocol.ChangesPage {
            pullCalls++
            return state.changesSince(since, limit, nodeId)
        }

        override fun push(
            baseUrl: String,
            request: LanSyncProtocol.PushRequest,
            token: String
        ): LanSyncProtocol.PushResponse {
            pushCalls++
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

    private class FakeSharedPreferences : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()
        var failCommits = false

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = FakeEditor()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private inner class FakeEditor : SharedPreferences.Editor {
            private val staged = LinkedHashMap<String, Any?>()
            private val removed = HashSet<String>()
            private var cleared = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                if (key != null) {
                    removed.remove(key)
                    staged[key] = value
                }
                return this
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                if (key != null) {
                    removed.remove(key)
                    staged[key] = values?.toSet()
                }
                return this
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                if (key != null) {
                    removed.remove(key)
                    staged[key] = value
                }
                return this
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                if (key != null) {
                    removed.remove(key)
                    staged[key] = value
                }
                return this
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                if (key != null) {
                    removed.remove(key)
                    staged[key] = value
                }
                return this
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                if (key != null) {
                    removed.remove(key)
                    staged[key] = value
                }
                return this
            }

            override fun remove(key: String?): SharedPreferences.Editor {
                if (key != null) {
                    staged.remove(key)
                    removed.add(key)
                }
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                cleared = true
                staged.clear()
                removed.clear()
                return this
            }

            override fun commit(): Boolean {
                if (failCommits) return false
                flush()
                return true
            }

            override fun apply() {
                flush()
            }

            private fun flush() {
                if (cleared) map.clear()
                for (k in removed) map.remove(k)
                for ((k, v) in staged) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }
    }
}
