package com.fongmi.android.tv.playback.vod;

import androidx.media3.common.C;

import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.History;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.TimeUnit;
import java.lang.reflect.Method;

public class VodHistoryPolicyTest {

    @Test
    public void shouldPreserveProgressOnlyForTheSameExplicitIdAndKeepGeneratedLabels() {
        History history = new History();
        history.setVodRemarks("old title");
        history.setEpisodeUrl("selected-id");
        history.setPosition(240_000);
        history.setDuration(1_800_000);
        Episode selected = Episode.create("04", "selected-id");
        selected.setGeneratedLabel(true);
        VodHistoryPolicy policy = new VodHistoryPolicy();

        policy.updateEpisode(history, new Flag("new-line"), selected, true);

        assertEquals(240_000, history.getPosition());
        assertEquals(1_800_000, history.getDuration());
        assertTrue(history.isEpisodeLabelGenerated());
        policy.updateEpisode(history, new Flag("new-line"), Episode.create("04", "different-id"), true);
        assertEquals(C.TIME_UNSET, history.getPosition());
        assertEquals(C.TIME_UNSET, history.getDuration());
        assertFalse(history.isEpisodeLabelGenerated());
    }

    @Test
    public void shouldPreferIncomingHistoryForTheSameVideoAcrossReceiverConfigurations() {
        History incoming = new History();
        incoming.setKey("site@@@video@@@1");
        History current = new History();
        current.setKey("site@@@video@@@2");

        assertSame(incoming, VodHistoryPolicy.preferredHistory("site@@@video@@@2", incoming, current));
        assertSame(current, VodHistoryPolicy.preferredHistory("site@@@video@@@2", null, current));
    }

    @Test
    public void shouldRejectIncomingHistoryForAnotherSiteOrVideoAndReuseOnlyAnExactCurrentKey() {
        History incoming = new History();
        incoming.setKey("other@@@video@@@1");
        History current = new History();
        current.setKey("site@@@video@@@2");

        assertSame(current, VodHistoryPolicy.preferredHistory("site@@@video@@@2", incoming, current));
        incoming.setKey("site@@@other-video@@@1");
        assertSame(current, VodHistoryPolicy.preferredHistory("site@@@video@@@2", incoming, current));
        current.setKey("site@@@video@@@1");
        assertNull(VodHistoryPolicy.preferredHistory("site@@@video@@@2", incoming, current));
        incoming.setKey(null);
        assertNull(VodHistoryPolicy.preferredHistory("site@@@video@@@2", incoming, null));
    }

    @Test
    public void shouldKeepLocalProgressWhenSourceReportsAnotherPosition() {
        History history = new History();
        history.setPosition(240_000);
        history.setDuration(1_800_000);

        assertNull(new VodHistoryPolicy().acceptedResultPosition(history, 0L));
        assertEquals(240_000, history.getPosition());
    }

    @Test
    public void shouldAcceptSourcePositionWhenLocalProgressIsMissing() {
        History history = new History();
        history.setPosition(-1);
        history.setDuration(1_800_000);

        assertEquals(Long.valueOf(90_000), new VodHistoryPolicy().acceptedResultPosition(history, 90_000L));
    }

    @Test
    public void shouldRejectInvalidOrOutOfRangeSourcePosition() {
        History history = new History();
        history.setPosition(-1);
        history.setDuration(1_800_000);
        VodHistoryPolicy policy = new VodHistoryPolicy();

        assertNull(policy.acceptedResultPosition(history, -1L));
        assertNull(policy.acceptedResultPosition(history, 1_800_000L));
        assertNull(policy.acceptedResultPosition(history, null));
    }

    @Test
    public void shouldAcceptZeroSourcePositionForFreshHistory() {
        History history = new History();
        history.setPosition(-1);

        assertEquals(Long.valueOf(0), new VodHistoryPolicy().acceptedResultPosition(history, 0L));
    }

