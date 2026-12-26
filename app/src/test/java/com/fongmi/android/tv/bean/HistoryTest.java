package com.fongmi.android.tv.bean;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class HistoryTest {

    @Test
    public void isSameContentShouldHandleNullOtherAndNullFieldsSafely() {
        History emptyA = new History();
        History emptyB = new History();
        assertFalse(emptyA.isSameContent(null));
        assertTrue(emptyA.isSameContent(emptyB));

        History populated = new History();
        populated.setVodName("Test Show");
        populated.setVodPic("https://example.com/poster.jpg");
        populated.setVodFlag("Line 1");
        populated.setVodRemarks("EP 01");
        populated.setPosition(1200L);
        populated.setDuration(2400L);
        populated.setCreateTime(5000L);

        assertFalse(emptyA.isSameContent(populated));
        assertFalse(populated.isSameContent(emptyA));

        History clone = new History();
        clone.setVodName("Test Show");
        clone.setVodPic("https://example.com/poster.jpg");
        clone.setVodFlag("Line 1");
        clone.setVodRemarks("EP 01");
        clone.setPosition(1200L);
        clone.setDuration(2400L);
        clone.setCreateTime(5000L);
        assertTrue(populated.isSameContent(clone));

        clone.setVodPic(null);
        assertFalse(populated.isSameContent(clone));
        assertFalse(clone.isSameContent(populated));

        clone.setVodPic("https://example.com/poster.jpg");
        clone.setPosition(1500L);
        assertFalse(populated.isSameContent(clone));

        clone.setPosition(1200L);
        clone.setCreateTime(6000L);
        assertFalse(populated.isSameContent(clone));
    }

    @Test
    public void keyAccessorsShouldBeBoundsSafeAndNullSafe() {
        History threePart = new History();
        threePart.setKey("siteA@@@vod123@@@2");
        assertEquals("siteA", threePart.getSiteKey());
        assertEquals("vod123", threePart.getVodId());

        History twoPart = new History();
        twoPart.setKey("siteA@@@vod123");
        assertEquals("siteA", twoPart.getSiteKey());
        assertEquals("vod123", twoPart.getVodId());

        History singlePart = new History();
        singlePart.setKey("malformedKeyWithoutDelimiter");
        assertEquals("malformedKeyWithoutDelimiter", singlePart.getSiteKey());
        assertEquals("", singlePart.getVodId());

        History emptyKey = new History();
        emptyKey.setKey("");
        assertEquals("", emptyKey.getSiteKey());
        assertEquals("", emptyKey.getVodId());

        History nullKey = new History();
        nullKey.setKey(null);
        assertEquals("", nullKey.getSiteKey());
        assertEquals("", nullKey.getVodId());

        History trailingDelimiter = new History();
        trailingDelimiter.setKey("siteA@@@");
        assertEquals("siteA", trailingDelimiter.getSiteKey());
        assertEquals("", trailingDelimiter.getVodId());

        History embeddedDelimiters = new History();
        embeddedDelimiters.setKey("siteA@@@part1@@@part2@@@2");
        assertEquals("siteA", embeddedDelimiters.getSiteKey());
        assertEquals("part1@@@part2", embeddedDelimiters.getVodId());

        History numericVodIdWithCid = new History();
        numericVodIdWithCid.setCid(2);
        numericVodIdWithCid.setKey("siteA@@@show@@@2024@@@2");
        assertEquals("siteA", numericVodIdWithCid.getSiteKey());
        assertEquals("show@@@2024", numericVodIdWithCid.getVodId());

        History twoPartNumericVodId = new History();
        twoPartNumericVodId.setCid(2);
        twoPartNumericVodId.setKey("siteA@@@2");
        assertEquals("siteA", twoPartNumericVodId.getSiteKey());
        assertEquals("2", twoPartNumericVodId.getVodId());
    }

    @Test
    public void canonicalMatchShouldPickNewestLegacyRowAndReportAllStaleKeys() {
        History olderBare = new History();
        olderBare.setKey("siteA@@@vod123");
        olderBare.setCreateTime(1_000L);
        olderBare.setVodRemarks("第03集");

        History newerLegacy = new History();
        newerLegacy.setKey("siteA@@@vod123@@@2");
        newerLegacy.setCreateTime(3_000L);
        newerLegacy.setVodRemarks("第12集");

        History otherVideo = new History();
        otherVideo.setKey("siteA@@@vod999@@@2");
        otherVideo.setCreateTime(5_000L);

        History malformed = new History();
        malformed.setKey("siteA@@@");
        malformed.setCreateTime(9_000L);

        java.util.List<History> rows = java.util.Arrays.asList(olderBare, newerLegacy, otherVideo, malformed);
        History matched = History.findCanonicalMatch("siteA@@@vod123@@@1", rows);
        assertTrue(matched == newerLegacy);

        java.util.List<String> stale = History.findStaleCanonicalKeys("siteA@@@vod123@@@1", rows);
        assertEquals(java.util.Arrays.asList("siteA@@@vod123", "siteA@@@vod123@@@2"), stale);

        assertEquals(null, History.findCanonicalMatch("siteA@@@", rows));
        assertTrue(History.findStaleCanonicalKeys("siteA@@@", rows).isEmpty());
    }
}
