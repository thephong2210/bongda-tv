package com.bongda.tv.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.bongda.tv.model.FootballMatch;
import com.bongda.tv.model.StreamSource;
import com.bongda.tv.net.DohHttpClient;
import com.bongda.tv.proxy.LiveSyncHlsProxyServer;

import org.junit.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

public final class DualSyncOffsetTest {

    @Test
    public void clampOffsetMs_enforcesBroadcastBounds() {
        assertEquals(-30_000L, DualSyncPlayerController.clampOffsetMs(-45_000L));
        assertEquals(-30_000L, DualSyncPlayerController.clampOffsetMs(-30_000L));
        assertEquals(0L, DualSyncPlayerController.clampOffsetMs(0L));
        assertEquals(12_500L, DualSyncPlayerController.clampOffsetMs(12_500L));
        assertEquals(60_000L, DualSyncPlayerController.clampOffsetMs(60_000L));
        assertEquals(60_000L, DualSyncPlayerController.clampOffsetMs(95_000L));
    }

    @Test
    public void streamSource_isPlayableHlsHandlesUppercaseAndEmpty() {
        StreamSource upper = new StreamSource(
                "s1", "HD", "https://cdn.example/live/STREAM.M3U8", "", "", StreamSource.KIND_FLV, "1080p", 50f, false, "X");
        assertTrue(upper.isPlayableHls());

        StreamSource empty = new StreamSource(
                "s2", "Empty", "", "", "", StreamSource.KIND_HLS, "720p", 30f, false, "X");
        assertFalse(empty.isPlayableHls());

        StreamSource flvOnly = new StreamSource(
                "s3", "FLV", "https://cdn.example/live/stream.flv", "", "", StreamSource.KIND_FLV, "720p", 30f, true, "X");
        assertFalse(flvOnly.isPlayableHls());
    }

    @Test
    public void footballMatch_prefersLiveVietnameseHlsCommentaryAndClampsCards() {
        StreamSource foreign = new StreamSource(
                "f1", "EN", "https://cdn.example/en.m3u8", "", "", StreamSource.KIND_HLS, "720p", 30f, false, "X", true, 500, "");
        StreamSource vnOffline = new StreamSource(
                "v0", "BLV Offline", "https://cdn.example/vn0.m3u8", "", "", StreamSource.KIND_HLS, "720p", 30f, true, "X", false, 999, "");
        StreamSource vnLive = new StreamSource(
                "v1", "BLV Live", "https://cdn.example/vn1.m3u8", "", "", StreamSource.KIND_HLS, "720p", 30f, true, "X", true, 100, "");

        FootballMatch m = new FootballMatch(
                "m1", "Real Madrid", "Barcelona", "", "", "La Liga",
                1000L, true, "1 - 1", "VeBo",
                Collections.emptyList(), Arrays.asList(foreign, vnOffline, vnLive),
                "", "H2", "HT 1-0", -2, 3, false);

        assertEquals(0, m.homeRedCards);
        assertEquals(3, m.awayRedCards);
        assertNotNull(m.getBestCommentarySource());
        assertEquals("v1", m.getBestCommentarySource().id);
        assertEquals(3, m.getTotalStreamCount());
        assertFalse(m.hasDualSyncStreams());
        assertTrue(m.hasAnyPlayableStream());
    }