    @Test
    public void shouldTreatNegativeHistoryPositionAsUnset() {
        History history = new History();
        history.setOpening(-1);
        history.setPosition(-1);

        assertEquals(C.TIME_UNSET, new VodHistoryPolicy().startPositionMs(history));
    }

    @Test
    public void shouldRejectImplausibleSourcePositionWhenDurationIsUnknown() {
        History history = new History();
        history.setPosition(-1);

        assertNull(new VodHistoryPolicy().acceptedResultPosition(history, TimeUnit.DAYS.toMillis(1)));
    }

    @Test
    public void shouldClearPreviousEpisodeDurationWhenEpisodeChanges() {
        History history = new History();
        history.setVodRemarks("Episode 1");
        history.setEpisodeUrl("episode-1");
        history.setPosition(240_000);
        history.setDuration(1_800_000);

        new VodHistoryPolicy().updateEpisode(history, Flag.create("line"), Episode.create("Episode 2", "episode-2"));

        assertEquals(C.TIME_UNSET, history.getPosition());
        assertEquals(C.TIME_UNSET, history.getDuration());
    }

    @Test
    public void shouldCarryGeneratedLabelProvenanceIntoTheRestoredEpisode() {
        History history = new History();
        Episode generated = Episode.create("03", "third-file");
        generated.setGeneratedLabel(true);
        VodHistoryPolicy policy = new VodHistoryPolicy();

        policy.updateEpisode(history, Flag.create("line"), generated);

        assertTrue(history.isEpisodeLabelGenerated());
        assertTrue(history.getEpisode().isGeneratedLabel());
        assertEquals(-1, history.getEpisode().getNumber());
        assertEquals("third-file", history.getEpisode().getUrl());

        policy.updateEpisode(history, Flag.create("line"), Episode.create("第3集", "known-episode"));

        assertFalse(history.isEpisodeLabelGenerated());
        assertEquals(3, history.getEpisode().getNumber());
    }

    @Test
    public void shouldKeepEpisodeProvenanceAttachedToItsOwnHistoryWhenMergingOffsets() throws Exception {
        History otherSource = new History();
        otherSource.setEpisodeLabelGenerated(true);
        otherSource.setVodRemarks("03");
        otherSource.setEpisodeUrl("generated-file");
        otherSource.setOpening(45_000);
        otherSource.setOpeningSource("manual");
        History current = new History();
        current.setVodRemarks("第3集");
        current.setEpisodeUrl("known-episode");
        Method copy = History.class.getDeclaredMethod("copyTo", History.class);
        copy.setAccessible(true);

        copy.invoke(otherSource, current);

        assertFalse(current.isEpisodeLabelGenerated());
        assertEquals("known-episode", current.getEpisodeUrl());
        assertEquals(45_000, current.getOpening());

        current.setEpisodeLabelGenerated(true);
        otherSource.setEpisodeLabelGenerated(false);
        copy.invoke(otherSource, current);
        assertTrue(current.isEpisodeLabelGenerated());
    }

    @Test
    public void shouldRemoveLegacyAiOffsetsBeforeStartingWithoutLosingProgress() {
        History history = new History();
        history.setOpening(90_000);
        history.setOpeningSource("ai:old-episode");
        history.setEnding(120_000);
        history.setEndingSource("AI");
        history.setPosition(25_000);

        assertEquals(25_000, new VodHistoryPolicy().startPositionMs(history));
        assertEquals(C.TIME_UNSET, history.getOpening());
        assertEquals(C.TIME_UNSET, history.getEnding());
        assertEquals("unknown", history.getOpeningSource());
    }

    @Test
    public void shouldPreserveManualAndImportedOffsetsWhileRemovingLegacyAi() {
        History history = new History();
        history.setOpening(90_000);
        history.setOpeningSource("manual");
        history.setEnding(120_000);
        history.setEndingSource("unknown");

        assertEquals(90_000, new VodHistoryPolicy().startPositionMs(history));
        assertEquals(120_000, history.getEnding());
    }

