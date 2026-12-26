package com.fongmi.android.tv.playback.vod;

import androidx.media3.common.C;
import androidx.media3.common.Player;

import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.bean.Parse;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.player.skip.CommunitySkipRuntime;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.setting.SourceSelectionSetting;
import com.fongmi.android.tv.source.EpisodeLabel;
import com.fongmi.android.tv.source.EpisodeNavigator;
import com.fongmi.android.tv.source.EpisodeTarget;
import com.fongmi.android.tv.source.MediaIdentity;
import com.fongmi.android.tv.source.MediaMatcher;
import com.fongmi.android.tv.source.SmartSourceSelector;
import com.fongmi.android.tv.source.SourceReliabilityStore;
import com.fongmi.android.tv.source.SourceSelectionMode;
import com.fongmi.android.tv.utils.MpvLogCollector;
import com.fongmi.android.tv.utils.ResUtil;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

public class VodPlaybackController {

    private final VodHistoryPolicy historyPolicy;
    private final VodFallbackPolicy fallbackPolicy;
    private final VodEndingPolicy endingPolicy;
    private final VodPlaybackState state;
    private final VodPlaybackHost host;
    private History lastHistory;
    private History fallbackHistory;
    private Integer fallbackSourceSeason;
    private Vod fallbackMedia;
    private final Supplier<SourceSelectionMode> modeSupplier;
    private final SourceReliabilityStore reliability;
    private final NextEpisodePreloader preloader;
    private final CommunitySkipRuntime communitySkip = new CommunitySkipRuntime();
    private boolean communitySkipEnabled = Setting.isCommunitySkipEnabled();
    private boolean requestedEpisodeMissing;
    private VodPlayRequest replayRequest;
    private long repeatOpeningMs = C.TIME_UNSET;

    public VodPlaybackController(VodPlaybackHost host, VodPlaybackState state) {
        this(host, state, new VodHistoryPolicy(), SourceSelectionSetting::getMode, new SourceReliabilityStore());
    }

    VodPlaybackController(VodPlaybackHost host, VodPlaybackState state, VodHistoryPolicy historyPolicy,
                          Supplier<SourceSelectionMode> modeSupplier, SourceReliabilityStore reliability) {
        this.historyPolicy = historyPolicy;
        this.endingPolicy = new VodEndingPolicy();
        this.state = state;
        this.host = host;
        this.modeSupplier = modeSupplier;
        this.fallbackPolicy = new VodFallbackPolicy(this, state, host);
        this.reliability = reliability;
        this.preloader = new NextEpisodePreloader(host);
    }

    public void reset() {
        requestedEpisodeMissing = false;
        clearFallbackResume();
        stopCommunitySkip();
        clearPreload();
        endingPolicy.reset();
        state.reset();
    }

    private void clearFallbackResume() {
        fallbackHistory = null;
        fallbackSourceSeason = null;
        fallbackMedia = null;
    }

    public void checkId() {
        String id = host.getVodId();
        if (id.startsWith("push://")) {
            host.usePushId(id.substring(7));
            id = host.getVodId();
        }
        if (id.isEmpty() || id.startsWith("msearch:")) detailEmpty(false);
        else {
            List<Vod> candidates = host.getSourceCandidates();
            if (!candidates.isEmpty()) {
                state.setSources(candidates);
                state.setAutoFallback(modeSupplier.get() == SourceSelectionMode.SMART);
            }
            requestDetail();
        }
    }

    /** Rebuild the controls for a retained player without resolving or restarting its media. */
    public boolean restorePlayback() {
        History history = state.getHistory();
        if (state.getMedia() == null || history == null || !host.getHistoryKey().equals(history.getKey())
                || !state.hasEpisode() || state.getPlayingRequest() == null || state.getPendingRequest() != null
                || !host.getVodPlayId().isEmpty()) return false;
        lastHistory = history;
        host.renderDetail(state.getMedia(), history);
        host.renderFlags(state.getFlags());
        host.renderHistory(history);
        host.renderFlagSelection(state.getFlag());
        host.renderEpisodes(state.getFlag().getEpisodes());
        host.renderEpisodeSelection(state.getEpisode());
        host.renderUseParse(state.isUseParse());
        Result result = state.getQuality();
        host.renderQuality(result, result.getUrl().isMulti());
        if (result.hasDesc()) host.renderDescription(result.getDesc());
        if (result.hasArtwork()) host.renderArtwork(result.getArtwork());
        host.onDetailFallbackCancelled();
        communitySkipEnabled = Setting.isCommunitySkipEnabled();
        if (!host.isTimeshiftPlayback()) communitySkip.start(state.getMedia(), history, state.getEpisode());
        return true;
    }

    public void requestDetail() {
        stopCommunitySkip();
        Vod prepared = host.takePreparedDetail();
        if (prepared != null) onDetailResult(Result.vod(prepared));
        else host.requestDetail(host.getVodKey(), host.getVodId());
    }

