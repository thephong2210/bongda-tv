package com.bongda.tv.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.bongda.tv.proxy.LiveSyncHlsProxyServer;

import org.junit.Test;

import java.net.InetAddress;

public final class HttpPolicyAndProxyTest {

    @Test
    public void resolveSafeReferer_stripsXoilacRefererOnZundrixAndHztx() {
        assertEquals("", HttpStreamPolicy.resolveSafeReferer(
                "https://node1.zundrixmediapipeline.com/live/s1.m3u8",
                "https://xoilac86xo.cc/"));
        assertEquals("", HttpStreamPolicy.resolveSafeReferer(
                "https://cdn.hztx2020.com/live/s2.m3u8",
                "https://vebotv.show/"));
        assertEquals("https://trusted-partner.example/", HttpStreamPolicy.resolveSafeReferer(
                "https://cdn.trusted.example/live/s3.m3u8",
                "https://trusted-partner.example/"));
    }

    @Test
    public void ipAndGzipChecks_identifyPoisonedDnsAndCompressionHeaders() throws Exception {
        assertTrue(HttpStreamPolicy.isIpLiteral("88.212.15.50"));
        assertFalse(HttpStreamPolicy.isIpLiteral("tructiepbongda.ebaclofen.net"));
        assertTrue(HttpStreamPolicy.isPoisonedOrLoopback(InetAddress.getByName("127.0.0.1")));
        assertTrue(HttpStreamPolicy.isPoisonedOrLoopback(InetAddress.getByName("0.0.0.0")));
        assertFalse(HttpStreamPolicy.isPoisonedOrLoopback(InetAddress.getByName("1.1.1.1")));
        assertTrue(HttpStreamPolicy.isGzipMagic(new byte[] {(byte) 0x1F, (byte) 0x8B, 0x08}));
        assertFalse(HttpStreamPolicy.isGzipMagic("{\"ok\":true}".getBytes()));
    }

    @Test
    public void proxyPlaylistHelpers_pickHighestResolutionAndResolveRelativeUrls() {
        String master = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=854x480\n"
                + "480p/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=5800000,RESOLUTION=1920x1080\n"
                + "1080p/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=2400000,RESOLUTION=1280x720\n"
                + "720p/index.m3u8\n";

        String picked = LiveSyncHlsProxyServer.pickBestVariantUrl(
                master, "https://cdn.example.com/live/match1/master.m3u8");
        assertEquals("https://cdn.example.com/live/match1/1080p/index.m3u8", picked);

        String media = "#EXTM3U\n"
                + "#EXT-X-VERSION:3\n"
                + "#EXT-X-TARGETDURATION:2\n"
                + "#EXT-X-MEDIA-SEQUENCE:410\n"
                + "#EXTINF:2.000,\n"
                + "seg_410.ts\n"
                + "#EXT-X-DISCONTINUITY\n"
                + "#EXTINF:2.500,\n"
                + "/abs/seg_411.ts?token=abc\n";

        LiveSyncHlsProxyServer.ParsedPlaylist parsed = LiveSyncHlsProxyServer.parseMediaPlaylist(
                media, "https://cdn.example.com/live/match1/1080p/index.m3u8");
        assertEquals(410L, parsed.mediaSequence);
        assertEquals(2.0d, parsed.targetDurationSec, 0.01d);
        assertEquals(2, parsed.segments.size());
        assertEquals("https://cdn.example.com/live/match1/1080p/seg_410.ts", parsed.segments.get(0).url);
        assertFalse(parsed.segments.get(0).discontinuityBefore);
        assertEquals("https://cdn.example.com/abs/seg_411.ts?token=abc", parsed.segments.get(1).url);
        assertTrue(parsed.segments.get(1).discontinuityBefore);
    }
}