    @Test
    public void shouldNotRestoreLegacyOffsetsWhenMergingAnotherSource() throws Exception {
        History archivedSource = new History();
        archivedSource.setOpening(90_000);
        archivedSource.setOpeningSource("ai:previous-source");
        archivedSource.setEnding(120_000);
        archivedSource.setEndingSource("ai");
        History current = new History();
        current.setPosition(25_000);
        Method copy = History.class.getDeclaredMethod("copyTo", History.class);
        copy.setAccessible(true);
        copy.invoke(archivedSource, current);

        assertEquals(C.TIME_UNSET, current.getOpening());
        assertEquals(C.TIME_UNSET, current.getEnding());
        assertEquals(25_000, new VodHistoryPolicy().startPositionMs(current));

        archivedSource.setOpening(70_000);
        archivedSource.setOpeningSource("manual");
        copy.invoke(archivedSource, current);
        assertEquals(70_000, current.getOpening());
        assertEquals("manual", current.getOpeningSource());
    }

    @Test
    public void shouldCarryManualZeroToAnotherSourceAndPreserveTheCurrentManualChoice() throws Exception {
        History source = new History();
        source.setOpening(0);
        source.setOpeningSource("manual");
        source.setEnding(0);
        source.setEndingSource("manual");
        History current = new History();
        Method copy = History.class.getDeclaredMethod("copyTo", History.class);
        copy.setAccessible(true);
        copy.invoke(source, current);
        assertEquals(0, current.getOpening());
        assertEquals(0, current.getEnding());
        assertEquals("manual", current.getOpeningSource());
        assertEquals("manual", current.getEndingSource());

        source.setOpening(70_000);
        source.setEnding(90_000);
        copy.invoke(source, current);
        assertEquals(0, current.getOpening());
        assertEquals(0, current.getEnding());
        current.setOpening(50_000);
        copy.invoke(source, current);
        assertEquals(50_000, current.getOpening());
    }

    @Test
    public void shouldFallbackToNewestLegacyPollutedKeyAndDeleteStaleRowsOnSave() {
        InMemoryStore store = new InMemoryStore(1);
        History olderBare = new History();
        olderBare.setKey("siteA@@@vod123");
        olderBare.setCid(1);
        olderBare.setVodName("庆余年");
        olderBare.setVodFlag("夸克");
        olderBare.setVodRemarks("第03集");
        olderBare.setPosition(300_000L);
        olderBare.setDuration(2_700_000L);
        olderBare.setCreateTime(1_000L);
        store.put(olderBare);

        History newerPolluted = new History();
        newerPolluted.setKey("siteA@@@vod123@@@2");
        newerPolluted.setCid(1);
        newerPolluted.setVodName("庆余年");
        newerPolluted.setVodFlag("夸克");
        newerPolluted.setVodRemarks("第12集");
        newerPolluted.setPosition(1_380_000L);
        newerPolluted.setDuration(2_700_000L);
        newerPolluted.setCreateTime(3_000L);
        store.put(newerPolluted);

        History unrelated = new History();
        unrelated.setKey("siteA@@@other@@@2");
        unrelated.setCid(1);
        unrelated.setVodName("其他剧");
        unrelated.setCreateTime(4_000L);
        store.put(unrelated);

        com.fongmi.android.tv.bean.Vod vod = new com.fongmi.android.tv.bean.Vod();
        vod.setName("庆余年");

        VodHistoryPolicy policy = new VodHistoryPolicy(store);
        History migrated = policy.findOrCreate("siteA@@@vod123@@@1", "", vod);

        assertEquals("siteA@@@vod123@@@1", migrated.getKey());
        assertEquals(1, migrated.getCid());
        assertEquals("第12集", migrated.getVodRemarks());
        assertEquals(1_380_000L, migrated.getPosition());
        assertEquals(2_700_000L, migrated.getDuration());
        // Stale rows are kept until a save/sync actually commits the migrated key.
        assertTrue(store.contains(1, "siteA@@@vod123@@@2"));
        assertTrue(store.contains(1, "siteA@@@vod123"));

        policy.save(migrated, false);

        assertTrue(store.contains(1, "siteA@@@vod123@@@1"));
        assertEquals(1_380_000L, store.find(1, "siteA@@@vod123@@@1").getPosition());
        assertFalse(store.contains(1, "siteA@@@vod123@@@2"));
        assertFalse(store.contains(1, "siteA@@@vod123"));
        assertTrue(store.contains(1, "siteA@@@other@@@2"));
        assertEquals(1, store.playbackSavedCalls);
        assertFalse(store.lastSavedExit);
        assertEquals(0, store.refreshHistoryCalls);
    }