    public void onDetailResult(Result result) {
        if (result.getList().isEmpty()) detailEmpty(result.hasMsg());
        else detailLoaded(result.getVod());
        host.showDetailMessage(result.getMsg());
    }

    public void onPlayerResult(Result result) {
        VodPlayRequest request = state.getPendingRequest();
        if (request == null) request = currentRequest();
        if (cannotApply(result, request)) return;
        applyPlayerResult(result, request);
    }

    public boolean isCurrentResult(Result result) {
        return !host.isHostFinishing() && !requestedEpisodeMissing && host.getVodPlayId().isEmpty() && state.getPendingRequest() == null
                && state.getQuality() == result;
    }

    public void reclaim(long position) {
        VodPlayRequest request = state.getPlayingRequest();
        Result result = state.getQuality();
        if (cannotApply(result, request)) return;
        startPlayback(result, position);
    }

    private void applyPlayerResult(Result result, VodPlayRequest request) {
        Vod media = state.getMedia();
        if (media != null && modeSupplier.get() == SourceSelectionMode.SMART) reliability.recordSuccess(media);
        state.setQuality(result);
        state.setPlayingRequest(request);
        state.setUseParse(result.isUseParse());
        host.renderUseParse(state.isUseParse());
        result.getUrl().set(state.getQualityPosition());
        host.renderQuality(result, result.getUrl().isMulti());
        if (result.hasDesc()) host.renderDescription(result.getDesc());
        if (result.hasArtwork()) host.renderArtwork(result.getArtwork());
        boolean replayFromStart = replayRequest == request;
        Long sourcePosition = replayFromStart ? null : historyPolicy.acceptedResultPosition(state.getHistory(), result.getPosition());
        replayRequest = null;
        if (sourcePosition != null) state.getHistory().setPosition(sourcePosition);
        boolean live = result.getTimeshift() != null && result.getTimeshift().isValid(System.currentTimeMillis());
        startPlayback(result, live ? C.TIME_UNSET : replayFromStart ? replayPositionMs() : startPositionMs());
        host.loadDanmaku(result, state.getHistory(), state.getEpisode());
        clearPreload();
    }

    private void preloadNext() {
        if (host.isRepeatOne() || !state.hasEpisode() || state.isUseParse() || state.getQuality().needParse()) {
            clearPreload();
            return;
        }
        Episode next = getRelativeEpisode(state.getHistory() != null && state.getHistory().isRevPlay() ? -1 : 1);
        if (next.isSelected()) clearPreload();
        else preloader.prepare(state.getFlag(), next, state.getQualityPosition(), state.getHistory());
    }

    public void clearPreload() {
        preloader.clear();
    }

    private void startPlayback(Result result, long startPositionMs) {
        repeatOpeningMs = C.TIME_UNSET;
        endingPolicy.reset();
        communitySkipEnabled = Setting.isCommunitySkipEnabled();
        boolean live = result.getTimeshift() != null && result.getTimeshift().isValid(System.currentTimeMillis());
        if (live) stopCommunitySkip();
        else communitySkip.prepare(state.getMedia(), state.getHistory(), state.getEpisode());
        host.startPlayback(result, state.isUseParse(), startPositionMs, state.getHistory(), state.getEpisode());
    }

    public void onSearchResult(Result result) {
        fallbackPolicy.onSearchResult(result);
    }

    public void selectFlag(Flag item) {
        selectFlag(item, false);
    }

    private void selectFlag(Flag item, boolean force) {
        if (!state.hasFlags()) return;
        Flag selected = resolveFlag(item);
        if (!force && selected.isSelected()) return;
        bindFlag(selected);
        if (!host.getVodPlayId().isEmpty()) return;
        seamless(selected);
    }

    private void bindFlag(Flag selected) {
        for (Flag flag : state.getFlags()) flag.setSelected(selected);
        host.renderFlagSelection(selected);
        host.renderEpisodes(selected.getEpisodes());
        host.renderQualityVisible(false);
    }

    public void selectEpisode(Episode item) {
        if (!state.hasFlags() || item == null) return;
        replayRequest = null;
        clearFallbackResume();
        boolean explicit = !host.getVodPlayId().isEmpty();
        if (explicit) host.clearVodPlayId();
        requestedEpisodeMissing = false;
        Integer sourceSeason = state.getMediaSeason();
        state.setEpisodeTarget(EpisodeTarget.of(item, sourceSeason));
        Flag selected = state.getFlag();
        for (Flag flag : state.getFlags()) flag.toggle(flag == selected, item);
        History history = state.getHistory();
        boolean sameEpisode = history != null && VodHistoryPolicy.matchesEpisode(history, item, explicit, sourceSeason);
        if (history != null && !sameEpisode) {
            updateMediaCoordinatesOnEpisodeChange(history, item);
        }
        historyPolicy.updateEpisode(history, state.getFlag(), item, explicit, sourceSeason);
        host.renderEpisodeSelection(item);
        if (host.isFullscreenForPlayback()) host.showEpisodeReady(item);
        refresh(false);
    }

