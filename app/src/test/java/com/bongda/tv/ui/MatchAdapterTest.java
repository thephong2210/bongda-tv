package com.bongda.tv.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.bongda.tv.R;
import com.bongda.tv.model.FootballMatch;
import com.bongda.tv.model.StreamSource;
import com.bongda.tv.net.MatchFilterAndSorter;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

public final class MatchAdapterTest {

    @Test
    public void stableItemId_isDeterministicAndDistinguishesIdsAndKickoffTimes() {
        long id1 = MatchAdapter.stableItemId("gv:1001", 1796650000000L);
        long id1Again = MatchAdapter.stableItemId("gv:1001", 1796650000000L);
        long id2 = MatchAdapter.stableItemId("gv:1002", 1796650000000L);
        long id1DifferentTime = MatchAdapter.stableItemId("gv:1001", 1796653600000L);
        long idNull = MatchAdapter.stableItemId(null, 0L);

        assertEquals(id1, id1Again);
        assertNotEquals(id1, id2);
        assertNotEquals(id1, id1DifferentTime);
        assertNotEquals(id1, idNull);
    }

    @Test
    public void classifyStreamAvailability_andAssembleContentDescription_coverAllStates() {
        StreamSource vid = new StreamSource("v1", "HD", "https://cdn.example/v.m3u8", "", "", "HLS", "1080p", 50f, false, "X");
        StreamSource blv = new StreamSource("c1", "BLV", "https://cdn.example/c.m3u8", "", "", "HLS", "720p", 30f, true, "X");

        FootballMatch none = new FootballMatch("m0", "A", "B", "", "", "League", 1000L, false, "", "X",
                Collections.emptyList(), Collections.emptyList());
        FootballMatch dual = new FootballMatch("m1", "A", "B", "", "", "League", 1000L, true, "1 - 0", "X",
                Collections.singletonList(vid), Collections.singletonList(blv), "", "H1", "", 1, 0, false);
        FootballMatch vidOnly = new FootballMatch("m2", "A", "B", "", "", "League", 1000L, true, "0 - 0", "X",
                Collections.singletonList(vid), Collections.emptyList());
        FootballMatch blvOnly = new FootballMatch("m3", "A", "B", "", "", "League", 1000L, true, "0 - 0", "X",
                Collections.emptyList(), Collections.singletonList(blv));
        StreamSource flvVid = new StreamSource("fv", "FLV", "https://cdn.example/v.flv", "", "", "FLV", "720p", 30f, false, "X");
        FootballMatch flvVidWithHlsBlv = new FootballMatch("m4", "A", "B", "", "", "League", 1000L, true, "0 - 0", "X",
                Collections.singletonList(flvVid), Collections.singletonList(blv));
        FootballMatch flvOnly = new FootballMatch("m5", "A", "B", "", "", "League", 1000L, true, "0 - 0", "X",
                Collections.singletonList(flvVid), Collections.emptyList());
        StreamSource sameUrlBlv = new StreamSource("c_dup", "BLV", "https://cdn.example/v.m3u8", "", "", "HLS", "1080p", 50f, true, "X");
        FootballMatch sameUrlPair = new FootballMatch("m6", "A", "B", "", "", "League", 1000L, true, "0 - 0", "X",
                Collections.singletonList(vid), Collections.singletonList(sameUrlBlv));

        assertEquals(MatchAdapter.STREAM_CD_NONE, MatchAdapter.classifyStreamAvailability(null));
        assertEquals(MatchAdapter.STREAM_CD_NONE, MatchAdapter.classifyStreamAvailability(none));
        assertEquals(MatchAdapter.STREAM_CD_DUAL, MatchAdapter.classifyStreamAvailability(dual));
        assertEquals(MatchAdapter.STREAM_CD_VIDEO_ONLY, MatchAdapter.classifyStreamAvailability(vidOnly));
        assertEquals(MatchAdapter.STREAM_CD_BLV_ONLY, MatchAdapter.classifyStreamAvailability(blvOnly));
        assertEquals(MatchAdapter.STREAM_CD_BLV_ONLY, MatchAdapter.classifyStreamAvailability(flvVidWithHlsBlv));
        assertEquals(MatchAdapter.STREAM_CD_NONE, MatchAdapter.classifyStreamAvailability(flvOnly));
        assertEquals(MatchAdapter.STREAM_CD_VIDEO_ONLY, MatchAdapter.classifyStreamAvailability(sameUrlPair));

        String cdFull = MatchAdapter.assembleContentDescription(
                "A vs B, League, đang trực tiếp H1, 1 - 0",
                ", có luồng hình HD và BLV Tiếng Việt",
                1,
                ", 1 thẻ đỏ",
                true,
                ", đã ghim yêu thích");
        assertTrue(cdFull.contains("1 - 0"));
        assertTrue(cdFull.contains("BLV"));
        assertTrue(cdFull.contains("1 thẻ đỏ"));
        assertTrue(cdFull.contains("yêu thích"));

        String cdPlain = MatchAdapter.assembleContentDescription(
                "A vs B, League, chưa đá", ", chưa có luồng phát", 0, ", 0 thẻ đỏ", false, ", đã ghim yêu thích");
        assertEquals("A vs B, League, chưa đá, chưa có luồng phát", cdPlain);
    }

    @Test
    public void shouldAnimateFocus_respectsReducedMotionFlag() {
        assertTrue(MatchAdapter.shouldAnimateFocus(true));
        assertFalse(MatchAdapter.shouldAnimateFocus(false));
    }

    @Test
    public void mainActivityLeagueChipHelpers_preserveFocusAndRedirectNextFocusDown() {
        assertFalse(MainActivity.isLeagueListUnchanged(null, Arrays.asList("Premier League", "La Liga")));
        assertTrue(MainActivity.isLeagueListUnchanged(
                Arrays.asList("Premier League", "La Liga"),
                Arrays.asList("Premier League", "La Liga")));
        assertFalse(MainActivity.isLeagueListUnchanged(
                Arrays.asList("Premier League", "La Liga"),
                Arrays.asList("Premier League", "Serie A")));

        assertNull(MainActivity.resolveFocusRestoreLeagueKey(null, Arrays.asList("Premier League")));
        assertEquals(MatchFilterAndSorter.LEAGUE_ALL,
                MainActivity.resolveFocusRestoreLeagueKey(MatchFilterAndSorter.LEAGUE_ALL, Arrays.asList("Premier League")));
        assertEquals("Premier League",
                MainActivity.resolveFocusRestoreLeagueKey("Premier League", Arrays.asList("Premier League", "La Liga")));
        assertEquals(MatchFilterAndSorter.LEAGUE_ALL,
                MainActivity.resolveFocusRestoreLeagueKey("Serie A", Arrays.asList("Premier League", "La Liga")));

        assertEquals(R.id.hero_btn_watch, MainActivity.resolveLeagueChipNextFocusDownId(true, false));
        assertEquals(R.id.hero_btn_watch, MainActivity.resolveLeagueChipNextFocusDownId(true, true));
        assertEquals(R.id.recycler_content, MainActivity.resolveLeagueChipNextFocusDownId(false, false));
        assertEquals(R.id.btn_empty_retry, MainActivity.resolveLeagueChipNextFocusDownId(false, true));
    }
}
