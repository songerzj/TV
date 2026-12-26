package com.fongmi.android.tv.playback.vod;

import androidx.media3.common.C;

import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.db.AppDatabase;
import com.fongmi.android.tv.event.RefreshEvent;
import com.fongmi.android.tv.player.skip.LegacySkipMigration;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.source.EpisodeTarget;
import com.fongmi.android.tv.sync.lan.LanHistoryMapper;
import com.fongmi.android.tv.sync.lan.LanSyncManager;
import com.fongmi.android.tv.utils.Task;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public class VodHistoryPolicy {

    private static final long MAX_UNKNOWN_DURATION_POSITION_MS = TimeUnit.DAYS.toMillis(1);

    interface Store {
        int currentCid();
        boolean isIncognito();
        History find(int cid, String key);
        List<History> findAll(int cid);
        void save(History history, boolean merge);
        void delete(int cid, String key);
        void onPlaybackSaved(boolean exit);
        void onPlaybackProgressTick();
        void refreshHistory();
        void execute(Runnable action);
        default void findEpisode(History history, List<Flag> flags) {
            history.findEpisode(flags);
        }
    }

    private static final Store ROOM_STORE = new Store() {
        @Override public int currentCid() { return VodConfig.getCid(); }
        @Override public boolean isIncognito() { return Setting.isIncognito(); }
        @Override public History find(int cid, String key) { return AppDatabase.get().getHistoryDao().find(cid, key); }
        @Override public List<History> findAll(int cid) { return History.getAll(cid); }
        @Override public void save(History history, boolean merge) {
            if (merge) history.merge().save();
            else history.save();
        }
        @Override public void delete(int cid, String key) { AppDatabase.get().getHistoryDao().delete(cid, key); }
        @Override public void onPlaybackSaved(boolean exit) { LanSyncManager.get().onPlaybackSaved(exit); }
        @Override public void onPlaybackProgressTick() { LanSyncManager.get().onPlaybackProgressTick(); }
        @Override public void refreshHistory() { RefreshEvent.history(); }
        @Override public void execute(Runnable action) { Task.execute(action); }
    };

    private final Store store;
    private final Map<String, Set<String>> pendingLegacyDeletes = new ConcurrentHashMap<>();

    public VodHistoryPolicy() {
        this(ROOM_STORE);
    }

    VodHistoryPolicy(Store store) {
        this.store = store;
    }

    public History findOrCreate(String key, String mark, Vod item) {
        return findOrCreate(key, mark, item, null);
    }

    public History findOrCreate(String key, String mark, Vod item, History preferred) {
        int cid = store.currentCid();
        History history;
        if (matchesVideo(key, preferred)) {
            history = preferred.copy();
            if (preferred.getKey() != null && !key.equals(preferred.getKey())) {
                recordLegacyDeletes(cid, key, Collections.singletonList(preferred.getKey()));
            }
        } else {
            history = store.find(cid, key);
            if (history == null) {
                List<History> rows = store.findAll(cid);
                History legacy = History.findCanonicalMatch(key, rows);
                if (legacy != null) {
                    history = legacy.copy();
                    recordLegacyDeletes(cid, key, History.findStaleCanonicalKeys(key, rows));
                }
            }
        }
        history = history == null ? create(key, cid, item) : history;
        history.setKey(key);
        history.setCid(cid);
        LegacySkipMigration.clearBoundaries(history);
        if (mark != null && !mark.isEmpty()) {
            if (!mark.equals(history.getVodRemarks())) history.setEpisodeLabelGenerated(false);
            history.setVodRemarks(mark);
        }
        if (store.isIncognito()) {
            pendingLegacyDeletes.remove(deleteBucketKey(cid, key));
            if (history.getKey().equals(key)) store.delete(cid, key);
        }
        history.setVodName(item.getName());
        return history;
    }

    static History preferredHistory(String key, History incoming, History current) {
        if (key == null) return null;
        if (matchesVideo(key, incoming)) return incoming;
        return current != null && key.equals(current.getKey()) ? current : null;
    }

    private static boolean matchesVideo(String key, History history) {
        if (history == null || key == null || history.getKey() == null) return false;
        if (key.equals(history.getKey())) return true;
        if (!History.hasCanonicalVideoIdentity(key) || !History.hasCanonicalVideoIdentity(history.getKey())) return false;
        return LanHistoryMapper.canonicalKey(key).equals(LanHistoryMapper.canonicalKey(history.getKey()));
    }

    private History create(String key, int cid, Vod item) {
        History history = new History();
        history.setKey(key);
        history.setCid(cid);
        history.setVodName(item.getName());
        store.findEpisode(history, item.getFlags());
        return history;
    }

    public void save(History history) {
        save(history, false);
    }

    public void save(History history, boolean exit) {
        if (history != null && history.canSave() && !store.isIncognito()) {
            Set<String> staleKeys = takeLegacyDeletes(history.getCid(), history.getKey());
            store.execute(() -> {
                store.save(history, true);
                deleteStaleKeys(history.getCid(), history.getKey(), staleKeys);
                store.onPlaybackSaved(exit);
                if (exit) store.refreshHistory();
            });
        }
    }

    public void sync(History history) {
        if (history != null && !store.isIncognito()) {
            Set<String> staleKeys = takeLegacyDeletes(history.getCid(), history.getKey());
            store.execute(() -> {
                store.save(history, false);
                deleteStaleKeys(history.getCid(), history.getKey(), staleKeys);
                store.onPlaybackProgressTick();
            });
        }
    }

    public static boolean matchesEpisode(History history, Episode episode, boolean matchId, Integer sourceSeason) {
        return matchesEpisode(history, episode, matchId, sourceSeason, sourceSeason, true);
    }

    public static boolean matchesEpisode(History history, Episode episode, boolean matchId, Integer sourceSeason, Integer savedSourceSeason) {
        return matchesEpisode(history, episode, matchId, sourceSeason, savedSourceSeason, true);
    }

    public static boolean matchesEpisode(History history, Episode episode, boolean matchId, Integer sourceSeason,
                                         Integer savedSourceSeason, boolean allowGeneratedNameMatch) {
        if (history == null || episode == null) return false;
        if (matchId) return episode.getUrl().equals(history.getEpisodeUrl());
        if (history.getVodRemarks().isEmpty() || episode.getName().isEmpty()) return false;
        boolean generated = history.isEpisodeLabelGenerated() || episode.isGeneratedLabel();
        if (generated && !allowGeneratedNameMatch) return false;
        Integer savedLabelSeason = history.isEpisodeLabelGenerated() ? null : history.getEpisode().getLabel().season();
        Integer savedSeason = history.getMediaSeason() != null
                ? history.getMediaSeason()
                : (savedLabelSeason != null ? savedLabelSeason : savedSourceSeason);
        Integer episodeLabelSeason = episode.isGeneratedLabel() ? null : episode.getLabel().season();
        Integer episodeSeason = episodeLabelSeason != null ? episodeLabelSeason : sourceSeason;
        if (savedSeason != null && episodeSeason != null && !savedSeason.equals(episodeSeason)) return false;
        if (!allowGeneratedNameMatch && savedSeason != null && episodeSeason == null) return false;
        if (episode.matchesName(history.getEpisode())) {
            return !generated || (history.isEpisodeLabelGenerated() == episode.isGeneratedLabel());
        }
        if (generated) return false;
        return EpisodeTarget.of(history.getEpisode(), savedSeason).matches(episode, sourceSeason);
    }

    public void updateEpisode(History history, Flag flag, Episode episode) {
        updateEpisode(history, flag, episode, false, null);
    }

    public void updateEpisode(History history, Flag flag, Episode episode, boolean matchId) {
        updateEpisode(history, flag, episode, matchId, null);
    }

    public void updateEpisode(History history, Flag flag, Episode episode, boolean matchId, Integer sourceSeason) {
        if (history == null || flag == null || episode == null) return;
        boolean match = matchesEpisode(history, episode, matchId, sourceSeason);
        if (!match) {
            history.setPosition(C.TIME_UNSET);
            history.setDuration(C.TIME_UNSET);
        }
        history.setVodFlag(flag.getFlag());
        history.setVodRemarks(episode.getName());
        history.setEpisodeUrl(episode.getUrl());
        history.setEpisodeLabelGenerated(episode.isGeneratedLabel());
    }

    public void applyTime(History history, long time, long position, long duration) {
        if (history == null || position < 0 || duration <= 0) return;
        history.setCreateTime(time);
        history.setPosition(position);
        history.setDuration(duration);
    }

    public void updateTime(History history, long time, long position, long duration) {
        if (history == null || position < 0 || duration <= 0) return;
        applyTime(history, time, position, duration);
        if (history.canSave() && history.canSync()) sync(history);
    }

    /**
     * Returns a source-provided position only when local history has no usable progress.
     * A null result means the controller must keep the current local value.
     */
    public Long acceptedResultPosition(History history, Long sourcePosition) {
        if (history == null || sourcePosition == null || sourcePosition < 0) return null;
        if (history.getPosition() > 0) return null;
        long duration = history.getDuration();
        if (duration > 0 && sourcePosition >= duration) return null;
        if (duration <= 0 && sourcePosition >= MAX_UNKNOWN_DURATION_POSITION_MS) return null;
        return sourcePosition;
    }

    public long startPositionMs(History history) {
        if (history == null) return C.TIME_UNSET;
        LegacySkipMigration.clearBoundaries(history);
        long position = Math.max(history.getOpening(), history.getPosition());
        return position < 0 ? C.TIME_UNSET : position;
    }

    private static String deleteBucketKey(int cid, String key) {
        return cid + "\0" + (key == null ? "" : key);
    }

    private void recordLegacyDeletes(int cid, String targetKey, List<String> staleKeys) {
        if (staleKeys == null || staleKeys.isEmpty()) return;
        pendingLegacyDeletes.compute(deleteBucketKey(cid, targetKey), (bucket, existing) -> {
            Set<String> set = existing == null ? new LinkedHashSet<>() : existing;
            for (String stale : staleKeys) {
                if (stale != null && !stale.isEmpty() && !stale.equals(targetKey)) set.add(stale);
            }
            return set.isEmpty() ? null : set;
        });
    }

    private Set<String> takeLegacyDeletes(int cid, String targetKey) {
        Set<String> removed = pendingLegacyDeletes.remove(deleteBucketKey(cid, targetKey));
        return removed == null ? Collections.emptySet() : new LinkedHashSet<>(removed);
    }

    private void deleteStaleKeys(int cid, String currentKey, Set<String> staleKeys) {
        if (staleKeys == null || staleKeys.isEmpty()) return;
        for (String staleKey : staleKeys) {
            if (staleKey != null && !staleKey.isEmpty() && !staleKey.equals(currentKey)) {
                store.delete(cid, staleKey);
            }
        }
    }
}