    @Test
    public void footballMatch_dualAndPlayableRequireHlsAndDistinctCommentaryUrl() {
        StreamSource flvVid = new StreamSource(
                "fv1", "FLV HD", "https://cdn.example/live/v.flv", "", "", StreamSource.KIND_FLV, "1080p", 30f, false, "VeBo");
        StreamSource flvBlv = new StreamSource(
                "fc1", "FLV BLV", "https://cdn.example/live/c.flv", "", "", StreamSource.KIND_FLV, "720p", 30f, true, "VeBo");
        StreamSource hlsVid1 = new StreamSource(
                "hv1", "HLS HD 1", "https://cdn.example/live/v1.m3u8", "", "", StreamSource.KIND_HLS, "1080p", 50f, false, "Hoa Đào");
        StreamSource hlsVid2 = new StreamSource(
                "hv2", "HLS HD 2", "https://cdn.example/live/v2.m3u8", "", "", StreamSource.KIND_HLS, "720p", 30f, false, "Hoa Đào");
        StreamSource hlsBlvSameAsVid1 = new StreamSource(
                "hc_same", "BLV Dup", "https://cdn.example/live/v1.m3u8", "", "", StreamSource.KIND_HLS, "1080p", 50f, true, "Hoa Đào", true, 500, "");
        StreamSource hlsBlvDistinct = new StreamSource(
                "hc2", "BLV Distinct", "https://cdn.example/live/c2.m3u8", "", "", StreamSource.KIND_HLS, "720p", 30f, true, "VeBo", true, 100, "");

        FootballMatch flvVidWithHlsBlv = new FootballMatch(
                "m1", "A", "B", "", "", "League", 1000L, true, "0 - 0", "VeBo",
                Collections.singletonList(flvVid), Collections.singletonList(hlsBlvDistinct));
        assertFalse(flvVidWithHlsBlv.hasDualSyncStreams());
        assertTrue(flvVidWithHlsBlv.hasAnyPlayableStream());
        assertNull(flvVidWithHlsBlv.getBestVideoSource());
        assertEquals("hc2", flvVidWithHlsBlv.getBestCommentarySource().id);

        FootballMatch flvOnly = new FootballMatch(
                "m2", "A", "B", "", "", "League", 1000L, true, "0 - 0", "VeBo",
                Collections.singletonList(flvVid), Collections.singletonList(flvBlv));
        assertFalse(flvOnly.hasDualSyncStreams());
        assertFalse(flvOnly.hasAnyPlayableStream());
        assertNull(flvOnly.getBestVideoSource());
        assertNull(flvOnly.getBestCommentarySource());

        FootballMatch sameUrlOnly = new FootballMatch(
                "m3", "A", "B", "", "", "League", 1000L, true, "0 - 0", "Hoa Đào",
                Collections.singletonList(hlsVid1), Collections.singletonList(hlsBlvSameAsVid1));
        assertFalse(sameUrlOnly.hasDualSyncStreams());
        assertTrue(sameUrlOnly.hasAnyPlayableStream());
        assertNull(sameUrlOnly.getBestCommentarySourceExcluding(hlsVid1.url));

        FootballMatch mixedWithDistinct = new FootballMatch(
                "m4", "A", "B", "", "", "League", 1000L, true, "1 - 0", "VeBo + Hoa Đào",
                Arrays.asList(flvVid, hlsVid1), Arrays.asList(flvBlv, hlsBlvSameAsVid1, hlsBlvDistinct));
        assertTrue(mixedWithDistinct.hasDualSyncStreams());
        assertTrue(mixedWithDistinct.hasAnyPlayableStream());
        assertEquals("hv1", mixedWithDistinct.getBestVideoSource().id);
        assertEquals("hc2", mixedWithDistinct.getBestCommentarySourceExcluding(hlsVid1.url).id);

        // Matches PlayerActivity initial selection (picks first playable HLS video = hv1)
        FootballMatch secondVideoOnlyDistinct = new FootballMatch(
                "m5", "A", "B", "", "", "League", 1000L, true, "0 - 0", "Hoa Đào",
                Arrays.asList(hlsVid1, hlsVid2), Collections.singletonList(hlsBlvSameAsVid1));
        assertFalse(secondVideoOnlyDistinct.hasDualSyncStreams());

        // Playable counts exclude FLV entries and duplicate URLs
        assertEquals(1, flvVidWithHlsBlv.getPlayableStreamCount());
        assertEquals(1, flvVidWithHlsBlv.getPlayableCommentaryCountExcluding(null));
        assertEquals(0, flvOnly.getPlayableStreamCount());
        assertEquals(0, flvOnly.getPlayableCommentaryCountExcluding(null));
        assertEquals(1, sameUrlOnly.getPlayableStreamCount());
        assertEquals(0, sameUrlOnly.getPlayableCommentaryCountExcluding(hlsVid1.url));
        assertEquals(2, mixedWithDistinct.getPlayableStreamCount());
        assertEquals(1, mixedWithDistinct.getPlayableCommentaryCountExcluding(hlsVid1.url));
        assertEquals(2, mixedWithDistinct.getPlayableCommentaryCountExcluding(null));
        assertEquals(5, mixedWithDistinct.getTotalStreamCount());
    }