    private static void updateMediaCoordinatesOnEpisodeChange(History history, Episode item) {
        history.setMediaEpisode(null);
        Integer currentSeason = history.getMediaSeason();
        if (currentSeason == null) return;
        EpisodeLabel label = item.getLabel();
        if (item.isGeneratedLabel() || label.isPreview() || label.isAmbiguous()) {
            history.setMediaSeason(null);
            return;
        }
        if (label.isSpecial()) {
            if (!Integer.valueOf(0).equals(currentSeason) || !Integer.valueOf(0).equals(label.season())) {
                history.setMediaSeason(null);
            }
            return;
        }
        if (label.season() != null && !label.season().equals(currentSeason)) {
            history.setMediaSeason(label.isApiSafe() && !label.isVariety() ? label.season() : null);
        }
    }

    public void selectQuality(Result result) {
        if (requestedEpisodeMissing || !host.getVodPlayId().isEmpty()) return;
        if (!state.hasEpisode()) return;
        state.setQuality(result);
        state.setQualityPosition(result.getUrl().getPosition());
        startPlayback(result, host.getPlayerPosition());
        clearPreload();
    }

    public void selectParse(Parse item) {
        clearPreload();
        VodConfig.get().setParse(item);
        refresh();
    }

    public void mergeFlags(List<Flag> items) {
        if (items.isEmpty()) return;
        if (!state.hasFlags()) {
            state.setFlags(items);
            host.renderFlags(state.getFlags());
            return;
        }
        Flag activated = state.getFlag();
        for (Flag item : items) mergeFlag(activated, item);
        host.renderFlags(state.getFlags());
    }

    public void selectSource(Vod item) {
        switchSource(item, false);
    }

    void fallbackSource(Vod item) {
        if (requestedEpisodeMissing || !host.getVodPlayId().isEmpty()) return;
        switchSource(item, true);
    }

    private void switchSource(Vod item, boolean autoFallback) {
        clearPreload();
        History current = currentHistory();
        boolean currentHasEpisode = current != null && !current.getVodRemarks().isEmpty();
        if (currentHasEpisode && !host.isTimeshiftPlayback() && !host.isPlayerEmpty()
                && (state.getPlayingRequest() != null || state.getPendingRequest() != null)) {
            long position = host.getPlayerPosition();
            if (position > 0) current.setPosition(position);
        }
        if (currentHasEpisode && current.getPosition() > 0) {
            fallbackHistory = current.copy();
            fallbackSourceSeason = state.getMediaSeason();
            fallbackMedia = state.getMedia();
        } else if (!autoFallback) {
            clearFallbackResume();
        }
        if (!autoFallback && state.getMedia() != null && item != null && !isSameWork(state.getMedia(), item)) {
            clearFallbackResume();
        }
        if (modeSupplier.get() == SourceSelectionMode.SMART && state.hasEpisode()
                && (!autoFallback || !state.hasEpisodeTarget())) state.setEpisodeTarget(EpisodeTarget.of(state.getEpisode(), state.getMediaSeason()));
        state.setAutoFallback(autoFallback);
        state.clearPlayRequest();
        saveCurrentHistory();
        host.prepareSource(item);
        requestDetail();
    }

    public void search(String keyword, boolean autoFallback) {
        fallbackPolicy.search(keyword, autoFallback);
    }

    public void manualSwitchSource() {
        fallbackPolicy.manualSwitchSource();
    }

    public void playbackError(String msg) {
        stopCommunitySkip();
        if (state.getMedia() != null && modeSupplier.get() == SourceSelectionMode.SMART) reliability.recordFailure(state.getMedia());
        host.resetPlaybackForError(msg);
        if (requestedEpisodeMissing || !host.getVodPlayId().isEmpty()) return;
        fallbackPolicy.playbackError();
    }

    public void playbackEnded() {
        if (host.isTimeshiftPlayback()) return;
        if (host.isRepeatOne()) replay();
        else nextEpisode(true);
    }

    public void replay() {
        if (requestedEpisodeMissing || !host.getVodPlayId().isEmpty()) return;
        boolean timeshift = host.isTimeshiftPlayback();
        // A failed player can retain its URL after stop(), when a seek alone cannot restart it.
        boolean reload = host.isPlayerEmpty() || (!timeshift && host.isIdle());
        if (state.getHistory() != null) state.getHistory().setPosition(C.TIME_UNSET);
        resetReplayState();
        if (reload) refresh(false, true);
        else host.replay(timeshift ? C.TIME_UNSET : replayPositionMs());
    }

