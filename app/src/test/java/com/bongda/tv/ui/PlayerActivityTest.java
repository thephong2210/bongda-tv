package com.bongda.tv.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Intent;

import com.bongda.tv.model.FootballMatch;
import com.bongda.tv.model.StreamSource;
import com.bongda.tv.player.DualSyncPlayerController;
import com.bongda.tv.player.VideoQualityPolicy;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class PlayerActivityTest {

    @Test
    public void filterSelectableCommentaryIndices_excludesActiveVideoUrlAndEmptyEntries() {
        StreamSource vid = new StreamSource(
                "v1", "HD", "https://cdn.example/same.m3u8", "", "", "HLS", "1080p", 50f, false, "X");
        StreamSource dupBlv = new StreamSource(
                "c1", "BLV Same", "https://cdn.example/same.m3u8", "", "", "HLS", "720p", 30f, true, "X");
        StreamSource altBlv = new StreamSource(
                "c2", "BLV Alt", "https://cdn.example/alt.m3u8", "", "", "HLS", "720p", 30f, true, "X");
        StreamSource emptyBlv = new StreamSource(
                "c3", "BLV Empty", "", "", "", "HLS", "720p", 30f, true, "X");
        StreamSource flvBlv = new StreamSource(
                "c4", "BLV FLV", "https://cdn.example/c.flv", "", "", "FLV", "720p", 30f, true, "X");

        List<Integer> filtered = PlayerActivity.filterSelectableCommentaryIndices(
                Arrays.asList(dupBlv, altBlv, null, emptyBlv, flvBlv), vid);
        assertEquals(Collections.singletonList(1), filtered);

        List<Integer> allWhenNoVideo = PlayerActivity.filterSelectableCommentaryIndices(
                Arrays.asList(dupBlv, flvBlv, altBlv), null);
        assertEquals(Arrays.asList(0, 2), allWhenNoVideo);

        assertTrue(PlayerActivity.filterSelectableCommentaryIndices(null, vid).isEmpty());
    }

    @Test
    public void filterSelectableVideoIndices_prefersPlayableHlsAndFallsBackWhenAllFlv() {
        StreamSource flv = new StreamSource(
                "fv", "FLV", "https://cdn.example/v.flv", "", "", "FLV", "1080p", 30f, false, "X");
        StreamSource hls1 = new StreamSource(
                "hv1", "HLS 1", "https://cdn.example/v1.m3u8", "", "", "HLS", "1080p", 50f, false, "X");
        StreamSource empty = new StreamSource(
                "ev", "Empty", "", "", "", "HLS", "720p", 30f, false, "X");
        StreamSource hls2 = new StreamSource(
                "hv2", "HLS 2", "https://cdn.example/v2.m3u8", "", "", "HLS", "720p", 30f, false, "X");

        assertEquals(Arrays.asList(1, 4),
                PlayerActivity.filterSelectableVideoIndices(Arrays.asList(flv, hls1, null, empty, hls2)));
        assertEquals(Collections.singletonList(0),
                PlayerActivity.filterSelectableVideoIndices(Arrays.asList(flv, empty, null)));
        assertTrue(PlayerActivity.filterSelectableVideoIndices(null).isEmpty());
    }

    @Test
    public void shouldAnimateHud_andOnNewIntentOverride_matchAccessibilityAndLifecycleContract()
            throws NoSuchMethodException {
        assertTrue(PlayerActivity.shouldAnimateHud(true));
        assertFalse(PlayerActivity.shouldAnimateHud(false));
        assertEquals(PlayerActivity.class,
                PlayerActivity.class.getDeclaredMethod("onNewIntent", Intent.class).getDeclaringClass());
    }

    @Test
    public void classifySyncToast_andBufferingGuard_coverResetAndErrorBranches() {
        DualSyncPlayerController.SyncShiftPlan cleanReset =
                new DualSyncPlayerController.SyncShiftPlan(0L, -5_000L, 5_000L, 0L, 0L, 0L, false, false);
        assertEquals(PlayerActivity.SYNC_TOAST_RESET, PlayerActivity.classifySyncToast(cleanReset, 0L, true));

        DualSyncPlayerController.SyncShiftPlan limitedReset =
                new DualSyncPlayerController.SyncShiftPlan(10_000L, -5_000L, 2_000L, 3_000L, 0L, 0L, true, false);
        assertEquals(PlayerActivity.SYNC_TOAST_BUFFER_LIMITED, PlayerActivity.classifySyncToast(limitedReset, 0L, true));

        DualSyncPlayerController.SyncShiftPlan holdReset =
                new DualSyncPlayerController.SyncShiftPlan(0L, 10_000L, -4_000L, 0L, 6_000L, 6_000L, false, false);
        assertEquals(PlayerActivity.SYNC_TOAST_HOLD, PlayerActivity.classifySyncToast(holdReset, 0L, true));

        DualSyncPlayerController.SyncShiftPlan clampLimit =
                new DualSyncPlayerController.SyncShiftPlan(60_000L, 0L, 0L, 0L, 0L, 0L, false, true);
        assertEquals(PlayerActivity.SYNC_TOAST_LIMIT, PlayerActivity.classifySyncToast(clampLimit, 5_000L, false));

        DualSyncPlayerController.SyncShiftPlan later =
                new DualSyncPlayerController.SyncShiftPlan(1_000L, 1_000L, -1_000L, 0L, 0L, 0L, false, false);
        assertEquals(PlayerActivity.SYNC_TOAST_LATER, PlayerActivity.classifySyncToast(later, 1_000L, false));

        DualSyncPlayerController.SyncShiftPlan earlier =
                new DualSyncPlayerController.SyncShiftPlan(-1_000L, -1_000L, 1_000L, 0L, 0L, 0L, false, false);
        assertEquals(PlayerActivity.SYNC_TOAST_EARLIER, PlayerActivity.classifySyncToast(earlier, -1_000L, false));

        assertFalse(PlayerActivity.shouldHandleBufferingEvent(true));
        assertTrue(PlayerActivity.shouldHandleBufferingEvent(false));
    }

    @Test
    public void shouldAutoPairCommentary_andPickBestCommentaryIndex_requirePlayableHlsVideo() {
        StreamSource flvVid = new StreamSource(
                "fv", "FLV HD", "https://cdn.example/live/v.flv", "", "", "FLV", "1080p", 30f, false, "VeBo");
        StreamSource hlsVid = new StreamSource(
                "hv", "HLS HD", "https://cdn.example/live/v.m3u8", "", "", "HLS", "1080p", 50f, false, "Hoa Đào");
        StreamSource flvBlv = new StreamSource(
                "fc", "FLV BLV", "https://cdn.example/live/c.flv", "", "", "FLV", "720p", 30f, true, "VeBo");
        StreamSource enHls = new StreamSource(
                "en", "EN", "https://cdn.example/live/en.m3u8", "", "", "HLS", "720p", 30f, false, "X", true, 900, "");
        StreamSource vnOffline = new StreamSource(
                "vn0", "VN Off", "https://cdn.example/live/vn0.m3u8", "", "", "HLS", "720p", 30f, true, "VeBo", false, 999, "");
        StreamSource vnLive = new StreamSource(
                "vn1", "VN Live", "https://cdn.example/live/vn1.m3u8", "", "", "HLS", "720p", 30f, true, "VeBo", true, 100, "");
        StreamSource sameAsVid = new StreamSource(
                "dup", "Dup", "https://cdn.example/live/v.m3u8", "", "", "HLS", "1080p", 50f, true, "Hoa Đào", true, 500, "");

        FootballMatch flvVideoWithTwoHlsBlv = new FootballMatch(
                "m1", "Felgueiras", "Academica", "", "", "Hạng 2 Bồ Đào Nha",
                1000L, true, "0 - 0", "VeBo",
                Collections.singletonList(flvVid), Arrays.asList(vnOffline, vnLive));
        assertFalse(PlayerActivity.shouldAutoPairCommentary(flvVideoWithTwoHlsBlv));
        assertFalse(PlayerActivity.shouldAutoPairCommentary(null));

        FootballMatch mixedWithHlsVideo = new FootballMatch(
                "m2", "Gent", "Antwerp", "", "", "VĐQG Bỉ",
                1000L, true, "1 - 0", "VeBo + Hoa Đào",
                Arrays.asList(flvVid, hlsVid), Arrays.asList(flvBlv, sameAsVid, enHls, vnOffline, vnLive));
        assertTrue(PlayerActivity.shouldAutoPairCommentary(mixedWithHlsVideo));
        assertEquals(4, PlayerActivity.pickBestCommentaryIndex(mixedWithHlsVideo.commentarySources, hlsVid));
        assertEquals(2, PlayerActivity.pickBestCommentaryIndex(Arrays.asList(flvBlv, sameAsVid, enHls), hlsVid));
        assertEquals(1, PlayerActivity.pickBestCommentaryIndex(Arrays.asList(flvBlv, vnOffline, enHls), hlsVid));
        assertEquals(-1, PlayerActivity.pickBestCommentaryIndex(Arrays.asList(flvBlv, sameAsVid), hlsVid));
    }

    @Test
    public void pickBestVideoIndex_respectsDeviceCapsAndQualityCap() {
        StreamSource flv = new StreamSource(
                "flv", "FLV", "https://cdn.example/live.flv", "", "", "FLV", "4K", 60f, false, "X");
        StreamSource hd720 = new StreamSource(
                "720", "HD", "https://cdn.example/720.m3u8", "", "", "HLS", "720p", 30f, false, "X");
        StreamSource fhd1080 = new StreamSource(
                "1080", "FHD", "https://cdn.example/1080.m3u8", "", "", "HLS", "1080p", 50f, false, "X");
        StreamSource uhd4k = new StreamSource(
                "4k", "4K", "https://cdn.example/2160p.m3u8", "", "", "HLS", "4K", 50f, false, "X");

        VideoQualityPolicy.DeviceVideoCapabilities tv4k =
                new VideoQualityPolicy.DeviceVideoCapabilities(
                        true, false, false, false, true, true, true, false, false, 256, 3840, 2160);
        VideoQualityPolicy.DeviceVideoCapabilities tv1080 =
                VideoQualityPolicy.DeviceVideoCapabilities.conservativeDefault();

        List<StreamSource> all = Arrays.asList(flv, hd720, fhd1080, uhd4k);
        assertEquals(3, PlayerActivity.pickBestVideoIndex(all, tv4k, VideoQualityPolicy.MODE_AUTO));
        assertEquals(2, PlayerActivity.pickBestVideoIndex(all, tv1080, VideoQualityPolicy.MODE_AUTO));
        assertEquals(2, PlayerActivity.pickBestVideoIndex(all, tv4k, VideoQualityPolicy.MODE_1080P));
        assertEquals(1, PlayerActivity.pickBestVideoIndex(all, tv4k, VideoQualityPolicy.MODE_720P));
        // If every playable URL exceeds cap, pick the lowest tier above cap (1080p before 4K)
        assertEquals(1, PlayerActivity.pickBestVideoIndex(
                Arrays.asList(uhd4k, fhd1080), tv4k, VideoQualityPolicy.MODE_720P));
        assertEquals(0, PlayerActivity.pickBestVideoIndex(
                Collections.singletonList(uhd4k), tv1080, VideoQualityPolicy.MODE_AUTO));
        assertEquals(-1, PlayerActivity.pickBestVideoIndex(Collections.emptyList(), tv4k, VideoQualityPolicy.MODE_AUTO));

        // 4K50-only TV prefers 4K50 over 4K60 (including URL/label FPS hint when fpsHint <= 0)
        VideoQualityPolicy.DeviceVideoCapabilities tv4k50 =
                new VideoQualityPolicy.DeviceVideoCapabilities(
                        true, false, false, false, true, false, false, false, false, 256, 3840, 2160);
        StreamSource uhd60 = new StreamSource(
                "4k60", "4K 60fps", "https://cdn.example/2160p60.m3u8", "", "", "HLS", "4K60", 0f, false, "X");
        StreamSource uhd50 = new StreamSource(
                "4k50", "4K 50fps", "https://cdn.example/2160p50.m3u8", "", "", "HLS", "4K50", 0f, false, "X");
        assertEquals(1, PlayerActivity.pickBestVideoIndex(
                Arrays.asList(uhd60, uhd50), tv4k50, VideoQualityPolicy.MODE_AUTO));
        assertEquals(0, PlayerActivity.pickBestVideoIndex(
                Arrays.asList(uhd60, uhd50), tv4k, VideoQualityPolicy.MODE_AUTO));
    }

    @Test
    public void resolveQualityLabelKey_surfacesActive1080pFallbackState() {
        assertEquals(PlayerActivity.QUALITY_LABEL_1080P_FALLBACK,
                PlayerActivity.resolveQualityLabelKey(VideoQualityPolicy.MODE_AUTO, true));
        assertEquals(PlayerActivity.QUALITY_LABEL_1080P_FALLBACK,
                PlayerActivity.resolveQualityLabelKey(VideoQualityPolicy.MODE_4K, true));
        assertEquals(PlayerActivity.QUALITY_LABEL_AUTO,
                PlayerActivity.resolveQualityLabelKey(VideoQualityPolicy.MODE_AUTO, false));
        assertEquals(PlayerActivity.QUALITY_LABEL_4K,
                PlayerActivity.resolveQualityLabelKey(VideoQualityPolicy.MODE_4K, false));
        assertEquals(PlayerActivity.QUALITY_LABEL_1080P,
                PlayerActivity.resolveQualityLabelKey(VideoQualityPolicy.MODE_1080P, false));
        assertEquals(PlayerActivity.QUALITY_LABEL_720P,
                PlayerActivity.resolveQualityLabelKey(VideoQualityPolicy.MODE_720P, false));
    }

    @Test
    public void resolveKeyActionDeltaMs_usesVodSeekStepsForShowcaseVodAndSyncStepsForLive() {
        assertEquals(-10_000L, PlayerActivity.resolveKeyActionDeltaMs(true, false, false));
        assertEquals(10_000L, PlayerActivity.resolveKeyActionDeltaMs(true, false, true));
        assertEquals(-30_000L, PlayerActivity.resolveKeyActionDeltaMs(true, true, false));
        assertEquals(30_000L, PlayerActivity.resolveKeyActionDeltaMs(true, true, true));

        assertEquals(-1_000L, PlayerActivity.resolveKeyActionDeltaMs(false, false, false));
        assertEquals(1_000L, PlayerActivity.resolveKeyActionDeltaMs(false, false, true));
        assertEquals(-5_000L, PlayerActivity.resolveKeyActionDeltaMs(false, true, false));
        assertEquals(5_000L, PlayerActivity.resolveKeyActionDeltaMs(false, true, true));
    }
}