    @Test
    public void shouldReturnExactKeyWithoutScanningLegacyRowsAndCleanUpOnSync() {
        InMemoryStore store = new InMemoryStore(1);
        History exact = new History();
        exact.setKey("siteA@@@vod123@@@1");
        exact.setCid(1);
        exact.setVodRemarks("第08集");
        exact.setPosition(600_000L);
        exact.setDuration(2_400_000L);
        store.put(exact);

        com.fongmi.android.tv.bean.Vod vod = new com.fongmi.android.tv.bean.Vod();
        vod.setName("Show");
        VodHistoryPolicy policy = new VodHistoryPolicy(store);
        History found = policy.findOrCreate("siteA@@@vod123@@@1", "", vod);

        assertEquals("第08集", found.getVodRemarks());
        assertEquals(0, store.findAllCalls);

        // Now verify sync() also deletes stale migrated keys.
        History legacy = new History();
        legacy.setKey("siteB@@@vod999@@@5");
        legacy.setCid(1);
        legacy.setVodRemarks("第04集");
        legacy.setPosition(120_000L);
        legacy.setDuration(2_400_000L);
        store.put(legacy);

        History migrated = policy.findOrCreate("siteB@@@vod999@@@1", "", vod);
        policy.sync(migrated);
        assertTrue(store.contains(1, "siteB@@@vod999@@@1"));
        assertFalse(store.contains(1, "siteB@@@vod999@@@5"));
        assertEquals(1, store.progressTickCalls);
    }

    @Test
    public void shouldMatchEpisodesSemanticallyAndApplyTimeWithoutSyncing() {
        InMemoryStore store = new InMemoryStore(1);
        VodHistoryPolicy policy = new VodHistoryPolicy(store);
        History history = new History();
        history.setVodRemarks("第12集");
        history.setEpisodeUrl("");
        history.setPosition(900_000L);
        history.setDuration(2_700_000L);

        assertTrue(VodHistoryPolicy.matchesEpisode(history, Episode.create("Episode 12", "u-12"), false, 1));
        assertFalse(VodHistoryPolicy.matchesEpisode(history, Episode.create("Episode 1", "u-1"), false, 1));

        policy.applyTime(history, 9_999L, 950_000L, 2_700_000L);
        assertEquals(9_999L, history.getCreateTime());
        assertEquals(950_000L, history.getPosition());
        assertEquals(2_700_000L, history.getDuration());
        assertEquals(0, store.saveCalls);
        assertEquals(0, store.progressTickCalls);
    }