    private void resetReplayState() {
        repeatOpeningMs = C.TIME_UNSET;
        endingPolicy.reset();
        clearPreload();
        communitySkipEnabled = Setting.isCommunitySkipEnabled();
        if (host.isTimeshiftPlayback()) stopCommunitySkip();
        else communitySkip.start(state.getMedia(), state.getHistory(), state.getEpisode());
    }

    private long replayPositionMs() {
        long opening = startPositionMs();
        History history = state.getHistory();
        long duration = history == null ? C.TIME_UNSET : history.getDuration();
        long ending = history == null ? 0 : history.getEnding();
        long end = duration - (VodEndingPolicy.isValidEnding(duration, ending) ? ending : 0);
        return duration > 0 && opening >= end ? 0 : opening;
    }

    public void refresh() {
        refresh(true);
    }

    private void refresh(boolean preservePosition) {
        refresh(preservePosition, false);
    }

    private void refresh(boolean preservePosition, boolean replayFromStart) {
        stopCommunitySkip();
        History history = currentHistory();
        if (preservePosition && history != null && !requestedEpisodeMissing && host.getVodPlayId().isEmpty()
                && !host.isTimeshiftPlayback() && !host.isPlayerEmpty()) {
            long position = host.getPlayerPosition();
            if (position >= 0) history.setPosition(position);
        }
        historyPolicy.save(history);
        host.stopPlaybackForRefresh();
        if (requestedEpisodeMissing || !host.getVodPlayId().isEmpty()) return;
        if (!state.hasFlags() || !state.hasEpisode()) return;
        requestPlayer(state.getFlag(), state.getEpisode(), replayFromStart);
    }

    public void nextEpisode(boolean notify) {
        if (state.getHistory() != null && state.getHistory().isRevPlay()) prevEpisode(notify, true);
        else nextEpisode(notify, false);
    }

    public void prevEpisode(boolean notify) {
        if (state.getHistory() != null && state.getHistory().isRevPlay()) nextEpisode(notify, true);
        else prevEpisode(notify, false);
    }

    private void nextEpisode(boolean notify, boolean reversed) {
        if (requestedEpisodeMissing || !host.getVodPlayId().isEmpty()) return;
        if (!state.hasEpisode()) return;
        Episode item = getRelativeEpisode(1);
        if (!item.isSelected()) selectEpisode(item);
        else if (notify && tryCrossSiteEpisode(1)) {
        } else if (notify) host.showNoNext(reversed);
    }

    private void prevEpisode(boolean notify, boolean reversed) {
        if (requestedEpisodeMissing || !host.getVodPlayId().isEmpty()) return;
        if (!state.hasEpisode()) return;
        Episode item = getRelativeEpisode(-1);
        if (!item.isSelected()) selectEpisode(item);
        else if (notify) host.showNoPrev(reversed);
    }

    private boolean tryCrossSiteEpisode(int offset) {
        if (!SourceSelectionSetting.getMode().selectsAutomatically()
                || !SourceSelectionSetting.isCrossSiteEnabled() || !state.hasEpisode()) return false;
        EpisodeTarget current = state.getEpisodeTarget();
        if (host.strictLibraryEpisodeNavigation()) {
            History history = state.getHistory();
            Episode episode = state.getEpisode();
            if (history == null || history.getMediaSeason() == null || history.getMediaEpisode() == null
                    || episode.isGeneratedLabel() || !episode.getLabel().isApiSafe()) return false;
            current = EpisodeTarget.coordinate(history.getMediaSeason(), history.getMediaEpisode());
        }
        EpisodeTarget next = current.offset(offset);
        if (next == null) return false;
        state.setEpisodeTarget(next);
        fallbackPolicy.search(host.getVodName(), true);
        return true;
    }

    public void reverseEpisode(boolean scroll) {
        if (!state.hasFlags()) return;
        for (Flag flag : state.getFlags()) reverseEpisodesKeepingCurrent(flag);
        host.renderReverseEpisodes(state.getFlag().getEpisodes(), scroll);
    }

    static void reverseEpisodesKeepingCurrent(Flag flag) {
        List<Episode> episodes = flag.getEpisodes();
        if (episodes.size() <= 1) return;
        Episode current = currentEpisode(flag);
        Collections.reverse(episodes);
        if (current == null) return;
        int position = indexOf(episodes, current);
        if (position >= 0) flag.setPosition(position);
    }

    private static Episode currentEpisode(Flag flag) {
        int position = flag.getPosition();
        List<Episode> episodes = flag.getEpisodes();
        if (position >= 0 && position < episodes.size()) return episodes.get(position);
        for (Episode episode : episodes) if (episode.isSelected()) return episode;
        return null;
    }

