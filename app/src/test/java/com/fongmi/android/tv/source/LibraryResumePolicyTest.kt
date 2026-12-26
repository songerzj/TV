package com.fongmi.android.tv.source

import com.fongmi.android.tv.bean.Episode
import com.fongmi.android.tv.bean.Flag
import com.fongmi.android.tv.bean.History
import com.fongmi.android.tv.bean.Site
import com.fongmi.android.tv.bean.Vod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryResumePolicyTest {

    @Test
    fun mobileSyncedSeriesImpliesSeriesAllowsFallbackAndResolvesTarget() {
        val synced = History().apply {
            key = "siteA@@@vod123@@@1"
            vodName = "庆余年"
            vodFlag = "夸克"
            vodRemarks = "第12集"
            episodeUrl = ""
            position = 1_380_000L
            duration = 2_700_000L
        }
        assertTrue(LibraryResumePolicy.hasSavedEpisode(synced))
        assertTrue(LibraryResumePolicy.impliesSeries(synced))
        assertTrue(LibraryResumePolicy.canFallbackAcrossSites(synced))
        assertNull(LibraryResumePolicy.resolveSeason(synced))
        assertEquals(12, LibraryResumePolicy.resolveEpisodeNumber(synced))
        assertTrue(LibraryResumePolicy.matchesCoordinate(synced, 1, 12))
        assertFalse(LibraryResumePolicy.matchesCoordinate(synced, 1, 1))
        assertFalse(LibraryResumePolicy.matchesCoordinate(synced, 2, 12))
    }

    @Test
    fun seasonDerivedFromTitleOrCloudDriveFilenameButNotMovieSequelNumber() {
        val seasonFromTitle = History().apply {
            vodName = "庆余年 第二季"
            vodRemarks = "第5集"
        }
        assertEquals(2, LibraryResumePolicy.resolveSeason(seasonFromTitle))
        assertTrue(LibraryResumePolicy.matchesCoordinate(seasonFromTitle, 2, 5))
        assertFalse(LibraryResumePolicy.matchesCoordinate(seasonFromTitle, 1, 5))

        val seasonFromCloudName = History().apply {
            vodName = "庆余年"
            vodRemarks = "[1.4GB]05.4k.mp4【S02/4k】"
        }
        assertTrue(LibraryResumePolicy.impliesSeries(seasonFromCloudName))
        assertEquals(2, LibraryResumePolicy.resolveSeason(seasonFromCloudName))
        assertEquals(5, LibraryResumePolicy.resolveEpisodeNumber(seasonFromCloudName))

        val movieSequel = History().apply {
            vodName = "流浪地球2"
            vodRemarks = "4K蓝光"
        }
        assertFalse(LibraryResumePolicy.impliesSeries(movieSequel))
        assertFalse(LibraryResumePolicy.canFallbackAcrossSites(movieSequel))
        assertNull(LibraryResumePolicy.resolveSeason(movieSequel))
        assertNull(LibraryResumePolicy.resolveEpisodeNumber(movieSequel))
    }

    @Test
    fun selectSavedEpisodeResumesSyncedSeriesEvenWhenUnhydratedMovieFlagWasTrue() {
        val source = vod(
            "siteA", "vod123", "庆余年",
            flag("UC", "第1集" to "uc-1", "第12集" to "uc-12"),
            flag("夸克", "第1集" to "q-1", "第12集" to "q-12", "第13集" to "q-13")
        )
        val synced = History().apply {
            key = "siteA@@@vod123@@@1"
            vodName = "庆余年"
            vodFlag = "夸克"
            vodRemarks = "第12集"
            episodeUrl = ""
            position = 1_380_000L
            duration = 2_700_000L
        }

        // Case A: non-TMDB resume before hydration when movie=true and target=null
        val beforeHydration = LibraryResumePolicy.selectSavedEpisode(source, synced, true, null, null)
        assertNotNull(beforeHydration)
        assertEquals("夸克", beforeHydration!!.flag().flag)
        assertEquals("q-12", beforeHydration.episode().url)

        // Case B: non-TMDB resume with EpisodeTarget built from history.episode (empty episodeUrl)
        val target = EpisodeTarget.of(synced.episode, null)
        val withTarget = LibraryResumePolicy.selectSavedEpisode(source, synced, false, target, 1)
        assertNotNull(withTarget)
        assertEquals("夸克", withTarget!!.flag().flag)
        assertEquals("q-12", withTarget.episode().url)

        // Case C: user explicitly chose Episode 13 -> must NOT hijack with saved Episode 12
        assertNull(LibraryResumePolicy.selectSavedEpisode(source, synced, false, EpisodeTarget.coordinate(1, 13), 1))
    }

    @Test
    fun selectSavedEpisodeResumesSyncedMultiEditionCloudDriveEpisodeAndMultiCutMovie() {
        val ep5A = "[GroupA] Show.S01E05.1080p.mkv"
        val ep5B = "[GroupB] Show.S01E05.1080p.mkv"
        val seriesSource = vod(
            "siteA", "vod-cloud", "Show",
            flag("UC原画", ep5A to "fresh-a", ep5B to "fresh-b")
        )
        val syncedSeries = History().apply {
            key = "siteA@@@vod-cloud@@@1"
            vodName = "Show"
            vodFlag = "UC原画"
            vodRemarks = ep5A
            episodeUrl = ""
            mediaRef = "tmdb:tv:99"
            mediaSeason = 1
            mediaEpisode = 5
            position = 600_000L
            duration = 2_700_000L
        }
        val picked = LibraryResumePolicy.selectSavedEpisode(
            seriesSource, syncedSeries, false, EpisodeTarget.coordinate(1, 5), 1
        )
        assertNotNull(picked)
        assertEquals("fresh-a", picked!!.episode().url)

        // Synced multi-cut movie resumes exact saved cut instead of failing with null
        val movieSource = vod(
            "siteA", "vod-movie", "Film",
            flag("line", "影院版" to "theatrical", "导演剪辑版" to "director")
        ).apply { typeName = "电影" }
        val syncedMovie = History().apply {
            key = "siteA@@@vod-movie@@@1"
            vodName = "Film"
            vodFlag = "line"
            vodRemarks = "导演剪辑版"
            episodeUrl = ""
            position = 2_400_000L
            duration = 7_200_000L
        }
        val pickedCut = LibraryResumePolicy.selectSavedEpisode(movieSource, syncedMovie, true, null, null)
        assertNotNull(pickedCut)
        assertEquals("director", pickedCut!!.episode().url)

        // Preview-only movie still rejected
        val previewOnly = vod("siteA", "vod-prev", "Film", flag("line", "Trailer" to "prev")).apply { typeName = "电影" }
        val previewHistory = History().apply {
            key = "siteA@@@vod-prev@@@1"
            vodFlag = "line"
            vodRemarks = "Trailer"
            episodeUrl = ""
        }
        assertNull(LibraryResumePolicy.selectSavedEpisode(previewOnly, previewHistory, true, null, null))
    }

    @Test
    fun selectSavedEpisodeHandlesGeneratedLabelOnSavedLineWhenSynced() {
        val ep5 = Episode.create("05", "fresh-5").apply { isGeneratedLabel = true }
        val ep6 = Episode.create("06", "fresh-6").apply { isGeneratedLabel = true }
        val line = Flag("线路1").apply { episodes.addAll(listOf(ep5, ep6)) }
        val source = Vod().apply {
            name = "Show"; id = "gen"; site = Site.get("siteA", "SiteA"); flags = listOf(line)
        }
        val synced = History().apply {
            key = "siteA@@@gen@@@1"
            vodName = "Show"
            vodFlag = "线路1"
            vodRemarks = "05"
            episodeUrl = ""
            isEpisodeLabelGenerated = true
            position = 500_000L
            duration = 2_000_000L
        }
        assertFalse(LibraryResumePolicy.impliesSeries(synced))
        assertFalse(LibraryResumePolicy.canFallbackAcrossSites(synced))

        val target = EpisodeTarget.of(synced.episode, null)
        val fromTarget = LibraryResumePolicy.selectSavedEpisode(source, synced, false, target, null)
        assertNotNull(fromTarget)
        assertEquals("fresh-5", fromTarget!!.episode().url)

        val fromMoviePath = LibraryResumePolicy.selectSavedEpisode(source, synced, true, null, null)
        assertNotNull(fromMoviePath)
        assertEquals("fresh-5", fromMoviePath!!.episode().url)
    }

    @Test
    fun resolveProgressPreservesSyncedMinuteAndBlocksUnrelatedEpisodes() {
        val flag1 = flag("夸克", "第12集" to "fresh-12", "第13集" to "fresh-13")
        val flag2 = flag("UC", "第12集" to "uc-12")
        val sourceA = vod("siteA", "vod123", "庆余年", flag1, flag2)
        val sourceB = vod("siteB", "vod999", "庆余年", flag("线路B", "第12集" to "b-12", "第13集" to "b-13"))

        // 1. Mobile-originated non-TMDB synced history (mediaRef="", mediaSeason=null, mediaEpisode=null, episodeUrl="")
        val mobileSynced = History().apply {
            key = "siteA@@@vod123@@@1"
            vodName = "庆余年"
            vodFlag = "夸克"
            vodRemarks = "第12集"
            episodeUrl = ""
            position = 1_380_000L
            duration = 2_700_000L
        }
        // Automatic resume on same source & saved flag -> keeps 23:00
        assertEquals(
            mobileSynced,
            LibraryResumePolicy.resolveProgress(mobileSynced, sourceA, flag1, flag1.episodes[0], null, null, true, false)
        )
        // Manual click on remembered episode in original/version list -> keeps 23:00
        assertEquals(
            mobileSynced,
            LibraryResumePolicy.resolveProgress(mobileSynced, sourceA, flag1, flag1.episodes[0], null, null, true, true)
        )
        // Manual click on DIFFERENT episode (第13集) -> drops progress (starts at 00:00)
        assertNull(
            LibraryResumePolicy.resolveProgress(mobileSynced, sourceA, flag1, flag1.episodes[1], null, null, true, true)
        )
        // Automatic cross-site fallback to Site B 第12集 -> keeps 23:00
        assertEquals(
            mobileSynced,
            LibraryResumePolicy.resolveProgress(mobileSynced, sourceB, sourceB.flags[0], sourceB.flags[0].episodes[0], null, null, true, false)
        )
        // Cross-site fallback to wrong episode (第13集) -> drops progress
        assertNull(
            LibraryResumePolicy.resolveProgress(mobileSynced, sourceB, sourceB.flags[0], sourceB.flags[0].episodes[1], null, null, true, false)
        )

        // 2. TMDB history whose mediaSeason/mediaEpisode were cleared after Mobile switched to 第12集
        val mobileUpdatedTmdb = mobileSynced.copy().apply { mediaRef = "tmdb:tv:101" }
        assertEquals(
            mobileUpdatedTmdb,
            LibraryResumePolicy.resolveProgress(mobileUpdatedTmdb, sourceA, flag1, flag1.episodes[0], 1, 12, false, false)
        )
        assertNull(
            LibraryResumePolicy.resolveProgress(mobileUpdatedTmdb, sourceA, flag1, flag1.episodes[1], 1, 13, false, false)
        )
        assertNull(
            LibraryResumePolicy.resolveProgress(mobileUpdatedTmdb, sourceA, flag1, flag1.episodes[0], 2, 12, false, false)
        )

        // 3. Multi-cut movie: same cut resumes, other cut resets to 00:00
        val movieFlag = flag("line", "影院版" to "theatrical", "导演剪辑版" to "director")
        val movieSource = vod("siteA", "vod-movie", "Film", movieFlag).apply { typeName = "电影" }
        val movieSynced = History().apply {
            key = "siteA@@@vod-movie@@@1"
            vodName = "Film"
            vodFlag = "line"
            vodRemarks = "导演剪辑版"
            episodeUrl = ""
            position = 2_400_000L
            duration = 7_200_000L
        }
        assertEquals(
            movieSynced,
            LibraryResumePolicy.resolveProgress(movieSynced, movieSource, movieFlag, movieFlag.episodes[1], null, null, false, true)
        )
        assertNull(
            LibraryResumePolicy.resolveProgress(movieSynced, movieSource, movieFlag, movieFlag.episodes[0], null, null, false, true)
        )
    }

    @Test
    fun previousSourceForSeasonPreservesMatchingSeasonAndFiltersOtherSeasons() {
        val prev = vod("siteA", "vod123", "庆余年")
        val other = vod("siteB", "vod999", "庆余年")
        val season2History = History().apply {
            key = "siteA@@@vod123@@@1"
            vodName = "庆余年"
            mediaRef = "tmdb:tv:101"
            mediaSeason = 2
            mediaEpisode = 5
        }
        assertTrue(LibraryResumePolicy.isPreviousSourceForSeason(prev, season2History, 2))
        assertTrue(LibraryResumePolicy.isPreviousSourceForSeason(prev, season2History, null))
        assertFalse(LibraryResumePolicy.isPreviousSourceForSeason(prev, season2History, 1))
        assertFalse(LibraryResumePolicy.isPreviousSourceForSeason(other, season2History, 2))

        val unseasonedHistory = History().apply {
            key = "siteA@@@vod123@@@1"
            vodName = "庆余年"
            vodRemarks = "第5集"
        }
        assertTrue(LibraryResumePolicy.isPreviousSourceForSeason(prev, unseasonedHistory, 1))
        assertTrue(LibraryResumePolicy.isPreviousSourceForSeason(prev, unseasonedHistory, 2))
    }

    @Test
    fun selectSavedEpisodeHandlesRotatedCloudDriveUrlWithGeneratedLabel() {
        val ep5 = Episode.create("05", "https://cloud.example/fresh-sig-5").apply { isGeneratedLabel = true }
        val ep6 = Episode.create("06", "https://cloud.example/fresh-sig-6").apply { isGeneratedLabel = true }
        val line = Flag("夸克").apply { episodes.addAll(listOf(ep5, ep6)) }
        val source = Vod().apply {
            name = "Show"; id = "cloud-gen"; site = Site.get("siteA", "SiteA"); flags = listOf(line)
        }
        val rotated = History().apply {
            key = "siteA@@@cloud-gen@@@1"
            vodName = "Show"
            vodFlag = "夸克"
            vodRemarks = "05"
            episodeUrl = "https://cloud.example/expired-sig-5"
            isEpisodeLabelGenerated = true
            position = 720_000L
            duration = 2_400_000L
        }

        val target = EpisodeTarget.of(rotated.episode, null)
        val matched = LibraryResumePolicy.selectSavedEpisode(source, rotated, false, target, null)
        assertNotNull(matched)
        assertEquals("https://cloud.example/fresh-sig-5", matched!!.episode().url)

        val matchedFromMoviePath = LibraryResumePolicy.selectSavedEpisode(source, rotated, true, null, null)
        assertNotNull(matchedFromMoviePath)
        assertEquals("https://cloud.example/fresh-sig-5", matchedFromMoviePath!!.episode().url)
    }

    @Test
    fun resolveProgressPreservesProgressForUnconfirmedVersionsPanelSelection() {
        val ep5 = Episode.create("05", "https://cloud.example/fresh-5").apply { isGeneratedLabel = true }
        val ep6 = Episode.create("06", "https://cloud.example/fresh-6").apply { isGeneratedLabel = true }
        val line = Flag("夸克").apply { episodes.addAll(listOf(ep5, ep6)) }
        val sourceA = Vod().apply {
            name = "Show"; id = "gen-1"; site = Site.get("siteA", "SiteA"); flags = listOf(line)
        }
        val sourceB = Vod().apply {
            name = "Show"; id = "gen-2"; site = Site.get("siteB", "SiteB")
            flags = listOf(Flag("夸克").apply {
                episodes.add(Episode.create("05", "https://other.example/5").apply { isGeneratedLabel = true })
            })
        }
        val history = History().apply {
            key = "siteA@@@gen-1@@@1"
            vodName = "Show"
            vodFlag = "夸克"
            vodRemarks = "05"
            episodeUrl = "https://cloud.example/expired-5"
            isEpisodeLabelGenerated = true
            mediaRef = "tmdb:tv:501"
            mediaSeason = 1
            mediaEpisode = 5
            position = 900_000L
            duration = 2_700_000L
        }

        // Clicking watched generated episode from Versions panel passes confirmed==false -> playSeason=null, playNumber=null, originalEpisodeSelection=true, manualPlayback=true.
        assertEquals(
            history,
            LibraryResumePolicy.resolveProgress(history, sourceA, line, ep5, null, null, true, true)
        )
        // Clicking a different generated episode on the same line must reset progress.
        assertNull(
            LibraryResumePolicy.resolveProgress(history, sourceA, line, ep6, null, null, true, true)
        )
        // Clicking generated "05" on a different source must NOT reuse progress.
        assertNull(
            LibraryResumePolicy.resolveProgress(history, sourceB, sourceB.flags[0], sourceB.flags[0].episodes[0], null, null, true, true)
        )

        // Variety show episode clicked in Versions panel with confirmed==false also preserves progress.
        val varFlag = flag("线路1", "第12期 会员版" to "v-12", "第13期 会员版" to "v-13")
        val varSource = vod("siteA", "var-1", "综艺节目", varFlag)
        val varHistory = History().apply {
            key = "siteA@@@var-1@@@1"
            vodName = "综艺节目"
            vodFlag = "线路1"
            vodRemarks = "第12期 会员版"
            episodeUrl = ""
            mediaRef = "tmdb:tv:701"
            mediaSeason = 1
            position = 1_100_000L
            duration = 3_600_000L
        }
        assertEquals(
            varHistory,
            LibraryResumePolicy.resolveProgress(varHistory, varSource, varFlag, varFlag.episodes[0], null, null, true, true)
        )
        assertNull(
            LibraryResumePolicy.resolveProgress(varHistory, varSource, varFlag, varFlag.episodes[1], null, null, true, true)
        )
    }

    @Test
    fun findMatchingWorkHistoryFallsBackToCanonicalSourceAndCandidateKeys() {
        val primary = vod("siteA", "vod1", "非TMDB剧")
        val candidate = vod("siteB", "vod2", "非TMDB剧")
        primary.sourceCandidates = listOf(candidate)

        val olderPrimary = History().apply {
            key = "siteA@@@vod1@@@1"
            cid = 1
            vodRemarks = "第03集"
            position = 300_000L
            duration = 2_400_000L
            createTime = 1_000L
        }
        val newerCandidate = History().apply {
            key = "siteB@@@vod2@@@4"
            cid = 1
            vodRemarks = "第08集"
            position = 900_000L
            duration = 2_400_000L
            createTime = 2_500L
        }
        val unrelated = History().apply {
            key = "siteC@@@vod999@@@1"
            cid = 1
            createTime = 9_999L
        }

        val rows = listOf(olderPrimary, newerCandidate, unrelated)
        assertEquals(newerCandidate, LibraryResumePolicy.findMatchingWorkHistory(primary, 1, null, rows))

        val byMedia = History().apply { key = "siteX@@@media@@@1"; createTime = 500L }
        assertEquals(byMedia, LibraryResumePolicy.findMatchingWorkHistory(primary, 1, byMedia, rows))
    }

    @Test
    fun resolveSeasonParsesTrailingDigitsAndRomanNumeralsWithoutFalsePositives() {
        fun seriesHistory(title: String, remarks: String = "第5集", ref: String = "") = History().apply {
            vodName = title
            vodRemarks = remarks
            mediaRef = ref
        }

        assertEquals(2, LibraryResumePolicy.resolveSeason(seriesHistory("庆余年2")))
        assertEquals(2, LibraryResumePolicy.resolveSeason(seriesHistory("庆余年 2")))
        assertEquals(2, LibraryResumePolicy.resolveSeason(seriesHistory("庆余年：2")))
        assertEquals(2, LibraryResumePolicy.resolveSeason(seriesHistory("庆余年 II")))
        assertEquals(2, LibraryResumePolicy.resolveSeason(seriesHistory("慶餘年Ⅱ")))
        assertEquals(3, LibraryResumePolicy.resolveSeason(seriesHistory("Show Season III")))
        assertEquals(5, LibraryResumePolicy.resolveSeason(seriesHistory("Show Season V")))
        assertEquals(10, LibraryResumePolicy.resolveSeason(seriesHistory("Show Season X")))
        assertEquals(4, LibraryResumePolicy.resolveSeason(seriesHistory("Show IV")))
        assertEquals(9, LibraryResumePolicy.resolveSeason(seriesHistory("Show IX")))
        assertEquals(2, LibraryResumePolicy.resolveSeason(seriesHistory("庆余年2", remarks = "", ref = "tmdb:tv:123")))

        // Guard against 4-digit years, English words ending in I/V/X, and movie sequels.
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("三体 2024")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("庆余年2024")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("1999")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Loki")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Matrix")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Apple TV")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("流浪地球2", remarks = "4K蓝光")))

        // Guard against non-season qualifiers, numbered English titles, and single-letter Roman titles.
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("The Glory Part 2")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("黑暗荣耀 Part 2")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Attack on Titan Part II")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Attack on Titan Part Ⅱ")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Show Cour 2")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Show Vol 2")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Show Volume 3")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Show Chapter 2")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Show Ch 2")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Show Ep 2")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Show Episode 2")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Show No. 2")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Show Act II")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Show Stage 2")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Show Phase 2")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Sense8")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("DS9")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Station 19")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Babylon 5")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Warehouse 13")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Ben 10")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Gen V")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Sonic X")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("假面骑士X")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("奥特曼X")))
        assertNull(LibraryResumePolicy.resolveSeason(seriesHistory("Show I")))
    }

    @Test
    fun sameHistorySnapshotAndCanAdoptSourceHistoryEnforceContentAndMediaRefGuards() {
        val base = History().apply {
            key = "siteA@@@vod1@@@1"
            mediaRef = "tmdb:tv:101"
            mediaSeason = 1
            mediaEpisode = 5
            vodFlag = "夸克"
            vodRemarks = "第05集"
            episodeUrl = "u-5"
            position = 900_000L
            duration = 2_700_000L
            createTime = 1_000L
        }
        val clone = base.copy()
        assertTrue(LibraryResumePolicy.sameHistorySnapshot(base, clone))
        assertTrue(LibraryResumePolicy.sameHistorySnapshot(null, null))
        assertFalse(LibraryResumePolicy.sameHistorySnapshot(base, null))

        assertFalse(LibraryResumePolicy.sameHistorySnapshot(base, base.copy().apply { position = 905_000L }))
        assertFalse(LibraryResumePolicy.sameHistorySnapshot(base, base.copy().apply { duration = 2_800_000L }))
        assertFalse(LibraryResumePolicy.sameHistorySnapshot(base, base.copy().apply { mediaSeason = 2 }))
        assertFalse(LibraryResumePolicy.sameHistorySnapshot(base, base.copy().apply { mediaEpisode = 6 }))
        assertFalse(LibraryResumePolicy.sameHistorySnapshot(base, base.copy().apply { vodFlag = "UC" }))
        assertFalse(LibraryResumePolicy.sameHistorySnapshot(base, base.copy().apply { vodRemarks = "第06集" }))
        assertFalse(LibraryResumePolicy.sameHistorySnapshot(base, base.copy().apply { episodeUrl = "u-6" }))
        assertFalse(LibraryResumePolicy.sameHistorySnapshot(base, base.copy().apply { mediaRef = "tmdb:tv:202" }))
        assertFalse(LibraryResumePolicy.sameHistorySnapshot(base, base.copy().apply { createTime = 2_000L }))
        assertFalse(LibraryResumePolicy.sameHistorySnapshot(base, base.copy().apply { key = "siteB@@@vod1@@@1" }))

        val unlinked = History().apply { key = "siteA@@@vod1@@@1"; mediaRef = "" }
        assertTrue(LibraryResumePolicy.canAdoptSourceHistory(unlinked, "tmdb:tv:101"))
        assertTrue(LibraryResumePolicy.canAdoptSourceHistory(unlinked, "source:siteA:vod1:1"))
        assertTrue(LibraryResumePolicy.canAdoptSourceHistory(base, "tmdb:tv:101"))
        assertFalse(LibraryResumePolicy.canAdoptSourceHistory(base, "tmdb:tv:999"))
        assertFalse(LibraryResumePolicy.canAdoptSourceHistory(base, "source:siteA:vod1:1"))
        assertFalse(LibraryResumePolicy.canAdoptSourceHistory(null, "tmdb:tv:101"))
    }

    @Test
    fun matchesCoordinateAndResolveProgressRespectPreservedMediaSeasonWhenEpisodeCleared() {
        val season2Updated = History().apply {
            key = "siteA@@@vod2@@@1"
            vodName = "庆余年"
            vodFlag = "夸克"
            vodRemarks = "第6集"
            episodeUrl = ""
            mediaRef = "tmdb:tv:101"
            mediaSeason = 2
            mediaEpisode = null
            position = 600_000L
            duration = 2_700_000L
        }
        assertTrue(LibraryResumePolicy.matchesCoordinate(season2Updated, 2, 6))
        assertFalse(LibraryResumePolicy.matchesCoordinate(season2Updated, 1, 6))
        assertFalse(LibraryResumePolicy.matchesCoordinate(season2Updated, 2, 5))

        val flag = flag("夸克", "第6集" to "q-6")
        val source = vod("siteA", "vod2", "庆余年", flag)
        assertEquals(
            season2Updated,
            LibraryResumePolicy.resolveProgress(season2Updated, source, flag, flag.episodes[0], 2, 6, false, false)
        )
        assertNull(
            LibraryResumePolicy.resolveProgress(season2Updated, source, flag, flag.episodes[0], 1, 6, false, false)
        )
    }

    @Test
    fun returnedHistoryValidationRejectsUnsavedTimeUnsetAndPreservesExistingProgress() {
        val existing = History().apply {
            key = "siteA@@@vod1@@@1"
            mediaRef = "tmdb:tv:101"
            mediaSeason = 1
            mediaEpisode = 5
            position = 1_380_000L
            duration = 2_700_000L
        }
        val unsavedAbort = History().apply {
            key = "siteA@@@vod1@@@1"
            mediaRef = "tmdb:tv:101"
            mediaSeason = 1
            mediaEpisode = 6
            position = androidx.media3.common.C.TIME_UNSET
            duration = androidx.media3.common.C.TIME_UNSET
        }
        assertFalse(LibraryResumePolicy.isValidReturnedHistory(unsavedAbort, "tmdb:tv:101"))
        assertEquals(existing, LibraryResumePolicy.acceptReturnedHistory(existing, unsavedAbort, "tmdb:tv:101", null))

        val stored = existing.copy().apply { position = 1_500_000L }
        assertEquals(stored, LibraryResumePolicy.acceptReturnedHistory(existing, unsavedAbort, "tmdb:tv:101", stored))

        val wrongRef = existing.copy().apply { mediaRef = "tmdb:tv:999" }
        assertFalse(LibraryResumePolicy.isValidReturnedHistory(wrongRef, "tmdb:tv:101"))

        val validSaved = existing.copy().apply { mediaEpisode = 6; position = 120_000L; duration = 2_700_000L }
        assertTrue(LibraryResumePolicy.isValidReturnedHistory(validSaved, "tmdb:tv:101"))
        assertEquals(validSaved, LibraryResumePolicy.acceptReturnedHistory(existing, validSaved, "tmdb:tv:101", stored))
    }

    @Test
    fun updateLibraryPlaybackCoordinatesPreservesSwitchedSeasonAndSkipsSpecialVarietyPart() {
        val history = History().apply {
            mediaRef = "tmdb:tv:101"
            mediaSeason = 2
            mediaEpisode = 1
        }
        // Regular episode after switching to Season 2 keeps Season 2 (never falls back to stale launch intent season 1).
        LibraryResumePolicy.updateLibraryPlaybackCoordinates(history, Episode.create("第2集", "u2"), true)
        assertEquals(2, history.mediaSeason)
        assertEquals(2, history.mediaEpisode)

        // Special, Variety, Part, Preview, and Generated episodes must NOT overwrite coordinates.
        history.mediaEpisode = null
        LibraryResumePolicy.updateLibraryPlaybackCoordinates(history, Episode.create("特别篇 第3集", "sp3"), true)
        assertEquals(2, history.mediaSeason)
        assertNull(history.mediaEpisode)

        LibraryResumePolicy.updateLibraryPlaybackCoordinates(history, Episode.create("S00E03", "s0e3"), true)
        assertEquals(2, history.mediaSeason)
        assertNull(history.mediaEpisode)

        LibraryResumePolicy.updateLibraryPlaybackCoordinates(history, Episode.create("第12期", "v12"), true)
        assertEquals(2, history.mediaSeason)
        assertNull(history.mediaEpisode)

        LibraryResumePolicy.updateLibraryPlaybackCoordinates(history, Episode.create("2026-03-15 第12期", "vd12"), true)
        assertEquals(2, history.mediaSeason)
        assertNull(history.mediaEpisode)

        LibraryResumePolicy.updateLibraryPlaybackCoordinates(history, Episode.create("第5集上", "p5a"), true)
        assertEquals(2, history.mediaSeason)
        assertNull(history.mediaEpisode)

        val generated = Episode.create("05", "g5").apply { isGeneratedLabel = true }
        LibraryResumePolicy.updateLibraryPlaybackCoordinates(history, generated, true)
        assertEquals(2, history.mediaSeason)
        assertNull(history.mediaEpisode)

        // Already watching Specials (season 0) updates S00E03 cleanly.
        val specialsHistory = History().apply {
            mediaRef = "tmdb:tv:101"
            mediaSeason = 0
            mediaEpisode = 1
        }
        LibraryResumePolicy.updateLibraryPlaybackCoordinates(specialsHistory, Episode.create("S00E03", "s0e3"), true)
        assertEquals(0, specialsHistory.mediaSeason)
        assertEquals(3, specialsHistory.mediaEpisode)
    }

    private fun flag(name: String, vararg items: Pair<String, String>): Flag = Flag(name).apply {
        episodes.addAll(items.map { Episode.create(it.first, it.second) })
    }

    private fun vod(siteKey: String, id: String, name: String, vararg flags: Flag): Vod = Vod().apply {
        this.name = name
        this.id = id
        this.site = Site.get(siteKey, siteKey)
        this.flags = flags.toList()
    }
}
