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
