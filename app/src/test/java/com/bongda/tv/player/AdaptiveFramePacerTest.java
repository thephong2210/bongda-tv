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
}