    @Test
    public void computeInitialStartOffsetsSec_isSymmetricAndPreservesClampedDelta() {
        double[] zero = DualSyncPlayerController.computeInitialStartOffsetsSec(0L);
        assertEquals(-8.0d, zero[0], 0.001d);
        assertEquals(-8.0d, zero[1], 0.001d);
        assertEquals(0.0d, zero[0] - zero[1], 0.001d);

        double[] pos = DualSyncPlayerController.computeInitialStartOffsetsSec(10_000L);
        assertEquals(-8.0d, pos[0], 0.001d);
        assertEquals(-18.0d, pos[1], 0.001d);
        assertEquals(10.0d, pos[0] - pos[1], 0.001d);

        double[] neg = DualSyncPlayerController.computeInitialStartOffsetsSec(-5_000L);
        assertEquals(-13.0d, neg[0], 0.001d);
        assertEquals(-8.0d, neg[1], 0.001d);
        assertEquals(-5.0d, neg[0] - neg[1], 0.001d);

        double[] clampedNeg = DualSyncPlayerController.computeInitialStartOffsetsSec(-90_000L);
        assertEquals(-38.0d, clampedNeg[0], 0.001d);
        assertEquals(-8.0d, clampedNeg[1], 0.001d);
        assertEquals(-30.0d, clampedNeg[0] - clampedNeg[1], 0.001d);

        double[] clampedPos = DualSyncPlayerController.computeInitialStartOffsetsSec(90_000L);
        assertEquals(-8.0d, clampedPos[0], 0.001d);
        assertEquals(-68.0d, clampedPos[1], 0.001d);
        assertEquals(60.0d, clampedPos[0] - clampedPos[1], 0.001d);
    }

    @Test
    public void planSyncAdjustment_handlesPositiveHoldNegativeBufferLimitsAndClampBounds() {
        // Positive shift within audio back buffer -> direct audio rewind, no hold
        DualSyncPlayerController.SyncShiftPlan p1 =
                DualSyncPlayerController.planSyncAdjustment(0L, 5_000L, 0L, 20_000L, 5_000L, 15_000L);
        assertEquals(5_000L, p1.newOffsetMs);
        assertEquals(-5_000L, p1.audioSeekDeltaMs);
        assertEquals(0L, p1.addedHoldMs);
        assertFalse(p1.bufferLimited);
        assertFalse(p1.atClampLimit);

        // Positive shift exceeding audio back buffer -> partial rewind + exact hold remainder
        DualSyncPlayerController.SyncShiftPlan p2 =
                DualSyncPlayerController.planSyncAdjustment(0L, 10_000L, 0L, 4_000L, 5_000L, 15_000L);
        assertEquals(10_000L, p2.newOffsetMs);
        assertEquals(-4_000L, p2.audioSeekDeltaMs);
        assertEquals(6_000L, p2.addedHoldMs);
        assertEquals(6_000L, p2.newPendingHoldMs);

        // Negative shift absorbs hold first, then advances audio, then delays video
        DualSyncPlayerController.SyncShiftPlan p3 =
                DualSyncPlayerController.planSyncAdjustment(10_000L, -10_000L, 3_000L, 10_000L, 4_000L, 5_000L);
        assertEquals(0L, p3.newOffsetMs);
        assertEquals(0L, p3.newPendingHoldMs);
        assertEquals(4_000L, p3.audioSeekDeltaMs);
        assertEquals(3_000L, p3.videoSeekBackMs);
        assertFalse(p3.bufferLimited);

        // Negative shift exceeding both audio forward & video back buffer -> flags bufferLimited and reports real offset
        DualSyncPlayerController.SyncShiftPlan p4 =
                DualSyncPlayerController.planSyncAdjustment(0L, -15_000L, 0L, 5_000L, 2_000L, 5_000L);
        assertEquals(-7_000L, p4.newOffsetMs);
        assertEquals(-7_000L, p4.appliedDeltaMs);
        assertEquals(2_000L, p4.audioSeekDeltaMs);
        assertEquals(5_000L, p4.videoSeekBackMs);
        assertTrue(p4.bufferLimited);

        // Tiny sub-400ms buffers are ignored cleanly without claiming phantom shifts
        DualSyncPlayerController.SyncShiftPlan p5 =
                DualSyncPlayerController.planSyncAdjustment(0L, -5_000L, 0L, 0L, 200L, 300L);
        assertEquals(0L, p5.newOffsetMs);
        assertEquals(0L, p5.appliedDeltaMs);
        assertTrue(p5.bufferLimited);

        // Clamp limit at +60s and -30s
        DualSyncPlayerController.SyncShiftPlan pMax =
                DualSyncPlayerController.planSyncAdjustment(60_000L, 5_000L, 0L, 10_000L, 0L, 10_000L);
        assertEquals(60_000L, pMax.newOffsetMs);
        assertEquals(0L, pMax.appliedDeltaMs);
        assertTrue(pMax.atClampLimit);

        DualSyncPlayerController.SyncShiftPlan pMin =
                DualSyncPlayerController.planSyncAdjustment(-30_000L, -5_000L, 0L, 10_000L, 10_000L, 10_000L);
        assertEquals(-30_000L, pMin.newOffsetMs);
        assertEquals(0L, pMin.appliedDeltaMs);
        assertTrue(pMin.atClampLimit);

        assertEquals(30_000L, DualSyncPlayerController.VIDEO_BACK_BUFFER_MS);
        assertEquals(60_000L, DualSyncPlayerController.AUDIO_BACK_BUFFER_MS);
    }

