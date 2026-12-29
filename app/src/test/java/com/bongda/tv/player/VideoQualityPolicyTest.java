package com.bongda.tv.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public final class VideoQualityPolicyTest {

    @Test
    public void infers4kQualityTierLabelsAndFpsHints() {
        assertEquals(4, VideoQualityPolicy.inferQualityTierScore("4K", "", "https://cdn/live.m3u8"));
        assertEquals(4, VideoQualityPolicy.inferQualityTierScore("", "Nguồn UHD", "https://cdn/2160p/index.m3u8"));
        assertEquals(3, VideoQualityPolicy.inferQualityTierScore("1440p", "", "https://cdn/qhd.m3u8"));
        assertEquals(2, VideoQualityPolicy.inferQualityTierScore("1080p", "", "https://cdn/live.m3u8"));
        assertEquals(1, VideoQualityPolicy.inferQualityTierScore("720p", "", "https://cdn/live.m3u8"));
        assertEquals(0, VideoQualityPolicy.inferQualityTierScore("", "Nguồn gốc", "https://cdn/live.m3u8"));
        assertTrue(VideoQualityPolicy.is4kSource("2160p", "", "https://cdn/stream.m3u8"));
        assertTrue(VideoQualityPolicy.is4kSource("", "", "https://cdn/live/2160p60/index.m3u8"));
        assertTrue(VideoQualityPolicy.is4kSource("", "4KHDR", "https://cdn/stream.m3u8"));
        assertTrue(VideoQualityPolicy.is4kSource("", "UHD50", "https://cdn/stream.m3u8"));
        assertFalse(VideoQualityPolicy.is4kSource("1080p", "HD", "https://cdn/stream_1080.m3u8"));
        assertFalse(VideoQualityPolicy.is4kSource("", "", "https://cdn/12160/stream.m3u8"));
        assertFalse(VideoQualityPolicy.is4kSource("", "", "https://cdn/x4k9z/stream.m3u8"));

        assertEquals(60f, VideoQualityPolicy.inferFpsHint(25f, "4K 60fps", "https://cdn/a.m3u8"), 0.01f);
        assertEquals(60f, VideoQualityPolicy.inferFpsHint(25f, "", "https://cdn/2160p60/a.m3u8"), 0.01f);
        assertEquals(50f, VideoQualityPolicy.inferFpsHint(25f, "", "https://cdn/live_50.m3u8"), 0.01f);
        assertEquals(25f, VideoQualityPolicy.inferFpsHint(25f, "HD", "https://cdn/match_60/live.m3u8"), 0.01f);
        assertEquals(25f, VideoQualityPolicy.inferFpsHint(25f, "HD", "https://cdn/live.m3u8"), 0.01f);
        assertEquals(50f, VideoQualityPolicy.inferFpsHint(25f, "", "https://cdn/live_50_uhd.m3u8"), 0.01f);
        assertEquals(60f, VideoQualityPolicy.inferFpsHint(25f, "", "https://cdn/live_60_uhd.m3u8"), 0.01f);
        assertEquals(50f, VideoQualityPolicy.inferFpsHint(25f, "", "https://cdn/live-50-uhd.m3u8"), 0.01f);
        assertEquals(60f, VideoQualityPolicy.inferFpsHint(25f, "", "https://cdn/live-60-uhd.m3u8"), 0.01f);
        assertEquals(50f, VideoQualityPolicy.inferFpsHint(25f, "", "https://cdn/live/50/index.m3u8"), 0.01f);
        assertEquals(60f, VideoQualityPolicy.inferFpsHint(25f, "", "https://cdn/live/60/index.m3u8"), 0.01f);

        assertEquals("4K50 HDR", VideoQualityPolicy.inferQualityLabel("1080p", "UHD HDR", "https://cdn/2160p.m3u8", 50f));
        assertEquals("4K60", VideoQualityPolicy.inferQualityLabel("4K60", "", "https://cdn/live.m3u8", 0f));
        assertEquals("1440p50", VideoQualityPolicy.inferQualityLabel("2K50", "", "https://cdn/live.m3u8", 0f));
        assertEquals("4K60 DV", VideoQualityPolicy.inferQualityLabel("4K60", "dvh1.08.07", "", 0f));
        assertEquals("4K50 DV", VideoQualityPolicy.inferQualityLabel("4K", "dvhe.05.06", "", 50f));
        assertEquals("4K DV", VideoQualityPolicy.inferQualityLabel("4K", "Dolby Vision", "", 0f));
        assertTrue(VideoQualityPolicy.isDolbyVisionCodecToken("dvh1.08.07,mp4a.40.2"));
        assertTrue(VideoQualityPolicy.isDolbyVisionCodecToken("dvhe.05.06"));
        assertFalse(VideoQualityPolicy.isDolbyVisionCodecToken("hvc1.2.4.L153.B0,mp4a.40.2"));
        assertEquals("4K UHD 60fps HDR10", VideoQualityPolicy.formatResolutionBadge(3840, 2160, 60f, VideoQualityPolicy.RANGE_HDR10));
        assertEquals("1080p 50fps", VideoQualityPolicy.formatResolutionBadge(1920, 1080, 50f, VideoQualityPolicy.RANGE_SDR));
    }

    @Test
    public void deviceCapabilities_scaleBudgetsAndValidateCodecs() {
        VideoQualityPolicy.DeviceVideoCapabilities tv4k =
                new VideoQualityPolicy.DeviceVideoCapabilities(
                        true, true, true, false, true, true, false, 3840, 2160);
        assertTrue(tv4k.supportsAny4k());
        assertEquals(2160, tv4k.effectiveMaxHeight(VideoQualityPolicy.MODE_AUTO));
        assertEquals(4096, tv4k.effectiveMaxWidth(VideoQualityPolicy.MODE_4K));
        assertEquals(1080, tv4k.effectiveMaxHeight(VideoQualityPolicy.MODE_1080P));
        assertEquals(32 * 1024 * 1024, tv4k.maxSegmentBytes());
        assertEquals(64L * 1024L * 1024L, tv4k.maxVideoProxyBytes());
        assertEquals(64 * 1024 * 1024, tv4k.videoTargetBufferBytes());
        assertEquals(20_000, tv4k.videoMaxBufferMs());
        assertTrue(tv4k.supports4kCodecToken("hvc1.2.4.L153.B0,mp4a.40.2"));
        assertTrue(tv4k.supports4kCodecToken("av01.0.12M.10"));
        // HDR10-only TV must NOT falsely accept Dolby Vision profiles
        assertFalse(tv4k.supports4kCodecToken("dvh1.08.07"));
        assertFalse(tv4k.supports4kCodecToken("avc1.640033,mp4a.40.2"));
        assertFalse(tv4k.supports4kCodecToken("vp08.0.1,mp4a.40.2"));
        assertEquals("4K HEVC/AV1 60fps HDR", tv4k.summarize());

        VideoQualityPolicy.DeviceVideoCapabilities tvDv =
                new VideoQualityPolicy.DeviceVideoCapabilities(
                        true, false, false, false, true, true, true, false, 192, 3840, 2160);
        assertTrue(tvDv.supports4kCodecToken("dvh1.08.07"));
        assertEquals("4K HEVC 60fps DV", tvDv.summarize());
        assertEquals(24 * 1024 * 1024, tvDv.maxSegmentBytes());
        assertEquals(32L * 1024L * 1024L, tvDv.maxVideoProxyBytes());
        assertEquals(48 * 1024 * 1024, tvDv.videoTargetBufferBytes());

        // 4K50-only decoder must report 50fps honestly, never 60fps
        VideoQualityPolicy.DeviceVideoCapabilities tv4k50 =
                new VideoQualityPolicy.DeviceVideoCapabilities(
                        true, false, false, false, true, false, false, false, false, 256, 3840, 2160);
        assertTrue(tv4k50.supports4k50);
        assertFalse(tv4k50.supports4k60);
        assertEquals("4K HEVC 50fps", tv4k50.summarize());

        // DV-only display with DV hardware decoder (no HDR10/HLG)
        VideoQualityPolicy.DeviceVideoCapabilities tvDvOnly =
                new VideoQualityPolicy.DeviceVideoCapabilities(
                        true, false, false, false, true, true, false, true, false, 256, 3840, 2160);
        assertFalse(tvDvOnly.supportsHdr);
        assertTrue(tvDvOnly.supportsDolbyVision);
        assertEquals("4K HEVC 60fps DV", tvDvOnly.summarize());

        VideoQualityPolicy.DeviceVideoCapabilities lowRam =
                VideoQualityPolicy.DeviceVideoCapabilities.conservativeDefault();
        assertFalse(lowRam.supportsAny4k());
        assertFalse(lowRam.supportsAc3);
        assertFalse(lowRam.supportsEac3);
        assertFalse(lowRam.supportsEac3Joc);
        assertTrue(lowRam.supportsAudioCodecToken("av01.0.12M.10,mp4a.40.2"));
        assertFalse(lowRam.supportsAudioCodecToken("av01.0.12M.10,ec-3"));
        assertFalse(lowRam.supportsAudioCodecToken("hvc1.2.4.L153.B0,ac-3"));
        assertTrue(lowRam.supportsAudioCodecToken(""));
        assertEquals(1080, lowRam.effectiveMaxHeight(VideoQualityPolicy.MODE_AUTO));
        assertEquals(16 * 1024 * 1024, lowRam.maxSegmentBytes());
        assertEquals(24L * 1024L * 1024L, lowRam.maxVideoProxyBytes());
        assertEquals(36 * 1024 * 1024, lowRam.videoTargetBufferBytes());

        VideoQualityPolicy.DeviceVideoCapabilities tvEac3Only =
                new VideoQualityPolicy.DeviceVideoCapabilities(
                        true, true, false, false, true, true, true, true,
                        false, true, false, false, 256, 3840, 2160);
        assertTrue(tvEac3Only.supportsAudioCodecToken("dvh1.05.06,ec-3"));
        assertFalse(tvEac3Only.supportsAudioCodecToken("dvh1.05.06,ac-3"));
        assertTrue(tvEac3Only.supportsAudioCodecToken("dvh1.05.06,mp4a.40.2"));
    }

    @Test
    public void computeBestDisplayModeId_matches4kAndRefreshCadence() {
        List<VideoQualityPolicy.DisplayModeSpec> modes = Arrays.asList(
                new VideoQualityPolicy.DisplayModeSpec(1, 1920, 1080, 60.0f),
                new VideoQualityPolicy.DisplayModeSpec(2, 1920, 1080, 50.0f),
                new VideoQualityPolicy.DisplayModeSpec(3, 3840, 2160, 60.0f),
                new VideoQualityPolicy.DisplayModeSpec(4, 3840, 2160, 50.0f),
                new VideoQualityPolicy.DisplayModeSpec(5, 3840, 2160, 120.0f));

        // 4K 50fps -> 3840x2160 @ 50 Hz (mode 4)
        assertEquals(4, VideoQualityPolicy.computeBestDisplayModeId(modes, 3840, 2160, 50f, 3));
        // 4K 60fps -> 3840x2160 @ 60 Hz (mode 3, exact 1:1 over 120 Hz pulldown)
        assertEquals(3, VideoQualityPolicy.computeBestDisplayModeId(modes, 3840, 2160, 60f, 4));
        // 1080p 50fps -> keep native 4K panel at 50 Hz (mode 4) for hardware upscaling
        assertEquals(4, VideoQualityPolicy.computeBestDisplayModeId(modes, 1920, 1080, 50f, 3));
        // 24fps film -> 4K 120 Hz (mode 5, exact 5x pulldown)
        assertEquals(5, VideoQualityPolicy.computeBestDisplayModeId(modes, 3840, 2160, 24f, 3));
        // Empty / null mode list preserves currentModeId
        assertEquals(3, VideoQualityPolicy.computeBestDisplayModeId(null, 3840, 2160, 50f, 3));
        assertEquals(3, VideoQualityPolicy.computeBestDisplayModeId(java.util.Collections.emptyList(), 3840, 2160, 50f, 3));
    }

    @Test
    public void normalizeMode_clampsUnknownValuesToAuto() {
        assertEquals(VideoQualityPolicy.MODE_AUTO, VideoQualityPolicy.normalizeMode(VideoQualityPolicy.MODE_AUTO));
        assertEquals(VideoQualityPolicy.MODE_4K, VideoQualityPolicy.normalizeMode(VideoQualityPolicy.MODE_4K));
        assertEquals(VideoQualityPolicy.MODE_1080P, VideoQualityPolicy.normalizeMode(VideoQualityPolicy.MODE_1080P));
        assertEquals(VideoQualityPolicy.MODE_720P, VideoQualityPolicy.normalizeMode(VideoQualityPolicy.MODE_720P));
        assertEquals(VideoQualityPolicy.MODE_AUTO, VideoQualityPolicy.normalizeMode(480));
        assertEquals(VideoQualityPolicy.MODE_AUTO, VideoQualityPolicy.normalizeMode(-1));
    }
}
