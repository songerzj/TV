package com.fongmi.android.tv.playback;

import com.fongmi.android.tv.player.PlayerManager;

import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class PlaybackResetTest {

    @Test
    public void afterErrorShouldClearMediaItemsAndResetPlayerInOrder() throws Exception {
        RecordingPlayerManager player = allocate(RecordingPlayerManager.class);
        player.calls = new ArrayList<>();

        PlaybackReset.afterError(player, () -> player.calls.add("beforeReset"));

        assertEquals(
                List.of("beforeReset", "resetTrack", "reset", "stop", "clearMediaItems", "clear"),
                player.calls
        );
    }

    private static class RecordingPlayerManager extends PlayerManager {
        List<String> calls;

        RecordingPlayerManager() {
            super(null);
        }

        @Override
        public String getKey() {
            return "";
        }

        @Override
        public void resetTrack() {
            calls.add("resetTrack");
        }

        @Override
        public void reset() {
            calls.add("reset");
        }

        @Override
        public void stop() {
            calls.add("stop");
        }

        @Override
        public void clearMediaItems() {
            calls.add("clearMediaItems");
        }

        @Override
        public void clear() {
            calls.add("clear");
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
}