    @Test
    public void footballMatch_prefers4kThenHigherFpsVideoSource() {
        StreamSource hd720 = new StreamSource(
                "v720", "HD", "https://cdn.example/720.m3u8", "", "", StreamSource.KIND_HLS, "720p", 30f, false, "A");
        StreamSource fhd30 = new StreamSource(
                "v1080_30", "FHD 30", "https://cdn.example/1080_30.m3u8", "", "", StreamSource.KIND_HLS, "1080p", 30f, false, "B");
        StreamSource fhd60 = new StreamSource(
                "v1080_60", "FHD 60", "https://cdn.example/1080_60.m3u8", "", "", StreamSource.KIND_HLS, "1080p", 60f, false, "C");
        StreamSource uhd4k = new StreamSource(
                "v4k", "4K UHD", "https://cdn.example/2160p/index.m3u8", "", "", StreamSource.KIND_HLS, "4K", 50f, false, "D");

        FootballMatch mFhd = new FootballMatch(
                "m1", "A", "B", "", "", "EPL", 1000L, true, "0 - 0", "X",
                Arrays.asList(hd720, fhd30, fhd60), Collections.emptyList());
        assertFalse(mFhd.has4kStream());
        assertEquals("v1080_60", mFhd.getBestVideoSource().id);

        FootballMatch m4k = new FootballMatch(
                "m2", "A", "B", "", "", "UCL", 1000L, true, "1 - 0", "X",
                Arrays.asList(hd720, fhd60, uhd4k), Collections.emptyList());
        assertTrue(m4k.has4kStream());
        assertEquals("v4k", m4k.getBestVideoSource().id);
    }

