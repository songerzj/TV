package com.fongmi.android.tv.ui.activity;

import android.content.Intent;
import android.net.Uri;
import android.os.Handler;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleObserver;
import androidx.media3.common.C;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.session.MediaController;
import androidx.media3.ui.PlayerSeekView;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.TimeBar;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.service.PlaybackService;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class PlaybackActivitySeekViewTest {

    @Test
    public void shouldBindSeekViewWhenPlaybackPreparesAfterControllerConnects() throws Exception {
        Harness harness = new Harness("site@@@vod-new@@@1", null);
        harness.connectController();

        assertNull("Seek view must stay unbound before ownership begins", harness.seekView.boundPlayer);
        assertFalse("TimeBar must stay disabled before ownership begins", harness.timeBar.enabled);

        harness.playerManager.key = "site@@@vod-new@@@1";
        harness.controllerState.durationMs = TimeUnit.MINUTES.toMillis(45);
        harness.controllerState.seekable = true;
        harness.callback.onPrepare();

        assertSame("Seek view must bind to MediaController when playback prepares", harness.controller, harness.seekView.boundPlayer);
        assertTrue("TimeBar must be enabled when prepared media is seekable", harness.timeBar.enabled);
        assertEquals(TimeUnit.MINUTES.toMillis(1), harness.timeBar.keyTimeIncrementMs);
    }

    @Test
    public void shouldUnbindOnBindingReplacedAndRebindWhenReclaimedPlaybackPrepares() throws Exception {
        Harness harness = new Harness("site@@@vod-a@@@1", "site@@@vod-a@@@1");
        harness.controllerState.durationMs = TimeUnit.MINUTES.toMillis(20);
        harness.controllerState.seekable = true;
        harness.connectController();

        assertSame(harness.controller, harness.seekView.boundPlayer);
        assertTrue(harness.timeBar.enabled);

        harness.activity.bindingOwner = false;
        harness.bindingCallback.run();
        assertNull("Losing playback binding must unbind seek view", harness.seekView.boundPlayer);
        assertFalse("Losing playback binding must disable TimeBar", harness.timeBar.enabled);

        harness.activity.bindingOwner = true;
        harness.callback.onPrepare();

        assertSame("Preparing reclaimed playback must rebind seek view to MediaController", harness.controller, harness.seekView.boundPlayer);
        assertTrue("Preparing reclaimed playback must re-enable TimeBar", harness.timeBar.enabled);
    }

    @Test
    public void shouldNotEnableTimeBarForForeignVideoDurationBeforeOwnership() throws Exception {
        Harness harness = new Harness("site@@@vod-new@@@1", "site@@@vod-old@@@1");
        harness.controllerState.durationMs = TimeUnit.HOURS.toMillis(2);
        harness.controllerState.seekable = true;
        harness.connectController();

        assertNull("Seek view must not bind to a previous video's playback", harness.seekView.boundPlayer);
        assertFalse("TimeBar must not be enabled for a foreign video's duration", harness.timeBar.enabled);
    }

    @Test
    public void shouldBindSeekViewWhenControllerConnectsAfterPrepare() throws Exception {
        Harness harness = new Harness("site@@@vod-a@@@1", "site@@@vod-a@@@1");
        harness.controllerState.durationMs = TimeUnit.MINUTES.toMillis(40);
        harness.controllerState.seekable = true;

        harness.callback.onPrepare();
        assertNull("Seek view must remain unbound while MediaController is not connected yet", harness.seekView.boundPlayer);
        assertFalse("TimeBar must stay disabled while MediaController is not connected yet", harness.timeBar.enabled);

        harness.connectController();
        assertSame("Seek view must bind once MediaController connects to already-prepared playback", harness.controller, harness.seekView.boundPlayer);
        assertTrue("TimeBar must enable once MediaController connects", harness.timeBar.enabled);
        assertEquals(TimeUnit.MINUTES.toMillis(1), harness.timeBar.keyTimeIncrementMs);
    }

    @Test
    public void shouldUnbindSeekViewCancelScrubbingAndDisableTimeBarWhenPlayerBecomesIdle() throws Exception {
        Harness harness = new Harness("site@@@vod-a@@@1", "site@@@vod-a@@@1");
        harness.controllerState.durationMs = TimeUnit.MINUTES.toMillis(30);
        harness.controllerState.seekable = true;
        harness.connectController();

        assertSame(harness.controller, harness.seekView.boundPlayer);
        assertTrue(harness.timeBar.enabled);

        Method setScrubbing = PlaybackActivity.class.getDeclaredMethod("setScrubbing", boolean.class);
        setScrubbing.setAccessible(true);
        setScrubbing.invoke(harness.activity, true);
        assertTrue(harness.activity.isScrubbing());
        assertEquals(java.util.List.of(true), harness.activity.scrubbingEvents);

        // Transitioning to STATE_IDLE (refresh / source-switch / error) must unbind SeekView, cancel scrubbing, and disable TimeBar.
        harness.rawPlayerState = Player.STATE_IDLE;
        harness.controllerState.playbackState = Player.STATE_IDLE;
        harness.activity.onEvents(harness.playerManager.rawPlayer, buildEvents(Player.EVENT_PLAYBACK_STATE_CHANGED));

        assertNull("Seek view must unbind when player enters STATE_IDLE", harness.seekView.boundPlayer);
        assertFalse("TimeBar must be disabled when player enters STATE_IDLE", harness.timeBar.enabled);
        assertFalse("Scrubbing state must be cleared when player enters STATE_IDLE", harness.activity.isScrubbing());
        assertEquals(java.util.List.of(true, false), harness.activity.scrubbingEvents);

        // Preparing the next item rebinds cleanly.
        harness.rawPlayerState = Player.STATE_READY;
        harness.controllerState.playbackState = Player.STATE_READY;
        harness.callback.onPrepare();
        assertSame(harness.controller, harness.seekView.boundPlayer);
        assertTrue(harness.timeBar.enabled);
    }

    @Test
    public void shouldRejectSeekToWhenPlayerCannotSeekAndAllowWhenSeekable() throws Exception {
        Harness harness = new Harness("site@@@vod-a@@@1", "site@@@vod-a@@@1");
        harness.controllerState.durationMs = TimeUnit.MINUTES.toMillis(30);
        harness.controllerState.seekable = true;
        harness.connectController();

        harness.playerManager.seekable = false;
        assertFalse(harness.activity.seekTo(10_000L));
        assertEquals(0, harness.controllerState.seekToCalls);

        harness.playerManager.seekable = true;
        harness.activity.seekTo(10_000L);
        assertEquals(1, harness.controllerState.seekToCalls);
        assertEquals(10_000L, harness.controllerState.lastSeekPositionMs);
    }

    private static final class Harness {
        final StubPlayerManager playerManager;
        final RecordingTimeBar timeBar = new RecordingTimeBar();
        final RecordingSeekView seekView;
        final StubPlayerView playerView;
        final ControllerState controllerState = new ControllerState();
        final MediaController controller;
        final TestPlaybackActivity activity;
        final PlaybackService.PlayerCallback callback;
        final Runnable bindingCallback;
        int rawPlayerState = Player.STATE_READY;

        Harness(String activityKey, @Nullable String initialPlayerKey) throws Exception {
            playerManager = allocate(StubPlayerManager.class);
            playerManager.key = initialPlayerKey;
            playerManager.seekable = true;
            playerManager.rawPlayer = createRawPlayer(() -> rawPlayerState);

            seekView = allocate(RecordingSeekView.class);
            seekView.timeBar = timeBar;
            playerView = allocate(StubPlayerView.class);
            controller = createMediaController(controllerState);

            activity = new TestPlaybackActivity(activityKey, playerManager, seekView, playerView);
            callback = field(activity, PlaybackActivity.class, "mPlayerCallback");
            bindingCallback = field(activity, PlaybackActivity.class, "bindingCallback");
        }

        void connectController() throws Exception {
            ListenableFuture<MediaController> future = Futures.immediateFuture(controller);
            set(activity, PlaybackActivity.class, "mControllerFuture", future);
            Method method = PlaybackActivity.class.getDeclaredMethod("onControllerConnected", ListenableFuture.class);
            method.setAccessible(true);
            method.invoke(activity, future);
        }
    }

    private static final class ControllerState {
        long durationMs = C.TIME_UNSET;
        boolean seekable;
        int playbackState = Player.STATE_READY;
        int seekToCalls;
        long lastSeekPositionMs = C.TIME_UNSET;
    }

    private static MediaController createMediaController(ControllerState state) throws Exception {
        MediaController controller = allocate(MediaController.class);
        Field implField = MediaController.class.getDeclaredField("impl");
        Class<?> implType = implField.getType();
        Object impl = Proxy.newProxyInstance(implType.getClassLoader(), new Class<?>[]{implType}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "isConnected":
                    return true;
                case "getDuration":
                    return state.durationMs;
                case "getPlaybackState":
                    return state.playbackState;
                case "seekTo":
                    state.seekToCalls++;
                    if (args != null && args.length > 0 && args[0] instanceof Long) {
                        state.lastSeekPositionMs = (Long) args[0];
                    }
                    return null;
                case "getAvailableCommands":
                    return buildCommands(state.seekable);
                default:
                    return defaultValue(method.getReturnType());
            }
        });
        set(controller, MediaController.class, "impl", impl);
        set(controller, MediaController.class, "applicationHandler", new Handler());
        return controller;
    }

    private static Player.Events buildEvents(int... eventIds) throws Exception {
        androidx.media3.common.FlagSet.Builder builder = new androidx.media3.common.FlagSet.Builder();
        androidx.media3.common.FlagSet flagSet = builder.build();
        java.util.Set<Integer> allowed = new java.util.HashSet<>();
        for (int id : eventIds) allowed.add(id);
        android.util.SparseBooleanArray flags = new android.util.SparseBooleanArray() {
            @Override
            public boolean get(int key) {
                return allowed.contains(key);
            }

            @Override
            public boolean get(int key, boolean valueIfKeyNotFound) {
                return allowed.contains(key) || valueIfKeyNotFound;
            }
        };
        set(flagSet, androidx.media3.common.FlagSet.class, "flags", flags);
        return new Player.Events(flagSet);
    }

    private static Player.Commands buildCommands(boolean seekable) throws Exception {
        Player.Commands commands = new Player.Commands.Builder().build();
        androidx.media3.common.FlagSet flagSet = field(commands, Player.Commands.class, "flags");
        android.util.SparseBooleanArray flags = new android.util.SparseBooleanArray() {
            @Override
            public boolean get(int key) {
                return seekable && key == Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM;
            }

            @Override
            public boolean get(int key, boolean valueIfKeyNotFound) {
                return get(key) || valueIfKeyNotFound;
            }
        };
        set(flagSet, androidx.media3.common.FlagSet.class, "flags", flags);
        return commands;
    }

    private static Player createRawPlayer(java.util.function.IntSupplier playbackState) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getPlaybackState":
                    return playbackState.getAsInt();
                case "isPlaying":
                    return playbackState.getAsInt() == Player.STATE_READY;
                case "getVideoSize":
                    return VideoSize.UNKNOWN;
                default:
                    return defaultValue(method.getReturnType());
            }
        });
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        if (type == short.class) return (short) 0;
        if (type == byte.class) return (byte) 0;
        if (type == char.class) return '\0';
        return null;
    }

    private static class StubPlayerManager extends PlayerManager {
        String key;
        Player rawPlayer;
        boolean seekable;

        StubPlayerManager() {
            super(null);
        }

        @Override
        public String getKey() {
            return key;
        }

        @Override
        public Player getPlayer() {
            return rawPlayer;
        }

        @Override
        public boolean isReleased() {
            return false;
        }

        @Override
        public boolean canSeek() {
            return seekable;
        }

        @Override
        public long getPosition() {
            return 0L;
        }

        @Override
        public long getDuration() {
            return TimeUnit.MINUTES.toMillis(30);
        }

        @Override
        public void bindPlayerView(PlayerView view) {
        }

        @Override
        public Uri getSelectedDanmakuUri() {
            return null;
        }
    }

    private static class RecordingSeekView extends PlayerSeekView {
        Player boundPlayer;
        RecordingTimeBar timeBar;

        RecordingSeekView() {
            super(null);
        }

        @Override
        public void setPlayer(@Nullable Player player) {
            boundPlayer = player;
        }

        @Override
        public TimeBar getTimeBar() {
            return timeBar;
        }
    }

    private static class StubPlayerView extends PlayerView {
        Player boundPlayer;

        StubPlayerView() {
            super(null);
        }

        @Override
        public Player getPlayer() {
            return boundPlayer;
        }

        @Override
        public void setPlayer(@Nullable Player player) {
            boundPlayer = player;
        }

        @Override
        public void setDanmakuSource(@Nullable Uri uri) {
        }
    }

    private static final class RecordingTimeBar implements TimeBar {
        boolean enabled = true;
        long keyTimeIncrementMs = C.TIME_UNSET;

        @Override
        public void addListener(OnScrubListener listener) {
        }

        @Override
        public void removeListener(OnScrubListener listener) {
        }

        @Override
        public void setKeyTimeIncrement(long time) {
            keyTimeIncrementMs = time;
        }

        @Override
        public void setKeyCountIncrement(int count) {
        }

        @Override
        public void setPosition(long position) {
        }

        @Override
        public void setBufferedPosition(long bufferedPosition) {
        }

        @Override
        public void setDuration(long duration) {
        }

        @Override
        public long getPreferredUpdateDelay() {
            return Long.MAX_VALUE;
        }

        @Override
        public void setAdGroupTimesMs(@Nullable long[] adGroupTimesMs, @Nullable boolean[] playedAdGroups, int adGroupCount) {
        }

        @Override
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }

    private static final class TestPlaybackActivity extends PlaybackActivity {
        String playbackKey;
        boolean bindingOwner = true;
        final StubPlayerManager playerManager;
        final RecordingSeekView seekView;
        final StubPlayerView playerView;
        final Intent intent = new Intent();
        final java.util.List<Boolean> scrubbingEvents = new java.util.ArrayList<>();
        private MutableLifecycle lifecycle;

        TestPlaybackActivity(String playbackKey, StubPlayerManager playerManager, RecordingSeekView seekView, StubPlayerView playerView) {
            this.playbackKey = playbackKey;
            this.playerManager = playerManager;
            this.seekView = seekView;
            this.playerView = playerView;
            ((MutableLifecycle) getLifecycle()).state = Lifecycle.State.STARTED;
        }

        @Override
        protected void onScrubbingChanged(boolean scrubbing) {
            scrubbingEvents.add(scrubbing);
        }

        @Override
        protected boolean isBindingOwner() {
            return bindingOwner;
        }

        @Override
        protected PlayerManager player() {
            return playerManager;
        }

        @NonNull
        @Override
        public Lifecycle getLifecycle() {
            if (lifecycle == null) lifecycle = new MutableLifecycle();
            return lifecycle;
        }

        @Override
        public Intent getIntent() {
            return intent;
        }

        @Override
        protected ViewBinding getBinding() {
            return () -> playerView;
        }

        @Override
        protected PlaybackService.NavigationCallback getNavigationCallback() {
            return null;
        }

        @Override
        protected PlayerSeekView getSeekView() {
            return seekView;
        }

        @Override
        protected PlayerView getPlayerView() {
            return playerView;
        }

        @Override
        protected String getPlaybackKey() {
            return playbackKey;
        }

        @Override
        protected void updatePlaybackScreen(@Nullable Player current) {
        }
    }

    private static final class MutableLifecycle extends Lifecycle {
        State state = State.INITIALIZED;

        @Override
        public void addObserver(@NonNull LifecycleObserver observer) {
        }

        @Override
        public void removeObserver(@NonNull LifecycleObserver observer) {
        }

        @NonNull
        @Override
        public State getCurrentState() {
            return state;
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocate(Class<T> type) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method allocateInstance = unsafeClass.getMethod("allocateInstance", Class.class);
        return (T) allocateInstance.invoke(unsafe, type);
    }

    @SuppressWarnings("unchecked")
    private static <T> T field(Object target, Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return (T) field.get(target);
    }

    private static void set(Object target, Class<?> type, String name, Object value) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