    @Test
    public void shouldGuardEmptyNamesSeasonConflictsAndGeneratedLabelsInMatchesEpisode() {
        // Empty vodRemarks / empty episode name must never match.
        History emptyHistory = new History();
        emptyHistory.setVodRemarks("");
        assertFalse(VodHistoryPolicy.matchesEpisode(emptyHistory, Episode.create("", "u-empty"), false, 1));

        // Exact-name match must NOT bypass multi-season conflicts.
        History season2History = new History();
        season2History.setMediaSeason(2);
        season2History.setVodRemarks("第05集");
        assertFalse(VodHistoryPolicy.matchesEpisode(season2History, Episode.create("第05集", "s1-5"), false, 1));
        assertTrue(VodHistoryPolicy.matchesEpisode(season2History, Episode.create("第05集", "s2-5"), false, 2));

        // Implicit source season mismatch must also be rejected before exact-name match.
        History implicitSeason2 = new History();
        implicitSeason2.setVodRemarks("第05集");
        assertFalse(VodHistoryPolicy.matchesEpisode(implicitSeason2, Episode.create("第05集", "s1-5"), false, 1, 2, true));
        assertTrue(VodHistoryPolicy.matchesEpisode(implicitSeason2, Episode.create("第05集", "s2-5"), false, 2, 2, true));

        // Cross-site (allowGeneratedNameMatch=false) rejects bare episode on mixed-season catalogue (sourceSeason=null)
        // when savedSeason is known, while same-source (allowGeneratedNameMatch=true) allows exact-name match.
        assertFalse(VodHistoryPolicy.matchesEpisode(season2History, Episode.create("第05集", "mixed-5"), false, null, 2, false));
        assertTrue(VodHistoryPolicy.matchesEpisode(season2History, Episode.create("第05集", "mixed-5"), false, null, 2, true));

        // Generated labels match only on same-source when both are generated, never cross-site or mixed generated/parsed.
        History genHistory = new History();
        genHistory.setVodRemarks("05");
        genHistory.setEpisodeLabelGenerated(true);
        Episode genEpisode = Episode.create("05", "g-5");
        genEpisode.setGeneratedLabel(true);
        Episode parsedEpisode = Episode.create("05", "p-5");

        assertTrue(VodHistoryPolicy.matchesEpisode(genHistory, genEpisode, false, 1, 1, true));
        assertFalse(VodHistoryPolicy.matchesEpisode(genHistory, genEpisode, false, 1, 1, false));
        assertFalse(VodHistoryPolicy.matchesEpisode(genHistory, parsedEpisode, false, 1, 1, true));
    }

    static final class InMemoryStore implements VodHistoryPolicy.Store {
        final int cid;
        boolean incognito;
        final java.util.Map<String, History> rows = new java.util.LinkedHashMap<>();
        int findAllCalls;
        int saveCalls;
        int playbackSavedCalls;
        boolean lastSavedExit;
        int progressTickCalls;
        int refreshHistoryCalls;

        InMemoryStore(int cid) {
            this.cid = cid;
        }

        private static String mapKey(int cid, String key) {
            return cid + "\0" + key;
        }

        void put(History history) {
            rows.put(mapKey(history.getCid(), history.getKey()), history.copy());
        }

        boolean contains(int cid, String key) {
            return rows.containsKey(mapKey(cid, key));
        }

        @Override public int currentCid() { return cid; }
        @Override public boolean isIncognito() { return incognito; }
        @Override public History find(int cid, String key) {
            History found = rows.get(mapKey(cid, key));
            return found == null ? null : found.copy();
        }
        @Override public java.util.List<History> findAll(int cid) {
            findAllCalls++;
            java.util.List<History> list = new java.util.ArrayList<>();
            for (History row : rows.values()) {
                if (row.getCid() == cid) list.add(row.copy());
            }
            return list;
        }
        @Override public void save(History history, boolean merge) {
            saveCalls++;
            rows.put(mapKey(history.getCid(), history.getKey()), history.copy());
        }
        @Override public void delete(int cid, String key) { rows.remove(mapKey(cid, key)); }
        @Override public void onPlaybackSaved(boolean exit) { playbackSavedCalls++; lastSavedExit = exit; }
        @Override public void onPlaybackProgressTick() { progressTickCalls++; }
        @Override public void refreshHistory() { refreshHistoryCalls++; }
        @Override public void execute(Runnable action) { action.run(); }
        @Override public void findEpisode(History history, java.util.List<Flag> flags) {
            if (flags == null || flags.isEmpty()) return;
            history.setVodFlag(flags.get(0).getFlag());
            if (!flags.get(0).getEpisodes().isEmpty()) {
                Episode first = flags.get(0).getEpisodes().get(0);
                history.setVodRemarks(first.getName());
                history.setEpisodeUrl(first.getUrl());
                history.setEpisodeLabelGenerated(first.isGeneratedLabel());
            }
        }
    }
}