    private static int indexOf(List<Episode> episodes, Episode target) {
        for (int i = 0; i < episodes.size(); i++) if (episodes.get(i) == target) return i;
        return -1;
    }

    private void saveCurrentHistory() {
        historyPolicy.save(currentHistory());
    }

    public void saveHistory(boolean exit, long time, long position, long duration) {
        History history = exit ? historyForExit() : currentHistory();
        if (!host.isTimeshiftPlayback() && position > 0 && duration > 0) historyPolicy.applyTime(history, time, position, duration);
        historyPolicy.save(history, exit);
    }

    public void syncHistory() {
        historyPolicy.sync(currentHistory());
    }

    public void onTimeChanged(long time, long position, long duration) {
        if (requestedEpisodeMissing || !host.getVodPlayId().isEmpty()) return;
        if (host.isTimeshiftPlayback()) return;
        boolean skipEnabled = Setting.isCommunitySkipEnabled();
        if (communitySkipEnabled != skipEnabled) {
            communitySkipEnabled = skipEnabled;
            if (skipEnabled && state.hasEpisode()) communitySkip.start(state.getMedia(), state.getHistory(), state.getEpisode());
            else communitySkip.stop();
        }
        History history = currentHistory();
        historyPolicy.updateTime(history, time, position, duration);
        if (applyRepeatOpening(position)) return;
        long skipTarget = communitySkip.target(position, duration, history, host.canSkipCommunitySegment());
        if (skipTarget != C.TIME_UNSET) {
            endingPolicy.resetPosition();
            host.skipCommunitySegment(skipTarget);
            return;
        }
        if (NextEpisodePreloader.shouldPrepare(position, duration, history == null ? 0 : history.getEnding())) preloadNext();
        else preloader.expire();
        if (history != null && endingPolicy.update(position, duration, history.getEnding())) {
            if (host.isRepeatOne()) replay();
            else nextEpisode(false);
        }
    }

    public void onSeek() {
        repeatOpeningMs = C.TIME_UNSET;
        endingPolicy.resetPosition();
    }

    public void onPositionDiscontinuity(Player.PositionInfo oldPosition, Player.PositionInfo newPosition, int reason) {
        boolean sameContent = oldPosition.mediaItemIndex == newPosition.mediaItemIndex
                && Objects.equals(oldPosition.mediaItem, newPosition.mediaItem)
                && oldPosition.adGroupIndex == C.INDEX_UNSET && newPosition.adGroupIndex == C.INDEX_UNSET;
        if (sameContent && reason == Player.DISCONTINUITY_REASON_INTERNAL) endingPolicy.resetPosition();
        else onSeek();
        if (requestedEpisodeMissing || !host.getVodPlayId().isEmpty() || host.isTimeshiftPlayback()
                || !host.isRepeatOne() || state.getPlayingRequest() == null || state.getPendingRequest() != null
                || !sameContent
                || !isRepeatTransition(oldPosition.positionMs, newPosition.positionMs, reason)) return;
        if (state.getHistory() != null) state.getHistory().setPosition(C.TIME_UNSET);
        resetReplayState();
        long opening = replayPositionMs();
        if (opening > newPosition.positionMs && opening < oldPosition.positionMs) {
            repeatOpeningMs = opening;
            applyRepeatOpening(host.getPlayerPosition());
        }
    }

    private boolean applyRepeatOpening(long positionMs) {
        if (repeatOpeningMs <= 0) return false;
        if (!host.isRepeatOne() || positionMs >= repeatOpeningMs) {
            repeatOpeningMs = C.TIME_UNSET;
            return false;
        }
        // A native loop can report its position while MPV is still buffering.
        if (positionMs < 0 || !host.canSkipCommunitySegment()) return false;
        long opening = repeatOpeningMs;
        repeatOpeningMs = C.TIME_UNSET;
        endingPolicy.resetPosition();
        host.replay(opening);
        return true;
    }

