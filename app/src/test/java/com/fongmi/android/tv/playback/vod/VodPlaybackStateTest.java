package com.fongmi.android.tv.playback.vod;

import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;

import org.junit.Test;

import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class VodPlaybackStateTest {

    @Test
    public void shouldNormalizeMissingEpisodePositionToFirstEpisode() {
        VodPlaybackState state = new VodPlaybackState();
        Flag flag = createFlagWithTwoEpisodes();
        flag.setPosition(-1);
        state.setFlags(Collections.singletonList(flag));

        Episode episode = state.getEpisode();

        assertSame(flag.getEpisodes().get(0), episode);
        assertEquals(0, flag.getPosition());
        assertTrue(flag.getEpisodes().get(0).isSelected());
        assertFalse(flag.getEpisodes().get(1).isSelected());
    }

    @Test
    public void shouldNormalizeOutOfBoundsEpisodePositionToFirstEpisode() {
        VodPlaybackState state = new VodPlaybackState();
        Flag flag = createFlagWithTwoEpisodes();
        flag.setPosition(5);
        state.setFlags(Collections.singletonList(flag));

        Episode episode = state.getEpisode();

        assertSame(flag.getEpisodes().get(0), episode);
        assertEquals(0, flag.getPosition());
        assertTrue(flag.getEpisodes().get(0).isSelected());
        assertFalse(flag.getEpisodes().get(1).isSelected());
    }

    @Test
    public void shouldKeepCurrentEpisodeWhenReversingEpisodes() {
        Flag flag = createFlagWithTwoEpisodes();
        Episode first = flag.getEpisodes().get(0);
        flag.toggle(true, first);

        VodPlaybackController.reverseEpisodesKeepingCurrent(flag);

        assertSame(first, flag.getEpisodes().get(1));
        assertEquals(1, flag.getPosition());
        assertTrue(first.isSelected());
        assertFalse(flag.getEpisodes().get(0).isSelected());
    }

    @Test
    public void shouldDeriveImplicitSeasonFromMediaTitleAndCatalogue() {
        VodPlaybackState state = new VodPlaybackState();
        assertEquals(null, state.getMediaSeason());

        com.fongmi.android.tv.bean.Vod season2 = new com.fongmi.android.tv.bean.Vod();
        season2.setName("庆余年2");
        Flag flag2 = new Flag("line");
        flag2.getEpisodes().add(Episode.create("第1集", "u1"));
        flag2.getEpisodes().add(Episode.create("第12集", "u12"));
        season2.setFlags(Collections.singletonList(flag2));
        state.setMedia(season2);
        assertEquals(Integer.valueOf(2), state.getMediaSeason());

        com.fongmi.android.tv.bean.Vod unseasoned = new com.fongmi.android.tv.bean.Vod();
        unseasoned.setName("庆余年");
        unseasoned.setFlags(Collections.singletonList(flag2));
        state.setMedia(unseasoned);
        assertEquals(Integer.valueOf(1), state.getMediaSeason());

        com.fongmi.android.tv.bean.Vod mixed = new com.fongmi.android.tv.bean.Vod();
        mixed.setName("Show");
        Flag mixedFlag = new Flag("line");
        mixedFlag.getEpisodes().add(Episode.create("S01E01", "s1e1"));
        mixedFlag.getEpisodes().add(Episode.create("S02E01", "s2e1"));
        mixed.setFlags(Collections.singletonList(mixedFlag));
        state.setMedia(mixed);
        assertEquals(null, state.getMediaSeason());
    }

    private Flag createFlagWithTwoEpisodes() {
        Flag flag = new Flag("main");
        flag.getEpisodes().add(Episode.create("01", "url1"));
        flag.getEpisodes().add(Episode.create("02", "url2"));
        return flag;
    }
}