    @Test
    public void deviceProbeHelpers_fpsFallbackAndFallbackGuard_areAccurate() {
        // HDR classification must not conflate Dolby Vision-only displays with HDR10/HLG
        boolean[] dvOnly = DualSyncPlayerController.classifyHdrTypes(
                new int[] {android.view.Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION});
        assertFalse(dvOnly[0]);
        assertTrue(dvOnly[1]);

        boolean[] hdr10Only = DualSyncPlayerController.classifyHdrTypes(
                new int[] {android.view.Display.HdrCapabilities.HDR_TYPE_HDR10});
        assertTrue(hdr10Only[0]);
        assertFalse(hdr10Only[1]);

        boolean[] hlgOnly = DualSyncPlayerController.classifyHdrTypes(
                new int[] {android.view.Display.HdrCapabilities.HDR_TYPE_HLG});
        assertTrue(hlgOnly[0]);
        assertFalse(hlgOnly[1]);

        boolean[] both = DualSyncPlayerController.classifyHdrTypes(new int[] {
                android.view.Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION,
                android.view.Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS
        });
        assertTrue(both[0]);
        assertTrue(both[1]);

        boolean[] empty = DualSyncPlayerController.classifyHdrTypes(new int[0]);
        assertFalse(empty[0]);
        assertFalse(empty[1]);

        // Rate classification distinguishes 4K50-only vs 4K59.94/60
        boolean[] only50 = DualSyncPlayerController.classify4kRates(true, false, false);
        assertTrue(only50[0]);
        assertFalse(only50[1]);

        boolean[] ntsc60 = DualSyncPlayerController.classify4kRates(false, true, false);
        assertTrue(ntsc60[0]);
        assertTrue(ntsc60[1]);

        boolean[] true60 = DualSyncPlayerController.classify4kRates(false, false, true);
        assertTrue(true60[0]);
        assertTrue(true60[1]);

        boolean[] none = DualSyncPlayerController.classify4kRates(false, false, false);
        assertFalse(none[0]);
        assertFalse(none[1]);

        // Frame-rate fallback uses AdaptiveFramePacer value when Format.frameRate is NO_VALUE (-1)
        assertEquals(50f, DualSyncPlayerController.resolveEffectiveFps(-1f, 50f), 0.01f);
        assertEquals(60f, DualSyncPlayerController.resolveEffectiveFps(60f, 50f), 0.01f);
        assertEquals(0f, DualSyncPlayerController.resolveEffectiveFps(Float.NaN, -1f), 0.01f);
        assertEquals(-1f, SmoothVideoRenderer.sanitizeFrameRate(Float.POSITIVE_INFINITY), 0.01f);
        assertEquals(59.94f, SmoothVideoRenderer.sanitizeFrameRate(59.94f), 0.01f);

        // Fallback to 1080p must NOT trigger when failing format/stream is already <= 1080p
        StreamSource hdSrc = new StreamSource(
                "hd", "FHD", "https://cdn.example/live/1080p.m3u8", "", "", StreamSource.KIND_HLS, "1080p", 50f, false, "X");
        StreamSource uhdSrc = new StreamSource(
                "uhd", "4K", "https://cdn.example/live/2160p.m3u8", "", "", StreamSource.KIND_HLS, "4K", 50f, false, "X");
        StreamSource unknownSrc = new StreamSource(
                "unk", "Master", "https://cdn.example/live/master.m3u8", "", "", StreamSource.KIND_HLS, "", 0f, false, "X");

        assertFalse(DualSyncPlayerController.shouldFallbackTo1080p(true, false, 2160, 1920, 1080, uhdSrc));
        assertFalse(DualSyncPlayerController.shouldFallbackTo1080p(true, false, 2160, 1280, 720, unknownSrc));
        assertTrue(DualSyncPlayerController.shouldFallbackTo1080p(true, false, 2160, 3840, 2160, unknownSrc));
        assertTrue(DualSyncPlayerController.shouldFallbackTo1080p(true, false, 2160, 0, 0, uhdSrc));
        assertFalse(DualSyncPlayerController.shouldFallbackTo1080p(true, false, 2160, 0, 0, hdSrc));
        assertFalse(DualSyncPlayerController.shouldFallbackTo1080p(true, false, 2160, 0, 0, unknownSrc));
        assertFalse(DualSyncPlayerController.shouldFallbackTo1080p(true, true, 2160, 3840, 2160, uhdSrc));
        assertFalse(DualSyncPlayerController.shouldFallbackTo1080p(true, false, 1080, 3840, 2160, uhdSrc));
        assertFalse(DualSyncPlayerController.shouldFallbackTo1080p(false, false, 2160, 3840, 2160, uhdSrc));

        // Audio renderer errors on a 4K stream must NOT trigger video 1080p fallback
        assertFalse(DualSyncPlayerController.isVideoDecoderFallbackError(true, true, "audio/eac3"));
        assertFalse(DualSyncPlayerController.isVideoDecoderFallbackError(true, false, "audio/mp4a-latm"));
        assertTrue(DualSyncPlayerController.isVideoDecoderFallbackError(true, false, "video/hevc"));
        assertTrue(DualSyncPlayerController.isVideoDecoderFallbackError(true, false, null));
        assertFalse(DualSyncPlayerController.isVideoDecoderFallbackError(false, false, "video/hevc"));

        // Only supported streaming 4K codecs contribute to 4K50/4K60 capability probing
        assertTrue(DualSyncPlayerController.isSupported4kVideoMime("video/hevc"));
        assertTrue(DualSyncPlayerController.isSupported4kVideoMime("video/av01"));
        assertTrue(DualSyncPlayerController.isSupported4kVideoMime("video/x-vnd.on2.vp9"));
        assertTrue(DualSyncPlayerController.isSupported4kVideoMime("video/avc"));
        assertTrue(DualSyncPlayerController.isSupported4kVideoMime("video/dolby-vision"));
        assertFalse(DualSyncPlayerController.isSupported4kVideoMime("video/x-vnd.on2.vp8"));
        assertFalse(DualSyncPlayerController.isSupported4kVideoMime("video/mpeg2"));

        // PlaybackStats preserves demuxed audio proxy flag cleanly
        DualSyncPlayerController.PlaybackStats legacy = new DualSyncPlayerController.PlaybackStats(
                3840, 2160, 50f, 1f, VideoQualityPolicy.RANGE_HDR10, "dec", "4K HEVC",
                "video/hevc", 18000, "audio/mp4a-latm", 128, 8000L, 8000L, 4000L, 0L,
                0, 0, 50f, 20.0d, false, 0d, null, null);
        assertFalse(legacy.audioProxyIsDemuxed);

        DualSyncPlayerController.PlaybackStats dmx = new DualSyncPlayerController.PlaybackStats(
                3840, 2160, 50f, 1f, VideoQualityPolicy.RANGE_HDR10, "dec", "4K HEVC",
                "video/hevc", 18000, "audio/mp4a-latm", 128, 8000L, 8000L, 4000L, 0L,
                0, 0, 50f, 20.0d, false, 0d, null, null, true);
        assertTrue(dmx.audioProxyIsDemuxed);
    }