    private boolean isRepeatTransition(long oldPositionMs, long newPositionMs, int reason) {
        if (newPositionMs < 0 || oldPositionMs <= newPositionMs) return false;
        if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) return true;
        if (reason != Player.DISCONTINUITY_REASON_INTERNAL) return false;
        // MPV's loop-file can wrap before SimpleBasePlayer has observed the exact EOF position.
        History history = state.getHistory();
        long duration = history == null ? C.TIME_UNSET : history.getDuration();
        return duration > Constant.INTERVAL_SEEK && oldPositionMs >= duration - Constant.INTERVAL_SEEK
                && newPositionMs < Constant.INTERVAL_SEEK;
    }

    public void stopCommunitySkip() {
        // The UI also calls this when playback is stopped, cancelled, or loses ownership.
        replayRequest = null;
        repeatOpeningMs = C.TIME_UNSET;
        communitySkip.stop();
    }

    public long startPositionMs() {
        return historyPolicy.startPositionMs(state.getHistory());
    }

    private History currentHistory() {
        History history = state.getHistory();
        if (history != null) lastHistory = history;
        return history;
    }

    private History historyForExit() {
        History history = currentHistory();
        return history == null ? lastHistory : history;
    }

    public void setOpening(long opening) {
        repeatOpeningMs = C.TIME_UNSET;
        clearPreload();
        if (state.getHistory() != null) {
            state.getHistory().setOpening(opening);
            state.getHistory().setOpeningSource("manual");
        }
    }

    public void setEnding(long ending) {
        repeatOpeningMs = C.TIME_UNSET;
        if (state.getHistory() != null) {
            state.getHistory().setEnding(ending);
            state.getHistory().setEndingSource("manual");
            endingPolicy.resetPosition();
        }
    }

    public void setSpeed(float speed) {
        if (state.getHistory() != null) state.getHistory().setSpeed(speed);
    }

    public void setScale(int scale) {
        if (state.getHistory() != null) state.getHistory().setScale(scale);
    }

    public void setRevSort(boolean revSort) {
        if (state.getHistory() != null) state.getHistory().setRevSort(revSort);
    }

    public void setRevPlay(boolean revPlay) {
        if (state.getHistory() != null) state.getHistory().setRevPlay(revPlay);
        clearPreload();
    }

    private void detailEmpty(boolean finish) {
        if (!host.getVodPlayId().isEmpty()) {
            showMissingEpisode();
            return;
        }
        if (modeSupplier.get() == SourceSelectionMode.SMART && state.isAutoFallback()) {
            fallbackPolicy.emptyDetail();
            return;
        }
        if (host.isFromCollect() || finish) {
            clearFallbackResume();
            host.finishVod();
        } else if (host.getVodName().isEmpty()) {
            clearFallbackResume();
            host.renderEmptyDetail();
        } else {
            host.renderFallbackName(host.getVodName());
            host.onDetailFallbackScheduled();
            fallbackPolicy.emptyDetail();
        }
    }

    private void detailLoaded(Vod item) {
        requestedEpisodeMissing = false;
        item.checkPic(host.getVodPic());
        item.checkName(host.getVodName());
        state.setFlags(item.getFlags());
        state.setMedia(item);
        String key = host.getHistoryKey();
        History preferred = VodHistoryPolicy.preferredHistory(key, host.takeCastHistory(), state.getHistory());
        String mark = host.getVodPlayId().isEmpty() ? host.getVodMark() : "";
        state.setHistory(historyPolicy.findOrCreate(key, mark, item, preferred));
        lastHistory = state.getHistory();
        host.renderDetail(item, state.getHistory());
        host.renderFlags(item.getFlags());
        host.renderHistory(state.getHistory());
        host.onDetailFallbackCancelled();
        if (!host.getVodPlayId().isEmpty()) {
            SmartSourceSelector.FlagSelection selection = host.getVodPlayName().isEmpty()
                    ? SmartSourceSelector.selectExplicitEpisode(item, host.getVodPlayId(), state.getHistory().getVodFlag())
                    : SmartSourceSelector.selectLibraryEpisode(item, host.getVodPlayId(), host.getVodPlayName(), state.getHistory().getVodFlag());
            if (selection == null) showMissingEpisode();
            else {
                // A refreshed URL for the confirmed library choice retains its resume position.
                if (!host.getVodPlayName().isEmpty()) state.getHistory().setEpisodeUrl(selection.episode().getUrl());
                bindFlag(selection.flag());
                selectEpisode(selection.episode());
                if (state.getHistory().isRevSort()) reverseEpisode(true);
            }
            return;
        }
        if (item.getFlags().isEmpty()) {
            if (!state.isAutoFallback()) clearFallbackResume();
            fallbackPolicy.emptyFlag();
        } else {
            SmartSourceSelector.FlagSelection selection = modeSupplier.get() == SourceSelectionMode.SMART && state.hasEpisodeTarget()
                    ? SmartSourceSelector.selectFlag(item, state.getEpisodeTarget(), state.getHistory().getFlag().getFlag(), reliability)
                    : null;
            if (selection != null) {
                applyCrossSiteResumeIfSameEpisode(state.getHistory(), selection.episode());
                bindFlag(resolveFlag(selection.flag()));
                selectEpisode(selection.episode());
            } else if (modeSupplier.get() == SourceSelectionMode.SMART && state.hasEpisodeTarget() && state.isAutoFallback()) {
                fallbackPolicy.emptyFlag();
                return;
            } else {
                selectFlag(state.getHistory().getFlag(), true);
                clearFallbackResume();
            }
            if (state.getHistory().isRevSort()) reverseEpisode(true);
        }
    }

    private void showMissingEpisode() {
        requestedEpisodeMissing = true;
        clearFallbackResume();
        clearPreload();
        stopCommunitySkip();
        state.clearPlayRequest();
        state.setAutoFallback(false);
        state.setSelectFirstSource(false);
        if (state.hasFlags()) bindFlag(resolveFlag(state.getHistory() == null ? null : state.getHistory().getFlag()));
        host.onDetailFallbackCancelled();
        host.resetPlaybackForError(ResUtil.getString(R.string.error_episode_not_found));
    }

    private void requestPlayer(Flag flag, Episode episode, boolean replayFromStart) {
        historyPolicy.updateEpisode(state.getHistory(), flag, episode, false, state.getMediaSeason());
        communitySkipEnabled = Setting.isCommunitySkipEnabled();
        if (host.getVodPlayId().isEmpty()) communitySkip.prepare(state.getMedia(), state.getHistory(), episode);
        else stopCommunitySkip();
        VodPlayRequest request = VodPlayRequest.create(host.getVodKey(), flag, episode);
        replayRequest = replayFromStart ? request : null;
        state.setPendingRequest(request);
        Result cached = host.takePrefetchedPlayer(request);
        if (cached != null && cannotApply(cached, request)) cached = null;
        if (cached == null) cached = preloader.consume(request);
        if (cached != null) {
            applyPlayerResult(cached, request);
            return;
        }
        MpvLogCollector.log("VodPlaybackController", "requestPlayer: key=" + request.getKey() + ", flag=" + request.getFlag() + ", id=" + request.getId() + ", title=" + request.getTitle());
        host.requestPlayer(request);
    }

    private void seamless(Flag flag) {
        History history = state.getHistory();
        Integer sourceSeason = state.getMediaSeason();
        Integer savedSeason = history != null && history.getMediaSeason() != null
                ? history.getMediaSeason() : sourceSeason;
        EpisodeTarget target = history == null ? null : state.hasEpisodeTarget() ? state.getEpisodeTarget()
                : EpisodeTarget.of(history.getEpisode(), savedSeason);
        Episode episode = target == null ? null : SmartSourceSelector.findEpisode(flag, target, sourceSeason);
        if (episode == null && history != null && !state.hasEpisodeTarget()) {
            episode = findUniqueExactEpisode(flag, history, savedSeason, sourceSeason);
        }
        if (episode == null && target != null && target.isUnnumbered()) {
            episode = flag.find(history.getVodRemarks(), host.getVodMark().isEmpty());
        }
        boolean matched = episode != null;
        boolean activePlayback = state.getPlayingRequest() != null || state.getPendingRequest() != null;
        if (episode == null && !activePlayback) {
            episode = firstPlayableEpisode(flag);
        }
        host.renderQualityVisible(episode != null && episode.isSelected() && state.getQuality().getUrl().isMulti());
        if (episode == null || (episode.isSelected() && activePlayback)) return;
        if (matched) applyCrossSiteResumeIfSameEpisode(history, episode);
        selectEpisode(episode);
    }

    private void applyCrossSiteResumeIfSameEpisode(History targetHistory, Episode selectedEpisode) {
        if (targetHistory == null || selectedEpisode == null || fallbackHistory == null || fallbackHistory.getPosition() <= 0) return;
        if (fallbackHistory.isEpisodeLabelGenerated() || selectedEpisode.isGeneratedLabel()) return;
        if (!fallbackHistory.getMediaRef().isEmpty() && !targetHistory.getMediaRef().isEmpty()
                && !fallbackHistory.getMediaRef().equals(targetHistory.getMediaRef())) return;
        boolean sameWork = fallbackMedia != null && state.getMedia() != null
                ? isSameWork(fallbackMedia, state.getMedia())
                : isSameWorkIdentity(MediaMatcher.identity(fallbackHistory.getVodName()), MediaMatcher.identity(targetHistory.getVodName()));
        if (!sameWork) return;
        if (!VodHistoryPolicy.matchesEpisode(fallbackHistory, selectedEpisode, false, state.getMediaSeason(), fallbackSourceSeason, false)) return;
        targetHistory.setPosition(fallbackHistory.getPosition());
        if (fallbackHistory.getDuration() > 0) targetHistory.setDuration(fallbackHistory.getDuration());
        targetHistory.setVodRemarks(selectedEpisode.getName());
        targetHistory.setEpisodeUrl(selectedEpisode.getUrl());
        targetHistory.setEpisodeLabelGenerated(selectedEpisode.isGeneratedLabel());
        if (targetHistory.getMediaRef().isEmpty() && !fallbackHistory.getMediaRef().isEmpty()) {
            targetHistory.setMediaRef(fallbackHistory.getMediaRef());
            targetHistory.setMediaSeason(fallbackHistory.getMediaSeason());
            targetHistory.setMediaEpisode(fallbackHistory.getMediaEpisode());
        }
        if (targetHistory.getOpening() <= 0 && fallbackHistory.getOpening() > 0) {
            targetHistory.setOpening(fallbackHistory.getOpening());
            targetHistory.setOpeningSource(fallbackHistory.getOpeningSource());
        }
        if (targetHistory.getEnding() <= 0 && fallbackHistory.getEnding() > 0) {
            targetHistory.setEnding(fallbackHistory.getEnding());
            targetHistory.setEndingSource(fallbackHistory.getEndingSource());
        }
    }

    static boolean isSameWork(Vod first, Vod second) {
        return first != null && second != null
                && isSameWorkIdentity(MediaMatcher.identity(first), MediaMatcher.identity(second));
    }

    static boolean isSameWorkIdentity(MediaIdentity first, MediaIdentity second) {
        if (first == null || second == null) return false;
        if (first.getTitle().isEmpty() || !first.getTitle().equals(second.getTitle())) return false;
        if (first.getKind() != MediaIdentity.Kind.UNKNOWN && second.getKind() != MediaIdentity.Kind.UNKNOWN
                && first.getKind() != second.getKind()) return false;
        if (!first.getYear().isEmpty() && !second.getYear().isEmpty()
                && !first.getYear().equals(second.getYear())) return false;
        if (first.getSeason() != null && second.getSeason() != null
                && !first.getSeason().equals(second.getSeason())) return false;
        return true;
    }

    private static Episode findUniqueExactEpisode(Flag flag, History history, Integer savedSeason, Integer sourceSeason) {
        if (flag == null || history == null) return null;
        String savedName = history.getVodRemarks().trim();
        if (savedName.isEmpty()) return null;
        String savedFlag = history.getVodFlag() == null ? "" : history.getVodFlag();
        boolean onSavedFlag = savedFlag.isEmpty() || savedFlag.equals(flag.getFlag());
        if (!onSavedFlag) return null;
        String savedUrl = history.getEpisodeUrl();
        if (!savedUrl.isEmpty()) {
            for (Episode candidate : flag.getEpisodes()) {
                if (savedUrl.equals(candidate.getUrl())) return null;
            }
        }
        Episode match = null;
        for (Episode candidate : flag.getEpisodes()) {
            if (!savedName.equalsIgnoreCase(candidate.getName().trim())) continue;
            Integer candidateLabelSeason = candidate.isGeneratedLabel() ? null : candidate.getLabel().season();
            Integer candidateSeason = candidateLabelSeason != null ? candidateLabelSeason : sourceSeason;
            if (savedSeason != null && candidateSeason != null && !savedSeason.equals(candidateSeason)) continue;
            if (match != null) {
                String existingUrl = match.getUrl();
                if (existingUrl.isEmpty() || !existingUrl.equals(candidate.getUrl())) return null;
            } else {
                match = candidate;
            }
        }
        return match;
    }

    private static Episode firstPlayableEpisode(Flag flag) {
        if (flag == null || flag.getEpisodes().isEmpty()) return null;
        for (Episode episode : flag.getEpisodes()) {
            if (!episode.getUrl().isEmpty()) return episode;
        }
        return flag.getEpisodes().get(0);
    }

    private void mergeFlag(Flag activated, Flag item) {
        Flag target = findFlag(item);
        if (target == null) {
            state.getFlags().add(item);
        } else {
            target.mergeEpisodes(item.getEpisodes(), state.getHistory() != null && state.getHistory().isRevSort());
            if (target.equals(activated)) host.renderEpisodes(target.getEpisodes());
        }
    }

    private Flag resolveFlag(Flag item) {
        Flag flag = findFlag(item);
        if (flag != null) return flag;
        return state.getFlags().get(0);
    }

    private Flag findFlag(Flag item) {
        if (item != null) for (Flag flag : state.getFlags()) if (flag.equals(item)) return flag;
        return null;
    }

    private boolean cannotApply(Result result, VodPlayRequest request) {
        return host.isHostFinishing() || requestedEpisodeMissing || !host.getVodPlayId().isEmpty() || !state.hasEpisode() || request == null || !request.matches(host.getVodKey(), state.getFlag(), state.getEpisode()) || !request.accepts(result);
    }

    private VodPlayRequest currentRequest() {
        return state.hasEpisode() ? VodPlayRequest.create(host.getVodKey(), state.getFlag(), state.getEpisode()) : null;
    }

    private Episode getRelativeEpisode(int offset) {
        List<Episode> episodes = state.getFlag().getEpisodes();
        int current = state.getFlag().getPosition();
        if (host.strictLibraryEpisodeNavigation()) {
            History history = state.getHistory();
            return EpisodeNavigator.relativeCoordinate(episodes, current, offset,
                    history == null ? null : history.getMediaSeason(), SmartSourceSelector.implicitEpisodeSeason(state.getMedia()));
        }
        return EpisodeNavigator.relative(episodes, current, offset);
    }
}
