package com.fongmi.android.tv.playback.vod;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;

import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.bean.Result;
import com.google.gson.Gson;

import org.junit.Test;

import java.lang.reflect.Proxy;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class VodPlaybackControllerTest {

    private static final long DURATION_MS = 30 * 60 * 1000L;
    private static final long ENDING_START_MS = DURATION_MS - 60_000;
    private static final MediaItem MEDIA_ITEM = new MediaItem.Builder().setMediaId("episode-1").build();

    @Test
    public void shouldCaptureCurrentPositionBeforeStoppingAndRequestingRefresh() {
        Fixture fixture = new Fixture();
        fixture.playerPosition = 42_345;

        fixture.controller.refresh();

        assertEquals(List.of("position", "stop", "request"), fixture.calls);
        assertEquals(42_345, fixture.positionAtStop);
        assertEquals(42_345, fixture.positionAtRequest);
        assertEquals(42_345, fixture.controller.startPositionMs());
    }

    @Test
    public void shouldCaptureTheNewPositionOnEveryRefresh() {
        Fixture fixture = new Fixture();
        for (long position : new long[]{42_345, 57_891, 83_210}) {
            fixture.playerPosition = position;

            fixture.controller.refresh();

            assertEquals(position, fixture.positionAtStop);
            assertEquals(position, fixture.positionAtRequest);
        }
    }

    @Test
    public void shouldPreserveZeroInsteadOfResumingAnOlderHistoryPosition() {
        Fixture fixture = new Fixture();
        fixture.playerPosition = 0;

        fixture.controller.refresh();

        assertEquals(0, fixture.positionAtStop);
        assertEquals(0, fixture.controller.startPositionMs());
    }

    @Test
    public void shouldKeepHistoryWhenThePlayerPositionIsInvalid() {
        for (long position : new long[]{C.TIME_UNSET, -1}) {
            Fixture fixture = new Fixture();
            fixture.playerPosition = position;

            fixture.controller.refresh();

            assertEquals(12_000, fixture.positionAtStop);
            assertEquals(12_000, fixture.positionAtRequest);
        }
    }

    @Test
    public void shouldNotCopyTimeshiftPositionIntoVodHistory() {
        Fixture fixture = new Fixture();
        fixture.timeshift = true;
        fixture.playerPosition = 42_345;

        fixture.controller.refresh();

        assertEquals(List.of("stop", "request"), fixture.calls);
        assertEquals(12_000, fixture.positionAtStop);
    }

    @Test
    public void shouldNotCopyAnEmptyPlayerPositionIntoHistory() {
        Fixture fixture = new Fixture();
        fixture.playerEmpty = true;

        fixture.controller.refresh();

        assertEquals(List.of("stop", "request"), fixture.calls);
        assertEquals(12_000, fixture.positionAtStop);
    }

    @Test
    public void shouldKeepReplayAtTheBeginningWhenThePlayerIsEmpty() {
        Fixture fixture = new Fixture();
        fixture.playerEmpty = true;
        fixture.playerPosition = 42_345;

        fixture.controller.replay();

        assertEquals(List.of("stop", "request"), fixture.calls);
        assertEquals(C.TIME_UNSET, fixture.positionAtStop);
        assertEquals(C.TIME_UNSET, fixture.controller.startPositionMs());
    }

    @Test
    public void shouldReloadStoppedVodAfterErrorAndIgnoreSourceResume() throws Exception {
        Fixture fixture = new Fixture().withEnding(false).playing();
        fixture.playerPosition = 35_000;
        fixture.controller.playbackError("timeout");

        fixture.controller.replay();

        assertEquals(List.of("stop", "request"), fixture.calls);
        assertEquals("episode-1", fixture.request.getId());
        assertEquals(C.TIME_UNSET, fixture.positionAtRequest);
        fixture.applyPlayerResult(sourceResult("episode-1"));
        assertEquals(List.of(10_000L), fixture.startPositions);
    }

    @Test
    public void shouldSeekDirectlyWhenReplayingReadyVod() {
        Fixture fixture = new Fixture().withEnding(false).playing();

        fixture.controller.replay();

        assertEquals(List.of(10_000L), fixture.replayPositions);
        assertNull(fixture.request);
    }

    @Test
    public void shouldKeepTimeshiftReplayAtLiveEdgeWhileIdle() {
        Fixture fixture = new Fixture().withEnding(true).playing();
        fixture.timeshift = true;
        fixture.playerIdle = true;

        fixture.controller.replay();

        assertEquals(List.of(C.TIME_UNSET), fixture.replayPositions);
        assertNull(fixture.request);
    }

    @Test
    public void shouldStartEmptyReplayAtOpeningInsteadOfSourceResumePosition() throws Exception {
        Fixture fixture = new Fixture().withEnding(false);
        fixture.playerEmpty = true;
        fixture.controller.replay();
        Result result = sourceResult("episode-1");

        fixture.applyPlayerResult(result);

        assertEquals(List.of(10_000L), fixture.startPositions);
        assertEquals(C.TIME_UNSET, fixture.history.getPosition());
    }

    @Test
    public void shouldStartEmptyReplayAtZeroWhenOpeningOverlapsEnding() throws Exception {
        Fixture fixture = new Fixture().withEnding(false);
        fixture.playerEmpty = true;
        fixture.controller.setOpening(ENDING_START_MS);
        fixture.controller.replay();

        fixture.applyPlayerResult(sourceResult("episode-1"));

        assertEquals(List.of(0L), fixture.startPositions);
    }

    @Test
    public void shouldAcceptSourceResumeForEpisodeSelectedAfterPendingReplay() throws Exception {
        Fixture fixture = new Fixture().withEnding(false);
        fixture.playerEmpty = true;
        fixture.controller.replay();
        fixture.controller.selectEpisode(fixture.secondEpisode);
        Result result = sourceResult("episode-2");

        fixture.applyPlayerResult(result);

        assertEquals(List.of(42_345L), fixture.startPositions);
    }

    @Test
    public void shouldAcceptSourceResumeForOrdinaryRequestAfterPendingReplay() throws Exception {
        Fixture fixture = new Fixture().withEnding(false);
        fixture.playerEmpty = true;
        fixture.controller.replay();
        fixture.controller.refresh();
        Result result = sourceResult("episode-1");

        fixture.applyPlayerResult(result);

        assertEquals(List.of(42_345L), fixture.startPositions);
    }

    @Test
    public void shouldClearReplayResumeOverrideWhenPlaybackIsCancelled() throws Exception {
        Fixture fixture = new Fixture().withEnding(false);
        fixture.playerEmpty = true;
        fixture.controller.replay();
        fixture.controller.stopCommunitySkip();
        Result result = sourceResult("episode-1");

        fixture.applyPlayerResult(result);

        assertEquals(List.of(42_345L), fixture.startPositions);
    }

    @Test
    public void shouldClearReplayResumeOverrideWhenPlaybackFails() throws Exception {
        Fixture fixture = new Fixture().withEnding(false);
        fixture.playerEmpty = true;
        fixture.controller.replay();

        fixture.controller.playbackError("failed replay");
        fixture.applyPlayerResult(sourceResult("episode-1"));

        assertEquals(List.of(42_345L), fixture.startPositions);
    }

    @Test
    public void shouldBindReplayResumeOverrideToOneRequestInstance() throws Exception {
        Fixture fixture = new Fixture().withEnding(false);
        fixture.playerEmpty = true;
        fixture.controller.replay();
        VodPlayRequest replacement = VodPlayRequest.create("", fixture.flag, fixture.firstEpisode);
        fixture.state.setPendingRequest(replacement);

        fixture.applyPlayerResult(sourceResult("episode-1"), replacement);

        assertEquals(List.of(42_345L), fixture.startPositions);
    }

    @Test
    public void shouldNotCopyPreviousEpisodePositionWhenSelectingAnotherEpisode() {
        Fixture fixture = new Fixture();
        fixture.playerPosition = 42_345;

        fixture.controller.selectEpisode(fixture.secondEpisode);

        assertEquals(List.of("stop", "request"), fixture.calls);
        assertEquals(C.TIME_UNSET, fixture.positionAtStop);
        assertEquals(C.TIME_UNSET, fixture.positionAtRequest);
        assertEquals("episode-2", fixture.request.getId());
    }

    @Test
    public void shouldReplayCurrentEpisodeAtEndingWhenRepeating() {
        Fixture fixture = new Fixture().withEnding(true);

        fixture.tick(ENDING_START_MS - 1_000);
        fixture.tick(ENDING_START_MS);

        assertEquals(List.of("replay"), fixture.calls);
        assertEquals(List.of(10_000L), fixture.replayPositions);
        assertTrue(fixture.firstEpisode.isSelected());
        assertNull(fixture.request);
    }

    @Test
    public void shouldRepeatOnEveryPassWithoutRetriggeringFromStaleEndingTicks() {
        Fixture fixture = new Fixture().withEnding(true);
        fixture.tick(ENDING_START_MS - 1_000);
        fixture.tick(ENDING_START_MS);

        fixture.tick(ENDING_START_MS + 1_000);
        fixture.tick(ENDING_START_MS + 2_000);
        assertEquals(1, fixture.replayPositions.size());
        fixture.tick(10_000);
        fixture.tick(11_000);
        fixture.tick(ENDING_START_MS - 1_000);
        fixture.tick(ENDING_START_MS);

        assertEquals(List.of(10_000L, 10_000L), fixture.replayPositions);
        assertNull(fixture.request);
    }

    @Test
    public void shouldAdvanceAtEndingWithoutRepeat() {
        Fixture fixture = new Fixture().withEnding(false);

        fixture.tick(ENDING_START_MS - 1_000);
        fixture.tick(ENDING_START_MS);

        assertEquals(List.of("stop", "request"), fixture.calls);
        assertEquals("episode-2", fixture.request.getId());
        assertTrue(fixture.replayPositions.isEmpty());
    }

    @Test
    public void shouldReplayCurrentEpisodeAfterNaturalEndWhenRepeating() {
        Fixture fixture = new Fixture().withEnding(true);

        fixture.controller.playbackEnded();

        assertEquals(List.of(10_000L), fixture.replayPositions);
        assertTrue(fixture.firstEpisode.isSelected());
        assertNull(fixture.request);
    }

    @Test
    public void shouldAdvanceAfterNaturalEndWithoutRepeat() {
        Fixture fixture = new Fixture().withEnding(false);

        fixture.controller.playbackEnded();

        assertEquals("episode-2", fixture.request.getId());
        assertTrue(fixture.replayPositions.isEmpty());
    }

    @Test
    public void shouldHonorManualNextAndPreviousWhileRepeating() {
        Fixture fixture = new Fixture().withEnding(true);

        fixture.controller.nextEpisode(true);
        assertEquals("episode-2", fixture.request.getId());
        fixture.controller.prevEpisode(true);

        assertEquals("episode-1", fixture.request.getId());
        assertTrue(fixture.replayPositions.isEmpty());
    }

    @Test
    public void shouldHonorReverseOrderAtEndingWithoutRepeat() {
        Fixture fixture = new Fixture().withEnding(false);
        fixture.flag.toggle(true, fixture.secondEpisode);
        fixture.history.setVodRemarks(fixture.secondEpisode.getName());
        fixture.history.setEpisodeUrl(fixture.secondEpisode.getUrl());
        fixture.history.setRevPlay(true);

        fixture.tick(ENDING_START_MS - 1_000);
        fixture.tick(ENDING_START_MS);

        assertEquals("episode-1", fixture.request.getId());
        assertTrue(fixture.replayPositions.isEmpty());
    }

    @Test
    public void shouldSkipOpeningOnNativeRepeatAndRearmTheEnding() {
        Fixture fixture = new Fixture().withEnding(true).playing();
        fixture.tick(ENDING_START_MS - 1_000);
        fixture.playerPosition = 0;

        fixture.controller.onPositionDiscontinuity(position(DURATION_MS), position(0), Player.DISCONTINUITY_REASON_AUTO_TRANSITION);

        assertEquals(List.of(10_000L), fixture.replayPositions);
        fixture.tick(10_000);
        fixture.tick(ENDING_START_MS - 1_000);
        fixture.tick(ENDING_START_MS);
        assertEquals(List.of(10_000L, 10_000L), fixture.replayPositions);
        assertNull(fixture.request);
    }

    @Test
    public void shouldSkipOpeningWhenMpvWrapIsReportedAsInternal() {
        Fixture fixture = new Fixture().withEnding(true).playing();
        fixture.playerPosition = 0;

        fixture.controller.onPositionDiscontinuity(position(DURATION_MS - 500), position(0), Player.DISCONTINUITY_REASON_INTERNAL);

        assertEquals(List.of(10_000L), fixture.replayPositions);
        assertNull(fixture.request);
    }

    @Test
    public void shouldPreserveManualSeekToBeginningWhileRepeating() {
        Fixture fixture = new Fixture().withEnding(true).playing();
        fixture.playerPosition = 0;

        fixture.controller.onPositionDiscontinuity(position(DURATION_MS), position(0), Player.DISCONTINUITY_REASON_SEEK);

        assertTrue(fixture.replayPositions.isEmpty());
        fixture.tick(ENDING_START_MS - 1_000);
        fixture.tick(ENDING_START_MS);
        assertEquals(List.of(10_000L), fixture.replayPositions);
    }

    @Test
    public void shouldIgnoreInternalSeekAwayFromTheEndAndStaleRepeatAfterOpening() {
        Fixture fixture = new Fixture().withEnding(true).playing();
        fixture.controller.onPositionDiscontinuity(position(60_000), position(0), Player.DISCONTINUITY_REASON_INTERNAL);
        fixture.playerPosition = 15_000;
        fixture.controller.onPositionDiscontinuity(position(DURATION_MS), position(0), Player.DISCONTINUITY_REASON_AUTO_TRANSITION);

        assertTrue(fixture.replayPositions.isEmpty());
    }

    @Test
    public void shouldIgnoreAdsAndOtherMediaItemsDuringRepeat() {
        Fixture fixture = new Fixture().withEnding(true).playing();
        Player.PositionInfo ad = new Player.PositionInfo(null, 0, MEDIA_ITEM, null, 0, DURATION_MS, DURATION_MS, 0, 0);
        Player.PositionInfo nextItem = new Player.PositionInfo(null, 1, MEDIA_ITEM, null, 0, 0, 0, C.INDEX_UNSET, C.INDEX_UNSET);
        MediaItem replacement = new MediaItem.Builder().setMediaId("replacement").build();
        Player.PositionInfo changedItem = new Player.PositionInfo(null, 0, replacement, null, 0, 0, 0, C.INDEX_UNSET, C.INDEX_UNSET);

        fixture.controller.onPositionDiscontinuity(ad, position(0), Player.DISCONTINUITY_REASON_AUTO_TRANSITION);
        fixture.controller.onPositionDiscontinuity(position(DURATION_MS), nextItem, Player.DISCONTINUITY_REASON_AUTO_TRANSITION);
        fixture.controller.onPositionDiscontinuity(position(DURATION_MS), changedItem, Player.DISCONTINUITY_REASON_AUTO_TRANSITION);

        assertTrue(fixture.replayPositions.isEmpty());
    }

    @Test
    public void shouldIgnoreNativeRepeatWhileAnotherEpisodeIsResolving() {
        Fixture fixture = new Fixture().withEnding(true).playing();
        fixture.state.setPendingRequest(VodPlayRequest.create("", fixture.flag, fixture.secondEpisode));

        fixture.controller.onPositionDiscontinuity(position(DURATION_MS), position(0), Player.DISCONTINUITY_REASON_AUTO_TRANSITION);

        assertTrue(fixture.replayPositions.isEmpty());
    }

    @Test
    public void shouldLeaveNativeRepeatOpeningAloneWhenSeekingIsUnavailable() {
        Fixture fixture = new Fixture().withEnding(true).playing();
        fixture.canSeek = false;

        fixture.controller.onPositionDiscontinuity(position(DURATION_MS), position(0), Player.DISCONTINUITY_REASON_AUTO_TRANSITION);

        assertTrue(fixture.replayPositions.isEmpty());
        assertNull(fixture.request);
    }

    @Test
    public void shouldApplyNativeRepeatOpeningAfterBufferingEnds() {
        Fixture fixture = new Fixture().withEnding(true).playing();
        fixture.canSeek = false;
        fixture.controller.onPositionDiscontinuity(position(DURATION_MS), position(0), Player.DISCONTINUITY_REASON_AUTO_TRANSITION);
        fixture.tick(0);
        assertTrue(fixture.replayPositions.isEmpty());

        fixture.canSeek = true;
        fixture.tick(500);
        fixture.tick(10_000);

        assertEquals(List.of(10_000L), fixture.replayPositions);
    }

    @Test
    public void shouldKeepPendingRepeatOpeningAcrossNativePositionCorrection() {
        Fixture fixture = new Fixture().withEnding(true).playing();
        fixture.canSeek = false;
        fixture.controller.onPositionDiscontinuity(position(DURATION_MS), position(0), Player.DISCONTINUITY_REASON_AUTO_TRANSITION);

        fixture.controller.onPositionDiscontinuity(position(0), position(500), Player.DISCONTINUITY_REASON_INTERNAL);
        fixture.canSeek = true;
        fixture.tick(500);

        assertEquals(List.of(10_000L), fixture.replayPositions);
    }

    @Test
    public void shouldCancelPendingRepeatOpeningOnManualSeek() {
        Fixture fixture = new Fixture().withEnding(true).playing();
        fixture.canSeek = false;
        fixture.controller.onPositionDiscontinuity(position(DURATION_MS), position(0), Player.DISCONTINUITY_REASON_AUTO_TRANSITION);

        fixture.controller.onSeek();
        fixture.canSeek = true;
        fixture.tick(0);

        assertTrue(fixture.replayPositions.isEmpty());
    }

    @Test
    public void shouldLeaveAutoTransitionAloneWhenRepeatIsDisabled() {
        Fixture fixture = new Fixture().withEnding(false).playing();

        fixture.controller.onPositionDiscontinuity(position(DURATION_MS), position(0), Player.DISCONTINUITY_REASON_AUTO_TRANSITION);

        assertTrue(fixture.replayPositions.isEmpty());
        assertNull(fixture.request);
    }

    @Test
    public void shouldAvoidReplayingIntoAnOpeningThatOverlapsEnding() {
        Fixture fixture = new Fixture().withEnding(true);
        fixture.controller.setOpening(ENDING_START_MS);

        fixture.tick(ENDING_START_MS - 1_000);
        fixture.tick(ENDING_START_MS);
        fixture.tick(0);
        fixture.tick(1_000);

        assertEquals(List.of(0L), fixture.replayPositions);
        assertNull(fixture.request);
    }

    @Test
    public void shouldNotAdvanceAfterSeekingIntoEnding() {
        Fixture fixture = new Fixture().withEnding(false);
        fixture.tick(ENDING_START_MS - 1_000);

        fixture.controller.onSeek();
        fixture.tick(ENDING_START_MS + 1_000);
        fixture.tick(ENDING_START_MS + 2_000);

        assertNull(fixture.request);
        assertTrue(fixture.replayPositions.isEmpty());
    }

    @Test
    public void shouldPreserveMediaSeasonOnSameSeasonAdvanceAndClearOnSpecialOrGenerated() {
        Fixture fixture = new Fixture();
        fixture.history.setMediaRef("tmdb:tv:12345");
        fixture.history.setMediaSeason(1);
        fixture.history.setMediaEpisode(3);

        // Same episode selection preserves mediaSeason and mediaEpisode.
        fixture.controller.selectEpisode(fixture.firstEpisode);
        assertEquals("tmdb:tv:12345", fixture.history.getMediaRef());
        assertEquals(Integer.valueOf(1), fixture.history.getMediaSeason());
        assertEquals(Integer.valueOf(3), fixture.history.getMediaEpisode());
        assertEquals(Integer.valueOf(1), fixture.seasonAtRenderEpisode);
        assertEquals(Integer.valueOf(3), fixture.episodeAtRenderEpisode);

        // Explicit launch matching episodeUrl (e.g. LibraryDetailActivity initial launch) preserves coordinates.
        fixture.vodPlayId = "episode-1";
        fixture.controller.selectEpisode(fixture.firstEpisode);
        assertEquals("", fixture.vodPlayId);
        assertEquals(Integer.valueOf(1), fixture.history.getMediaSeason());
        assertEquals(Integer.valueOf(3), fixture.history.getMediaEpisode());

        // Advancing within the same season preserves mediaSeason and clears stale mediaEpisode BEFORE host.renderEpisodeSelection.
        fixture.controller.selectEpisode(fixture.secondEpisode);
        assertEquals("tmdb:tv:12345", fixture.history.getMediaRef());
        assertEquals(Integer.valueOf(1), fixture.seasonAtRenderEpisode);
        assertNull(fixture.episodeAtRenderEpisode);
        assertEquals(Integer.valueOf(1), fixture.history.getMediaSeason());
        assertNull(fixture.history.getMediaEpisode());

        // Switching to an explicit different season updates mediaSeason.
        Episode season2Ep1 = Episode.create("S02E01", "s2e1");
        fixture.flag.getEpisodes().add(season2Ep1);
        fixture.controller.selectEpisode(season2Ep1);
        assertEquals(Integer.valueOf(2), fixture.seasonAtRenderEpisode);
        assertNull(fixture.episodeAtRenderEpisode);
        assertEquals(Integer.valueOf(2), fixture.history.getMediaSeason());
        assertNull(fixture.history.getMediaEpisode());

        // Switching to a Special episode clears mediaSeason so non-season items are not misattributed.
        Episode special = Episode.create("特别篇1", "sp-1");
        fixture.flag.getEpisodes().add(special);
        fixture.controller.selectEpisode(special);
        assertNull(fixture.seasonAtRenderEpisode);
        assertNull(fixture.history.getMediaSeason());
        assertNull(fixture.history.getMediaEpisode());

        // Switching to a generated label also clears mediaSeason.
        fixture.history.setMediaSeason(2);
        Episode generated = Episode.create("05", "gen-5");
        generated.setGeneratedLabel(true);
        fixture.flag.getEpisodes().add(generated);
        fixture.controller.selectEpisode(generated);
        assertNull(fixture.history.getMediaSeason());
        assertNull(fixture.history.getMediaEpisode());
    }

    @Test
    public void shouldResumeSyncedEmptyUrlHistoryForTrailingSeasonTitleWithoutHanging() {
        VodHistoryPolicyTest.InMemoryStore store = new VodHistoryPolicyTest.InMemoryStore(1);
        History synced = new History();
        synced.setKey("siteA@@@vod2@@@1");
        synced.setCid(1);
        synced.setVodName("庆余年2");
        synced.setVodFlag("夸克");
        synced.setVodRemarks("第12集");
        synced.setEpisodeUrl("");
        synced.setPosition(1_380_000L);
        synced.setDuration(2_700_000L);
        store.put(synced);

        Flag flag = Flag.create("夸克");
        flag.getEpisodes().add(Episode.create("第1集", "u-1"));
        flag.getEpisodes().add(Episode.create("第12集", "u-12"));
        com.fongmi.android.tv.bean.Vod vod = vod("siteA", "vod2", "庆余年2", flag);

        FullFixture fx = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.LEGACY, "siteA@@@vod2@@@1", "siteA", "vod2", "庆余年2");
        fx.controller.onDetailResult(Result.vod(vod));

        assertTrue(fx.request != null);
        assertEquals("u-12", fx.request.getId());
        assertEquals("第12集", fx.state.getHistory().getVodRemarks());
        assertEquals(1_380_000L, fx.state.getHistory().getPosition());
        assertEquals(1_380_000L, fx.controller.startPositionMs());
    }

    @Test
    public void shouldResumeSyncedGeneratedLabelOnlyOnSavedFlagAndFallbackCleanlyOnOtherFlag() {
        VodHistoryPolicyTest.InMemoryStore store = new VodHistoryPolicyTest.InMemoryStore(1);
        History synced = new History();
        synced.setKey("siteA@@@gen@@@1");
        synced.setCid(1);
        synced.setVodName("Show");
        synced.setVodFlag("线路1");
        synced.setVodRemarks("05");
        synced.setEpisodeUrl("");
        synced.setEpisodeLabelGenerated(true);
        synced.setPosition(500_000L);
        synced.setDuration(2_000_000L);
        store.put(synced);

        Episode g1 = Episode.create("01", "u-1");
        g1.setGeneratedLabel(true);
        Episode g5 = Episode.create("05", "u-5");
        g5.setGeneratedLabel(true);
        Flag savedFlag = Flag.create("线路1");
        savedFlag.getEpisodes().add(g1);
        savedFlag.getEpisodes().add(g5);
        com.fongmi.android.tv.bean.Vod vod = vod("siteA", "gen", "Show", savedFlag);

        FullFixture fx = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.LEGACY, "siteA@@@gen@@@1", "siteA", "gen", "Show");
        fx.controller.onDetailResult(Result.vod(vod));

        assertTrue(fx.request != null);
        assertEquals("u-5", fx.request.getId());
        assertEquals(500_000L, fx.state.getHistory().getPosition());

        // When saved flag is absent and only another flag exists, must NOT hang or misattribute 500_000L onto another flag's generated "05".
        Episode o1 = Episode.create("01", "other-1");
        o1.setGeneratedLabel(true);
        Episode o5 = Episode.create("05", "other-5");
        o5.setGeneratedLabel(true);
        Flag otherFlag = Flag.create("线路2");
        otherFlag.getEpisodes().add(o1);
        otherFlag.getEpisodes().add(o5);
        com.fongmi.android.tv.bean.Vod otherVod = vod("siteA", "gen", "Show", otherFlag);

        FullFixture otherFx = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.LEGACY, "siteA@@@gen@@@1", "siteA", "gen", "Show");
        otherFx.controller.onDetailResult(Result.vod(otherVod));

        assertTrue(otherFx.request != null);
        assertEquals("other-1", otherFx.request.getId());
        assertEquals(C.TIME_UNSET, otherFx.state.getHistory().getPosition());
        assertEquals(C.TIME_UNSET, otherFx.state.getHistory().getDuration());
    }

    @Test
    public void shouldResumeSyncedUniqueExactTrimmedNameMatchOnSavedFlag() {
        VodHistoryPolicyTest.InMemoryStore store = new VodHistoryPolicyTest.InMemoryStore(1);
        History synced = new History();
        synced.setKey("siteA@@@cloud@@@1");
        synced.setCid(1);
        synced.setVodName("Show");
        synced.setVodFlag("UC原画");
        synced.setVodRemarks("  [GroupA] Show.S01E05.1080p.mkv  ");
        synced.setEpisodeUrl("");
        synced.setPosition(600_000L);
        synced.setDuration(2_700_000L);
        store.put(synced);

        Flag flag = Flag.create("UC原画");
        flag.getEpisodes().add(Episode.create("[GroupA] Show.S01E05.1080p.mkv", "fresh-a"));
        flag.getEpisodes().add(Episode.create("[GroupB] Show.S01E05.1080p.mkv", "fresh-b"));
        com.fongmi.android.tv.bean.Vod vod = vod("siteA", "cloud", "Show", flag);

        FullFixture fx = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.LEGACY, "siteA@@@cloud@@@1", "siteA", "cloud", "Show");
        fx.controller.onDetailResult(Result.vod(vod));

        assertTrue(fx.request != null);
        assertEquals("fresh-a", fx.request.getId());
        assertEquals(600_000L, fx.state.getHistory().getPosition());
    }

    @Test
    public void shouldFallbackToFirstEpisodeWithoutMisattributingProgressWhenSyncedEpisodeMissing() {
        VodHistoryPolicyTest.InMemoryStore store = new VodHistoryPolicyTest.InMemoryStore(1);
        History synced = new History();
        synced.setKey("siteA@@@missing@@@1");
        synced.setCid(1);
        synced.setVodName("Show");
        synced.setVodFlag("线路1");
        synced.setVodRemarks("第12集");
        synced.setEpisodeUrl("");
        synced.setPosition(1_380_000L);
        synced.setDuration(2_700_000L);
        store.put(synced);

        Flag flag = Flag.create("线路1");
        flag.getEpisodes().add(Episode.create("第1集", "u-1"));
        flag.getEpisodes().add(Episode.create("第2集", "u-2"));
        com.fongmi.android.tv.bean.Vod vod = vod("siteA", "missing", "Show", flag);

        FullFixture fx = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.LEGACY, "siteA@@@missing@@@1", "siteA", "missing", "Show");
        fx.controller.onDetailResult(Result.vod(vod));

        // Anti-hang: selects and requests playback for Episode 1.
        assertTrue(fx.request != null);
        assertEquals("u-1", fx.request.getId());
        assertEquals("第1集", fx.state.getHistory().getVodRemarks());
        // No progress misattribution: Ep 12's 23:00 must NOT leak onto Ep 1!
        assertEquals(C.TIME_UNSET, fx.state.getHistory().getPosition());
        assertEquals(C.TIME_UNSET, fx.state.getHistory().getDuration());

        // When playback IS already active, switching to a flag missing the current episode must not hijack playback to Ep 1.
        fx.state.setPlayingRequest(fx.request);
        fx.request = null;
        Flag otherFlag = Flag.create("线路2");
        otherFlag.getEpisodes().add(Episode.create("第99集", "u-99"));
        fx.state.setFlags(java.util.Arrays.asList(flag, otherFlag));
        fx.controller.selectFlag(otherFlag);
        assertNull(fx.request);
    }

    @Test
    public void shouldPreserveSavedProgressAcrossSmartCrossSiteFallbackAndNotOnNextEpisodeSwitch() {
        VodHistoryPolicyTest.InMemoryStore store = new VodHistoryPolicyTest.InMemoryStore(1);
        History siteAHistory = new History();
        siteAHistory.setKey("siteA@@@vodA@@@1");
        siteAHistory.setCid(1);
        siteAHistory.setVodName("庆余年");
        siteAHistory.setVodFlag("线路A");
        siteAHistory.setVodRemarks("第12集");
        siteAHistory.setEpisodeUrl("a-12");
        siteAHistory.setPosition(1_380_000L);
        siteAHistory.setDuration(2_700_000L);
        store.put(siteAHistory);

        Flag flagA = Flag.create("线路A");
        flagA.getEpisodes().add(Episode.create("第12集", "a-12"));
        com.fongmi.android.tv.bean.Vod vodA = vod("siteA", "vodA", "庆余年", flagA);

        Flag flagB = Flag.create("线路B");
        flagB.getEpisodes().add(Episode.create("Episode 1", "b-1"));
        flagB.getEpisodes().add(Episode.create("Episode 12", "b-12"));
        flagB.getEpisodes().add(Episode.create("Episode 13", "b-13"));
        com.fongmi.android.tv.bean.Vod vodB = vod("siteB", "vodB", "庆余年", flagB);

        FullFixture fx = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.SMART, "siteA@@@vodA@@@1", "siteA", "vodA", "庆余年");
        fx.controller.onDetailResult(Result.vod(vodA));
        assertEquals("a-12", fx.request.getId());
        fx.playerPosition = 1_440_000L;

        // SMART fallback from Site A to Site B (even with intermediate empty source) preserves live position 1_440_000L!
        com.fongmi.android.tv.bean.Vod emptySite = vod("siteEmpty", "vodEmpty", "庆余年");
        fx.controller.fallbackSource(emptySite);
        fx.controller.onDetailResult(Result.vod(emptySite));
        fx.controller.fallbackSource(vodB);
        fx.controller.onDetailResult(Result.vod(vodB));

        assertTrue(fx.request != null);
        assertEquals("b-12", fx.request.getId());
        assertEquals(1_440_000L, fx.state.getHistory().getPosition());
        assertEquals(2_700_000L, fx.state.getHistory().getDuration());
        assertEquals(1_440_000L, fx.controller.startPositionMs());

        // Cross-site advance to NEXT episode (Ep 13) must NOT carry Ep 12's 1_440_000L onto Ep 13.
        Flag flagC = Flag.create("线路C");
        flagC.getEpisodes().add(Episode.create("第13集", "c-13"));
        com.fongmi.android.tv.bean.Vod vodC = vod("siteC", "vodC", "庆余年", flagC);
        fx.state.setSources(Collections.singletonList(vodC));
        fx.state.setEpisodeTarget(com.fongmi.android.tv.source.EpisodeTarget.of(Episode.create("第13集", "b-13"), 1));
        fx.controller.fallbackSource(vodC);
        fx.controller.onDetailResult(Result.vod(vodC));

        assertEquals("c-13", fx.request.getId());
        assertEquals(C.TIME_UNSET, fx.state.getHistory().getPosition());
    }

    @Test
    public void shouldPersistLatestPositionOnBackgroundSaveWithoutOverwritingWithUnsetOrZero() {
        VodHistoryPolicyTest.InMemoryStore store = new VodHistoryPolicyTest.InMemoryStore(1);
        History existing = new History();
        existing.setKey("siteA@@@vod1@@@1");
        existing.setCid(1);
        existing.setVodName("Show");
        existing.setVodFlag("线路1");
        existing.setVodRemarks("第1集");
        existing.setEpisodeUrl("u-1");
        existing.setPosition(120_000L);
        existing.setDuration(2_400_000L);
        store.put(existing);

        FullFixture fx = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.LEGACY, "siteA@@@vod1@@@1", "siteA", "vod1", "Show");
        fx.state.setHistory(existing);

        // Background onStop flush saves updated position once with exit=false.
        fx.controller.saveHistory(false, 9_999L, 325_000L, 2_400_000L);
        assertEquals(1, store.saveCalls);
        assertEquals(1, store.playbackSavedCalls);
        assertEquals(false, store.lastSavedExit);
        assertEquals(0, store.refreshHistoryCalls);
        assertEquals(325_000L, store.find(1, "siteA@@@vod1@@@1").getPosition());

        // Calling saveHistory with C.TIME_UNSET or 0L (e.g. empty player / pre-seek) must preserve 325_000L.
        fx.controller.saveHistory(false, 10_000L, C.TIME_UNSET, C.TIME_UNSET);
        assertEquals(325_000L, store.find(1, "siteA@@@vod1@@@1").getPosition());
        fx.controller.saveHistory(false, 10_001L, 0L, 2_400_000L);
        assertEquals(325_000L, store.find(1, "siteA@@@vod1@@@1").getPosition());
    }

    @Test
    public void shouldNotLeakFallbackProgressOrMediaRefAcrossDifferentShowsSeasonsGeneratedLabelsOrFailedSwitches() {
        VodHistoryPolicyTest.InMemoryStore store = new VodHistoryPolicyTest.InMemoryStore(1);
        History showAHistory = new History();
        showAHistory.setKey("siteA@@@showA@@@1");
        showAHistory.setCid(1);
        showAHistory.setVodName("庆余年");
        showAHistory.setVodFlag("线路A");
        showAHistory.setVodRemarks("第12集");
        showAHistory.setEpisodeUrl("a-12");
        showAHistory.setMediaRef("tmdb:tv:101");
        showAHistory.setMediaSeason(1);
        showAHistory.setMediaEpisode(12);
        showAHistory.setPosition(1_380_000L);
        showAHistory.setDuration(2_700_000L);
        store.put(showAHistory);

        Flag flagA = Flag.create("线路A");
        flagA.getEpisodes().add(Episode.create("第12集", "a-12"));
        com.fongmi.android.tv.bean.Vod showA = vod("siteA", "showA", "庆余年", flagA);

        // 1. Manual switch to a DIFFERENT show ("三体") must NOT leak 1_380_000L or tmdb:tv:101.
        Flag flagOther = Flag.create("线路B");
        flagOther.getEpisodes().add(Episode.create("第12集", "b-12"));
        com.fongmi.android.tv.bean.Vod otherShow = vod("siteB", "showB", "三体", flagOther);

        FullFixture fx1 = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.SMART, "siteA@@@showA@@@1", "siteA", "showA", "庆余年");
        fx1.controller.onDetailResult(Result.vod(showA));
        fx1.controller.selectSource(otherShow);
        fx1.controller.onDetailResult(Result.vod(otherShow));
        assertEquals(C.TIME_UNSET, fx1.state.getHistory().getPosition());
        assertEquals("", fx1.state.getHistory().getMediaRef());

        // 2. Fallback to a DIFFERENT season ("庆余年2") must NOT leak Season 1's 1_380_000L onto Season 2.
        Flag flagS2 = Flag.create("线路S2");
        flagS2.getEpisodes().add(Episode.create("第12集", "s2-12"));
        com.fongmi.android.tv.bean.Vod season2 = vod("siteB", "showS2", "庆余年2", flagS2);

        FullFixture fx2 = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.SMART, "siteA@@@showA@@@1", "siteA", "showA", "庆余年");
        fx2.controller.onDetailResult(Result.vod(showA));
        fx2.controller.fallbackSource(season2);
        fx2.controller.onDetailResult(Result.vod(season2));
        assertEquals(C.TIME_UNSET, fx2.state.getHistory().getPosition());

        // 3. Mismatched non-empty mediaRef must block progress copy even with matching title.
        History foreignTargetHistory = new History();
        foreignTargetHistory.setKey("siteC@@@showC@@@1");
        foreignTargetHistory.setCid(1);
        foreignTargetHistory.setVodName("庆余年");
        foreignTargetHistory.setVodFlag("线路C");
        foreignTargetHistory.setVodRemarks("第01集");
        foreignTargetHistory.setMediaRef("tmdb:tv:999");
        store.put(foreignTargetHistory);
        Flag flagC = Flag.create("线路C");
        flagC.getEpisodes().add(Episode.create("第12集", "c-12"));
        com.fongmi.android.tv.bean.Vod showC = vod("siteC", "showC", "庆余年", flagC);

        FullFixture fx3 = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.SMART, "siteA@@@showA@@@1", "siteA", "showA", "庆余年");
        fx3.controller.onDetailResult(Result.vod(showA));
        fx3.controller.fallbackSource(showC);
        fx3.controller.onDetailResult(Result.vod(showC));
        assertEquals(C.TIME_UNSET, fx3.state.getHistory().getPosition());
        assertEquals("tmdb:tv:999", fx3.state.getHistory().getMediaRef());

        // 4. Generated-label episodes must NEVER copy progress across sites.
        History genHistory = new History();
        genHistory.setKey("siteG1@@@genA@@@1");
        genHistory.setCid(1);
        genHistory.setVodName("同源剧");
        genHistory.setVodFlag("线路1");
        genHistory.setVodRemarks("05");
        genHistory.setEpisodeUrl("g1-5");
        genHistory.setEpisodeLabelGenerated(true);
        genHistory.setPosition(600_000L);
        genHistory.setDuration(2_400_000L);
        store.put(genHistory);
        Episode gA5 = Episode.create("05", "g1-5");
        gA5.setGeneratedLabel(true);
        Flag flagGA = Flag.create("线路1");
        flagGA.getEpisodes().add(gA5);
        com.fongmi.android.tv.bean.Vod vodGA = vod("siteG1", "genA", "同源剧", flagGA);

        Episode gB5 = Episode.create("05", "g2-5");
        gB5.setGeneratedLabel(true);
        Flag flagGB = Flag.create("线路1");
        flagGB.getEpisodes().add(gB5);
        com.fongmi.android.tv.bean.Vod vodGB = vod("siteG2", "genB", "同源剧", flagGB);

        FullFixture fx4 = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.LEGACY, "siteG1@@@genA@@@1", "siteG1", "genA", "同源剧");
        fx4.controller.onDetailResult(Result.vod(vodGA));
        fx4.controller.selectSource(vodGB);
        fx4.controller.onDetailResult(Result.vod(vodGB));
        assertEquals(C.TIME_UNSET, fx4.state.getHistory().getPosition());

        // 5. Failed manual switch (empty flags) clears stale fallbackHistory so a later source cannot inherit it.
        com.fongmi.android.tv.bean.Vod emptyManual = vod("siteEmpty", "empty1", "庆余年");
        Flag flagD = Flag.create("线路D");
        flagD.getEpisodes().add(Episode.create("第12集", "d-12"));
        com.fongmi.android.tv.bean.Vod showD = vod("siteD", "showD", "庆余年", flagD);

        FullFixture fx5 = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.SMART, "siteA@@@showA@@@1", "siteA", "showA", "庆余年");
        fx5.controller.onDetailResult(Result.vod(showA));
        fx5.controller.selectSource(emptyManual);
        fx5.controller.onDetailResult(Result.vod(emptyManual));
        // Now manually switch to showD after emptyManual had no position.
        fx5.controller.selectSource(showD);
        fx5.controller.onDetailResult(Result.vod(showD));
        assertEquals(C.TIME_UNSET, fx5.state.getHistory().getPosition());
    }

    @Test
    public void shouldNotUseFindUniqueExactEpisodeWhenEpisodeTargetIsSetOrSeasonConflicts() {
        VodHistoryPolicyTest.InMemoryStore store = new VodHistoryPolicyTest.InMemoryStore(1);

        // Case A: Explicit episodeTarget set -> seamless() must NOT fall back to findUniqueExactEpisode using stale history.
        History historyA = new History();
        historyA.setKey("siteA@@@vodA@@@1");
        historyA.setCid(1);
        historyA.setVodName("Show");
        historyA.setVodFlag("线路1");
        historyA.setVodRemarks("[GroupA] Ep5");
        historyA.setEpisodeUrl("");
        historyA.setPosition(500_000L);
        historyA.setDuration(2_000_000L);
        store.put(historyA);

        Flag flag1 = Flag.create("线路1");
        flag1.getEpisodes().add(Episode.create("[GroupA] Ep5", "u-5"));
        flag1.getEpisodes().add(Episode.create("第1集", "u-1"));
        com.fongmi.android.tv.bean.Vod vodA = vod("siteA", "vodA", "Show", flag1);

        FullFixture fxA = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.LEGACY, "siteA@@@vodA@@@1", "siteA", "vodA", "Show");
        fxA.state.setMedia(vodA);
        fxA.state.setFlags(Collections.singletonList(flag1));
        fxA.state.setHistory(historyA);
        fxA.state.setEpisodeTarget(com.fongmi.android.tv.source.EpisodeTarget.coordinate(1, 13));
        fxA.state.setPlayingRequest(VodPlayRequest.create("siteA", flag1, Episode.create("第13集", "active-13")));
        fxA.controller.selectFlag(flag1);
        assertNull(fxA.request);

        // Case B: Season conflict -> saved history is Season 2 ("第05集"), loaded source is Season 1 ("庆余年").
        // findUniqueExactEpisode must reject Season 1's "第05集" and fall back cleanly to first episode with reset position.
        History historyS2 = new History();
        historyS2.setKey("siteA@@@vodS1@@@1");
        historyS2.setCid(1);
        historyS2.setVodName("庆余年");
        historyS2.setVodFlag("线路1");
        historyS2.setVodRemarks("第05集");
        historyS2.setEpisodeUrl("");
        historyS2.setMediaSeason(2);
        historyS2.setPosition(900_000L);
        historyS2.setDuration(2_700_000L);
        store.put(historyS2);

        Flag flagS1 = Flag.create("线路1");
        flagS1.getEpisodes().add(Episode.create("第01集", "s1-1"));
        flagS1.getEpisodes().add(Episode.create("第05集", "s1-5"));
        com.fongmi.android.tv.bean.Vod vodS1 = vod("siteA", "vodS1", "庆余年", flagS1);

        FullFixture fxB = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.LEGACY, "siteA@@@vodS1@@@1", "siteA", "vodS1", "庆余年");
        fxB.controller.onDetailResult(Result.vod(vodS1));
        assertTrue(fxB.request != null);
        assertEquals("s1-1", fxB.request.getId());
        assertEquals(C.TIME_UNSET, fxB.state.getHistory().getPosition());
    }

    @Test
    public void shouldAllowCrossSiteResumeWithOneSidedYearAndRejectConflictingYearSeasonOrEmptyTitle() {
        VodHistoryPolicyTest.InMemoryStore store = new VodHistoryPolicyTest.InMemoryStore(1);
        History siteAHistory = new History();
        siteAHistory.setKey("siteA@@@qynA@@@1");
        siteAHistory.setCid(1);
        siteAHistory.setVodName("庆余年");
        siteAHistory.setVodFlag("线路A");
        siteAHistory.setVodRemarks("第12集");
        siteAHistory.setEpisodeUrl("a-12");
        siteAHistory.setPosition(1_380_000L);
        siteAHistory.setDuration(2_700_000L);
        store.put(siteAHistory);

        com.fongmi.android.tv.bean.Vod vodA2019 = vod("siteA", "qynA", "庆余年", singleFlag("线路A", "第12集", "a-12"));
        vodA2019.setYear("2019");

        // 1. Manual switch: Site A has year="2019", Site B has year="" -> MUST preserve 1_380_000L.
        com.fongmi.android.tv.bean.Vod vodBNoYear = vod("siteB", "qynB", "庆余年", singleFlag("线路B", "第12集", "b-12"));
        vodBNoYear.setYear("");
        assertTrue(VodPlaybackController.isSameWork(vodA2019, vodBNoYear));

        FullFixture fxManual = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.SMART, "siteA@@@qynA@@@1", "siteA", "qynA", "庆余年");
        fxManual.controller.onDetailResult(Result.vod(vodA2019));
        fxManual.controller.selectSource(vodBNoYear);
        fxManual.controller.onDetailResult(Result.vod(vodBNoYear));
        assertEquals("b-12", fxManual.request.getId());
        assertEquals(1_380_000L, fxManual.state.getHistory().getPosition());
        assertEquals(2_700_000L, fxManual.state.getHistory().getDuration());

        // 2. Auto-fallback: Site A has year="2019", Site C has year="" -> MUST preserve 1_380_000L.
        com.fongmi.android.tv.bean.Vod vodA2019Auto = vod("siteA", "qynA", "庆余年", singleFlag("线路A", "第12集", "a-12"));
        vodA2019Auto.setYear("2019");
        com.fongmi.android.tv.bean.Vod vodCNoYear = vod("siteC", "qynC", "庆余年", singleFlag("线路C", "Episode 12", "c-12"));
        vodCNoYear.setYear("");

        FullFixture fxAuto = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.SMART, "siteA@@@qynA@@@1", "siteA", "qynA", "庆余年");
        fxAuto.controller.onDetailResult(Result.vod(vodA2019Auto));
        fxAuto.controller.fallbackSource(vodCNoYear);
        fxAuto.controller.onDetailResult(Result.vod(vodCNoYear));
        assertEquals("c-12", fxAuto.request.getId());
        assertEquals(1_380_000L, fxAuto.state.getHistory().getPosition());
        assertEquals(2_700_000L, fxAuto.state.getHistory().getDuration());

        // 3. Conflicting non-empty years ("2023" vs "2024") -> MUST reject progress copy.
        History site2023History = siteAHistory.copy();
        site2023History.setKey("siteY1@@@show2023@@@1");
        store.put(site2023History);
        com.fongmi.android.tv.bean.Vod vod2023 = vod("siteY1", "show2023", "庆余年", singleFlag("线路A", "第12集", "a-12"));
        vod2023.setYear("2023");
        com.fongmi.android.tv.bean.Vod vod2024 = vod("siteY2", "show2024", "庆余年", singleFlag("线路D", "第12集", "d-12"));
        vod2024.setYear("2024");
        assertEquals(false, VodPlaybackController.isSameWork(vod2023, vod2024));

        FullFixture fxYearConflict = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.SMART, "siteY1@@@show2023@@@1", "siteY1", "show2023", "庆余年");
        fxYearConflict.controller.onDetailResult(Result.vod(vod2023));
        fxYearConflict.controller.fallbackSource(vod2024);
        fxYearConflict.controller.onDetailResult(Result.vod(vod2024));
        assertEquals(C.TIME_UNSET, fxYearConflict.state.getHistory().getPosition());

        // 4. Conflicting seasons with MATCHING non-empty years ("2023" S1 vs "2023" S2) -> MUST reject progress copy.
        History s1History = siteAHistory.copy();
        s1History.setKey("siteS1@@@showS1@@@1");
        s1History.setVodName("庆余年 第一季");
        store.put(s1History);
        com.fongmi.android.tv.bean.Vod vodS1Year = vod("siteS1", "showS1", "庆余年 第一季", singleFlag("线路A", "第12集", "a-12"));
        vodS1Year.setYear("2023");
        com.fongmi.android.tv.bean.Vod vodS2Year = vod("siteS2", "showS2", "庆余年 第二季", singleFlag("线路E", "第12集", "e-12"));
        vodS2Year.setYear("2023");
        assertEquals(false, VodPlaybackController.isSameWork(vodS1Year, vodS2Year));

        FullFixture fxSeasonConflict = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.SMART, "siteS1@@@showS1@@@1", "siteS1", "showS1", "庆余年 第一季");
        fxSeasonConflict.controller.onDetailResult(Result.vod(vodS1Year));
        fxSeasonConflict.controller.fallbackSource(vodS2Year);
        fxSeasonConflict.controller.onDetailResult(Result.vod(vodS2Year));
        assertEquals(C.TIME_UNSET, fxSeasonConflict.state.getHistory().getPosition());

        // 5. Empty titles on both sides -> MUST reject progress copy.
        History emptyTitleHistory = siteAHistory.copy();
        emptyTitleHistory.setKey("siteE1@@@empty1@@@1");
        emptyTitleHistory.setVodName("");
        store.put(emptyTitleHistory);
        com.fongmi.android.tv.bean.Vod vodEmptyA = vod("siteE1", "empty1", "", singleFlag("线路A", "第12集", "a-12"));
        com.fongmi.android.tv.bean.Vod vodEmptyB = vod("siteE2", "empty2", "", singleFlag("线路F", "第12集", "f-12"));
        assertEquals(false, VodPlaybackController.isSameWork(vodEmptyA, vodEmptyB));
        assertEquals(false, VodPlaybackController.isSameWorkIdentity(
                com.fongmi.android.tv.source.MediaMatcher.identity(""),
                com.fongmi.android.tv.source.MediaMatcher.identity("")));

        FullFixture fxEmptyTitle = new FullFixture(store, com.fongmi.android.tv.source.SourceSelectionMode.SMART, "siteE1@@@empty1@@@1", "siteE1", "empty1", "");
        fxEmptyTitle.controller.onDetailResult(Result.vod(vodEmptyA));
        fxEmptyTitle.controller.fallbackSource(vodEmptyB);
        fxEmptyTitle.controller.onDetailResult(Result.vod(vodEmptyB));
        assertEquals(C.TIME_UNSET, fxEmptyTitle.state.getHistory().getPosition());
    }

    private static Flag singleFlag(String flagName, String episodeName, String episodeUrl) {
        Flag flag = Flag.create(flagName);
        flag.getEpisodes().add(Episode.create(episodeName, episodeUrl));
        return flag;
    }

    private static com.fongmi.android.tv.bean.Vod vod(String siteKey, String id, String name, Flag... flags) {
        com.fongmi.android.tv.bean.Vod item = new com.fongmi.android.tv.bean.Vod();
        item.setSite(com.fongmi.android.tv.bean.Site.get(siteKey, siteKey));
        item.setId(id);
        item.setName(name);
        item.setPic("https://example.com/poster.jpg");
        item.setFlags(java.util.Arrays.asList(flags));
        return item;
    }

    private static final class FullFixture {
        final VodPlaybackState state = new VodPlaybackState();
        final VodPlaybackController controller;
        String historyKey;
        String vodKey;
        String vodId;
        String vodName;
        long playerPosition;
        VodPlayRequest request;

        FullFixture(VodHistoryPolicyTest.InMemoryStore store, com.fongmi.android.tv.source.SourceSelectionMode mode,
                    String historyKey, String vodKey, String vodId, String vodName) {
            this.historyKey = historyKey;
            this.vodKey = vodKey;
            this.vodId = vodId;
            this.vodName = vodName;
            VodPlaybackHost host = (VodPlaybackHost) Proxy.newProxyInstance(
                    VodPlaybackHost.class.getClassLoader(), new Class[]{VodPlaybackHost.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "getHistoryKey": return this.historyKey;
                            case "getVodKey": return this.vodKey;
                            case "getVodId": return this.vodId;
                            case "getVodName": return this.vodName;
                            case "getVodPic": return "https://example.com/poster.jpg";
                            case "getPlayerPosition": return this.playerPosition;
                            case "prepareSource":
                                com.fongmi.android.tv.bean.Vod next = (com.fongmi.android.tv.bean.Vod) args[0];
                                this.vodKey = next.getSiteKey();
                                this.vodId = next.getId();
                                this.vodName = next.getName();
                                this.historyKey = next.getSiteKey() + "@@@" + next.getId() + "@@@" + store.cid;
                                return null;
                            case "requestPlayer":
                                this.request = (VodPlayRequest) args[0];
                                return null;
                            case "getSourceCandidates":
                                return Collections.emptyList();
                        }
                        if (method.getReturnType() == String.class) return "";
                        if (method.getReturnType() == boolean.class) return false;
                        if (method.getReturnType() == long.class) return 0L;
                        if (method.getReturnType() == int.class) return 0;
                        return null;
                    });
            this.controller = new VodPlaybackController(
                    host,
                    state,
                    new VodHistoryPolicy(store),
                    () -> mode,
                    new com.fongmi.android.tv.source.SourceReliabilityStore(Collections.emptyMap())
            );
        }
    }

    private static Player.PositionInfo position(long positionMs) {
        return new Player.PositionInfo(null, 0, MEDIA_ITEM, null, 0, positionMs, positionMs, C.INDEX_UNSET, C.INDEX_UNSET);
    }

    private static Result sourceResult(String episode) {
        // Supply valid empty presentation fields instead of relying on mockable TextUtils null handling.
        Result result = new Gson().fromJson("{\"desc\":\"\",\"artwork\":\"\",\"playUrl\":\"\",\"flag\":\"\"}", Result.class);
        result.setUrl("https://example.com/" + episode + ".mp4");
        result.setPosition(42_345L);
        return result;
    }

    private static final class Fixture {
        final History history = new History() {
            // Controller tests verify playback actions, without scheduling Room writes.
            @Override public boolean canSave() { return false; }
        };
        final List<String> calls = new ArrayList<>();
        final List<Long> replayPositions = new ArrayList<>();
        final List<Long> startPositions = new ArrayList<>();
        final Episode firstEpisode = Episode.create("Episode 1", "episode-1");
        final Episode secondEpisode = Episode.create("Episode 2", "episode-2");
        final Flag flag = Flag.create("line");
        final VodPlaybackState state = new VodPlaybackState();
        final VodPlaybackController controller;
        long playerPosition;
        long positionAtStop;
        long positionAtRequest;
        boolean timeshift;
        boolean playerEmpty;
        boolean playerIdle;
        boolean repeatOne;
        boolean canSeek = true;
        String vodPlayId = "";
        Integer seasonAtRenderEpisode;
        Integer episodeAtRenderEpisode;
        VodPlayRequest request;

        Fixture() {
            history.setVodRemarks("Episode 1");
            history.setEpisodeUrl("episode-1");
            history.setOpening(C.TIME_UNSET);
            history.setPosition(12_000);
            // No duration has arrived, so refresh must retain progress without a database write.
            history.setDuration(C.TIME_UNSET);
            flag.getEpisodes().add(firstEpisode);
            flag.getEpisodes().add(secondEpisode);
            flag.toggle(true, flag.getEpisodes().get(0));
            state.setHistory(history);
            state.setFlags(Collections.singletonList(flag));
            VodPlaybackHost host = (VodPlaybackHost) Proxy.newProxyInstance(
                    VodPlaybackHost.class.getClassLoader(), new Class[]{VodPlaybackHost.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "getVodPlayId": return vodPlayId;
                            case "clearVodPlayId":
                                vodPlayId = "";
                                return null;
                            case "renderEpisodeSelection":
                                seasonAtRenderEpisode = history.getMediaSeason();
                                episodeAtRenderEpisode = history.getMediaEpisode();
                                return null;
                            case "isPlayerEmpty": return playerEmpty;
                            case "isIdle": return playerIdle;
                            case "resetPlaybackForError":
                                // PlaybackReset stops the player but keeps the resolved URL.
                                playerIdle = true;
                                return null;
                            case "isTimeshiftPlayback": return timeshift;
                            case "isRepeatOne": return repeatOne;
                            case "canSkipCommunitySegment": return canSeek;
                            case "startPlayback":
                                startPositions.add((Long) args[2]);
                                return null;
                            case "replay":
                                calls.add("replay");
                                replayPositions.add((Long) args[0]);
                                playerPosition = (long) args[0];
                                return null;
                            case "getPlayerPosition":
                                calls.add("position");
                                return playerPosition;
                            case "stopPlaybackForRefresh":
                                calls.add("stop");
                                positionAtStop = history.getPosition();
                                playerPosition = 0;
                                return null;
                            case "requestPlayer":
                                calls.add("request");
                                positionAtRequest = history.getPosition();
                                request = (VodPlayRequest) args[0];
                                return null;
                        }
                        if (method.getReturnType() == String.class) return "";
                        if (method.getReturnType() == boolean.class) return false;
                        return null;
                    });
            controller = new VodPlaybackController(host, state);
        }

        Fixture withEnding(boolean repeat) {
            repeatOne = repeat;
            history.setDuration(DURATION_MS);
            controller.setOpening(10_000);
            controller.setEnding(60_000);
            return this;
        }

        Fixture playing() {
            state.setPlayingRequest(VodPlayRequest.create("", flag, firstEpisode));
            return this;
        }

        void tick(long position) {
            playerPosition = position;
            controller.onTimeChanged(0, position, DURATION_MS);
        }

        void applyPlayerResult(Result result) throws Exception {
            applyPlayerResult(result, request);
        }

        void applyPlayerResult(Result result, VodPlayRequest acceptedRequest) throws Exception {
            // Android's mockable TextUtils.equals rejects all onPlayerResult matches in plain JVM tests.
            // Exercise the actual accepted-result path using the request captured by this host.
            Method method = VodPlaybackController.class.getDeclaredMethod("applyPlayerResult", Result.class, VodPlayRequest.class);
            method.setAccessible(true);
            method.invoke(controller, result, acceptedRequest);
        }
    }
}