    @Test
    public void vodSeekTargetAndTimeFormatting_clampSafelyWithoutOverflow() {
        assertEquals(20_000L, DualSyncPlayerController.computeVodSeekTargetMs(10_000L, 120_000L, +10_000L));
        assertEquals(0L, DualSyncPlayerController.computeVodSeekTargetMs(5_000L, 120_000L, -10_000L));
        assertEquals(120_000L, DualSyncPlayerController.computeVodSeekTargetMs(115_000L, 120_000L, +30_000L));
        assertEquals(40_000L, DualSyncPlayerController.computeVodSeekTargetMs(10_000L, 0L, +30_000L));
        assertEquals(40_000L, DualSyncPlayerController.computeVodSeekTargetMs(10_000L, -9_223_372_036_854_775_807L, +30_000L));
        assertEquals(0L, DualSyncPlayerController.computeVodSeekTargetMs(10_000L, 120_000L, Long.MIN_VALUE));
        assertEquals(120_000L, DualSyncPlayerController.computeVodSeekTargetMs(10_000L, 120_000L, Long.MAX_VALUE));
        assertEquals(Long.MAX_VALUE, DualSyncPlayerController.computeVodSeekTargetMs(Long.MAX_VALUE - 5L, 0L, +100L));
        assertEquals(0L, DualSyncPlayerController.computeVodSeekTargetMs(-5_000L, 120_000L, -1_000L));

        assertEquals("0:00", DualSyncPlayerController.formatPlaybackTimeMs(-500L));
        assertEquals("0:00", DualSyncPlayerController.formatPlaybackTimeMs(0L));
        assertEquals("0:10", DualSyncPlayerController.formatPlaybackTimeMs(10_000L));
        assertEquals("2:05", DualSyncPlayerController.formatPlaybackTimeMs(125_999L));
        assertEquals("1:01:05", DualSyncPlayerController.formatPlaybackTimeMs(3_665_000L));
    }

    @Test
    public void resolveSetPausedAction_neverReplaysWhenPausingAtVodEnd() {
        assertEquals(DualSyncPlayerController.SET_PAUSED_NOOP,
                DualSyncPlayerController.resolveSetPausedAction(true, false, true));
        assertEquals(DualSyncPlayerController.SET_PAUSED_NOOP,
                DualSyncPlayerController.resolveSetPausedAction(true, true, true));
        assertEquals(DualSyncPlayerController.SET_PAUSED_REPLAY,
                DualSyncPlayerController.resolveSetPausedAction(false, false, true));
        assertEquals(DualSyncPlayerController.SET_PAUSED_REPLAY,
                DualSyncPlayerController.resolveSetPausedAction(false, true, true));
        assertEquals(DualSyncPlayerController.SET_PAUSED_TOGGLE,
                DualSyncPlayerController.resolveSetPausedAction(true, false, false));
        assertEquals(DualSyncPlayerController.SET_PAUSED_NOOP,
                DualSyncPlayerController.resolveSetPausedAction(true, true, false));
        assertEquals(DualSyncPlayerController.SET_PAUSED_TOGGLE,
                DualSyncPlayerController.resolveSetPausedAction(false, true, false));
        assertEquals(DualSyncPlayerController.SET_PAUSED_NOOP,
                DualSyncPlayerController.resolveSetPausedAction(false, false, false));
    }

