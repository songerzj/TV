package com.fongmi.android.tv.ui.activity

import com.fongmi.android.tv.bean.Episode
import com.fongmi.android.tv.bean.Flag
import com.fongmi.android.tv.bean.History
import com.fongmi.android.tv.bean.Site
import com.fongmi.android.tv.bean.Vod
import com.fongmi.android.tv.source.EpisodeTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LibraryResourcesControllerFindTest {

    @Test
    fun findResumesSyncedMobileSeriesWhenMovieDefaultedTrueBeforeHydration() {
        val source = Vod().apply {
            name = "庆余年"
            id = "vod123"
            site = Site.get("siteA", "SiteA")
            flags = listOf(
                Flag("UC").apply {
                    episodes.addAll(listOf(Episode.create("第1集", "uc-1"), Episode.create("第12集", "uc-12")))
                },
                Flag("夸克").apply {
                    episodes.addAll(listOf(Episode.create("第1集", "q-1"), Episode.create("第12集", "q-12")))
                }
            )
        }
        val synced = History().apply {
            key = "siteA@@@vod123@@@1"
            vodName = "庆余年"
            vodFlag = "夸克"
            vodRemarks = "第12集"
            episodeUrl = ""
            position = 1_380_000L
            duration = 2_700_000L
        }

        val selection = LibraryResourcesController.find(source, true, null, true, synced, null)
        assertNotNull(selection)
        assertEquals("夸克", selection!!.flag().flag)
        assertEquals("q-12", selection.episode().url)
    }

    @Test
    fun findResumesSyncedTmdbEpisodeOnSavedEditionAndDoesNotHijackOtherEpisodes() {
        val ep5A = "[GroupA] Show.S01E05.1080p.mkv"
        val ep5B = "[GroupB] Show.S01E05.1080p.mkv"
        val ep6A = "[GroupA] Show.S01E06.1080p.mkv"
        val source = Vod().apply {
            name = "Show"
            id = "vod-cloud"
            site = Site.get("siteA", "SiteA")
            flags = listOf(
                Flag("UC原画").apply {
                    episodes.addAll(
                        listOf(
                            Episode.create(ep5A, "fresh-5a"),
                            Episode.create(ep5B, "fresh-5b"),
                            Episode.create(ep6A, "fresh-6a")
                        )
                    )
                }
            )
        }
        val synced = History().apply {
            key = "siteA@@@vod-cloud@@@1"
            vodName = "Show"
            vodFlag = "UC原画"
            vodRemarks = ep5A
            episodeUrl = ""
            mediaRef = "tmdb:tv:101"
            mediaSeason = 1
            mediaEpisode = 5
            position = 900_000L
            duration = 2_700_000L
        }

        val resumed = LibraryResourcesController.find(source, false, EpisodeTarget.coordinate(1, 5), true, synced, 1)
        assertNotNull(resumed)
        assertEquals("fresh-5a", resumed!!.episode().url)

        val next = LibraryResourcesController.find(source, false, EpisodeTarget.coordinate(1, 6), true, synced, 1)
        assertNotNull(next)
        assertEquals("fresh-6a", next!!.episode().url)

        val missing = LibraryResourcesController.find(source, false, EpisodeTarget.coordinate(1, 7), true, synced, 1)
        assertNull(missing)
    }

    @Test
    fun findRetriesSiblingFlagAndKeepsBareSeason2SavedSourceForNextEpisode() {
        val source = Vod().apply {
            name = "庆余年"
            id = "vod-s2"
            site = Site.get("siteA", "SiteA")
            flags = listOf(
                Flag("线路1").apply {
                    episodes.addAll(listOf(Episode.create("第05集", "l1-5"), Episode.create("第06集", "l1-6")))
                },
                Flag("线路2").apply {
                    episodes.addAll(listOf(Episode.create("第05集", "l2-5"), Episode.create("第06集", "l2-6")))
                }
            )
        }
        val history = History().apply {
            key = "siteA@@@vod-s2@@@1"
            vodName = "庆余年"
            vodFlag = "线路1"
            vodRemarks = "第05集"
            episodeUrl = "l1-5"
            mediaRef = "tmdb:tv:91363"
            mediaSeason = 2
            mediaEpisode = 5
            position = 900_000L
            duration = 2_700_000L
        }

        // Resuming S2E5 stays on saved source & saved flag even though source title omits "第二季".
        val firstTry = LibraryResourcesController.find(source, false, EpisodeTarget.coordinate(2, 5), true, history, 2, emptySet())
        assertNotNull(firstTry)
        assertEquals("线路1", firstTry!!.flag().flag)
        assertEquals("l1-5", firstTry.episode().url)

        // If 线路1 fails playback, excluding 线路1 retries 线路2 on the SAME saved source instead of leaving siteA.
        val siblingRetry = LibraryResourcesController.find(source, false, EpisodeTarget.coordinate(2, 5), true, history, 2, setOf("线路1"))
        assertNotNull(siblingRetry)
        assertEquals("线路2", siblingRetry!!.flag().flag)
        assertEquals("l2-5", siblingRetry.episode().url)

        // Clicking S2E6 on the detail page also stays on saved source siteA instead of failing bare-season check.
        val ep6 = LibraryResourcesController.find(source, false, EpisodeTarget.coordinate(2, 6), true, history, 2, emptySet())
        assertNotNull(ep6)
        assertEquals("线路1", ep6!!.flag().flag)
        assertEquals("l1-6", ep6.episode().url)

        // Once all flags are excluded, returns null so controller can fall back to another site.
        assertNull(LibraryResourcesController.find(source, false, EpisodeTarget.coordinate(2, 5), true, history, 2, setOf("线路1", "线路2")))

        // Mixed-season source (bare S1 + explicit S2) must NOT match bare 第06集 (S1) as S2E6.
        val mixedSource = Vod().apply {
            name = "庆余年"
            id = "vod-mix"
            site = Site.get("siteA", "SiteA")
            flags = listOf(
                Flag("线路1").apply {
                    episodes.addAll(listOf(Episode.create("第06集", "s1-6"), Episode.create("S02E05", "s2-5")))
                }
            )
        }
        val mixedHistory = history.copy().apply {
            key = "siteA@@@vod-mix@@@1"
            vodRemarks = "S02E05"
            episodeUrl = "s2-5"
        }
        assertNull(LibraryResourcesController.find(mixedSource, false, EpisodeTarget.coordinate(2, 6), true, mixedHistory, 2, emptySet()))
    }
}
