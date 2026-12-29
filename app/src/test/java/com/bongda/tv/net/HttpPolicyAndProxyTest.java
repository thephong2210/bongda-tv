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
        assertFalse(parsed.endList);
    }

    @Test
    public void sanitizeHeaderValue_stripsCrlfAndValidatesSchemes() {
        assertEquals("https://ok.example/ref",
                HttpStreamPolicy.sanitizeHeaderValue("  https://ok.example/ref\r\nX-Injected: evil  "));
        assertTrue(HttpStreamPolicy.isHttpOrHttpsUrl("https://cdn.example/live.m3u8"));
        assertTrue(HttpStreamPolicy.isHttpOrHttpsUrl("http://127.0.0.1:8080/session/1/playlist.m3u8"));
        assertFalse(HttpStreamPolicy.isHttpOrHttpsUrl("file:///etc/passwd"));
        assertFalse(HttpStreamPolicy.isHttpOrHttpsUrl("https://bad.example/a b.m3u8"));
        assertFalse(HttpStreamPolicy.isHttpOrHttpsUrl("https://bad.example/\r\nfoo"));
        assertFalse(HttpStreamPolicy.isHttpOrHttpsUrl("https://bad.example/\tfoo"));
        assertFalse(HttpStreamPolicy.isHttpOrHttpsUrl("https://bad.example/\u0000foo"));
    }

    @Test
    public void pickBestVariantUrl_comparesResolutionAndBandwidthWithoutOverflow() {
        String master = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=60000000,RESOLUTION=1280x720\n"
                + "720p_huge/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=1920x1080\n"
                + "1080p/index.m3u8\n";
        assertEquals("https://cdn.example/1080p/index.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(master, "https://cdn.example/master.m3u8"));
        // Close pixel counts where 60 Mbps would overflow a 1_000_000L multiplier bucket
        String closeRes = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=60000000,RESOLUTION=1000x500\n"
                + "low/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=1000x501\n"
                + "high/index.m3u8\n";
        assertEquals("https://cdn.example/high/index.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(closeRes, "https://cdn.example/master.m3u8"));
    }

    @Test
    public void proxyPlaylistHelpers_handleAverageBandwidthIFramesAndEndList() {
        String master = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=9000000,BANDWIDTH=1200000,RESOLUTION=640x360\n"
                + "360p/index.m3u8\n"
                + "#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=99000000,RESOLUTION=3840x2160,URI=\"iframe.m3u8\"\n"
                + "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=2800000,BANDWIDTH=3500000,RESOLUTION=1280x720\n"
                + "720p/index.m3u8\n";

        assertEquals(1200000L, LiveSyncHlsProxyServer.parseAttrLong(
                "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=9000000,BANDWIDTH=1200000", "BANDWIDTH"));
        assertEquals(0L, LiveSyncHlsProxyServer.parseAttrLong(
                "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=9000000", "BANDWIDTH"));

        String picked = LiveSyncHlsProxyServer.pickBestVariantUrl(
                master, "https://cdn.example/live/master.m3u8");
        assertEquals("https://cdn.example/live/720p/index.m3u8", picked);

        String vod = "#EXTM3U\n"
                + "#EXT-X-TARGETDURATION:4\n"
                + "#EXTINF:4.0,\n"
                + "clip_0.ts\n"
                + "#EXT-X-ENDLIST\n";
        LiveSyncHlsProxyServer.ParsedPlaylist parsedVod = LiveSyncHlsProxyServer.parseMediaPlaylist(
                vod, "https://cdn.example/vod/index.m3u8");
        assertTrue(parsedVod.endList);
        assertEquals(1, parsedVod.segments.size());
    }

    @Test
    public void proxyPlaylistHelpers_resolveKeyAndMapRelativeUris() {
        String enc = "#EXTM3U\n"
                + "#EXT-X-TARGETDURATION:2\n"
                + "#EXT-X-KEY:METHOD=AES-128,URI=\"keys/k1.bin\",IV=0x1\n"
                + "#EXT-X-MAP:URI=\"init/header.mp4\"\n"
                + "#EXTINF:2.0,\n"
                + "seg_0.m4s\n";
        LiveSyncHlsProxyServer.ParsedPlaylist p = LiveSyncHlsProxyServer.parseMediaPlaylist(
                enc, "https://cdn.example/live/ch1/index.m3u8");
        assertEquals("#EXT-X-KEY:METHOD=AES-128,URI=\"https://cdn.example/live/ch1/keys/k1.bin\",IV=0x1", p.keyLine);
        assertEquals("#EXT-X-MAP:URI=\"https://cdn.example/live/ch1/init/header.mp4\"", p.mapLine);
        assertEquals("https://cdn.example/live/ch1/seg_0.m4s", p.segments.get(0).url);

        assertEquals("#EXT-X-KEY:METHOD=NONE",
                LiveSyncHlsProxyServer.resolveTagUri("#EXT-X-KEY:METHOD=NONE", "https://cdn.example/a/b.m3u8"));
        assertEquals("#EXT-X-KEY:METHOD=AES-128,URI=\"https://keys.example/k.bin\"",
                LiveSyncHlsProxyServer.resolveTagUri(
                        "#EXT-X-KEY:METHOD=AES-128,URI=\"https://keys.example/k.bin\"",
                        "https://cdn.example/a/b.m3u8"));
        assertTrue(!HttpStreamPolicy.isSafeImageUrl("https://cdn.example/logo.png\r\nX-Inject: 1"));
        assertTrue(!HttpStreamPolicy.isSafeImageUrl("https://cdn.example/logo\t.png"));
    }

    @Test
    public void resolveSafeReferer_usesDomainSuffixMatchingAndRejectsSubstrings() {
        assertEquals("", HttpStreamPolicy.resolveSafeReferer(
                "https://wecile.app/live/s.m3u8", "https://ref.example/"));
        assertEquals("", HttpStreamPolicy.resolveSafeReferer(
                "https://edge.wecile.app/live/s.m3u8", "https://ref.example/"));
        assertEquals("https://ref.example/", HttpStreamPolicy.resolveSafeReferer(
                "https://evil-wecile.app.tld/live/s.m3u8", "https://ref.example/"));
        assertEquals("https://ref.example/", HttpStreamPolicy.resolveSafeReferer(
                "https://not-hztx2020.com.attacker.org/live/s.m3u8", "https://ref.example/"));
        assertEquals("https://xoilac86xo.cc/", HttpStreamPolicy.resolveSafeReferer(
                "https://fake-zundrixmediapipeline.com.evil/live/s.m3u8", "https://xoilac86xo.cc/"));
    }

    @Test
    public void isSafeImageUrl_rejectsSvgWithFragmentAndAllowsRasterWithFragment() {
        assertFalse(HttpStreamPolicy.isSafeImageUrl("https://cdn.example/crest.svg"));
        assertFalse(HttpStreamPolicy.isSafeImageUrl("https://cdn.example/crest.svg?v=2"));
        assertFalse(HttpStreamPolicy.isSafeImageUrl("https://cdn.example/crest.svg#icon"));
        assertFalse(HttpStreamPolicy.isSafeImageUrl("https://cdn.example/crest.svg?v=2#icon"));
        assertTrue(HttpStreamPolicy.isSafeImageUrl("https://cdn.example/crest.png#v=1"));
        assertTrue(HttpStreamPolicy.isSafeImageUrl("https://cdn.example/crest.webp?w=128"));
    }

    @Test
    public void ipAndAddressPolicies_blockLinkLocalMulticastPrivateAndNonStandardLiterals() throws Exception {
        assertTrue(HttpStreamPolicy.isPoisonedOrLoopback(InetAddress.getByName("169.254.169.254")));
        assertTrue(HttpStreamPolicy.isPoisonedOrLoopback(InetAddress.getByName("fe80::1")));
        assertTrue(HttpStreamPolicy.isPoisonedOrLoopback(InetAddress.getByName("224.0.0.1")));
        assertTrue(HttpStreamPolicy.isPoisonedOrLoopback(InetAddress.getByName("ff02::1")));
        assertTrue(HttpStreamPolicy.isPoisonedOrLoopback(InetAddress.getByName("::ffff:127.0.0.1")));

        assertTrue(HttpStreamPolicy.isDisallowedExternalAddress(InetAddress.getByName("10.0.0.1")));
        assertTrue(HttpStreamPolicy.isDisallowedExternalAddress(InetAddress.getByName("172.16.0.1")));
        assertTrue(HttpStreamPolicy.isDisallowedExternalAddress(InetAddress.getByName("192.168.1.1")));
        assertTrue(HttpStreamPolicy.isDisallowedExternalAddress(InetAddress.getByName("100.64.0.1")));
        assertTrue(HttpStreamPolicy.isDisallowedExternalAddress(InetAddress.getByName("fc00::1")));
        assertTrue(HttpStreamPolicy.isDisallowedExternalAddress(InetAddress.getByName("fd12:3456::1")));
        assertTrue(HttpStreamPolicy.isDisallowedExternalAddress(InetAddress.getByName("::127.0.0.1")));
        assertTrue(HttpStreamPolicy.isDisallowedExternalAddress(InetAddress.getByName("::169.254.169.254")));
        assertTrue(HttpStreamPolicy.isDisallowedExternalAddress(InetAddress.getByName("::10.0.0.1")));
        assertTrue(HttpStreamPolicy.isDisallowedExternalAddress(InetAddress.getByName("::100.64.0.1")));
        assertTrue(HttpStreamPolicy.isDisallowedExternalAddress(InetAddress.getByName("0.1.2.3")));
        assertFalse(HttpStreamPolicy.isDisallowedExternalAddress(InetAddress.getByName("93.184.216.34")));
        assertFalse(HttpStreamPolicy.isDisallowedExternalAddress(InetAddress.getByName("2606:4700:4700::1111")));

        assertEquals("127.0.0.1", HttpStreamPolicy.parseNumericIpv4Literal("0177.0.0.1").getHostAddress());
        assertEquals("127.0.0.1", HttpStreamPolicy.parseNumericIpv4Literal("2130706433").getHostAddress());
        assertEquals("127.0.0.1", HttpStreamPolicy.parseNumericIpv4Literal("0x7f.0.0.1").getHostAddress());
        assertEquals("127.0.0.1", HttpStreamPolicy.parseNumericIpv4Literal("127.1").getHostAddress());
        assertEquals("169.254.169.254", HttpStreamPolicy.parseNumericIpv4Literal("2852039166").getHostAddress());
        assertTrue(HttpStreamPolicy.isIpLiteral("0177.0.0.1"));
        assertTrue(HttpStreamPolicy.isIpLiteral("2130706433"));
        assertTrue(HttpStreamPolicy.isIpLiteral("[::ffff:127.0.0.1]"));
    }

    @Test
    public void teamLogoLoader_capsMaxDimensionAndBoundsFailedCooldown() {
        android.graphics.BitmapFactory.Options bannerOpts = new android.graphics.BitmapFactory.Options();
        bannerOpts.outWidth = 10000;
        bannerOpts.outHeight = 40;
        int sampleSize = TeamLogoLoader.calculateInSampleSize(bannerOpts, 64, 64);
        assertTrue("Expected inSampleSize to cap width <= 512, got " + sampleSize,
                (bannerOpts.outWidth / sampleSize) <= TeamLogoLoader.MAX_DECODED_DIMENSION_PX);

        DohHttpClient dummyClient = new DohHttpClient();
        TeamLogoLoader loader = new TeamLogoLoader(dummyClient);
        try {
            long t0 = 1_000_000L;
            for (int i = 0; i < 300; i++) {
                loader.recordFailedUrl("https://cdn.example/logo-" + i + ".png", t0 + i);
            }
            assertTrue("Failed cache must remain bounded <= 256, got " + loader.getFailedCacheSize(),
                    loader.getFailedCacheSize() <= TeamLogoLoader.MAX_FAILED_CACHE_ENTRIES);

            loader.clearFailedCache();
            loader.recordFailedUrl("https://cdn.example/transient.png", t0);
            assertTrue(loader.isInFailedCooldown("https://cdn.example/transient.png", t0 + 60_000L));
            assertFalse("Cooldown must expire after 120s",
                    loader.isInFailedCooldown("https://cdn.example/transient.png",
                            t0 + TeamLogoLoader.FAILED_URL_COOLDOWN_MS));
        } finally {
            loader.shutdown();
            dummyClient.shutdown();
        }
    }
}