    @Test
    public void syncProxyStartOffsets_updatesBothVideoAndAudioExtXStartInProxy() throws Exception {
        byte[] dummyTs = new byte[188];
        dummyTs[0] = 0x47;
        AtomicBoolean upRunning = new AtomicBoolean(true);

        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread serverThread = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        InputStream in = s.getInputStream();
                        byte[] buf = new byte[2048];
                        int n = in.read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains(".m3u8")) {
                            String media = "#EXTM3U\n"
                                    + "#EXT-X-TARGETDURATION:2\n"
                                    + "#EXT-X-MEDIA-SEQUENCE:10\n"
                                    + "#EXTINF:2.0,\n"
                                    + "seg_10.ts\n"
                                    + "#EXTINF:2.0,\n"
                                    + "seg_11.ts\n"
                                    + "#EXTINF:2.0,\n"
                                    + "seg_12.ts\n"
                                    + "#EXTINF:2.0,\n"
                                    + "seg_13.ts\n"
                                    + "#EXTINF:2.0,\n"
                                    + "seg_14.ts\n"
                                    + "#EXTINF:2.0,\n"
                                    + "seg_15.ts\n"
                                    + "#EXTINF:2.0,\n"
                                    + "seg_16.ts\n"
                                    + "#EXTINF:2.0,\n"
                                    + "seg_17.ts\n"
                                    + "#EXTINF:2.0,\n"
                                    + "seg_18.ts\n"
                                    + "#EXTINF:2.0,\n"
                                    + "seg_19.ts\n"
                                    + "#EXTINF:2.0,\n"
                                    + "seg_20.ts\n";
                            byte[] body = media.getBytes(StandardCharsets.UTF_8);
                            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: "
                                    + body.length + "\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                            out.write(body);
                            out.flush();
                        } else {
                            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nContent-Length: "
                                    + dummyTs.length + "\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                            out.write(dummyTs);
                            out.flush();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            try {
                StreamSource vSrc = new StreamSource(
                        "v1", "Video", "http://127.0.0.1:" + upPort + "/video.m3u8",
                        "", "", StreamSource.KIND_HLS, "1080p", 50f, false, "V");
                StreamSource aSrc = new StreamSource(
                        "a1", "BLV", "http://127.0.0.1:" + upPort + "/audio.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, true, "A");

                double[] init = DualSyncPlayerController.computeInitialStartOffsetsSec(10_000L);
                String vProxy = proxy.registerSession(vSrc, false, init[0]);
                String aProxy = proxy.registerSession(aSrc, true, init[1]);

                assertTrue(client.get(vProxy, "", "").bodyAsUtf8().contains("TIME-OFFSET=-8.0,"));
                assertTrue(client.get(aProxy, "", "").bodyAsUtf8().contains("TIME-OFFSET=-18.0,"));

                // Reset to live edge (0 ms) -> audio start offset must update from -18.0 to -8.0
                DualSyncPlayerController.syncProxyStartOffsets(proxy, vProxy, aProxy, 0L);
                assertTrue(client.get(vProxy, "", "").bodyAsUtf8().contains("TIME-OFFSET=-8.0,"));
                assertTrue(client.get(aProxy, "", "").bodyAsUtf8().contains("TIME-OFFSET=-8.0,"));

                // Negative commentary offset (-5 s) -> video delays to -13.0 while audio stays at -8.0
                DualSyncPlayerController.syncProxyStartOffsets(proxy, vProxy, aProxy, -5_000L);
                assertTrue(client.get(vProxy, "", "").bodyAsUtf8().contains("TIME-OFFSET=-13.0,"));
                assertTrue(client.get(aProxy, "", "").bodyAsUtf8().contains("TIME-OFFSET=-8.0,"));

                // Null / non-proxy URLs must be safe no-ops
                DualSyncPlayerController.syncProxyStartOffsets(null, vProxy, aProxy, 0L);
                DualSyncPlayerController.syncProxyStartOffsets(proxy, null, "https://cdn.example/direct.flv", 0L);
            } finally {
                upRunning.set(false);
                proxy.stop();
            }
        }
    }

    @Test
    public void classifyHdrTypes_handlesNullAndStaticHardwareCacheReset() {
        boolean[] nullRes = DualSyncPlayerController.classifyHdrTypes(null);
        assertFalse(nullRes[0]);
        assertFalse(nullRes[1]);
        DualSyncPlayerController.clearHardwareCapabilityCacheForTest();
    }
}
