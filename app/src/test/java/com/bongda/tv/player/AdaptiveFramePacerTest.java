package com.bongda.tv.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class AdaptiveFramePacerTest {

    @Test
    public void detects50HzHardwarePanelWhenDisplayReports60Hz() {
        AdaptiveFramePacer pacer = new AdaptiveFramePacer(60.0f);
        pacer.onFormatFrameRate(50.0f);

        long ptsUs = 100_000L;
        long vsyncNs = 1_000_000_000L;
        // Feed 15 frames locked on true 20ms (50 Hz) hardware VSYNC deltas
        for (int i = 0; i < 15; i++) {
            long exoTarget = vsyncNs + 4_000_000L;
            pacer.adjustReleaseTimeNs(ptsUs, exoTarget, 1.0f, vsyncNs - 10_000_000L);
            pacer.onFrameRendered(ptsUs, vsyncNs);
            ptsUs += 20_000L;
            vsyncNs += 20_000_000L;
        }

        assertEquals(20_000_000L, pacer.getMeasuredHwPeriodNs());
        assertTrue(pacer.isMismatchDetected());
    }

    @Test
    public void confirmsDisplayMatchWhenPanelAndDisplayAreBoth60Hz() {
        AdaptiveFramePacer pacer = new AdaptiveFramePacer(60.0f);

        long ptsUs = 100_000L;
        long vsyncNs = 1_000_000_000L;
        for (int i = 0; i < 15; i++) {
            pacer.adjustReleaseTimeNs(ptsUs, vsyncNs + 4_000_000L, 1.0f, vsyncNs - 10_000_000L);
            pacer.onFrameRendered(ptsUs, vsyncNs);
            ptsUs += 16_667L;
            vsyncNs += 16_666_667L;
        }

        assertEquals(16_666_667L, pacer.getMeasuredHwPeriodNs());
        assertFalse(pacer.isMismatchDetected());
    }

    @Test
    public void reAnchorsCleanlyAfterLargePtsJump() {
        AdaptiveFramePacer pacer = new AdaptiveFramePacer(50.0f);
        long t1 = pacer.adjustReleaseTimeNs(1_000_000L, 500_000_000L, 1.0f, 490_000_000L);
        assertEquals(500_000_000L, t1);

        // Large jump (> 250ms) simulates HLS seek / commentary sync jump
        long t2 = pacer.adjustReleaseTimeNs(5_000_000L, 900_000_000L, 1.0f, 890_000_000L);
        assertEquals(900_000_000L, t2);
    }

    @Test
    public void detects5994HzAndHandlesInvalidRefreshFallback() {
        AdaptiveFramePacer invalid = new AdaptiveFramePacer(Float.NaN);
        assertEquals(60.0f, invalid.getReportedDisplayRefreshHz(), 0.2f);

        AdaptiveFramePacer pacer = new AdaptiveFramePacer(50.0f);
        long ptsUs = 0L;
        long vsyncNs = 2_000_000_000L;
        for (int i = 0; i < 20; i++) {
            pacer.adjustReleaseTimeNs(ptsUs, vsyncNs + 3_000_000L, 1.0f, vsyncNs - 10_000_000L);
            pacer.onFrameRendered(ptsUs, vsyncNs);
            ptsUs += 16_683L;
            vsyncNs += 16_683_333L;
        }
        assertTrue(pacer.isMismatchDetected());
        assertEquals(16_683_333L, pacer.getMeasuredHwPeriodNs());

        // reset() must preserve measured hardware panel period across seeks
        pacer.reset();
        assertEquals(16_683_333L, pacer.getMeasuredHwPeriodNs());
        assertTrue(pacer.isMismatchDetected());
    }

    @Test
    public void speedChangeReAnchorsAndPhaseOffsetStaysBounded() {
        AdaptiveFramePacer pacer = new AdaptiveFramePacer(60.0f);
        long t1 = pacer.adjustReleaseTimeNs(100_000L, 1_000_000_000L, 1.0f, 990_000_000L);
        assertEquals(1_000_000_000L, t1);

        long tSpeed = pacer.adjustReleaseTimeNs(120_000L, 1_040_000_000L, 1.5f, 1_020_000_000L);
        assertEquals(1_040_000_000L, tSpeed);

        long baseNs = 1_000_000_000L;
        long ptsUs = 200_000L;
        for (int i = 0; i < 40; i++) {
            long target = pacer.adjustReleaseTimeNs(ptsUs, baseNs + 5_000_000L, 1.0f, baseNs - 10_000_000L);
            pacer.onFrameRendered(ptsUs, baseNs + 24_000_000L);
            assertTrue(Math.abs(target - (baseNs + 5_000_000L)) <= 22_000_000L);
            ptsUs += 20_000L;
            baseNs += 20_000_000L;
        }
        assertTrue(Math.abs(pacer.getPhaseOffsetNs()) <= 12_000_000L);
    }

    @Test
    public void resetsPhaseOffsetOnMatchAndDetects120HzPanel() {
        AdaptiveFramePacer pacer = new AdaptiveFramePacer(60.0f);
        long ptsUs = 0L;
        long vsyncNs = 1_000_000_000L;
        for (int i = 0; i < 16; i++) {
            pacer.adjustReleaseTimeNs(ptsUs, vsyncNs + 2_000_000L, 1.0f, vsyncNs - 10_000_000L);
            pacer.onFrameRendered(ptsUs, vsyncNs + 16_666_667L);
            ptsUs += 16_667L;
            vsyncNs += 16_666_667L;
        }
        assertFalse(pacer.isMismatchDetected());
        assertEquals(0L, pacer.getPhaseOffsetNs());

        AdaptiveFramePacer pacer120 = new AdaptiveFramePacer(120.0f);
        ptsUs = 0L;
        vsyncNs = 2_000_000_000L;
        // 60fps content on a 120 Hz panel is an exact 2x harmonic match (no mismatch!)
        for (int i = 0; i < 16; i++) {
            pacer120.adjustReleaseTimeNs(ptsUs, vsyncNs + 2_000_000L, 1.0f, vsyncNs - 10_000_000L);
            pacer120.onFrameRendered(ptsUs, vsyncNs);
            ptsUs += 16_667L;
            vsyncNs += 16_666_667L;
        }
        assertFalse(pacer120.isMismatchDetected());
        assertEquals(8_333_333L, pacer120.getMeasuredHwPeriodNs());
        assertEquals(0L, pacer120.getPhaseOffsetNs());

        // True 120 Hz (8.33 ms < 10 ms!) native VSYNC deltas must be measured directly
        AdaptiveFramePacer pacer120Native = new AdaptiveFramePacer(100.0f);
        ptsUs = 0L;
        vsyncNs = 2_500_000_000L;
        for (int i = 0; i < 16; i++) {
            pacer120Native.adjustReleaseTimeNs(ptsUs, vsyncNs + 2_000_000L, 1.0f, vsyncNs - 10_000_000L);
            pacer120Native.onFrameRendered(ptsUs, vsyncNs);
            ptsUs += 8_333L;
            vsyncNs += 8_333_333L;
        }
        assertEquals(8_333_333L, pacer120Native.getMeasuredHwPeriodNs());
        assertTrue(pacer120Native.isMismatchDetected());

        // Jittery 100 Hz deltas (9.9ms / 10.1ms) must not be dropped at the 10ms floor
        AdaptiveFramePacer pacer100Jitter = new AdaptiveFramePacer(120.0f);
        ptsUs = 0L;
        vsyncNs = 3_000_000_000L;
        for (int i = 0; i < 16; i++) {
            pacer100Jitter.adjustReleaseTimeNs(ptsUs, vsyncNs + 2_000_000L, 1.0f, vsyncNs - 10_000_000L);
            pacer100Jitter.onFrameRendered(ptsUs, vsyncNs);
            ptsUs += 10_000L;
            vsyncNs += (i % 2 == 0) ? 9_900_000L : 10_100_000L;
        }
        assertEquals(10_000_000L, pacer100Jitter.getMeasuredHwPeriodNs());
        assertTrue(pacer100Jitter.isMismatchDetected());
    }

    @Test
    public void updateReportedDisplayRefreshHz_clears50HzMismatchAndResetsPhaseOffset() {
        AdaptiveFramePacer pacer = new AdaptiveFramePacer(60.0f);
        long ptsUs = 100_000L;
        long vsyncNs = 1_000_000_000L;
        // Feed 15 frames at 50 Hz (20 ms) with off-center render margin so phaseOffsetNs becomes non-zero
        for (int i = 0; i < 15; i++) {
            pacer.adjustReleaseTimeNs(ptsUs, vsyncNs + 4_000_000L, 1.0f, vsyncNs - 10_000_000L);
            pacer.onFrameRendered(ptsUs, vsyncNs + 22_000_000L);
            ptsUs += 20_000L;
            vsyncNs += 20_000_000L;
        }
        assertEquals(20_000_000L, pacer.getMeasuredHwPeriodNs());
        assertTrue(pacer.isMismatchDetected());
        assertTrue(pacer.getPhaseOffsetNs() != 0L);

        // Platform switches Display mode to 50 Hz -> mismatch clears and phaseOffsetNs resets to 0
        pacer.updateReportedDisplayRefreshHz(50.0f);
        assertEquals(50.0f, pacer.getReportedDisplayRefreshHz(), 0.2f);
        assertFalse(pacer.isMismatchDetected());
        assertEquals(0L, pacer.getPhaseOffsetNs());

        // Subsequent pacing takes exact displayMatchConfirmed fast path
        long exoTarget = vsyncNs + 4_000_000L;
        assertEquals(exoTarget, pacer.adjustReleaseTimeNs(ptsUs, exoTarget, 1.0f, vsyncNs - 10_000_000L));
    }

    @Test
    public void updateReportedDisplayRefreshHz_crosses90HzBoundaryWithoutArrayOutOfBounds() {
        AdaptiveFramePacer pacer = new AdaptiveFramePacer(60.0f);
        long ptsUs = 0L;
        long vsyncNs = 1_000_000_000L;
        for (int i = 0; i < 15; i++) {
            pacer.adjustReleaseTimeNs(ptsUs, vsyncNs + 2_000_000L, 1.0f, vsyncNs - 10_000_000L);
            pacer.onFrameRendered(ptsUs, vsyncNs);
            ptsUs += 16_667L;
            vsyncNs += 16_666_667L;
        }
        assertEquals(16_666_667L, pacer.getMeasuredHwPeriodNs());
        assertFalse(pacer.isMismatchDetected());

        // Cross up over 90 Hz -> 120 Hz (60 Hz panel period is 2x harmonic of 120 Hz -> compatible)
        pacer.updateReportedDisplayRefreshHz(120.0f);
        assertEquals(120.0f, pacer.getReportedDisplayRefreshHz(), 0.5f);
        assertFalse(pacer.isMismatchDetected());
        assertEquals(0L, pacer.getPhaseOffsetNs());

        // Feed native 120 Hz frames (must resize candidateResidualNs atomically without AIOOBE)
        for (int i = 0; i < 20; i++) {
            pacer.adjustReleaseTimeNs(ptsUs, vsyncNs + 2_000_000L, 1.0f, vsyncNs - 10_000_000L);
            pacer.onFrameRendered(ptsUs, vsyncNs);
            ptsUs += 8_333L;
            vsyncNs += 8_333_333L;
        }
        assertEquals(8_333_333L, pacer.getMeasuredHwPeriodNs());
        assertFalse(pacer.isMismatchDetected());

        // Cross back down over 90 Hz -> 50 Hz
        pacer.updateReportedDisplayRefreshHz(50.0f);
        assertEquals(50.0f, pacer.getReportedDisplayRefreshHz(), 0.2f);
        assertTrue(pacer.isMismatchDetected());

        for (int i = 0; i < 25; i++) {
            pacer.adjustReleaseTimeNs(ptsUs, vsyncNs + 2_000_000L, 1.0f, vsyncNs - 10_000_000L);
            pacer.onFrameRendered(ptsUs, vsyncNs);
            ptsUs += 20_000L;
            vsyncNs += 20_000_000L;
        }
        assertEquals(20_000_000L, pacer.getMeasuredHwPeriodNs());
        assertFalse(pacer.isMismatchDetected());
        assertEquals(0L, pacer.getPhaseOffsetNs());
    }

    @Test
    public void updateReportedDisplayRefreshHz_ignoresInvalidRates() {
        AdaptiveFramePacer pacer = new AdaptiveFramePacer(50.0f);
        pacer.updateReportedDisplayRefreshHz(0f);
        pacer.updateReportedDisplayRefreshHz(-60f);
        pacer.updateReportedDisplayRefreshHz(Float.NaN);
        pacer.updateReportedDisplayRefreshHz(Float.POSITIVE_INFINITY);
        pacer.updateReportedDisplayRefreshHz(500f);
        assertEquals(50.0f, pacer.getReportedDisplayRefreshHz(), 0.2f);
    }
}
