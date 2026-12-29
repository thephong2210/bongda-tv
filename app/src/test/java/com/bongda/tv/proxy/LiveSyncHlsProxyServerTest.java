package com.bongda.tv.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.bongda.tv.model.StreamSource;
import com.bongda.tv.net.DohHttpClient;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class LiveSyncHlsProxyServerTest {

    @Test
    public void proxyServer_fetchesMasterResolvesBestVariantAndServesRepackagedAudio() throws Exception {
        byte[] dummyTs = buildMinimalAacTs();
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
                        if (req.contains("GET /master.m3u8")) {
                            String master = "#EXTM3U\n"
                                    + "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360\n"
                                    + "low/index.m3u8\n"
                                    + "#EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080\n"
                                    + "high/index.m3u8\n";
                            writeResp(out, "application/vnd.apple.mpegurl", master.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /high/index.m3u8")) {
                            String media = "#EXTM3U\n"
                                    + "#EXT-X-TARGETDURATION:2\n"
                                    + "#EXT-X-MEDIA-SEQUENCE:50\n"
                                    + "#EXTINF:2.0,\n"
                                    + "seg_50.ts\n"
                                    + "#EXTINF:2.0,\n"
                                    + "seg_51.ts\n";
                            writeResp(out, "application/vnd.apple.mpegurl", media.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /high/seg_")) {
                            writeResp(out, "video/mp2t", dummyTs);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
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
                StreamSource src = new StreamSource(
                        "test_blv", "Test BLV", "http://127.0.0.1:" + upPort + "/master.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, true, "Test");
                String localPlaylistUrl = proxy.registerSession(src, true, -6.0d);

                DohHttpClient.FetchResult playlistRes = client.get(localPlaylistUrl, "", "");
                assertEquals(200, playlistRes.code);
                String body = playlistRes.bodyAsUtf8();
                assertTrue(body.contains("#EXTM3U"));
                assertTrue("Audio repackager should pick .aac matching media sequence", body.contains("seg/50.aac"));

                String segUrl = localPlaylistUrl.replace("playlist.m3u8", "seg/50.aac");
                DohHttpClient.FetchResult segRes = client.get(segUrl, "", "");
                assertEquals(200, segRes.code);
                assertTrue(segRes.body.length > 40);
                assertEquals('I', segRes.body[0]);
                assertEquals('D', segRes.body[1]);
                assertEquals('3', segRes.body[2]);

                // Verify live SessionStats telemetry
                LiveSyncHlsProxyServer.SessionStats stats = proxy.getSessionStats(localPlaylistUrl);
                assertTrue(stats != null);
                assertTrue(stats.bufferedSegments >= 2);
                assertTrue(stats.cachedBytes > 40);
                assertEquals("AAC_PACKED", stats.repackMode);
                assertEquals(200, stats.lastHttpCode);

                // Verify HTTP HEAD request returns 200 with Content-Length and empty body
                java.net.URI u = java.net.URI.create(localPlaylistUrl);
                try (Socket headSock = new Socket("127.0.0.1", u.getPort())) {
                    OutputStream hout = headSock.getOutputStream();
                    hout.write(("HEAD " + u.getPath() + " HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    hout.flush();
                    ByteArrayOutputStream respBuf = new ByteArrayOutputStream();
                    byte[] tmp = new byte[1024];
                    int r;
                    while ((r = headSock.getInputStream().read(tmp)) != -1) {
                        respBuf.write(tmp, 0, r);
                    }
                    String headResp = new String(respBuf.toByteArray(), StandardCharsets.US_ASCII);
                    assertTrue(headResp.startsWith("HTTP/1.1 200 OK"));
                    assertTrue(headResp.contains("Content-Length: "));
                    int hdrEnd = headResp.indexOf("\r\n\r\n");
                    assertTrue(hdrEnd > 0 && headResp.substring(hdrEnd + 4).isEmpty());
                }
                // Verify unknown session and malformed request line return 404 / 400
                java.net.URI badUri = java.net.URI.create(localPlaylistUrl);
                assertEquals(404, rawStatus("GET /session/99999/playlist.m3u8 HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n", badUri.getPort()));
                assertEquals(400, rawStatus("BADREQUEST\r\n\r\n", badUri.getPort()));
            } finally {
                proxy.stop();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_coalescesConcurrentSegmentFetchesAndPropagatesEndList() throws Exception {
        byte[] dummyTs = buildMinimalAacTs();
        AtomicBoolean upRunning = new AtomicBoolean(true);
        AtomicInteger segHits = new AtomicInteger(0);

        try (ServerSocket upstream = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread serverThread = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        InputStream in = s.getInputStream();
                        byte[] buf = new byte[2048];
                        int n = in.read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /vod/index.m3u8")) {
                            String media = "#EXTM3U\n"
                                    + "#EXT-X-TARGETDURATION:2\n"
                                    + "#EXT-X-MEDIA-SEQUENCE:10\n"
                                    + "#EXTINF:2.0,\n"
                                    + "seg_10.ts\n"
                                    + "#EXT-X-ENDLIST\n";
                            writeResp(out, "application/vnd.apple.mpegurl", media.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /vod/seg_10.ts")) {
                            segHits.incrementAndGet();
                            Thread.sleep(150L);
                            writeResp(out, "video/mp2t", dummyTs);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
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
                StreamSource src = new StreamSource(
                        "vod_1", "VOD", "http://127.0.0.1:" + upPort + "/vod/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, false, "Test");
                String localPlaylistUrl = proxy.registerSession(src, false, -6.0d);
                DohHttpClient.FetchResult pl = client.get(localPlaylistUrl, "", "");
                assertEquals(200, pl.code);
                assertTrue("VOD playlist must propagate #EXT-X-ENDLIST", pl.bodyAsUtf8().contains("#EXT-X-ENDLIST"));

                String segUrl = localPlaylistUrl.replace("playlist.m3u8", "seg/10.ts");
                ExecutorService racers = Executors.newFixedThreadPool(5);
                try {
                    List<Future<Integer>> results = new ArrayList<>();
                    for (int i = 0; i < 5; i++) {
                        results.add(racers.submit((Callable<Integer>) () -> client.get(segUrl, "", "").code));
                    }
                    for (Future<Integer> f : results) {
                        assertEquals(200, (int) f.get());
                    }
                } finally {
                    racers.shutdownNow();
                }
                assertEquals("Concurrent requests for same segment must hit upstream exactly once", 1, segHits.get());
            } finally {
                proxy.stop();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_selfHealsExpiredVariantUrlByReResolvingMaster() throws Exception {
        byte[] dummyTs = buildMinimalAacTs();
        AtomicBoolean upRunning = new AtomicBoolean(true);
        AtomicInteger masterHits = new AtomicInteger(0);
        AtomicBoolean expireV1 = new AtomicBoolean(false);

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
                        if (req.contains("GET /master.m3u8")) {
                            int hit = masterHits.incrementAndGet();
                            String target = hit == 1 ? "v1/index.m3u8" : "v2/index.m3u8";
                            String master = "#EXTM3U\n"
                                    + "#EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080\n"
                                    + target + "\n";
                            writeResp(out, "application/vnd.apple.mpegurl", master.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /v1/index.m3u8")) {
                            if (expireV1.get()) {
                                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                            } else {
                                String m1 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\nseg_1.ts\n";
                                writeResp(out, "application/vnd.apple.mpegurl", m1.getBytes(StandardCharsets.UTF_8));
                            }
                        } else if (req.contains("GET /v2/index.m3u8")) {
                            String m2 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:2\n#EXTINF:2.0,\nseg_2.ts\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m2.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("seg_")) {
                            writeResp(out, "video/mp2t", dummyTs);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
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
                StreamSource src = new StreamSource(
                        "heal_1", "Heal", "http://127.0.0.1:" + upPort + "/master.m3u8",
                        "", "", StreamSource.KIND_HLS, "1080p", 50f, false, "Test");
                String localPlaylistUrl = proxy.registerSession(src, false, -6.0d);
                assertEquals(200, client.get(localPlaylistUrl, "", "").code);
                assertEquals(1, masterHits.get());

                expireV1.set(true);
                Thread.sleep(950L); // pass 900ms playlist poll throttle
                DohHttpClient.FetchResult healed = client.get(localPlaylistUrl, "", "");
                assertEquals(200, healed.code);
                assertEquals("Expired variant must trigger master re-resolution", 2, masterHits.get());
                String healedBody = healed.bodyAsUtf8();
                assertTrue(healedBody.contains("seg/2.ts"));
                assertTrue("Self-healed variant transition must insert #EXT-X-DISCONTINUITY",
                        healedBody.contains("#EXT-X-DISCONTINUITY"));
            } finally {
                proxy.stop();
                upRunning.set(false);
            }
        }
    }

    private static int rawStatus(String request, int port) throws Exception {
        try (Socket sock = new Socket("127.0.0.1", port)) {
            sock.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            sock.getOutputStream().flush();
            byte[] buf = new byte[128];
            int n = sock.getInputStream().read(buf);
            String line = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
            String[] parts = line.split(" ");
            return parts.length >= 2 ? Integer.parseInt(parts[1]) : -1;
        }
    }

    private static void writeResp(OutputStream out, String ct, byte[] body) throws Exception {
        String hdr = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + ct + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    @Test
    public void proxyServer_doesNotReingestEvictedSegmentsWhenUpstreamWindowExceedsCap() throws Exception {
        byte[] dummyTs = buildMinimalAacTs();
        AtomicBoolean upRunning = new AtomicBoolean(true);
        AtomicInteger pollCount = new AtomicInteger(0);
        int upstreamWindow = LiveSyncHlsProxyServer.DEFAULT_MAX_VIDEO_WINDOW_SEGMENTS + 2;
        assertEquals(18, LiveSyncHlsProxyServer.DEFAULT_MAX_VIDEO_WINDOW_SEGMENTS);

        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread serverThread = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /wide/index.m3u8")) {
                            int start = pollCount.getAndIncrement() == 0 ? 0 : 1;
                            StringBuilder m = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:")
                                    .append(start).append('\n');
                            for (int i = start; i < start + upstreamWindow; i++) {
                                m.append("#EXTINF:2.0,\nseg_").append(i).append(".ts\n");
                            }
                            writeResp(out, "application/vnd.apple.mpegurl", m.toString().getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /wide/seg_")) {
                            writeResp(out, "video/mp2t", dummyTs);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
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
                StreamSource src = new StreamSource(
                        "wide_1", "Wide", "http://127.0.0.1:" + upPort + "/wide/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "1080p", 50f, false, "Test");
                String localPlaylistUrl = proxy.registerSession(src, false, -6.0d);
                String p1 = client.get(localPlaylistUrl, "", "").bodyAsUtf8();
                assertTrue(p1.contains("seg/" + (upstreamWindow - 1) + ".ts"));

                Thread.sleep(950L);
                String p2 = client.get(localPlaylistUrl, "", "").bodyAsUtf8();
                assertTrue("Only new seg_" + upstreamWindow + " should append as seg/" + upstreamWindow + ".ts",
                        p2.contains("seg/" + upstreamWindow + ".ts"));
                assertTrue("Evicted seg_1 must not re-enter as seg/" + (upstreamWindow + 1) + ".ts",
                        !p2.contains("seg/" + (upstreamWindow + 1) + ".ts"));
                assertTrue(p2.contains("#EXT-X-MEDIA-SEQUENCE:3"));
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_handlesAacToTsFallbackPerSegmentWithDiscontinuityAndNeverServesTsAsAac() throws Exception {
        byte[] aacWithPts = buildMinimalAacTs(true);
        byte[] aacNoPts = buildMinimalAacTs(false);
        AtomicBoolean upRunning = new AtomicBoolean(true);
        AtomicBoolean includeSecond = new AtomicBoolean(false);

        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread serverThread = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /mix/index.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\nseg_1.ts\n"
                                    + (includeSecond.get() ? "#EXTINF:2.0,\nseg_2.ts\n" : "");
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /mix/seg_1.ts")) {
                            writeResp(out, "video/mp2t", aacWithPts);
                        } else if (req.contains("GET /mix/seg_2.ts")) {
                            writeResp(out, "video/mp2t", aacNoPts);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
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
                StreamSource src = new StreamSource(
                        "mix_1", "Mix", "http://127.0.0.1:" + upPort + "/mix/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, true, "Test");
                String localPlaylistUrl = proxy.registerSession(src, true, -6.0d);
                String p1 = client.get(localPlaylistUrl, "", "").bodyAsUtf8();
                assertTrue(p1.contains("seg/1.aac"));

                includeSecond.set(true);
                Thread.sleep(950L);
                String p2 = client.get(localPlaylistUrl, "", "").bodyAsUtf8();
                assertTrue(p2.contains("seg/2."));

                // Requesting seg/2.aac must return 503 rather than serving MPEG-TS bytes under audio/aac
                DohHttpClient.FetchResult wrongExt = client.get(
                        localPlaylistUrl.replace("playlist.m3u8", "seg/2.aac"), "", "");
                assertEquals(503, wrongExt.code);

                Thread.sleep(950L);
                String p3 = client.get(localPlaylistUrl, "", "").bodyAsUtf8();
                assertTrue("Playlist must switch seg/2 to .ts", p3.contains("seg/2.ts"));
                assertTrue("Switching .aac -> .ts must emit #EXT-X-DISCONTINUITY",
                        p3.contains("#EXT-X-DISCONTINUITY"));

                DohHttpClient.FetchResult tsSeg = client.get(
                        localPlaylistUrl.replace("playlist.m3u8", "seg/2.ts"), "", "");
                assertEquals(200, tsSeg.code);
                assertTrue(tsSeg.contentType.contains("video/mp2t"));
                assertEquals(0x47, tsSeg.body[0] & 0xFF);
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_handlesKeyRotationMapVersion502And405() throws Exception {
        byte[] encryptedBlob = new byte[188 * 3];
        encryptedBlob[0] = 0x47;
        encryptedBlob[188] = 0x47;
        encryptedBlob[376] = 0x47;
        AtomicBoolean upRunning = new AtomicBoolean(true);
        AtomicBoolean failUpstream = new AtomicBoolean(false);

        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread serverThread = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /enc/index.m3u8")) {
                            if (failUpstream.get()) {
                                out.write("HTTP/1.1 500 Err\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                                continue;
                            }
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n"
                                    + "#EXT-X-MAP:URI=\"init.mp4\"\n"
                                    + "#EXT-X-KEY:METHOD=AES-128,URI=\"k1.bin\"\n"
                                    + "#EXTINF:2.0,\nseg_1.m4s\n"
                                    + "#EXT-X-KEY:METHOD=AES-128,URI=\"k2.bin\"\n"
                                    + "#EXTINF:2.0,\nseg_2.m4s\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /enc/seg_")) {
                            writeResp(out, "video/mp2t", encryptedBlob);
                        } else if (req.contains("GET /enc/init.mp4")) {
                            writeResp(out, "video/mp4", new byte[] {0, 0, 0, 8, 'f', 't', 'y', 'p'});
                        } else if (req.contains("GET /enc/k1.bin")) {
                            writeResp(out, "application/octet-stream", new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16});
                        } else if (req.contains("GET /enc/k2.bin")) {
                            writeResp(out, "application/octet-stream", new byte[] {16, 15, 14, 13, 12, 11, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1});
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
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
                StreamSource src = new StreamSource(
                        "enc_1", "Enc", "http://127.0.0.1:" + upPort + "/enc/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, true, "Test");
                String localPlaylistUrl = proxy.registerSession(src, true, -6.0d);
                String body = client.get(localPlaylistUrl, "", "").bodyAsUtf8();
                assertTrue(body.contains("#EXT-X-VERSION:7"));
                assertTrue("Upstream init/key URLs must be proxied instead of exposed verbatim",
                        !body.contains("init.mp4") && !body.contains("k1.bin") && !body.contains("k2.bin"));
                List<String> keyUris = extractTagUris(body, "#EXT-X-KEY:");
                List<String> mapUris = extractTagUris(body, "#EXT-X-MAP:");
                assertEquals(2, keyUris.size());
                assertEquals(1, mapUris.size());
                assertTrue(mapUris.get(0).matches("/session/\\d+/asset/\\d+"));
                assertTrue(keyUris.get(0).matches("/session/\\d+/asset/\\d+"));
                assertTrue(keyUris.get(1).matches("/session/\\d+/asset/\\d+"));
                assertTrue("Rotated keys must get distinct asset IDs", !keyUris.get(0).equals(keyUris.get(1)));
                int k1Idx = body.indexOf(keyUris.get(0));
                int seg1Idx = body.indexOf("/seg/1.m4s");
                int k2Idx = body.indexOf(keyUris.get(1));
                int seg2Idx = body.indexOf("/seg/2.m4s");
                assertTrue("k1 asset must precede seg/1 and k2 asset must sit between seg/1 and seg/2",
                        k1Idx > 0 && k1Idx < seg1Idx && seg1Idx < k2Idx && k2Idx < seg2Idx);
                java.net.URI u = java.net.URI.create(localPlaylistUrl);
                String baseOrigin = "http://127.0.0.1:" + u.getPort();
                DohHttpClient.FetchResult initRes = client.get(baseOrigin + mapUris.get(0), "", "");
                assertEquals(200, initRes.code);
                assertTrue(initRes.contentType.contains("video/mp4"));
                assertEquals(8, initRes.body.length);
                DohHttpClient.FetchResult k1Res = client.get(baseOrigin + keyUris.get(0), "", "");
                assertEquals(200, k1Res.code);
                assertEquals(1, k1Res.body[0]);
                DohHttpClient.FetchResult k2Res = client.get(baseOrigin + keyUris.get(1), "", "");
                assertEquals(200, k2Res.code);
                assertEquals(16, k2Res.body[0]);
                assertEquals("FMP4_PASS", proxy.getSessionStats(localPlaylistUrl).repackMode);
                DohHttpClient.FetchResult m4sSeg = client.get(
                        localPlaylistUrl.replace("playlist.m3u8", "seg/1.m4s"), "", "");
                assertEquals(200, m4sSeg.code);
                assertTrue("fMP4 .m4s must be served as video/iso.segment, not video/mp2t",
                        m4sSeg.contentType.contains("video/iso.segment"));
                assertEquals(503, client.get(
                        localPlaylistUrl.replace("playlist.m3u8", "seg/1.ts"), "", "").code);

                assertEquals(405, rawStatus("POST " + u.getPath() + " HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n", u.getPort()));

                // Upstream failure during foreground poll returns HTTP 502 (not empty EOF) and increments errors
                failUpstream.set(true);
                Thread.sleep(950L);
                assertEquals(502, rawStatus("GET " + u.getPath() + " HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n", u.getPort()));
                assertTrue(proxy.getSessionStats(localPlaylistUrl).consecutiveErrors >= 1);
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_servesFmp4CmafAudioOnlyVerbatimWithAccurateMime() throws Exception {
        byte[] fmp4Bytes = new byte[] {0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm', 1, 2, 3, 4};
        assertEquals(".m4s", LiveSyncHlsProxyServer.detectFmp4Extension("#EXT-X-MAP:URI=\"init.mp4\"", "https://cdn/s.m4s?tok=1", null));
        assertEquals(".mp4", LiveSyncHlsProxyServer.detectFmp4Extension("#EXT-X-MAP:URI=\"init.mp4\"", "https://cdn/s.mp4?tok=1", null));
        assertEquals(".m4a", LiveSyncHlsProxyServer.detectFmp4Extension("#EXT-X-MAP:URI=\"init.mp4\"", "https://cdn/s.m4a", null));
        assertEquals(".m4a", LiveSyncHlsProxyServer.detectFmp4Extension("#EXT-X-MAP:URI=\"init.mp4\"", "https://cdn/s.cmfa", "audio/mp4"));
        assertEquals(".m4s", LiveSyncHlsProxyServer.detectFmp4Extension("#EXT-X-MAP:URI=\"init.mp4\"", "https://cdn/s.cmfv", "video/mp4"));
        assertEquals(".m4s", LiveSyncHlsProxyServer.detectFmp4Extension("#EXT-X-MAP:URI=\"init.mp4\"", "https://cdn/chunk?id=1", null));
        assertEquals(".mp4", LiveSyncHlsProxyServer.detectFmp4Extension(null, "https://cdn/chunk", "video/mp4"));
        assertEquals(".m4a", LiveSyncHlsProxyServer.detectFmp4Extension(null, "https://cdn/chunk", "audio/mp4"));
        assertEquals("video/iso.segment", LiveSyncHlsProxyServer.contentTypeForExtension(".m4s"));
        assertEquals("video/mp4", LiveSyncHlsProxyServer.contentTypeForExtension(".mp4"));
        assertEquals("audio/mp4", LiveSyncHlsProxyServer.contentTypeForExtension(".m4a"));
        assertEquals("audio/aac", LiveSyncHlsProxyServer.contentTypeForExtension(".aac"));
        assertEquals("video/mp2t", LiveSyncHlsProxyServer.contentTypeForExtension(".ts"));

        AtomicBoolean upRunning = new AtomicBoolean(true);
        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread serverThread = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /cmaf/index.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n"
                                    + "#EXT-X-MAP:URI=\"init.mp4\"\n"
                                    + "#EXTINF:2.0,\nseg_1.mp4?token=abc\n"
                                    + "#EXTINF:2.0,\nseg_2.m4s?token=def\n"
                                    + "#EXTINF:2.0,\nseg_3.cmfa?token=ghi\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /cmaf/seg_")) {
                            writeResp(out, "video/mp4", fmp4Bytes);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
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
                StreamSource src = new StreamSource(
                        "cmaf_1", "CMAF", "http://127.0.0.1:" + upPort + "/cmaf/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, true, "Test");
                String localPlaylistUrl = proxy.registerSession(src, true, -8.0d);
                String body = client.get(localPlaylistUrl, "", "").bodyAsUtf8();
                assertTrue(body.contains("seg/1.mp4"));
                assertTrue(body.contains("seg/2.m4s"));
                assertTrue(body.contains("seg/3.m4a"));

                DohHttpClient.FetchResult s1 = client.get(
                        localPlaylistUrl.replace("playlist.m3u8", "seg/1.mp4"), "", "");
                assertEquals(200, s1.code);
                assertTrue(s1.contentType.contains("video/mp4"));
                assertEquals(fmp4Bytes.length, s1.body.length);
                assertEquals('f', s1.body[4]);
                assertEquals("FMP4_PASS", proxy.getSessionStats(localPlaylistUrl).repackMode);

                DohHttpClient.FetchResult s2 = client.get(
                        localPlaylistUrl.replace("playlist.m3u8", "seg/2.m4s"), "", "");
                assertEquals(200, s2.code);
                assertTrue(s2.contentType.contains("video/iso.segment"));
                DohHttpClient.FetchResult s3 = client.get(
                        localPlaylistUrl.replace("playlist.m3u8", "seg/3.m4a"), "", "");
                assertEquals(200, s3.code);
                assertTrue(s3.contentType.contains("audio/mp4"));
                assertEquals(503, client.get(
                        localPlaylistUrl.replace("playlist.m3u8", "seg/2.ts"), "", "").code);
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_shortCircuitsCompletedVodPlaylistExceedingMaxSeenUrls() throws Exception {
        byte[] dummyTs = buildMinimalAacTs();
        AtomicBoolean upRunning = new AtomicBoolean(true);
        AtomicInteger playlistHits = new AtomicInteger(0);

        StringBuilder vodBuilder = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n");
        for (int i = 0; i < 520; i++) {
            vodBuilder.append("#EXTINF:2.0,\nseg_").append(i).append(".ts\n");
        }
        vodBuilder.append("#EXT-X-ENDLIST\n");
        byte[] vodBytes = vodBuilder.toString().getBytes(StandardCharsets.UTF_8);

        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread serverThread = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /bigvod/index.m3u8")) {
                            playlistHits.incrementAndGet();
                            writeResp(out, "application/vnd.apple.mpegurl", vodBytes);
                        } else if (req.contains("GET /bigvod/seg_")) {
                            writeResp(out, "video/mp2t", dummyTs);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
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
                StreamSource src = new StreamSource(
                        "bigvod_1", "Big VOD", "http://127.0.0.1:" + upPort + "/bigvod/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, false, "Test");
                String localPlaylistUrl = proxy.registerSession(src, false, -8.0d);
                String p1 = client.get(localPlaylistUrl, "", "").bodyAsUtf8();
                assertTrue(p1.contains("#EXT-X-ENDLIST"));
                assertTrue(p1.contains("#EXT-X-MEDIA-SEQUENCE:20"));
                assertEquals(1, playlistHits.get());

                Thread.sleep(950L);
                String p2 = client.get(localPlaylistUrl, "", "").bodyAsUtf8();
                assertEquals("Completed VOD playlist must not re-poll upstream", 1, playlistHits.get());
                assertTrue(p2.contains("#EXT-X-MEDIA-SEQUENCE:20"));
                assertTrue("Evicted seg_0 must not be re-ingested as seg/520", !p2.contains("seg/520.ts"));
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_concurrentFirstPollOfLargeVodNeverReIngestsEvictedSegments() throws Exception {
        byte[] dummyTs = buildMinimalAacTs();
        AtomicBoolean upRunning = new AtomicBoolean(true);
        AtomicInteger playlistHits = new AtomicInteger(0);
        java.util.concurrent.CountDownLatch secondArrived = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseSecond = new java.util.concurrent.CountDownLatch(1);

        StringBuilder vodBuilder = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n");
        for (int i = 0; i < 520; i++) {
            vodBuilder.append("#EXTINF:2.0,\nseg_").append(i).append(".ts\n");
        }
        vodBuilder.append("#EXT-X-ENDLIST\n");
        byte[] vodBytes = vodBuilder.toString().getBytes(StandardCharsets.UTF_8);

        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread serverThread = new Thread(() -> {
                while (upRunning.get()) {
                    try {
                        final Socket s = upstream.accept();
                        Thread worker = new Thread(() -> {
                            try (Socket sock = s) {
                                byte[] buf = new byte[2048];
                                int n = sock.getInputStream().read(buf);
                                String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                                OutputStream out = sock.getOutputStream();
                                if (req.contains("GET /racevod/index.m3u8")) {
                                    int hit = playlistHits.incrementAndGet();
                                    if (hit == 2) {
                                        secondArrived.countDown();
                                        releaseSecond.await(3L, java.util.concurrent.TimeUnit.SECONDS);
                                    }
                                    writeResp(out, "application/vnd.apple.mpegurl", vodBytes);
                                } else if (req.contains("GET /racevod/seg_")) {
                                    writeResp(out, "video/mp2t", dummyTs);
                                } else {
                                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                                }
                            } catch (Throwable ignored) {
                            }
                        });
                        worker.setDaemon(true);
                        worker.start();
                    } catch (Throwable ignored) {
                    }
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                StreamSource src = new StreamSource(
                        "racevod_1", "Race VOD", "http://127.0.0.1:" + upPort + "/racevod/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, false, "Test");
                String localPlaylistUrl = proxy.registerSession(src, false, -8.0d);

                // Kick off two concurrent cold polls so request #2 finishes parsing strictly after request #1 locked endList
                java.util.concurrent.CountDownLatch firstDone = new java.util.concurrent.CountDownLatch(1);
                Future<String> f1 = pool.submit(() -> {
                    String res = client.get(localPlaylistUrl, "", "").bodyAsUtf8();
                    firstDone.countDown();
                    return res;
                });
                Future<String> f2 = pool.submit(() -> {
                    String res = client.get(localPlaylistUrl, "", "").bodyAsUtf8();
                    firstDone.countDown();
                    return res;
                });
                assertTrue("First cold VOD poll should finish while second is held",
                        firstDone.await(4L, java.util.concurrent.TimeUnit.SECONDS));
                assertTrue("Expected two concurrent upstream VOD fetches to exercise race guard",
                        secondArrived.await(2L, java.util.concurrent.TimeUnit.SECONDS));
                Thread.sleep(50L);
                releaseSecond.countDown();
                String r1 = f1.get(4L, java.util.concurrent.TimeUnit.SECONDS);
                String r2 = f2.get(4L, java.util.concurrent.TimeUnit.SECONDS);

                assertTrue(r1.contains("#EXT-X-MEDIA-SEQUENCE:20"));
                assertTrue(r2.contains("#EXT-X-MEDIA-SEQUENCE:20"));
                assertTrue("Stale concurrent VOD response must not re-ingest seg_0 as seg/520",
                        !r1.contains("seg/520.ts") && !r2.contains("seg/520.ts"));
            } finally {
                releaseSecond.countDown();
                pool.shutdownNow();
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_returns503UnderPoolSaturation() throws Exception {
        AtomicBoolean upRunning = new AtomicBoolean(true);
        java.util.concurrent.CountDownLatch releaseSlow = new java.util.concurrent.CountDownLatch(1);
        try (ServerSocket upstream = new ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread serverThread = new Thread(() -> {
                while (upRunning.get()) {
                    try {
                        final Socket s = upstream.accept();
                        Thread worker = new Thread(() -> {
                            try (Socket sock = s) {
                                sock.getInputStream().read(new byte[512]);
                                releaseSlow.await(2, java.util.concurrent.TimeUnit.SECONDS);
                                sock.getOutputStream().write(
                                        "HTTP/1.1 500 Slow\r\nContent-Length: 0\r\n\r\n"
                                                .getBytes(StandardCharsets.US_ASCII));
                            } catch (Throwable ignored) {
                            }
                        });
                        worker.setDaemon(true);
                        worker.start();
                    } catch (Throwable ignored) {
                    }
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            ExecutorService flood = Executors.newFixedThreadPool(56);
            try {
                StreamSource src = new StreamSource(
                        "sat_1", "Sat", "http://127.0.0.1:" + upPort + "/slow/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, false, "Test");
                String localPlaylistUrl = proxy.registerSession(src, false, -6.0d);
                java.net.URI u = java.net.URI.create(localPlaylistUrl);
                List<Future<Integer>> results = new ArrayList<>();
                for (int i = 0; i < 56; i++) {
                    results.add(flood.submit(() -> rawStatus(
                            "GET " + u.getPath() + " HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n", u.getPort())));
                }
                int got503 = 0;
                for (Future<Integer> f : results) {
                    int code = f.get();
                    if (code == 503) got503++;
                }
                releaseSlow.countDown();
                assertTrue("Expected bounded pool to reject excess requests with HTTP 503, got " + got503, got503 > 0);
            } finally {
                releaseSlow.countDown();
                flood.shutdownNow();
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_proxiesMapAndKeyWithRefererCoalescingDeduplicationAndMethodNoneUntouched() throws Exception {
        byte[] fmp4Bytes = new byte[] {0, 0, 0, 12, 'm', 'o', 'o', 'f', 1, 2, 3, 4};
        byte[] initBytes = new byte[] {0, 0, 0, 12, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};
        byte[] keyBytes = new byte[] {10, 20, 30, 40, 50, 60, 70, 80, 90, 100, 110, 120, 1, 2, 3, 4};
        String requiredRef = "https://ref.example/live";
        String requiredOrigin = "https://ref.example";
        AtomicBoolean upRunning = new AtomicBoolean(true);
        AtomicInteger initHits = new AtomicInteger(0);
        AtomicInteger keyHits = new AtomicInteger(0);

        try (ServerSocket upstream = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread serverThread = new Thread(() -> {
                while (upRunning.get()) {
                    try {
                        final Socket s = upstream.accept();
                        Thread worker = new Thread(() -> {
                            try (Socket sock = s) {
                                byte[] buf = new byte[4096];
                                int n = sock.getInputStream().read(buf);
                                String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                                OutputStream out = sock.getOutputStream();
                                boolean hasHeaders = req.contains("Referer: " + requiredRef)
                                        && req.contains("Origin: " + requiredOrigin);
                                if (req.contains("GET /gate/index.m3u8")) {
                                    if (!hasHeaders) {
                                        out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                                        return;
                                    }
                                    String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n"
                                            + "#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"12@0\"\n"
                                            + "#EXT-X-KEY:METHOD=AES-128,URI=\"k1.bin\",IV=0x01\n"
                                            + "#EXTINF:2.0,\nseg_1.m4s\n"
                                            + "#EXT-X-KEY:METHOD=AES-128,URI=\"k1.bin\",IV=0x02\n"
                                            + "#EXTINF:2.0,\nseg_2.m4s\n"
                                            + "#EXT-X-KEY:METHOD=NONE\n"
                                            + "#EXTINF:2.0,\nseg_3.m4s\n"
                                            + "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://fairplay/123\"\n"
                                            + "#EXTINF:2.0,\nseg_4.m4s\n";
                                    writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                                } else if (req.contains("GET /gate/init.mp4")) {
                                    if (!hasHeaders) {
                                        out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                                        return;
                                    }
                                    initHits.incrementAndGet();
                                    writeResp(out, "video/mp4", initBytes);
                                } else if (req.contains("GET /gate/k1.bin")) {
                                    if (!hasHeaders) {
                                        out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                                        return;
                                    }
                                    keyHits.incrementAndGet();
                                    Thread.sleep(150L);
                                    writeResp(out, "application/pgp-keys", keyBytes);
                                } else if (req.contains("GET /gate/seg_")) {
                                    writeResp(out, "video/iso.segment", fmp4Bytes);
                                } else {
                                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                                }
                            } catch (Throwable ignored) {
                            }
                        });
                        worker.setDaemon(true);
                        worker.start();
                    } catch (Throwable ignored) {
                    }
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            ExecutorService racers = Executors.newFixedThreadPool(5);
            try {
                StreamSource src = new StreamSource(
                        "gate_1", "Gate", "http://127.0.0.1:" + upPort + "/gate/index.m3u8",
                        requiredRef, requiredOrigin, StreamSource.KIND_HLS, "720p", 30f, false, "Test");
                String localPlaylistUrl = proxy.registerSession(src, false, -8.0d);
                String body = client.get(localPlaylistUrl, "", "").bodyAsUtf8();
                assertTrue("init.mp4 and k1.bin must not be exposed verbatim",
                        !body.contains("init.mp4") && !body.contains("k1.bin"));
                assertTrue("BYTERANGE and IV attributes must be preserved",
                        body.contains("BYTERANGE=\"12@0\"") && body.contains("IV=0x01") && body.contains("IV=0x02"));
                assertTrue("METHOD=NONE must remain untouched", body.contains("#EXT-X-KEY:METHOD=NONE\n"));
                assertTrue("Non-HTTP(S) key URI must remain untouched",
                        body.contains("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://fairplay/123\"\n"));

                List<String> mapUris = extractTagUris(body, "#EXT-X-MAP:");
                List<String> keyUris = extractTagUris(body, "#EXT-X-KEY:");
                assertEquals(1, mapUris.size());
                assertEquals(3, keyUris.size()); // k1 (IV=0x01), k1 (IV=0x02), skd://
                assertEquals("Duplicate key URLs must deduplicate to same asset route", keyUris.get(0), keyUris.get(1));
                assertEquals("skd://fairplay/123", keyUris.get(2));

                // Re-fetching the playlist must keep the same asset IDs (stable deduplication)
                String body2 = client.get(localPlaylistUrl, "", "").bodyAsUtf8();
                assertEquals(mapUris, extractTagUris(body2, "#EXT-X-MAP:"));
                assertEquals(keyUris, extractTagUris(body2, "#EXT-X-KEY:"));

                java.net.URI u = java.net.URI.create(localPlaylistUrl);
                String baseOrigin = "http://127.0.0.1:" + u.getPort();
                DohHttpClient.FetchResult initRes = client.get(baseOrigin + mapUris.get(0), "", "");
                assertEquals(200, initRes.code);
                assertTrue(initRes.contentType.contains("video/mp4"));
                assertEquals(1, initHits.get());
                assertEquals('f', initRes.body[4]);

                // Concurrent requests for the same key asset must coalesce into one upstream fetch
                String keyUrl = baseOrigin + keyUris.get(0);
                List<Future<DohHttpClient.FetchResult>> futures = new ArrayList<>();
                for (int i = 0; i < 5; i++) {
                    futures.add(racers.submit(() -> client.get(keyUrl, "", "")));
                }
                for (Future<DohHttpClient.FetchResult> f : futures) {
                    DohHttpClient.FetchResult res = f.get();
                    assertEquals(200, res.code);
                    assertTrue("Upstream Content-Type must be preserved", res.contentType.contains("application/pgp-keys"));
                    assertEquals(keyBytes.length, res.body.length);
                }
                assertEquals("Concurrent asset fetches must hit upstream exactly once", 1, keyHits.get());

                // HEAD support & invalid asset ID rejection
                assertEquals(200, rawStatus("HEAD " + mapUris.get(0) + " HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n", u.getPort()));
                assertEquals(404, rawStatus("GET /session/1/asset/abc HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n", u.getPort()));
                assertEquals(404, rawStatus("GET /session/1/asset/9999 HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n", u.getPort()));
            } finally {
                racers.shutdownNow();
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_rejectsOversizedAssetAndBoundsAssetEntryCount() throws Exception {
        byte[] dummyTs = buildMinimalAacTs();
        byte[] oversized = new byte[(int) LiveSyncHlsProxyServer.MAX_ASSET_PAYLOAD_BYTES + 1024];
        byte[] validKey = new byte[] {1, 2, 3, 4, 5, 6, 7, 8};
        AtomicBoolean upRunning = new AtomicBoolean(true);
        AtomicInteger bigHits = new AtomicInteger(0);
        int totalKeys = LiveSyncHlsProxyServer.MAX_SESSION_ASSETS + 6;

        try (ServerSocket upstream = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread serverThread = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /bigasset/index.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n"
                                    + "#EXT-X-MAP:URI=\"big.mp4\"\n"
                                    + "#EXT-X-KEY:METHOD=AES-128,URI=\"empty.bin\"\n"
                                    + "#EXTINF:2.0,\nseg_1.m4s\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /bigasset/big.mp4")) {
                            bigHits.incrementAndGet();
                            writeResp(out, "video/mp4", oversized);
                        } else if (req.contains("GET /bigasset/empty.bin")) {
                            writeResp(out, "application/octet-stream", new byte[0]);
                        } else if (req.contains("GET /manykeys/index.m3u8")) {
                            StringBuilder m = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n");
                            for (int i = 0; i < totalKeys; i++) {
                                m.append("#EXT-X-KEY:METHOD=AES-128,URI=\"k_").append(i).append(".bin\"\n");
                                m.append("#EXTINF:2.0,\nseg_").append(i).append(".ts\n");
                            }
                            m.append("#EXT-X-ENDLIST\n");
                            writeResp(out, "application/vnd.apple.mpegurl", m.toString().getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /manykeys/k_")) {
                            // Omit Content-Type header to verify application/octet-stream fallback
                            String hdr = "HTTP/1.1 200 OK\r\nContent-Length: " + validKey.length + "\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                            out.write(validKey);
                            out.flush();
                        } else if (req.contains("seg_")) {
                            writeResp(out, "video/mp2t", dummyTs);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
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
                StreamSource bigSrc = new StreamSource(
                        "big_1", "Big", "http://127.0.0.1:" + upPort + "/bigasset/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, false, "Test");
                String bigPlaylist = proxy.registerSession(bigSrc, false, -8.0d);
                String bigBody = client.get(bigPlaylist, "", "").bodyAsUtf8();
                String baseOrigin = "http://127.0.0.1:" + java.net.URI.create(bigPlaylist).getPort();
                String mapUri = extractTagUris(bigBody, "#EXT-X-MAP:").get(0);
                String emptyKeyUri = extractTagUris(bigBody, "#EXT-X-KEY:").get(0);

                assertEquals(502, client.get(baseOrigin + mapUri, "", "").code);
                assertEquals("Oversized asset must fail fast without retrying", 1, bigHits.get());
                assertEquals(502, client.get(baseOrigin + emptyKeyUri, "", "").code);

                StreamSource manySrc = new StreamSource(
                        "many_1", "Many", "http://127.0.0.1:" + upPort + "/manykeys/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, false, "Test");
                String manyPlaylist = proxy.registerSession(manySrc, false, -8.0d);
                String manyBody = client.get(manyPlaylist, "", "").bodyAsUtf8();
                List<String> keys = extractTagUris(manyBody, "#EXT-X-KEY:");
                assertEquals(totalKeys, keys.size());
                assertEquals("Oldest key asset must be evicted when count exceeds MAX_SESSION_ASSETS",
                        404, client.get(baseOrigin + keys.get(0), "", "").code);
                DohHttpClient.FetchResult newestKey = client.get(baseOrigin + keys.get(keys.size() - 1), "", "");
                assertEquals(200, newestKey.code);
                assertTrue("Missing upstream Content-Type must fall back to application/octet-stream",
                        newestKey.contentType.contains("application/octet-stream"));
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_enforcesBoundedRequestAndHeaderLines() throws Exception {
        // Direct unit tests on bounded reader stopping strictly before buffering past maxLen
        byte[] exactBuf = (repeat('A', 4096) + "\r\n").getBytes(StandardCharsets.US_ASCII);
        assertEquals(4096, LiveSyncHlsProxyServer.readBoundedAsciiLine(
                new java.io.BufferedInputStream(new java.io.ByteArrayInputStream(exactBuf)), 4096).length());

        byte[] overBuf = (repeat('B', 5000) + "\r\n").getBytes(StandardCharsets.US_ASCII);
        java.io.ByteArrayInputStream overStream = new java.io.ByteArrayInputStream(overBuf);
        boolean threwTooLong = false;
        try {
            LiveSyncHlsProxyServer.readBoundedAsciiLine(new java.io.BufferedInputStream(overStream, 1), 4096);
        } catch (java.io.IOException expected) {
            threwTooLong = true;
        }
        assertTrue("Expected oversized line to throw before buffering past 4096 bytes", threwTooLong);
        assertTrue("Reader must stop at maxLen+1 without consuming the rest of the stream",
                overStream.available() > 800);

        boolean threwBareCr = false;
        try {
            LiveSyncHlsProxyServer.readBoundedAsciiLine(
                    new java.io.BufferedInputStream(new java.io.ByteArrayInputStream(
                            "GET / HTTP/1.1\rX-Evil: 1\r\n".getBytes(StandardCharsets.US_ASCII))),
                    4096);
        } catch (java.io.IOException expected) {
            threwBareCr = true;
        }
        assertTrue("Bare CR must be rejected", threwBareCr);
        assertEquals("ok", LiveSyncHlsProxyServer.readBoundedAsciiLine(
                new java.io.BufferedInputStream(new java.io.ByteArrayInputStream("ok\n".getBytes(StandardCharsets.US_ASCII))),
                4096));
        assertEquals(null, LiveSyncHlsProxyServer.readBoundedAsciiLine(
                new java.io.BufferedInputStream(new java.io.ByteArrayInputStream(new byte[0])), 4096));

        // End-to-end socket checks against running proxy
        AtomicBoolean upRunning = new AtomicBoolean(true);
        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread serverThread = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        s.getInputStream().read(new byte[1024]);
                        String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\nseg_1.ts\n";
                        writeResp(s.getOutputStream(), "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                    } catch (Throwable ignored) {
                    }
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            try {
                StreamSource src = new StreamSource(
                        "hdr_1", "Hdr", "http://127.0.0.1:" + upPort + "/hdr/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, false, "Test");
                String localPlaylistUrl = proxy.registerSession(src, false, -6.0d);
                java.net.URI u = java.net.URI.create(localPlaylistUrl);
                int port = u.getPort();

                assertEquals(414, rawStatus("GET /" + repeat('a', 4100) + " HTTP/1.1\r\n\r\n", port));
                assertEquals(414, rawStatus(repeat('x', 10_000), port));
                assertEquals(431, rawStatus("GET " + u.getPath() + " HTTP/1.1\r\nX-Big: " + repeat('b', 8200) + "\r\n\r\n", port));

                StringBuilder manyHeaders = new StringBuilder("GET ").append(u.getPath()).append(" HTTP/1.1\r\n");
                for (int i = 0; i < 65; i++) {
                    manyHeaders.append("X-H").append(i).append(": v\r\n");
                }
                manyHeaders.append("\r\n");
                assertEquals(431, rawStatus(manyHeaders.toString(), port));

                assertEquals(400, rawStatus("GET / HTTP/1.1\rX-Evil: 1\r\n\r\n", port));
                assertEquals(400, rawStatus("\r\n", port));

                String exactHeader = "X-Exact: " + repeat('c', 8192 - "X-Exact: ".length());
                assertEquals(8192, exactHeader.length());
                assertEquals(200, rawStatus("GET " + u.getPath() + " HTTP/1.1\r\n" + exactHeader + "\r\n\r\n", port));
                assertEquals(200, rawStatus("GET " + u.getPath() + " HTTP/1.0\r\nHost: 127.0.0.1\r\n\r\n", port));
                assertEquals(200, rawStatus("GET " + u.getPath() + " HTTP/1.1\r\nX-Tab: a\tb\r\n\r\n", port));

                // Strict ASCII, bare-CR-at-EOF, request-line grammar, and header-syntax rejection
                boolean threwBareCrEof = false;
                try {
                    LiveSyncHlsProxyServer.readBoundedAsciiLine(
                            new java.io.BufferedInputStream(new java.io.ByteArrayInputStream(
                                    "GET / HTTP/1.1\r".getBytes(StandardCharsets.US_ASCII))),
                            4096, false);
                } catch (java.io.IOException expected) {
                    threwBareCrEof = true;
                }
                assertTrue("Bare CR at EOF must be rejected", threwBareCrEof);
                assertEquals(400, rawStatus("GET /\u0000 HTTP/1.1\r\n\r\n", port));
                assertEquals(400, rawStatus("GET / HTTP/1.1\r\nX-NonAscii: \u0007\r\n\r\n", port));
                try (Socket sock = new Socket("127.0.0.1", port)) {
                    OutputStream os = sock.getOutputStream();
                    os.write("GET / HTTP/1.1\r\nX-Hi: ".getBytes(StandardCharsets.US_ASCII));
                    os.write(new byte[] {(byte) 0xFF, '\r', '\n', '\r', '\n'});
                    os.flush();
                    byte[] resp = new byte[64];
                    int rn = sock.getInputStream().read(resp);
                    String status = rn > 0 ? new String(resp, 0, rn, StandardCharsets.US_ASCII) : "";
                    assertTrue("Non-ASCII byte must return 400, got: " + status, status.startsWith("HTTP/1.1 400 "));
                }
                assertEquals(400, rawStatus("GET\t" + u.getPath() + " HTTP/1.1\r\n\r\n", port));
                assertEquals(400, rawStatus(" GET " + u.getPath() + " HTTP/1.1\r\n\r\n", port));
                assertEquals(400, rawStatus("GET  " + u.getPath() + " HTTP/1.1\r\n\r\n", port));
                assertEquals(400, rawStatus("GET " + u.getPath() + " BOGUS\r\n\r\n", port));
                assertEquals(400, rawStatus("GET " + u.getPath() + " HTTP/1.1 EXTRA\r\n\r\n", port));
                assertEquals(400, rawStatus("GET " + u.getPath() + " HTTP/1.1\r\nBadHeaderNoColon\r\n\r\n", port));
                assertEquals(400, rawStatus("GET " + u.getPath() + " HTTP/1.1\r\nHost : 127.0.0.1\r\n\r\n", port));
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_parsesQuotedAttributesAndMethodNoneWithoutSubstringFalsePositives() throws Exception {
        assertTrue(LiveSyncHlsProxyServer.isEncryptedKeyLine(
                "#EXT-X-KEY:METHOD=AES-128,URI=\"https://cdn.example/key.bin?method=none\""));
        assertTrue(LiveSyncHlsProxyServer.isEncryptedKeyLine(
                "#EXT-X-KEY:FOO-METHOD=NONE,METHOD=AES-128,URI=\"https://cdn.example/key.bin\""));
        assertTrue(LiveSyncHlsProxyServer.isEncryptedKeyLine(
                "#EXT-X-KEY:METHOD=NONE-CUSTOM,URI=\"https://cdn.example/key.bin\""));
        assertTrue(!LiveSyncHlsProxyServer.isEncryptedKeyLine(
                "#EXT-X-KEY:METHOD=NONE,URI=\"https://cdn.example/ignored.bin\""));
        assertTrue(!LiveSyncHlsProxyServer.isEncryptedKeyLine(
                "#EXT-X-KEY:METHOD=\"NONE\",URI=\"https://cdn.example/ignored.bin\""));
        assertTrue(!LiveSyncHlsProxyServer.isEncryptedKeyLine(
                "#EXT-X-KEY:URI=\"https://cdn.example/no-method.bin\""));

        assertEquals(
                "#EXT-X-KEY:METHOD=AES-128,KEYFORMAT=\"com.example,URI=\",URI=\"https://cdn.example/dir/k.bin\"",
                LiveSyncHlsProxyServer.resolveTagUri(
                        "#EXT-X-KEY:METHOD=AES-128,KEYFORMAT=\"com.example,URI=\",URI=\"k.bin\"",
                        "https://cdn.example/dir/index.m3u8"));

        // Verify encrypted audio-only segment with "?method=none" in key URI is still proxied and NOT repackaged
        byte[] dummyTs = buildMinimalAacTs();
        byte[] keyBytes = new byte[] {9, 8, 7, 6, 5, 4, 3, 2, 1, 0, 1, 2, 3, 4, 5, 6};
        AtomicBoolean upRunning = new AtomicBoolean(true);
        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread serverThread = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /edge/index.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n"
                                    + "#EXT-X-KEY:METHOD=AES-128,KEYFORMAT=\"com.example,URI=\",URI=\"k.bin?method=none\"\n"
                                    + "#EXTINF:2.0,\nseg_1.ts\n"
                                    + "#EXT-X-KEY:METHOD=NONE,URI=\"http://ignored.invalid/none.bin\"\n"
                                    + "#EXTINF:2.0,\nseg_2.ts\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /edge/k.bin?method=none")) {
                            writeResp(out, "application/octet-stream", keyBytes);
                        } else if (req.contains("GET /edge/seg_")) {
                            writeResp(out, "video/mp2t", dummyTs);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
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
                StreamSource src = new StreamSource(
                        "edge_1", "Edge", "http://127.0.0.1:" + upPort + "/edge/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, true, "Test");
                String localPlaylistUrl = proxy.registerSession(src, true, -8.0d);
                String body = client.get(localPlaylistUrl, "", "").bodyAsUtf8();
                assertTrue("KEYFORMAT value must remain intact",
                        body.contains("KEYFORMAT=\"com.example,URI=\""));
                assertTrue("Encrypted key URI with ?method=none must be proxied",
                        !body.contains("k.bin?method=none"));
                assertTrue("METHOD=NONE tag with URI must stay untouched",
                        body.contains("#EXT-X-KEY:METHOD=NONE,URI=\"http://ignored.invalid/none.bin\"\n"));
                assertTrue("Encrypted segment must skip AAC repackaging and stay .ts",
                        body.contains("seg/1.ts"));

                String baseOrigin = "http://127.0.0.1:" + java.net.URI.create(localPlaylistUrl).getPort();
                List<String> keyUris = extractTagUris(body, "#EXT-X-KEY:");
                assertEquals(2, keyUris.size());
                DohHttpClient.FetchResult keyRes = client.get(baseOrigin + keyUris.get(0), "", "");
                assertEquals(200, keyRes.code);
                assertEquals(9, keyRes.body[0]);
                DohHttpClient.FetchResult seg1 = client.get(
                        localPlaylistUrl.replace("playlist.m3u8", "seg/1.ts"), "", "");
                assertEquals(200, seg1.code);
                assertEquals("Encrypted segment must be served verbatim as MPEG-TS", 0x47, seg1.body[0] & 0xFF);
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_evictsLruAssetsAtTotalByteCapRejectsGzipBombAndSelfHealsOnAsset403() throws Exception {
        byte[] dummyTs = buildMinimalAacTs();
        int assetSize = 1600 * 1024;
        byte[] a1 = new byte[assetSize];
        byte[] a2 = new byte[assetSize];
        byte[] a3 = new byte[assetSize];
        a1[0] = 1;
        a2[0] = 2;
        a3[0] = 3;
        ByteArrayOutputStream gzOut = new ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gos = new java.util.zip.GZIPOutputStream(gzOut)) {
            gos.write(new byte[(int) LiveSyncHlsProxyServer.MAX_ASSET_PAYLOAD_BYTES + 65536]);
        }
        byte[] gzBomb = gzOut.toByteArray();
        assertTrue("Gzip bomb must compress well below MAX_ASSET_PAYLOAD_BYTES",
                gzBomb.length < 64 * 1024);

        AtomicBoolean upRunning = new AtomicBoolean(true);
        AtomicInteger a1Hits = new AtomicInteger(0);
        AtomicInteger a2Hits = new AtomicInteger(0);
        AtomicInteger a3Hits = new AtomicInteger(0);
        AtomicInteger bombHits = new AtomicInteger(0);
        AtomicInteger masterHits = new AtomicInteger(0);
        AtomicBoolean expireAsset = new AtomicBoolean(false);

        try (ServerSocket upstream = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread serverThread = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /lru/index.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n"
                                    + "#EXT-X-MAP:URI=\"a1.mp4\"\n#EXTINF:2.0,\nseg_1.m4s\n"
                                    + "#EXT-X-MAP:URI=\"a2.mp4\"\n#EXTINF:2.0,\nseg_2.m4s\n"
                                    + "#EXT-X-MAP:URI=\"a3.mp4\"\n#EXTINF:2.0,\nseg_3.m4s\n"
                                    + "#EXT-X-MAP:URI=\"bomb.mp4\"\n#EXTINF:2.0,\nseg_4.m4s\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /lru/a1.mp4")) {
                            a1Hits.incrementAndGet();
                            writeResp(out, "video/mp4", a1);
                        } else if (req.contains("GET /lru/a2.mp4")) {
                            a2Hits.incrementAndGet();
                            writeResp(out, "video/mp4", a2);
                        } else if (req.contains("GET /lru/a3.mp4")) {
                            a3Hits.incrementAndGet();
                            writeResp(out, "video/mp4", a3);
                        } else if (req.contains("GET /lru/bomb.mp4")) {
                            bombHits.incrementAndGet();
                            writeResp(out, "video/mp4", gzBomb);
                        } else if (req.contains("GET /healasset/master.m3u8")) {
                            int hit = masterHits.incrementAndGet();
                            String target = hit == 1 ? "v1/index.m3u8" : "v2/index.m3u8";
                            String master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720\n"
                                    + target + "\n";
                            writeResp(out, "application/vnd.apple.mpegurl", master.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /healasset/v1/index.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n"
                                    + "#EXT-X-KEY:METHOD=AES-128,URI=\"k1.bin\"\n#EXTINF:2.0,\nseg_1.ts\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /healasset/v1/k1.bin")) {
                            if (expireAsset.get()) {
                                out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                            } else {
                                writeResp(out, "application/octet-stream", new byte[] {1, 2, 3, 4});
                            }
                        } else if (req.contains("GET /healasset/v2/index.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:2\n"
                                    + "#EXT-X-KEY:METHOD=AES-128,URI=\"k2.bin\"\n#EXTINF:2.0,\nseg_2.ts\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /healasset/v2/k2.bin")) {
                            writeResp(out, "application/octet-stream", new byte[] {5, 6, 7, 8});
                        } else if (req.contains("seg_")) {
                            writeResp(out, "video/mp2t", dummyTs);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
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
                StreamSource lruSrc = new StreamSource(
                        "lru_1", "LRU", "http://127.0.0.1:" + upPort + "/lru/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, false, "Test");
                String lruPlaylist = proxy.registerSession(lruSrc, false, -8.0d);
                String lruBody = client.get(lruPlaylist, "", "").bodyAsUtf8();
                String baseOrigin = "http://127.0.0.1:" + java.net.URI.create(lruPlaylist).getPort();
                List<String> mapUris = extractTagUris(lruBody, "#EXT-X-MAP:");
                assertEquals(4, mapUris.size());
                long segCachedBytes = proxy.getSessionStats(lruPlaylist).cachedBytes;

                assertEquals(1, client.get(baseOrigin + mapUris.get(0), "", "").body[0]);
                assertEquals(2, client.get(baseOrigin + mapUris.get(1), "", "").body[0]);
                // Promote a1 to MRU before inserting a3 so a2 (LRU) is evicted
                assertEquals(1, client.get(baseOrigin + mapUris.get(0), "", "").body[0]);
                assertEquals(3, client.get(baseOrigin + mapUris.get(2), "", "").body[0]);
                assertEquals(1, a1Hits.get());
                assertEquals(1, a2Hits.get());
                assertEquals(1, a3Hits.get());
                assertEquals("LRU asset byte eviction must keep cached bytes <= 4 MB (a1 + a3)",
                        segCachedBytes + (2L * assetSize),
                        proxy.getSessionStats(lruPlaylist).cachedBytes);

                // a1 and a3 stay cached; fetching evicted a2 transparently re-fetches from upstream
                assertEquals(1, client.get(baseOrigin + mapUris.get(0), "", "").body[0]);
                assertEquals(3, client.get(baseOrigin + mapUris.get(2), "", "").body[0]);
                assertEquals(1, a1Hits.get());
                assertEquals(1, a3Hits.get());
                assertEquals(2, client.get(baseOrigin + mapUris.get(1), "", "").body[0]);
                assertEquals(2, a2Hits.get());

                // Gzip-bomb asset must fail fast with 502 and no retry
                assertEquals(502, client.get(baseOrigin + mapUris.get(3), "", "").code);
                assertEquals("Gzip-bomb asset must fail fast without retrying", 1, bombHits.get());

                // Asset 403 must invalidate cached variant URL and re-resolve master playlist on next poll
                StreamSource healSrc = new StreamSource(
                        "heal_asset", "HealAsset", "http://127.0.0.1:" + upPort + "/healasset/master.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, false, "Test");
                String healPlaylist = proxy.registerSession(healSrc, false, -8.0d);
                String healBody1 = client.get(healPlaylist, "", "").bodyAsUtf8();
                assertEquals(1, masterHits.get());
                expireAsset.set(true);
                List<String> v1Keys = extractTagUris(healBody1, "#EXT-X-KEY:");
                assertEquals(1, v1Keys.size());
                assertEquals(502, client.get(baseOrigin + v1Keys.get(0), "", "").code);

                String healBody2 = client.get(healPlaylist, "", "").bodyAsUtf8();
                assertEquals("Asset 403 must invalidate mediaPlaylistUrl and re-resolve master",
                        2, masterHits.get());
                assertTrue("Self-healed playlist must include v2 segment", healBody2.contains("seg/2.ts"));
                assertTrue("Self-healed variant transition must insert #EXT-X-DISCONTINUITY",
                        healBody2.contains("#EXT-X-DISCONTINUITY"));
                List<String> v2Keys = extractTagUris(healBody2, "#EXT-X-KEY:");
                assertEquals(2, v2Keys.size());
                DohHttpClient.FetchResult k2Res = client.get(baseOrigin + v2Keys.get(1), "", "");
                assertEquals(200, k2Res.code);
                assertEquals(5, k2Res.body[0]);
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    private static List<String> extractTagUris(String playlist, String tagPrefix) {
        List<String> uris = new ArrayList<>();
        for (String line : playlist.split("\n")) {
            if (!line.startsWith(tagPrefix)) {
                continue;
            }
            int[] range = LiveSyncHlsProxyServer.findTagUriRange(line);
            if (range != null) {
                uris.add(line.substring(range[0], range[1]));
            }
        }
        return uris;
    }

    private static String repeat(char ch, int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            sb.append(ch);
        }
        return sb.toString();
    }

    private static byte[] buildMinimalAacTs() throws Exception {
        return buildMinimalAacTs(true);
    }

    private static byte[] buildMinimalAacTs(boolean withPts) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(TsAudioRepackager.buildPatPacket(1, 0x1000, 0));

        // PMT with AAC 0x0F on PID 0x101 + Video 0x1B on PID 0x100
        byte[] sec = new byte[26];
        sec[0] = 0x02;
        sec[1] = (byte) 0xB0;
        sec[2] = 23;
        sec[3] = 0x00;
        sec[4] = 0x01;
        sec[5] = (byte) 0xC1;
        sec[8] = (byte) 0xE1;
        sec[9] = 0x00;
        sec[10] = (byte) 0xF0;
        sec[12] = 0x1B;
        sec[13] = (byte) 0xE1;
        sec[14] = 0x00;
        sec[15] = (byte) 0xF0;
        sec[17] = TsAudioRepackager.STREAM_TYPE_AAC_ADTS;
        sec[18] = (byte) 0xE1;
        sec[19] = 0x01;
        sec[20] = (byte) 0xF0;
        int crc = TsAudioRepackager.mpeg2Crc32(sec, 0, 22);
        sec[22] = (byte) ((crc >>> 24) & 0xFF);
        sec[23] = (byte) ((crc >>> 16) & 0xFF);
        sec[24] = (byte) ((crc >>> 8) & 0xFF);
        sec[25] = (byte) (crc & 0xFF);

        byte[] pmtPkt = new byte[188];
        pmtPkt[0] = 0x47;
        pmtPkt[1] = 0x50;
        pmtPkt[2] = 0x00;
        pmtPkt[3] = 0x10;
        System.arraycopy(sec, 0, pmtPkt, 5, sec.length);
        for (int i = 5 + sec.length; i < 188; i++) pmtPkt[i] = (byte) 0xFF;
        out.write(pmtPkt);

        byte[] audioPkt = new byte[188];
        audioPkt[0] = 0x47;
        audioPkt[1] = 0x41;
        audioPkt[2] = 0x01;
        audioPkt[3] = 0x10;
        int p = 4;
        audioPkt[p++] = 0x00;
        audioPkt[p++] = 0x00;
        audioPkt[p++] = 0x01;
        audioPkt[p++] = (byte) 0xC0;
        audioPkt[p++] = 0x00;
        audioPkt[p++] = (byte) (withPts ? 15 : 10);
        audioPkt[p++] = (byte) 0x80;
        if (withPts) {
            audioPkt[p++] = (byte) 0x80;
            audioPkt[p++] = 0x05;
            audioPkt[p++] = 0x21;
            audioPkt[p++] = 0x00;
            audioPkt[p++] = 0x01;
            audioPkt[p++] = 0x00;
            audioPkt[p++] = 0x01;
        } else {
            audioPkt[p++] = 0x00;
            audioPkt[p++] = 0x00;
        }
        // 7-byte ADTS header
        audioPkt[p++] = (byte) 0xFF;
        audioPkt[p++] = (byte) 0xF1;
        audioPkt[p++] = 0x50;
        audioPkt[p++] = (byte) 0x80;
        audioPkt[p++] = 0x00;
        audioPkt[p++] = (byte) 0xFF;
        audioPkt[p++] = (byte) 0xFC;
        out.write(audioPkt);
        return out.toByteArray();
    }

    @Test
    public void pickBestVariantUrl_supports4kCodecsCapsOverflowGuardAndLowBandwidthAudio() {
        String master = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=350000,RESOLUTION=640x360,FRAME-RATE=30.000,CODECS=\"avc1.4d401e,mp4a.40.2\"\n"
                + "low360/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,FRAME-RATE=50.000,CODECS=\"avc1.64002a,mp4a.40.2\"\n"
                + "fhd50/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=24000000,RESOLUTION=3840x2160,FRAME-RATE=50.000,CODECS=\"hvc1.2.4.L153.B0,mp4a.40.2\",VIDEO-RANGE=PQ\n"
                + "uhd_hevc_hdr/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=28000000,RESOLUTION=3840x2160,FRAME-RATE=60.000,CODECS=\"av01.0.12M.10,mp4a.40.2\"\n"
                + "uhd_av1_60/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=99999999,MY-RESOLUTION=9999x9999,RESOLUTION=99999999999x99999999999\n"
                + "overflow/index.m3u8\n";

        com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities hevcOnly =
                new com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities(
                        true, false, false, false, true, true, false, 3840, 2160);
        // Hostile overflow resolution ignored; AV1 skipped since TV only supports HEVC 4K
        assertEquals("https://cdn.example/uhd_hevc_hdr/index.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(
                        master, "https://cdn.example/master.m3u8", 2160, hevcOnly, false));

        // AV1+HEVC capable 4K HDR TV picks 4K 50fps HDR10 (PQ) over 4K 60fps SDR
        com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities hevcAndAv1 =
                new com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities(
                        true, true, false, false, true, true, false, 3840, 2160);
        assertEquals("https://cdn.example/uhd_hevc_hdr/index.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(
                        master, "https://cdn.example/master.m3u8", 2160, hevcAndAv1, false));

        // On an SDR-only 4K TV (no HDR), AV1+HEVC picks highest bitrate/60fps 4K stream
        com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities hevcAndAv1Sdr =
                new com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities(
                        true, true, false, false, true, false, false, 3840, 2160);
        assertEquals("https://cdn.example/uhd_av1_60/index.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(
                        master, "https://cdn.example/master.m3u8", 2160, hevcAndAv1Sdr, false));

        // 1080p cap picks 1080p50 instead of 4K
        assertEquals("https://cdn.example/fhd50/index.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(
                        master, "https://cdn.example/master.m3u8", 1080, hevcAndAv1, false));

        // Low-bandwidth audio commentary mode picks 360p (350 kbps) instead of 28 Mbps 4K
        assertEquals("https://cdn.example/low360/index.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(
                        master, "https://cdn.example/master.m3u8", 0, hevcAndAv1, true));

        // Fallback when all variants exceed cap picks lowest resolution
        String uhdOnly = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=24000000,RESOLUTION=3840x2160\nuhd.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=12000000,RESOLUTION=2560x1440\nqhd.m3u8\n";
        assertEquals("https://cdn.example/qhd.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(
                        uhdOnly, "https://cdn.example/m.m3u8", 1080, hevcAndAv1, false));
    }

    @Test
    public void proxyServer_emitsMethodNoneOnDecryptTransitionDetectsFmp4MagicAndAllows405Header() throws Exception {
        byte[] moofSeg = new byte[] {0, 0, 0, 16, 'm', 'o', 'o', 'f', 0, 0, 0, 8, 'm', 'f', 'h', 'd'};
        byte[] aesKey = new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
        AtomicBoolean upRunning = new AtomicBoolean(true);
        AtomicInteger seg1Hits = new AtomicInteger(0);

        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /outer.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080\ninner.m3u8\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /inner.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=20000000,RESOLUTION=3840x2160\nmedia.m3u8\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /media.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n"
                                    + "#EXT-X-KEY:METHOD=AES-128,URI=\"k.bin\"\n"
                                    + "#EXTINF:2.0,\nchunk_10\n"
                                    + "#EXT-X-KEY:METHOD=NONE\n"
                                    + "#EXTINF:2.0,\nchunk_11\n"
                                    + "#EXTINF:2.0,\nchunk_12\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /k.bin")) {
                            writeResp(out, "application/octet-stream", aesKey);
                        } else if (req.contains("GET /chunk_")) {
                            if (req.contains("chunk_11")) seg1Hits.incrementAndGet();
                            writeResp(out, "application/octet-stream", moofSeg);
                        } else if (req.contains("GET /low_audio.m3u8")) {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        } else if (req.contains("GET /audio_master.m3u8")) {
                            String m = "#EXTM3U\n"
                                    + "#EXT-X-STREAM-INF:BANDWIDTH=256000,CODECS=\"mp4a.40.2\"\nlow_audio.m3u8\n"
                                    + "#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080\nmedia.m3u8\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            try {
                // Test nested master hop + fMP4 box magic detection + initial start-offset prefetch
                StreamSource vid = new StreamSource(
                        "uhd_1", "4K", "http://127.0.0.1:" + upPort + "/outer.m3u8",
                        "", "", StreamSource.KIND_HLS, "4K", 50f, false, "Test");
                String vUrl = proxy.registerSession(vid, false, -4.0d);
                String manifest = client.get(vUrl, "", "").bodyAsUtf8();
                assertTrue("Expected fMP4 box magic to select .m4s", manifest.contains("/seg/10.m4s"));
                assertTrue("Expected METHOD=NONE emitted when unencrypted follows encrypted",
                        manifest.contains("#EXT-X-KEY:METHOD=NONE"));
                assertEquals("Expected only the single start-offset segment prefetched synchronously for video",
                        1, seg1Hits.get());
                seg1Hits.set(0);

                // HTTP 405 must include Allow: GET, HEAD
                java.net.URI u = java.net.URI.create(vUrl);
                try (Socket postSock = new Socket("127.0.0.1", u.getPort())) {
                    OutputStream pout = postSock.getOutputStream();
                    pout.write(("DELETE " + u.getPath() + " HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    pout.flush();
                    ByteArrayOutputStream rbuf = new ByteArrayOutputStream();
                    byte[] tmp = new byte[512];
                    int r;
                    while ((r = postSock.getInputStream().read(tmp)) != -1) rbuf.write(tmp, 0, r);
                    String resp = new String(rbuf.toByteArray(), StandardCharsets.US_ASCII);
                    assertTrue(resp.startsWith("HTTP/1.1 405"));
                    assertTrue(resp.contains("Allow: GET, HEAD"));
                }

                // Low-bandwidth audio falls back cleanly if lowest variant returns 404
                StreamSource aud = new StreamSource(
                        "aud_1", "BLV", "http://127.0.0.1:" + upPort + "/audio_master.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, true, "Test");
                String aUrl = proxy.registerSession(
                        aud,
                        true,
                        -4.0d,
                        new LiveSyncHlsProxyServer.SessionOptions(
                                6L * 1024L * 1024L, 16 * 1024 * 1024, 0, null, true));
                DohHttpClient.FetchResult aRes = client.get(aUrl, "", "");
                assertEquals(200, aRes.code);
                assertTrue(aRes.bodyAsUtf8().contains("/seg/10.m4a"));

                // Check direct encrypted->null key transition in buildSlidingPlaylist
                assertTrue(LiveSyncHlsProxyServer.isFmp4BoxHeader(moofSeg));
                assertTrue(!LiveSyncHlsProxyServer.isFmp4BoxHeader(new byte[] {0x47, 0x40, 0x00, 0x10, 0, 0, 0, 0}));
                assertEquals("Expected only the single start-offset segment prefetched synchronously for audio fallback",
                        1, seg1Hits.get());
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void pickBestVariantUrl_excludesAudioOnlyForVideoAndAccepts32kbpsHeAacForAudio() {
        String master = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=32000,CODECS=\"mp4a.40.5\"\n"
                + "audio32.m3u8\n"
                + "#EXT-X-STREAM-INF:CODECS=\"mp4a.40.2\"\n"
                + "audio_nobw.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=24000000,RESOLUTION=3840x2160,CODECS=\"hvc1.2.4.L153.B0,mp4a.40.2\"\n"
                + "uhd.m3u8\n";
        com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities tv =
                new com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities(
                        true, false, false, false, true, true, false, false, 256, 3840, 2160);

        // Video mode capped at 1080p must fall back to uhd.m3u8, never audio32.m3u8
        assertEquals("https://cdn.example/uhd.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(
                        master, "https://cdn.example/m.m3u8", 1080, tv, false));

        // Low-bandwidth audio commentary mode must pick genuine 32kbps HE-AAC over missing-BW or 24Mbps video
        assertEquals("https://cdn.example/audio32.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(
                        master, "https://cdn.example/m.m3u8", 0, tv, true));
    }

    @Test
    public void proxyServer_supportsByteRangeFmp4DemuxedAudioAndRejectsMasterLoop() throws Exception {
        byte[] initSlice = new byte[] {0, 0, 0, 12, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};
        byte[] seg1Slice = new byte[] {0, 0, 0, 12, 'm', 'o', 'o', 'f', 1, 1, 1, 1};
        byte[] seg2Slice = new byte[] {0, 0, 0, 12, 'm', 'o', 'o', 'f', 2, 2, 2, 2};
        byte[] fullMp4 = new byte[initSlice.length + seg1Slice.length + seg2Slice.length];
        System.arraycopy(initSlice, 0, fullMp4, 0, initSlice.length);
        System.arraycopy(seg1Slice, 0, fullMp4, initSlice.length, seg1Slice.length);
        System.arraycopy(seg2Slice, 0, fullMp4, initSlice.length + seg1Slice.length, seg2Slice.length);
        byte[] audSeg = new byte[] {0, 0, 0, 12, 'm', 'o', 'o', 'f', 9, 9, 9, 9};

        AtomicBoolean upRunning = new AtomicBoolean(true);
        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /br/index.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n"
                                    + "#EXT-X-MAP:URI=\"main.mp4\",BYTERANGE=\"12@0\"\n"
                                    + "#EXTINF:2.0,\n#EXT-X-BYTERANGE:12@12\nmain.mp4\n"
                                    + "#EXTINF:2.0,\n#EXT-X-BYTERANGE:12\nmain.mp4\n"
                                    + "#EXT-X-ENDLIST\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /br_off/index.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n"
                                    + "#EXT-X-MAP:URI=\"../br/main.mp4\",BYTERANGE=\"12@12\"\n"
                                    + "#EXTINF:2.0,\n#EXT-X-BYTERANGE:12@24\n../br/main.mp4\n"
                                    + "#EXT-X-ENDLIST\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /br/main.mp4")) {
                            int start = 0;
                            int end = fullMp4.length - 1;
                            for (String line : req.split("\r\n")) {
                                if (line.toLowerCase(java.util.Locale.US).startsWith("range: bytes=")) {
                                    String[] parts = line.substring(13).trim().split("-");
                                    start = Integer.parseInt(parts[0]);
                                    end = Integer.parseInt(parts[1]);
                                }
                            }
                            byte[] slice = java.util.Arrays.copyOfRange(fullMp4, start, end + 1);
                            String hdr = "HTTP/1.1 206 Partial Content\r\nContent-Type: video/mp4\r\nContent-Length: "
                                    + slice.length + "\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                            out.write(slice);
                            out.flush();
                        } else if (req.contains("GET /dm/master.m3u8")) {
                            String m = "#EXTM3U\n"
                                    + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a0\",LANGUAGE=\"vi\",NAME=\"VN\",DEFAULT=YES,URI=\"audio.m3u8\"\n"
                                    + "#EXT-X-STREAM-INF:BANDWIDTH=20000000,RESOLUTION=3840x2160,CODECS=\"hvc1.2.4.L153.B0\",AUDIO=\"a0\"\n"
                                    + "video.m3u8\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /dm/video.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n"
                                    + "#EXTINF:2.0,\nv0.m4s\n#EXT-X-ENDLIST\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /dm/audio.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n"
                                    + "#EXTINF:2.0,\na0.m4a\n#EXT-X-ENDLIST\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /dm/v0.m4s")) {
                            writeResp(out, "video/iso.segment", seg1Slice);
                        } else if (req.contains("GET /dm/a0.m4a")) {
                            writeResp(out, "audio/mp4", audSeg);
                        } else if (req.contains("GET /loop/a.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080\nb.m3u8\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /loop/b.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080\na.m3u8\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            try {
                // 1) Byte-range fMP4 (explicit @offset + implicit running offset + MAP BYTERANGE stripped)
                StreamSource brSrc = new StreamSource(
                        "br_1", "4K BR", "http://127.0.0.1:" + upPort + "/br/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "4K", 50f, false, "Test");
                String brUrl = proxy.registerSession(brSrc, false, -4.0d);
                String brManifest = client.get(brUrl, "", "").bodyAsUtf8();
                assertTrue(brManifest.contains("/seg/0.mp4"));
                assertTrue(brManifest.contains("/seg/1.mp4"));
                assertTrue("Proxy MAP tag keeps zero-based BYTERANGE matching sliced asset",
                        brManifest.contains("BYTERANGE=\"12@0\""));
                int aIdx = brManifest.indexOf("/session/");
                int aEnd = brManifest.indexOf('"', aIdx);
                String mapPath = brManifest.substring(aIdx, aEnd);
                byte[] gotInit = client.get("http://127.0.0.1:" + java.net.URI.create(brUrl).getPort() + mapPath, "", "").body;
                assertTrue(java.util.Arrays.equals(initSlice, gotInit));
                byte[] gotSeg0 = client.get(brUrl.replace("playlist.m3u8", "seg/0.mp4"), "", "").body;
                byte[] gotSeg1 = client.get(brUrl.replace("playlist.m3u8", "seg/1.mp4"), "", "").body;
                assertTrue(java.util.Arrays.equals(seg1Slice, gotSeg0));
                assertTrue(java.util.Arrays.equals(seg2Slice, gotSeg1));

                // Non-zero MAP BYTERANGE must rebase to @0 and fetch exact offset bytes
                StreamSource brOffSrc = new StreamSource(
                        "br_off", "4K BR Off", "http://127.0.0.1:" + upPort + "/br_off/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "4K", 50f, false, "Test");
                String brOffUrl = proxy.registerSession(brOffSrc, false, -4.0d);
                String brOffManifest = client.get(brOffUrl, "", "").bodyAsUtf8();
                assertTrue("Non-zero MAP BYTERANGE must rebase to @0",
                        brOffManifest.contains("BYTERANGE=\"12@0\""));
                int aoIdx = brOffManifest.indexOf("/session/");
                int aoEnd = brOffManifest.indexOf('"', aoIdx);
                byte[] gotOffInit = client.get(
                        "http://127.0.0.1:" + java.net.URI.create(brOffUrl).getPort()
                                + brOffManifest.substring(aoIdx, aoEnd), "", "").body;
                assertTrue(java.util.Arrays.equals(seg1Slice, gotOffInit));
                byte[] gotOffSeg0 = client.get(brOffUrl.replace("playlist.m3u8", "seg/0.mp4"), "", "").body;
                assertTrue(java.util.Arrays.equals(seg2Slice, gotOffSeg0));

                // 2) Demuxed video + audio master playlist
                StreamSource dmSrc = new StreamSource(
                        "dm_1", "4K DM", "http://127.0.0.1:" + upPort + "/dm/master.m3u8",
                        "", "", StreamSource.KIND_HLS, "4K", 50f, false, "Test");
                String dmUrl = proxy.registerSession(dmSrc, false, -4.0d);
                String dmMaster = client.get(dmUrl, "", "").bodyAsUtf8();
                assertTrue(dmMaster.contains("#EXT-X-MEDIA:TYPE=AUDIO"));
                assertTrue(dmMaster.contains("/video.m3u8"));
                String dmVideo = client.get(dmUrl.replace("playlist.m3u8", "video.m3u8"), "", "").bodyAsUtf8();
                assertTrue(dmVideo.contains("/seg/0.m4s"));

                // Demuxed commentary-only grabs audio.m3u8 directly
                StreamSource dmAudSrc = new StreamSource(
                        "dm_a", "BLV", "http://127.0.0.1:" + upPort + "/dm/master.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, true, "Test");
                String dmAudUrl = proxy.registerSession(
                        dmAudSrc, true, -4.0d,
                        new LiveSyncHlsProxyServer.SessionOptions(
                                6L * 1024L * 1024L, 16 * 1024 * 1024, 0, null, true));
                String dmAudManifest = client.get(dmAudUrl, "", "").bodyAsUtf8();
                assertTrue(dmAudManifest.contains("/seg/0.m4a"));

                // 3) Master playlist loop returns HTTP 502 cleanly
                StreamSource loopSrc = new StreamSource(
                        "loop_1", "Loop", "http://127.0.0.1:" + upPort + "/loop/a.m3u8",
                        "", "", StreamSource.KIND_HLS, "1080p", 30f, false, "Test");
                String loopUrl = proxy.registerSession(loopSrc, false, -4.0d);
                assertEquals(502, client.get(loopUrl, "", "").code);
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_demuxesCmafWithMuxedCodecsPreservesAttrsAndServesHttpRange() throws Exception {
        byte[] initSlice = new byte[] {0, 0, 0, 12, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};
        byte[] segSlice = new byte[] {0, 0, 0, 12, 'm', 'o', 'o', 'f', 5, 6, 7, 8};
        byte[] audSlice = new byte[] {0, 0, 0, 12, 'm', 'o', 'o', 'f', 9, 8, 7, 6};
        AtomicBoolean upRunning = new AtomicBoolean(true);
        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /cmaf/master.m3u8")) {
                            // RFC 8216 compliant: CODECS lists BOTH video+audio while AUDIO points to separate URI
                            String m = "#EXTM3U\n"
                                    + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a1\",LANGUAGE=\"vi\",CHANNELS=\"6\",CHARACTERISTICS=\"public.accessibility.transcribes-spoken-dialog\",NAME=\"BLV 5.1\",DEFAULT=YES,AUTOSELECT=YES,URI=\"audio.m3u8\"\n"
                                    + "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"VI\",URI=\"subs.m3u8\"\n"
                                    + "#EXT-X-STREAM-INF:BANDWIDTH=24000000,RESOLUTION=3840x2160,CODECS=\"hvc1.2.4.L153.B0,mp4a.40.2\",AUDIO=\"a1\",SUBTITLES=\"subs\",CLOSED-CAPTIONS=\"cc1\"\n"
                                    + "video.m3u8\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /cmaf/video.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n"
                                    + "#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"12@0\"\n"
                                    + "#EXTINF:2.0,\nv0.m4s\n#EXT-X-ENDLIST\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /cmaf/audio.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n"
                                    + "#EXTINF:2.0,\na0.mp4\n#EXT-X-ENDLIST\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /cmaf/init.mp4")) {
                            writeResp(out, "video/mp4", initSlice);
                        } else if (req.contains("GET /cmaf/v0.m4s")) {
                            writeResp(out, "video/iso.segment", segSlice);
                        } else if (req.contains("GET /cmaf/a0.mp4")) {
                            writeResp(out, "audio/mp4", audSlice);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            try {
                // audioOnly detectFmp4Extension prefers .m4a when Content-Type is audio/mp4 or URL/CT is ambiguous,
                // while preserving explicit video/mp4 (.mp4) and .m4s containers verbatim.
                assertEquals(".m4a", LiveSyncHlsProxyServer.detectFmp4Extension(null, "https://cdn/a0.mp4", "audio/mp4", true));
                assertEquals(".m4a", LiveSyncHlsProxyServer.detectFmp4Extension(null, "https://cdn/a0.m4s", "audio/x-m4a", true));
                assertEquals(".m4a", LiveSyncHlsProxyServer.detectFmp4Extension("#EXT-X-MAP:URI=\"init.mp4\"", "https://cdn/seg", null, true));
                assertEquals(".mp4", LiveSyncHlsProxyServer.detectFmp4Extension(null, "https://cdn/v0.mp4", "video/mp4", true));
                assertEquals(".m4s", LiveSyncHlsProxyServer.detectFmp4Extension(null, "https://cdn/v0.m4s", "video/iso.segment", true));
                assertEquals(".mp4", LiveSyncHlsProxyServer.detectFmp4Extension(null, "https://cdn/v0.mp4", "video/mp4", false));

                // stripStreamInfAttrs drops dangling SUBTITLES/CLOSED-CAPTIONS (and AUDIO when no child)
                assertEquals("#EXT-X-STREAM-INF:BANDWIDTH=8000000,CLOSED-CAPTIONS=NONE",
                        LiveSyncHlsProxyServer.stripStreamInfAttrs(
                                "#EXT-X-STREAM-INF:BANDWIDTH=8000000,AUDIO=\"a0\",SUBTITLES=\"s0\",CLOSED-CAPTIONS=NONE",
                                false, "a0"));
                assertEquals("#EXT-X-STREAM-INF:BANDWIDTH=8000000,CODECS=\"hvc1,mp4a\",AUDIO=\"a0\"",
                        LiveSyncHlsProxyServer.stripStreamInfAttrs(
                                "#EXT-X-STREAM-INF:BANDWIDTH=8000000,CODECS=\"hvc1,mp4a\",SUBTITLES=\"s0\",CLOSED-CAPTIONS=\"cc1\"",
                                true, "a0"));
                // Empty/unquoted/unsanitized AUDIO attr must always be replaced with the sanitized GROUP-ID
                assertEquals("#EXT-X-STREAM-INF:BANDWIDTH=8000000,AUDIO=\"audio\"",
                        LiveSyncHlsProxyServer.stripStreamInfAttrs(
                                "#EXT-X-STREAM-INF:BANDWIDTH=8000000,AUDIO=\"\"",
                                true, "audio"));
                assertEquals("#EXT-X-STREAM-INF:BANDWIDTH=8000000,AUDIO=\"audio\"",
                        LiveSyncHlsProxyServer.stripStreamInfAttrs(
                                "#EXT-X-STREAM-INF:BANDWIDTH=8000000,AUDIO=a0",
                                true, "audio"));

                StreamSource src = new StreamSource(
                        "cmaf_1", "4K CMAF", "http://127.0.0.1:" + upPort + "/cmaf/master.m3u8",
                        "", "", StreamSource.KIND_HLS, "4K", 50f, false, "Test");
                String plUrl = proxy.registerSession(src, false, -4.0d);
                int port = java.net.URI.create(plUrl).getPort();

                String masterOut = client.get(plUrl, "", "").bodyAsUtf8();
                assertTrue("Must demux even when CODECS includes mp4a", masterOut.contains("#EXT-X-MEDIA:TYPE=AUDIO"));
                assertTrue("Must preserve NAME", masterOut.contains("NAME=\"BLV 5.1\""));
                assertTrue("Must preserve LANGUAGE", masterOut.contains("LANGUAGE=\"vi\""));
                assertTrue("Must preserve CHANNELS", masterOut.contains("CHANNELS=\"6\""));
                assertTrue("Must preserve CHARACTERISTICS", masterOut.contains("CHARACTERISTICS=\"public.accessibility.transcribes-spoken-dialog\""));
                assertTrue("Must strip dangling SUBTITLES", !masterOut.contains("SUBTITLES="));
                assertTrue("Must strip dangling CLOSED-CAPTIONS", !masterOut.contains("CLOSED-CAPTIONS="));

                // Demuxed audio session stats must be surfaced and use .m4a even though upstream URL was a0.mp4
                int mUriStart = masterOut.indexOf("URI=\"/session/") + 5;
                int mUriEnd = masterOut.indexOf('"', mUriStart);
                String childPlPath = masterOut.substring(mUriStart, mUriEnd);
                String childPlOut = client.get("http://127.0.0.1:" + port + childPlPath, "", "").bodyAsUtf8();
                assertTrue("Audio-only fMP4 session must serve .m4a: " + childPlOut, childPlOut.contains("/seg/0.m4a"));
                LiveSyncHlsProxyServer.SessionStats dmxStats = proxy.getDemuxedAudioSessionStats(plUrl);
                assertTrue(dmxStats != null);
                assertTrue(dmxStats.bufferedSegments >= 1);
                assertEquals(200, dmxStats.lastHttpCode);

                // Verify HTTP Range support on /asset/{id} and /seg/{seq}
                String vidPl = client.get(plUrl.replace("playlist.m3u8", "video.m3u8"), "", "").bodyAsUtf8();
                int aStart = vidPl.indexOf("/session/");
                int aEnd = vidPl.indexOf('"', aStart);
                String assetPath = vidPl.substring(aStart, aEnd);

                String r206Asset = rawRequest("GET " + assetPath + " HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=4-7\r\n\r\n", port);
                assertTrue(r206Asset.startsWith("HTTP/1.1 206 Partial Content"));
                assertTrue(r206Asset.contains("Content-Range: bytes 4-7/12"));
                assertTrue(r206Asset.contains("Accept-Ranges: bytes"));
                assertTrue(r206Asset.endsWith("ftyp"));

                String segPath = java.net.URI.create(plUrl.replace("playlist.m3u8", "seg/0.m4s")).getPath();
                String r206Seg = rawRequest("GET " + segPath + " HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=4-\r\n\r\n", port);
                assertTrue(r206Seg.startsWith("HTTP/1.1 206 Partial Content"));
                assertTrue(r206Seg.contains("Content-Range: bytes 4-11/12"));

                String rSuffix = rawRequest("GET " + segPath + " HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=-4\r\n\r\n", port);
                assertTrue(rSuffix.startsWith("HTTP/1.1 206 Partial Content"));
                assertTrue(rSuffix.contains("Content-Range: bytes 8-11/12"));

                String rHead206 = rawRequest("HEAD " + assetPath + " HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=0-3\r\n\r\n", port);
                assertTrue(rHead206.startsWith("HTTP/1.1 206 Partial Content"));
                assertTrue(rHead206.substring(rHead206.indexOf("\r\n\r\n") + 4).isEmpty());

                String r416 = rawRequest("GET " + assetPath + " HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=50-60\r\n\r\n", port);
                assertTrue(r416.startsWith("HTTP/1.1 416 Range Not Satisfiable"));
                assertTrue(r416.contains("Content-Range: bytes */12"));

                String rInvalidIgnore = rawRequest("GET " + assetPath + " HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=8-4\r\n\r\n", port);
                assertTrue(rInvalidIgnore.startsWith("HTTP/1.1 200 OK"));

                String rDupRange = rawRequest(
                        "GET " + assetPath + " HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=0-3\r\nRange: bytes=4-7\r\n\r\n",
                        port);
                assertTrue(rDupRange.startsWith("HTTP/1.1 200 OK"));

                String rHeadSeg206 = rawRequest("HEAD " + segPath + " HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=4-7\r\n\r\n", port);
                assertTrue(rHeadSeg206.startsWith("HTTP/1.1 206 Partial Content"));
                assertTrue(rHeadSeg206.contains("Content-Length: 4"));
                assertTrue(rHeadSeg206.substring(rHeadSeg206.indexOf("\r\n\r\n") + 4).isEmpty());

                // Unregister parent removes demuxed child cleanly too
                proxy.unregisterSessionByUrl(plUrl);
                assertEquals(null, proxy.getDemuxedAudioSessionStats(plUrl));
                assertEquals(404, rawStatus("GET " + childPlPath + " HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n", port));
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void pickBestVariantUrl_allowsDolbyVisionHdrWhenOnlyDvSupported() {
        String master = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=18000000,RESOLUTION=3840x2160,CODECS=\"dvh1.08.07\",VIDEO-RANGE=PQ\n"
                + "dv.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=18000000,RESOLUTION=3840x2160,CODECS=\"hvc1.2.4.L153.B0\",VIDEO-RANGE=PQ\n"
                + "hdr10.m3u8\n";
        com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities dvOnly =
                new com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities(
                        true, false, false, false, true, true, false, true, false, 256, 3840, 2160);
        assertEquals("https://cdn.example/dv.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(
                        master, "https://cdn.example/m.m3u8", 2160, dvOnly, false));
    }

    @Test
    public void parseSingleByteRange_andConcurrentUnregisterWithDemux_handleEdgeCases() throws Exception {
        assertEquals(null, LiveSyncHlsProxyServer.parseSingleByteRange("bytes=0-1, 2-3", 10L));
        assertEquals(null, LiveSyncHlsProxyServer.parseSingleByteRange("items=0-3", 10L));
        assertEquals(null, LiveSyncHlsProxyServer.parseSingleByteRange("bytes=5-2", 10L));
        assertEquals(null, LiveSyncHlsProxyServer.parseSingleByteRange("bytes=+0-+4", 10L));
        assertEquals(null, LiveSyncHlsProxyServer.parseSingleByteRange("bytes=-+4", 10L));
        assertEquals(-1L, LiveSyncHlsProxyServer.parseSingleByteRange("bytes=-0", 10L)[0]);
        assertEquals(-1L, LiveSyncHlsProxyServer.parseSingleByteRange("bytes=0-", 0L)[0]);
        long[] clamped = LiveSyncHlsProxyServer.parseSingleByteRange("bytes=6-999", 10L);
        assertEquals(6L, clamped[0]);
        assertEquals(9L, clamped[1]);

        byte[] seg = new byte[] {0, 0, 0, 12, 'm', 'o', 'o', 'f', 1, 2, 3, 4};
        AtomicBoolean upRunning = new AtomicBoolean(true);
        try (ServerSocket upstream = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /race/master.m3u8")) {
                            String m = "#EXTM3U\n"
                                    + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a0\",LANGUAGE=\"vi\",NAME=\"VN\",DEFAULT=YES,URI=\"audio.m3u8\"\n"
                                    + "#EXT-X-STREAM-INF:BANDWIDTH=12000000,RESOLUTION=3840x2160,CODECS=\"hvc1.2.4.L153.B0,mp4a.40.2\",AUDIO=\"a0\"\n"
                                    + "video.m3u8\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /race/video.m3u8")) {
                            Thread.sleep(20L);
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n#EXTINF:2.0,\nv0.m4s\n#EXT-X-ENDLIST\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /race/audio.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n#EXTINF:2.0,\na0.m4a\n#EXT-X-ENDLIST\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("v0.m4s") || req.contains("a0.m4a")) {
                            writeResp(out, "video/iso.segment", seg);
                        } else if (req.contains("GET /retry_aud/master.m3u8")) {
                            String m = "#EXTM3U\n"
                                    + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a0\",NAME=\"Broken\",DEFAULT=YES,URI=\"missing.m3u8\"\n"
                                    + "#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720,CODECS=\"avc1.4d401f,mp4a.40.2\",AUDIO=\"a0\"\n"
                                    + "muxed.m3u8\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /retry_aud/muxed.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n#EXTINF:2.0,\nm0.m4s\n#EXT-X-ENDLIST\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /retry_aud/m0.m4s")) {
                            writeResp(out, "audio/mp4", seg);
                        } else if (req.contains("GET /cmaf_multi/master.m3u8")) {
                            String m = "#EXTM3U\n"
                                    + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a0\",NAME=\"VN\",DEFAULT=YES,URI=\"audio.m3u8\"\n"
                                    + "#EXT-X-STREAM-INF:BANDWIDTH=12000000,RESOLUTION=3840x2160,CODECS=\"hvc1.2.4.L153.B0,mp4a.40.2\",AUDIO=\"a0\"\n"
                                    + "video.m3u8\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /cmaf_multi/video.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n"
                                    + "#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"12\"\n"
                                    + "#EXTINF:2.0,\nv0.m4s\n#EXT-X-ENDLIST\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /cmaf_multi/audio.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n"
                                    + "#EXTINF:2.0,\na0.mp4\n#EXTINF:2.0,\na1.mp4\n#EXTINF:2.0,\na2.mp4\n#EXT-X-ENDLIST\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("/cmaf_multi/a")) {
                            writeResp(out, "audio/mp4", seg);
                        } else if (req.contains("/cmaf_multi/v0.m4s") || req.contains("/cmaf_multi/init.mp4")) {
                            writeResp(out, "video/mp4", seg);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            try {
                // Verify retryVariant succeeds cleanly when demuxed audio URI returns 404
                StreamSource retrySrc = new StreamSource(
                        "ra_1", "BLV", "http://127.0.0.1:" + upPort + "/retry_aud/master.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, true, "Test");
                String retryUrl = proxy.registerSession(
                        retrySrc, true, -4.0d,
                        new LiveSyncHlsProxyServer.SessionOptions(
                                6L * 1024L * 1024L, 16 * 1024 * 1024, 0, null, true));
                DohHttpClient.FetchResult retryRes = client.get(retryUrl, "", "");
                assertEquals(200, retryRes.code);
                assertTrue(retryRes.bodyAsUtf8().contains("/seg/0.m4a"));
                assertEquals(null, proxy.getDemuxedAudioSessionStats(retryUrl));

                // Multi-segment audio-only CMAF (.mp4 URL served as audio/mp4) must lock ALL unfetched
                // segments to .m4a (no .mp4/.m4a 503 storm or bogus discontinuity), and BYTERANGE="12" rebases to 12@0.
                StreamSource multiSrc = new StreamSource(
                        "cm_1", "4K Multi", "http://127.0.0.1:" + upPort + "/cmaf_multi/master.m3u8",
                        "", "", StreamSource.KIND_HLS, "4K", 50f, false, "Test");
                String multiUrl = proxy.registerSession(multiSrc, false, -4.0d);
                String multiMaster = client.get(multiUrl, "", "").bodyAsUtf8();
                int cmUriStart = multiMaster.indexOf("URI=\"/session/") + 5;
                int cmUriEnd = multiMaster.indexOf('"', cmUriStart);
                String multiAudPl = client.get(
                        "http://127.0.0.1:" + java.net.URI.create(multiUrl).getPort()
                                + multiMaster.substring(cmUriStart, cmUriEnd), "", "").bodyAsUtf8();
                assertTrue("All audio/mp4 segments must emit .m4a: " + multiAudPl,
                        multiAudPl.contains("/seg/0.m4a")
                                && multiAudPl.contains("/seg/1.m4a")
                                && multiAudPl.contains("/seg/2.m4a")
                                && !multiAudPl.contains(".mp4")
                                && !multiAudPl.contains("#EXT-X-DISCONTINUITY"));
                String multiVidPl = client.get(multiUrl.replace("playlist.m3u8", "video.m3u8"), "", "").bodyAsUtf8();
                assertTrue("Implicit MAP BYTERANGE must rebase to 12@0: " + multiVidPl,
                        multiVidPl.contains("BYTERANGE=\"12@0\""));
                proxy.unregisterSessionByUrl(multiUrl);

                // Race concurrent playlist resolution with unregisterSessionByUrl
                ExecutorService racers = Executors.newFixedThreadPool(2);
                try {
                    for (int i = 0; i < 8; i++) {
                        StreamSource raceSrc = new StreamSource(
                                "rc_" + i, "Race", "http://127.0.0.1:" + upPort + "/race/master.m3u8",
                                "", "", StreamSource.KIND_HLS, "4K", 50f, false, "Test");
                        String raceUrl = proxy.registerSession(raceSrc, false, -4.0d);
                        Future<?> fGet = racers.submit(() -> {
                            try {
                                client.get(raceUrl, "", "");
                            } catch (Throwable ignored) {
                            }
                        });
                        Thread.sleep(10L);
                        proxy.unregisterSessionByUrl(raceUrl);
                        fGet.get();
                        assertEquals(null, proxy.getSessionStats(raceUrl));
                        assertEquals(null, proxy.getDemuxedAudioSessionStats(raceUrl));
                    }
                    proxy.unregisterSessionByUrl(retryUrl);
                    assertEquals("No parent or demuxed child session may leak", 0, proxy.getActiveSessionCount());
                } finally {
                    racers.shutdownNow();
                }
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_vodPrefetchesFirstSegmentInsteadOfLast() throws Exception {
        byte[] dummyTs = buildMinimalAacTs();
        AtomicBoolean upRunning = new AtomicBoolean(true);
        AtomicInteger seg0Hits = new AtomicInteger(0);
        AtomicInteger segLastHits = new AtomicInteger(0);

        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /vod4k/index.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:0\n"
                                    + "#EXTINF:4.0,\nseg_0.ts\n"
                                    + "#EXTINF:4.0,\nseg_1.ts\n"
                                    + "#EXTINF:4.0,\nseg_2.ts\n"
                                    + "#EXT-X-ENDLIST\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /vod4k/seg_0.ts")) {
                            seg0Hits.incrementAndGet();
                            writeResp(out, "video/mp2t", dummyTs);
                        } else if (req.contains("GET /vod4k/seg_2.ts")) {
                            segLastHits.incrementAndGet();
                            writeResp(out, "video/mp2t", dummyTs);
                        } else {
                            writeResp(out, "video/mp2t", dummyTs);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            try {
                StreamSource vod = new StreamSource(
                        "vod4k_1", "4K VOD", "http://127.0.0.1:" + upPort + "/vod4k/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "4K DV", 23.976f, false, "Test");
                String plUrl = proxy.registerSession(vod, false, -8.0d);
                DohHttpClient.FetchResult res = client.get(plUrl, "", "");
                assertEquals(200, res.code);
                assertTrue(res.bodyAsUtf8().contains("#EXT-X-ENDLIST"));
                assertEquals("VOD must prefetch segment 0 synchronously", 1, seg0Hits.get());
                assertEquals("VOD must not prefetch the final credits segment", 0, segLastHits.get());
                // Wait past background poller's initial delay to verify completed VOD does not prefetch tail
                Thread.sleep(1500L);
                assertEquals("Completed VOD background poll must not prefetch final segment", 0, segLastHits.get());
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void pickBestVariantUrl_handlesRealAppleAndDolby4kMasterStructures() {
        String appleAdv = "#EXTM3U\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"ec3-48-768\",NAME=\"English\",LANGUAGE=\"en-US\",AUTOSELECT=YES,DEFAULT=YES,CHANNELS=\"16/JOC\",URI=\"aud_ec3.m3u8\"\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aaclc-48-160\",NAME=\"English\",LANGUAGE=\"en-US\",AUTOSELECT=YES,DEFAULT=YES,CHANNELS=\"2\",URI=\"aud_aac.m3u8\"\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"ec3-48-768\",NAME=\"English (DVS)\",LANGUAGE=\"en-US\",AUTOSELECT=YES,DEFAULT=NO,CHANNELS=\"16/JOC\",CHARACTERISTICS=\"public.accessibility.describes-video\",URI=\"aud_ec3_dvs.m3u8\"\n"
                + "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=25097073,BANDWIDTH=37409767,VIDEO-RANGE=PQ,CODECS=\"dvh1.05.06,ec-3\",RESOLUTION=3840x2160,FRAME-RATE=23.976,CLOSED-CAPTIONS=\"cc\",AUDIO=\"ec3-48-768\"\n"
                + "dv_ec3.m3u8\n"
                + "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=24487893,BANDWIDTH=36800587,VIDEO-RANGE=PQ,CODECS=\"dvh1.05.06,mp4a.40.2\",RESOLUTION=3840x2160,FRAME-RATE=23.976,CLOSED-CAPTIONS=\"cc\",AUDIO=\"aaclc-48-160\"\n"
                + "dv_aac.m3u8\n"
                + "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=24757420,BANDWIDTH=40068766,VIDEO-RANGE=PQ,CODECS=\"hvc1.2.20000000.H150.B0,ec-3\",RESOLUTION=3840x2160,FRAME-RATE=23.976,CLOSED-CAPTIONS=\"cc\",AUDIO=\"ec3-48-768\"\n"
                + "hdr10p_ec3.m3u8\n"
                + "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=24148240,BANDWIDTH=39459586,VIDEO-RANGE=PQ,CODECS=\"hvc1.2.20000000.H150.B0,mp4a.40.2\",RESOLUTION=3840x2160,FRAME-RATE=23.976,CLOSED-CAPTIONS=\"cc\",AUDIO=\"aaclc-48-160\"\n"
                + "hdr10p_aac.m3u8\n"
                + "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=21623585,BANDWIDTH=38288489,VIDEO-RANGE=SDR,CODECS=\"hvc1.2.20000000.H150.B0,ec-3\",RESOLUTION=3840x2160,FRAME-RATE=23.976,CLOSED-CAPTIONS=\"cc\",AUDIO=\"ec3-48-768\"\n"
                + "sdr_ec3.m3u8\n"
                + "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=21014405,BANDWIDTH=37679309,VIDEO-RANGE=SDR,CODECS=\"hvc1.2.20000000.H150.B0,mp4a.40.2\",RESOLUTION=3840x2160,FRAME-RATE=23.976,CLOSED-CAPTIONS=\"cc\",AUDIO=\"aaclc-48-160\"\n"
                + "sdr_aac.m3u8\n"
                + "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=9395322,BANDWIDTH=12000000,VIDEO-RANGE=PQ,CODECS=\"dvh1.05.03,ec-3\",RESOLUTION=1920x1080,FRAME-RATE=23.976,CLOSED-CAPTIONS=\"cc\",AUDIO=\"ec3-48-768\"\n"
                + "1080_dv.m3u8\n"
                + "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=9392465,BANDWIDTH=11900000,VIDEO-RANGE=PQ,CODECS=\"hvc1.2.20000000.L123.B0,mp4a.40.2\",RESOLUTION=1920x1080,FRAME-RATE=23.976,CLOSED-CAPTIONS=\"cc\",AUDIO=\"aaclc-48-160\"\n"
                + "1080_hdr10p_aac.m3u8\n";

        com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities dvAtmosTv =
                new com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities(
                        true, true, false, false, true, true, true, true,
                        true, true, true, false, 256, 3840, 2160);
        com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities dvNoAtmosTv =
                new com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities(
                        true, true, false, false, true, true, true, true,
                        false, false, false, false, 256, 3840, 2160);
        com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities hdr10NoAtmosTv =
                new com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities(
                        true, false, false, false, true, true, true, false,
                        false, false, false, false, 256, 3840, 2160);
        com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities sdrOnlyNoAtmosTv =
                new com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities(
                        true, true, false, false, true, true, false, false,
                        false, false, false, false, 256, 3840, 2160);

        String base = "https://devstreaming-cdn.apple.com/videos/streaming/examples/adv_dv_atmos/main.m3u8";
        assertEquals("DV TV must pick dvh1.05.06 over higher-peak HDR10+",
                "https://devstreaming-cdn.apple.com/videos/streaming/examples/adv_dv_atmos/dv_ec3.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(appleAdv, base, 2160, dvAtmosTv, false));
        assertEquals("DV TV without EC-3 decoder must pick AAC-LC DV variant",
                "https://devstreaming-cdn.apple.com/videos/streaming/examples/adv_dv_atmos/dv_aac.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(appleAdv, base, 2160, dvNoAtmosTv, false));
        assertEquals("HDR10-only TV without EC-3 must pick HDR10+ AAC variant",
                "https://devstreaming-cdn.apple.com/videos/streaming/examples/adv_dv_atmos/hdr10p_aac.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(appleAdv, base, 2160, hdr10NoAtmosTv, false));
        assertEquals("SDR-only 4K TV must pick SDR over unsupported PQ",
                "https://devstreaming-cdn.apple.com/videos/streaming/examples/adv_dv_atmos/sdr_aac.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(appleAdv, base, 2160, sdrOnlyNoAtmosTv, false));
        assertEquals("Non-DV TV in 1080p mode must skip 1080p dvh1.05.03",
                "https://devstreaming-cdn.apple.com/videos/streaming/examples/adv_dv_atmos/1080_hdr10p_aac.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(appleAdv, base, 1080, hdr10NoAtmosTv, false));

        // Apple AV1 sample puts DVS (DEFAULT=NO) before English (DEFAULT=YES)
        String appleAv1 = "#EXTM3U\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"ec3-48-768\",NAME=\"English (DVS)\",LANGUAGE=\"en-US\",AUTOSELECT=YES,DEFAULT=NO,CHANNELS=\"16/JOC\",URI=\"dvs_ec3.m3u8\"\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"ec3-48-768\",NAME=\"English\",LANGUAGE=\"en-US\",AUTOSELECT=YES,DEFAULT=YES,CHANNELS=\"16/JOC\",URI=\"main_ec3.m3u8\"\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aaclc-48-160\",NAME=\"English\",LANGUAGE=\"en-US\",AUTOSELECT=YES,DEFAULT=YES,CHANNELS=\"2\",URI=\"main_aac.m3u8\"\n"
                + "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=21417325,BANDWIDTH=39214011,VIDEO-RANGE=SDR,CODECS=\"av01.0.12M.10.0.111.01.01.01.0,ec-3\",RESOLUTION=3840x2160,FRAME-RATE=23.976,CLOSED-CAPTIONS=NONE,AUDIO=\"ec3-48-768\"\n"
                + "av1_ec3.m3u8\n"
                + "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=20808145,BANDWIDTH=38604831,VIDEO-RANGE=SDR,CODECS=\"av01.0.12M.10.0.111.01.01.01.0,mp4a.40.2\",RESOLUTION=3840x2160,FRAME-RATE=23.976,CLOSED-CAPTIONS=NONE,AUDIO=\"aaclc-48-160\"\n"
                + "av1_aac.m3u8\n";
        String av1Base = "https://devstreaming-cdn.apple.com/videos/streaming/examples/av1-sample/av1-sample.m3u8";
        assertEquals("AV1 TV without EC-3 must pick AAC-LC 4K AV1",
                "https://devstreaming-cdn.apple.com/videos/streaming/examples/av1-sample/av1_aac.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(appleAv1, av1Base, 2160, sdrOnlyNoAtmosTv, false));
        assertEquals("AV1 TV with Atmos must pick EC-3 4K AV1",
                "https://devstreaming-cdn.apple.com/videos/streaming/examples/av1-sample/av1_ec3.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(appleAv1, av1Base, 2160, dvAtmosTv, false));
        assertEquals("Audio selection must choose DEFAULT=YES English over earlier DVS",
                "https://devstreaming-cdn.apple.com/videos/streaming/examples/av1-sample/main_ec3.m3u8",
                LiveSyncHlsProxyServer.pickDemuxedAudioUrl(appleAv1, av1Base, "ec3-48-768"));

        // Dolby P5 Atmos has ONLY ec-3 and includes #EXT-X-I-FRAME-STREAM-INF
        String dolbyP5 = "#EXTM3U\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio/ec-3/16-JOC\",LANGUAGE=\"und\",NAME=\"Unknown\",AUTOSELECT=YES,DEFAULT=YES,CHANNELS=\"16/JOC\",URI=\"audio/und/ec-3/media.m3u8\"\n"
                + "#EXT-X-STREAM-INF:AUDIO=\"audio/ec-3/16-JOC\",AVERAGE-BANDWIDTH=15830698,BANDWIDTH=23822059,VIDEO-RANGE=PQ,CODECS=\"dvh1.05.06,ec-3\",RESOLUTION=3840x2160,FRAME-RATE=59.940\n"
                + "video/dvh1/1/media.m3u8\n"
                + "#EXT-X-I-FRAME-STREAM-INF:AVERAGE-BANDWIDTH=691458,BANDWIDTH=1863836,VIDEO-RANGE=PQ,CODECS=\"dvh1.05.09\",RESOLUTION=3840x2160,URI=\"video/dvh1/1/iframes.m3u8\"\n";
        String dolbyBase = "https://media.developer.dolby.com/DolbyVision_Atmos/profile5_HLS/master.m3u8";
        assertEquals("Dolby P5 with EC-3 as sole audio rendition must still select 4K dvh1",
                "https://media.developer.dolby.com/DolbyVision_Atmos/profile5_HLS/video/dvh1/1/media.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(dolbyP5, dolbyBase, 2160, dvNoAtmosTv, false));

        // Non-AV1 4K HEVC TV opening Apple AV1 ladder (2160p/1440p/1080p) must demote 1440p AV1
        // below 1080p AAC-LC instead of jumping to software 1440p AV1.
        String appleAv1Ladder = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=38604831,VIDEO-RANGE=SDR,CODECS=\"av01.0.12M.10,mp4a.40.2\",RESOLUTION=3840x2160,FRAME-RATE=23.976\n"
                + "av1_2160.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=18900000,VIDEO-RANGE=SDR,CODECS=\"av01.0.09M.10,mp4a.40.2\",RESOLUTION=2560x1440,FRAME-RATE=23.976\n"
                + "av1_1440.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=9200000,VIDEO-RANGE=SDR,CODECS=\"av01.0.08M.10,ec-3\",RESOLUTION=1920x1080,FRAME-RATE=23.976\n"
                + "av1_1080_ec3.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=8500000,VIDEO-RANGE=SDR,CODECS=\"av01.0.08M.10,mp4a.40.2\",RESOLUTION=1920x1080,FRAME-RATE=23.976\n"
                + "av1_1080_aac.m3u8\n";
        com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities hevcOnlyNoAv1NoAtmos =
                new com.bongda.tv.player.VideoQualityPolicy.DeviceVideoCapabilities(
                        true, false, false, false, true, true, true, false,
                        false, false, false, false, 256, 3840, 2160);
        assertEquals("Non-AV1 4K TV must select 1080p AAC-LC over unverified 1440p AV1",
                "https://devstreaming-cdn.apple.com/videos/streaming/examples/av1-sample/av1_1080_aac.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(appleAv1Ladder, av1Base, 2160, hevcOnlyNoAv1NoAtmos, false));
        assertEquals("AV1-capable 4K TV still picks 2160p AV1",
                "https://devstreaming-cdn.apple.com/videos/streaming/examples/av1-sample/av1_2160.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(appleAv1Ladder, av1Base, 2160, sdrOnlyNoAtmosTv, false));

        // Mixed-codec playlist prefers hardware-verified 1080p HEVC over unverified 1440p AV1,
        // while keeping 1440p HEVC preferred on 4K HEVC TVs and 1440p AV1 selectable if nothing <=1080p exists.
        String mixed1440 = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=18900000,CODECS=\"av01.0.09M.10,mp4a.40.2\",RESOLUTION=2560x1440\n"
                + "av1_1440.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=8000000,CODECS=\"hvc1.2.4.L120.B0,mp4a.40.2\",RESOLUTION=1920x1080\n"
                + "hevc_1080.m3u8\n";
        assertEquals("Mixed ladder on non-AV1 4K HEVC TV must pick 1080p HEVC over 1440p AV1",
                "https://cdn.example/hevc_1080.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(mixed1440, "https://cdn.example/m.m3u8", 2160, hevcOnlyNoAv1NoAtmos, false));

        String av1UhdQhdOnly = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=38604831,CODECS=\"av01.0.12M.10,mp4a.40.2\",RESOLUTION=3840x2160\n"
                + "av1_2160.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=18900000,CODECS=\"av01.0.09M.10,mp4a.40.2\",RESOLUTION=2560x1440\n"
                + "av1_1440.m3u8\n";
        assertEquals("When only 2160p and 1440p AV1 exist on non-AV1 TV, pick 1440p rather than 2160p",
                "https://cdn.example/av1_1440.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(av1UhdQhdOnly, "https://cdn.example/m.m3u8", 2160, hevcOnlyNoAv1NoAtmos, false));

        String hevc1440And1080 = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=16000000,CODECS=\"hvc1.2.4.L150.B0,mp4a.40.2\",RESOLUTION=2560x1440\n"
                + "hevc_1440.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=8000000,CODECS=\"hvc1.2.4.L120.B0,mp4a.40.2\",RESOLUTION=1920x1080\n"
                + "hevc_1080.m3u8\n";
        assertEquals("4K HEVC TV keeps 1440p HEVC over 1080p HEVC",
                "https://cdn.example/hevc_1440.m3u8",
                LiveSyncHlsProxyServer.pickBestVariantUrl(hevc1440And1080, "https://cdn.example/m.m3u8", 2160, hevcOnlyNoAv1NoAtmos, false));
    }

    @Test
    public void proxyServer_servesBloombergRelativeRedirectAndAppleFormEncodedM4s() throws Exception {
        byte[] dummyTs = buildMinimalAacTs();
        byte[] fmp4Init = new byte[] {0, 0, 0, 12, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};
        byte[] fmp4Seg = new byte[] {0, 0, 0, 12, 'm', 'o', 'o', 'f', 1, 2, 3, 4};
        AtomicBoolean upRunning = new AtomicBoolean(true);

        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /master/hash/chan/playlist.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-VERSION:1\n"
                                    + "#EXT-X-STREAM-INF:CODECS=\"hev1.1.1.L153.90,mp4a.40.2\",RESOLUTION=3840x2160,BANDWIDTH=10000000\n"
                                    + "../../../manifest/hash/chan/uuid/0.m3u8\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /manifest/hash/chan/uuid/0.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:1\n"
                                    + "#EXTINF:6.006,\n/wurl-redirect/v1/seg0.ts\n"
                                    + "#EXT-X-DISCONTINUITY\n"
                                    + "#EXTINF:6.006,\n/wurl-redirect/v1/seg1.ts\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /wurl-redirect/v1/seg")) {
                            String redir = "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:" + upPort + "/cdn/real.ts\r\nContent-Length: 0\r\n\r\n";
                            out.write(redir.getBytes(StandardCharsets.US_ASCII));
                        } else if (req.contains("GET /cdn/real.ts")) {
                            writeResp(out, "video/MP2T", dummyTs);
                        } else if (req.contains("GET /av1/master.m3u8")) {
                            String m = "#EXTM3U\n"
                                    + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aac\",NAME=\"English\",DEFAULT=YES,AUTOSELECT=YES,URI=\"audio.m3u8\"\n"
                                    + "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=20808145,BANDWIDTH=38604831,VIDEO-RANGE=SDR,CODECS=\"av01.0.12M.10,mp4a.40.2\",RESOLUTION=3840x2160,FRAME-RATE=23.976,AUDIO=\"aac\"\n"
                                    + "video.m3u8\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /av1/video.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:0\n"
                                    + "#EXT-X-MAP:URI=\"fileSequence0.mp4\"\n"
                                    + "#EXTINF:4.004,\nfileSequence1.m4s\n#EXT-X-ENDLIST\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /av1/audio.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:0\n"
                                    + "#EXT-X-MAP:URI=\"aud0.mp4\"\n"
                                    + "#EXTINF:4.004,\naud1.m4s\n#EXT-X-ENDLIST\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("fileSequence0.mp4") || req.contains("aud0.mp4")) {
                            writeResp(out, "video/mp4", fmp4Init);
                        } else if (req.contains("fileSequence1.m4s") || req.contains("aud1.m4s")) {
                            // Mirrors Apple devstreaming-cdn mislabeled Content-Type on AV1 .m4s segments
                            writeResp(out, "application/x-www-form-urlencoded", fmp4Seg);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            try {
                // Bloomberg-style relative ../../../manifest + 302 redirect + discontinuity
                StreamSource bb = new StreamSource(
                        "bb_1", "Bloomberg 4K", "http://127.0.0.1:" + upPort + "/master/hash/chan/playlist.m3u8",
                        "", "", StreamSource.KIND_HLS, "4K", 0f, false, "Wurl");
                String bbUrl = proxy.registerSession(bb, false, -8.0d);
                String bbPl = client.get(bbUrl, "", "").bodyAsUtf8();
                assertTrue("Relative manifest + discontinuity must survive: " + bbPl,
                        bbPl.contains("/seg/1.ts") && bbPl.contains("#EXT-X-DISCONTINUITY"));
                DohHttpClient.FetchResult bbSeg = client.get(bbUrl.replace("playlist.m3u8", "seg/1.ts"), "", "");
                assertEquals(200, bbSeg.code);
                assertTrue(bbSeg.body.length > 0);

                // Apple AV1-style mislabeled application/x-www-form-urlencoded .m4s
                StreamSource av1 = new StreamSource(
                        "av1_1", "Apple AV1", "http://127.0.0.1:" + upPort + "/av1/master.m3u8",
                        "", "", StreamSource.KIND_HLS, "4K AV1", 23.976f, false, "Apple");
                String av1Url = proxy.registerSession(av1, false, -8.0d);
                String av1Master = client.get(av1Url, "", "").bodyAsUtf8();
                assertTrue("Demuxed master must expose AUDIO and video.m3u8: " + av1Master,
                        av1Master.contains("#EXT-X-MEDIA:TYPE=AUDIO") && av1Master.contains("/video.m3u8"));
                String av1Vid = client.get(av1Url.replace("playlist.m3u8", "video.m3u8"), "", "").bodyAsUtf8();
                assertTrue("Mislabeled .m4s must remain .m4s with #EXT-X-MAP and #EXT-X-ENDLIST: " + av1Vid,
                        av1Vid.contains("/seg/0.m4s") && av1Vid.contains("#EXT-X-MAP:URI=\"/session/") && av1Vid.contains("#EXT-X-ENDLIST"));
                DohHttpClient.FetchResult av1Seg = client.get(av1Url.replace("playlist.m3u8", "seg/0.m4s"), "", "");
                assertEquals(200, av1Seg.code);
                assertEquals("video/iso.segment", av1Seg.contentType);
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_servesDolbyP5AudioOnlyEc3Fmp4VerbatimAndEndlist() throws Exception {
        byte[] fmp4Init = new byte[] {0, 0, 0, 12, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};
        byte[] ec3Seg = new byte[] {0, 0, 0, 12, 'm', 'o', 'o', 'f', 9, 8, 7, 6};
        AtomicBoolean upRunning = new AtomicBoolean(true);

        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /dolby/audio/und/ec-3/media.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-VERSION:6\n#EXT-X-PLAYLIST-TYPE:VOD\n"
                                    + "#EXT-X-TARGETDURATION:3\n#EXT-X-MEDIA-SEQUENCE:0\n"
                                    + "#EXT-X-MAP:URI=\"init.mp4\"\n"
                                    + "#EXTINF:2.016,\nseg-1.m4s\n"
                                    + "#EXT-X-ENDLIST\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /dolby/audio/und/ec-3/init.mp4")) {
                            writeResp(out, "video/mp4", fmp4Init);
                        } else if (req.contains("GET /dolby/audio/und/ec-3/seg-1.m4s")) {
                            writeResp(out, "application/octet-stream", ec3Seg);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            try {
                StreamSource src = new StreamSource(
                        "dolby_ec3", "Dolby EC-3",
                        "http://127.0.0.1:" + upPort + "/dolby/audio/und/ec-3/media.m3u8",
                        "", "", StreamSource.KIND_HLS, "", 0f, false, "Dolby");
                String plUrl = proxy.registerSession(src, true, -8.0d);
                String pl = client.get(plUrl, "", "").bodyAsUtf8();
                assertTrue("Expected v7 VOD playlist with proxied init map and seg/0.m4s: " + pl,
                        pl.contains("#EXT-X-VERSION:7")
                                && pl.contains("#EXT-X-MAP:URI=\"/session/")
                                && pl.contains("/seg/0.m4s")
                                && pl.contains("#EXT-X-ENDLIST"));

                int mapIdx = pl.indexOf("#EXT-X-MAP:URI=\"");
                int mapStart = mapIdx + "#EXT-X-MAP:URI=\"".length();
                String mapPath = pl.substring(mapStart, pl.indexOf('"', mapStart));
                String origin = plUrl.substring(0, plUrl.indexOf("/session/"));
                DohHttpClient.FetchResult initRes = client.get(origin + mapPath, "", "");
                assertEquals(200, initRes.code);
                assertTrue(initRes.contentType.contains("video/mp4"));
                assertEquals(fmp4Init.length, initRes.body.length);

                DohHttpClient.FetchResult segRes = client.get(plUrl.replace("playlist.m3u8", "seg/0.m4s"), "", "");
                assertEquals(200, segRes.code);
                assertEquals("video/iso.segment", segRes.contentType);
                assertEquals(ec3Seg.length, segRes.body.length);
                assertEquals('m', segRes.body[4]);
                assertEquals("FMP4_PASS", proxy.getSessionStats(plUrl).repackMode);
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_serializesWarmPollsOnPollLock() throws Exception {
        byte[] dummyTs = buildMinimalAacTs();
        AtomicBoolean upRunning = new AtomicBoolean(true);
        AtomicInteger playlistHits = new AtomicInteger(0);
        AtomicInteger activeUpstreamPolls = new AtomicInteger(0);
        AtomicInteger maxConcurrentWarmPolls = new AtomicInteger(0);

        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try {
                        final Socket s = upstream.accept();
                        Thread worker = new Thread(() -> {
                            try (Socket sock = s) {
                                byte[] buf = new byte[2048];
                                int n = sock.getInputStream().read(buf);
                                String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                                OutputStream out = sock.getOutputStream();
                                if (req.contains("GET /warm/index.m3u8")) {
                                    int hit = playlistHits.incrementAndGet();
                                    if (hit >= 2) {
                                        int cur = activeUpstreamPolls.incrementAndGet();
                                        maxConcurrentWarmPolls.updateAndGet(prev -> Math.max(prev, cur));
                                        Thread.sleep(160L);
                                        activeUpstreamPolls.decrementAndGet();
                                    }
                                    String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:" + hit
                                            + "\n#EXTINF:2.0,\nseg_" + hit + ".ts\n";
                                    writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                                } else if (req.contains("GET /warm/seg_")) {
                                    writeResp(out, "video/mp2t", dummyTs);
                                } else {
                                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                                }
                            } catch (Throwable ignored) {
                            }
                        });
                        worker.setDaemon(true);
                        worker.start();
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            ExecutorService racers = Executors.newFixedThreadPool(2);
            try {
                StreamSource src = new StreamSource(
                        "warm_1", "Warm", "http://127.0.0.1:" + upPort + "/warm/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, false, "Test");
                String plUrl = proxy.registerSession(src, false, -6.0d);
                assertEquals(200, client.get(plUrl, "", "").code);
                int hitsBeforeWarm = playlistHits.get();

                Thread.sleep(950L); // pass 900ms playlist poll throttle
                Future<Integer> f1 = racers.submit(() -> client.get(plUrl, "", "").code);
                Future<Integer> f2 = racers.submit(() -> client.get(plUrl, "", "").code);
                assertEquals(200, (int) f1.get());
                assertEquals(200, (int) f2.get());

                assertEquals("Warm foreground polls must serialize on pollLock without overlapping upstream",
                        1, maxConcurrentWarmPolls.get());
                assertEquals("Second serialized warm poll must observe fresh lastPollMs and skip duplicate upstream fetch",
                        hitsBeforeWarm + 1, playlistHits.get());
            } finally {
                racers.shutdownNow();
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_selfHealsOn401AndVariantIoException() throws Exception {
        byte[] dummyTs = buildMinimalAacTs();
        AtomicBoolean upRunning = new AtomicBoolean(true);
        AtomicInteger masterHits = new AtomicInteger(0);
        AtomicBoolean expireV1With401 = new AtomicBoolean(false);

        ServerSocket deadEdgeServer = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        int edgePort = deadEdgeServer.getLocalPort();
        AtomicBoolean edgeRunning = new AtomicBoolean(true);
        Thread edgeThread = new Thread(() -> {
            while (edgeRunning.get()) {
                try (Socket s = deadEdgeServer.accept()) {
                    byte[] buf = new byte[2048];
                    int n = s.getInputStream().read(buf);
                    String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                    OutputStream out = s.getOutputStream();
                    if (req.contains("GET /v2/index.m3u8")) {
                        String m2 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:2\n#EXTINF:2.0,\nseg_2.ts\n";
                        writeResp(out, "application/vnd.apple.mpegurl", m2.getBytes(StandardCharsets.UTF_8));
                    } else if (req.contains("GET /v2/seg_2.ts")) {
                        writeResp(out, "video/mp2t", dummyTs);
                    } else {
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    }
                } catch (Throwable ignored) {
                }
            }
        });
        edgeThread.setDaemon(true);
        edgeThread.start();

        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread serverThread = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /master.m3u8")) {
                            int hit = masterHits.incrementAndGet();
                            String target;
                            if (hit == 1) {
                                target = "v1/index.m3u8";
                            } else if (hit == 2) {
                                target = "http://127.0.0.1:" + edgePort + "/v2/index.m3u8";
                            } else {
                                target = "v3/index.m3u8";
                            }
                            String master = "#EXTM3U\n"
                                    + "#EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080\n"
                                    + target + "\n";
                            writeResp(out, "application/vnd.apple.mpegurl", master.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /v1/index.m3u8")) {
                            if (expireV1With401.get()) {
                                out.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                            } else {
                                String m1 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2.0,\nseg_1.ts\n";
                                writeResp(out, "application/vnd.apple.mpegurl", m1.getBytes(StandardCharsets.UTF_8));
                            }
                        } else if (req.contains("GET /v3/index.m3u8")) {
                            String m3 = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:3\n#EXTINF:2.0,\nseg_3.ts\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m3.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("seg_")) {
                            writeResp(out, "video/mp2t", dummyTs);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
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
                StreamSource src = new StreamSource(
                        "heal401", "Heal401", "http://127.0.0.1:" + upPort + "/master.m3u8",
                        "", "", StreamSource.KIND_HLS, "1080p", 50f, false, "Test");
                String plUrl = proxy.registerSession(src, false, -6.0d);
                assertEquals(200, client.get(plUrl, "", "").code);
                assertEquals(1, masterHits.get());

                // 401 on variant must re-resolve master to v2 on edgePort
                expireV1With401.set(true);
                Thread.sleep(950L);
                DohHttpClient.FetchResult healed401 = client.get(plUrl, "", "");
                assertEquals(200, healed401.code);
                assertEquals(2, masterHits.get());
                assertTrue(healed401.bodyAsUtf8().contains("seg/2.ts"));

                // Close deadEdgeServer so variant fetch throws ConnectException (IOException) -> must self-heal to v3
                edgeRunning.set(false);
                deadEdgeServer.close();
                Thread.sleep(950L);
                DohHttpClient.FetchResult healedIo = client.get(plUrl, "", "");
                assertEquals(200, healedIo.code);
                assertEquals(3, masterHits.get());
                String bodyIo = healedIo.bodyAsUtf8();
                assertTrue(bodyIo.contains("seg/3.ts"));
                assertTrue(bodyIo.contains("#EXT-X-DISCONTINUITY"));
            } finally {
                edgeRunning.set(false);
                try {
                    deadEdgeServer.close();
                } catch (Throwable ignored) {
                }
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void hasMasterStreamInfLine_ignoresIframeAndComments() {
        assertFalse(LiveSyncHlsProxyServer.hasMasterStreamInfLine(
                "#EXTM3U\n#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=100,URI=\"if.m3u8\"\n#EXTINF:2.0,\nseg.ts\n"));
        assertFalse(LiveSyncHlsProxyServer.hasMasterStreamInfLine(
                "#EXTM3U\n# comment mentioning #EXT-X-STREAM-INF:BANDWIDTH=100\n#EXTINF:2.0,\nseg.ts\n"));
        assertTrue(LiveSyncHlsProxyServer.hasMasterStreamInfLine(
                "#EXTM3U\r\n  #EXT-X-STREAM-INF:BANDWIDTH=100\r\nv.m3u8\r\n"));
    }

    @Test
    public void proxyServer_emitsDiscontinuityBeforeNewKeyAndMap() throws Exception {
        byte[] initBytes = new byte[] {0, 0, 0, 12, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};
        byte[] fmp4Bytes = new byte[] {0, 0, 0, 12, 'm', 'o', 'o', 'f', 1, 2, 3, 4};
        byte[] keyBytes = new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
        AtomicBoolean upRunning = new AtomicBoolean(true);

        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /disc/index.m3u8")) {
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n"
                                    + "#EXT-X-MAP:URI=\"init1.mp4\"\n"
                                    + "#EXT-X-KEY:METHOD=AES-128,URI=\"k1.bin\"\n"
                                    + "#EXTINF:2.0,\nseg_1.m4s\n"
                                    + "#EXT-X-DISCONTINUITY\n"
                                    + "#EXT-X-MAP:URI=\"init2.mp4\"\n"
                                    + "#EXT-X-KEY:METHOD=AES-128,URI=\"k2.bin\"\n"
                                    + "#EXTINF:2.0,\nseg_2.m4s\n"
                                    + "#EXT-X-ENDLIST\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("init")) {
                            writeResp(out, "video/mp4", initBytes);
                        } else if (req.contains(".bin")) {
                            writeResp(out, "application/octet-stream", keyBytes);
                        } else if (req.contains("seg_")) {
                            writeResp(out, "video/iso.segment", fmp4Bytes);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            try {
                StreamSource src = new StreamSource(
                        "disc_1", "Disc", "http://127.0.0.1:" + upPort + "/disc/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, false, "Test");
                String plUrl = proxy.registerSession(src, false, -6.0d);
                String body = client.get(plUrl, "", "").bodyAsUtf8();

                List<String> keys = extractTagUris(body, "#EXT-X-KEY:");
                List<String> maps = extractTagUris(body, "#EXT-X-MAP:");
                assertEquals(2, keys.size());
                assertEquals(2, maps.size());

                int seg1Idx = body.indexOf("/seg/1.m4s");
                int discIdx = body.indexOf("#EXT-X-DISCONTINUITY");
                int k2Idx = body.indexOf(keys.get(1));
                int m2Idx = body.indexOf(maps.get(1));
                int seg2Idx = body.indexOf("/seg/2.m4s");
                assertTrue("Expected #EXT-X-DISCONTINUITY before seg 2's #EXT-X-KEY and #EXT-X-MAP:\n" + body,
                        seg1Idx > 0 && seg1Idx < discIdx && discIdx < k2Idx && k2Idx < m2Idx && m2Idx < seg2Idx);
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_blocksExternalSsrfTargetsAndPreservesLoopbackTests() throws Exception {
        assertTrue(LiveSyncHlsProxyServer.isLoopbackOrigin("http://127.0.0.1:8080/m.m3u8"));
        assertTrue(LiveSyncHlsProxyServer.isLoopbackOrigin("http://localhost:8080/m.m3u8"));
        assertTrue(LiveSyncHlsProxyServer.isLoopbackOrigin("http://[::1]:8080/m.m3u8"));
        assertFalse(LiveSyncHlsProxyServer.isLoopbackOrigin("http://169.254.169.254/latest/meta-data/"));
        assertFalse(LiveSyncHlsProxyServer.isLoopbackOrigin("http://0177.0.0.1:8080/m.m3u8"));
        assertFalse(LiveSyncHlsProxyServer.isLoopbackOrigin("https://cdn.example/m.m3u8"));

        AtomicBoolean upRunning = new AtomicBoolean(true);
        AtomicInteger upstreamHits = new AtomicInteger(0);
        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        upstreamHits.incrementAndGet();
                        s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            try {
                // Octal loopback URL is non-canonical -> treated as external origin and blocked by getExternal
                StreamSource octalSrc = new StreamSource(
                        "ssrf_octal", "SSRF", "http://0177.0.0.1:" + upPort + "/live.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, false, "Test");
                String octalPl = proxy.registerSession(octalSrc, false, -6.0d);
                assertEquals(502, client.get(octalPl, "", "").code);
                assertEquals("External SSRF guard must block octal loopback without connecting", 0, upstreamHits.get());

                // Link-local metadata endpoint is blocked immediately as external SSRF
                StreamSource metaSrc = new StreamSource(
                        "ssrf_meta", "SSRF", "http://169.254.169.254/latest/meta-data/live.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, false, "Test");
                String metaPl = proxy.registerSession(metaSrc, false, -6.0d);
                assertEquals(502, client.get(metaPl, "", "").code);
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_updateSessionStartOffsetSecUpdatesLiveAndDemuxedPlaylists() throws Exception {
        byte[] dummyTs = buildMinimalAacTs();
        byte[] fmp4Seg = new byte[] {0, 0, 0, 12, 'm', 'o', 'o', 'f', 1, 2, 3, 4};
        AtomicBoolean upRunning = new AtomicBoolean(true);

        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /live/index.m3u8")) {
                            StringBuilder m = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n");
                            for (int i = 1; i <= 6; i++) {
                                m.append("#EXTINF:2.0,\nseg_").append(i).append(".ts\n");
                            }
                            writeResp(out, "application/vnd.apple.mpegurl", m.toString().getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /dm/master.m3u8")) {
                            String m = "#EXTM3U\n"
                                    + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a0\",LANGUAGE=\"vi\",NAME=\"VN\",DEFAULT=YES,URI=\"audio.m3u8\"\n"
                                    + "#EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080,CODECS=\"hvc1.2.4.L120.B0\",AUDIO=\"a0\"\n"
                                    + "video.m3u8\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /dm/video.m3u8")) {
                            StringBuilder m = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n");
                            for (int i = 1; i <= 6; i++) {
                                m.append("#EXTINF:2.0,\nv_").append(i).append(".m4s\n");
                            }
                            writeResp(out, "application/vnd.apple.mpegurl", m.toString().getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /dm/audio.m3u8")) {
                            StringBuilder m = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n");
                            for (int i = 1; i <= 6; i++) {
                                m.append("#EXTINF:2.0,\na_").append(i).append(".m4a\n");
                            }
                            writeResp(out, "application/vnd.apple.mpegurl", m.toString().getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /live/seg_")) {
                            writeResp(out, "video/mp2t", dummyTs);
                        } else if (req.contains("GET /dm/v_") || req.contains("GET /dm/a_")) {
                            writeResp(out, "video/iso.segment", fmp4Seg);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            try {
                assertFalse(proxy.updateSessionStartOffsetSec("http://127.0.0.1:1/session/99999/playlist.m3u8", -4.0d));

                // 1) Standard live session
                StreamSource liveSrc = new StreamSource(
                        "live_off", "Live", "http://127.0.0.1:" + upPort + "/live/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, false, "Test");
                String liveUrl = proxy.registerSession(liveSrc, false, -8.0d);
                String pl1 = client.get(liveUrl, "", "").bodyAsUtf8();
                assertTrue(pl1.contains("#EXT-X-START:TIME-OFFSET=-8.0,PRECISE=YES"));

                assertTrue(proxy.updateSessionStartOffsetSec(liveUrl, -2.5d));
                String pl2 = client.get(liveUrl, "", "").bodyAsUtf8();
                assertTrue(pl2.contains("#EXT-X-START:TIME-OFFSET=-2.5,PRECISE=YES"));

                // 2) Demuxed master session (updates both video.m3u8 and child audio playlist)
                StreamSource dmSrc = new StreamSource(
                        "dm_off", "Demux", "http://127.0.0.1:" + upPort + "/dm/master.m3u8",
                        "", "", StreamSource.KIND_HLS, "1080p", 50f, false, "Test");
                String dmMasterUrl = proxy.registerSession(dmSrc, false, -8.0d);
                String masterBody = client.get(dmMasterUrl, "", "").bodyAsUtf8();
                List<String> audioUris = extractTagUris(masterBody, "#EXT-X-MEDIA:");
                assertEquals(1, audioUris.size());
                String baseOrigin = dmMasterUrl.substring(0, dmMasterUrl.indexOf("/session/"));
                String childAudioUrl = baseOrigin + audioUris.get(0);

                String childPl1 = client.get(childAudioUrl, "", "").bodyAsUtf8();
                assertTrue(childPl1.contains("#EXT-X-START:TIME-OFFSET=-8.0,PRECISE=YES"));

                assertTrue(proxy.updateSessionStartOffsetSec(dmMasterUrl, 0.0d));
                String videoPl2 = client.get(dmMasterUrl.replace("playlist.m3u8", "video.m3u8"), "", "").bodyAsUtf8();
                String childPl2 = client.get(childAudioUrl, "", "").bodyAsUtf8();
                assertTrue(videoPl2.contains("#EXT-X-START:TIME-OFFSET=0.0,PRECISE=YES"));
                assertTrue(childPl2.contains("#EXT-X-START:TIME-OFFSET=0.0,PRECISE=YES"));
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_staleColdLivePollDoesNotAppendOlderSegmentsAfterNewerWindow() throws Exception {
        byte[] dummyTs = buildMinimalAacTs();
        AtomicBoolean upRunning = new AtomicBoolean(true);
        AtomicInteger playlistHits = new AtomicInteger(0);
        java.util.concurrent.CountDownLatch firstArrived = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseFirst = new java.util.concurrent.CountDownLatch(1);

        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try {
                        final Socket s = upstream.accept();
                        Thread worker = new Thread(() -> {
                            try (Socket sock = s) {
                                byte[] buf = new byte[2048];
                                int n = sock.getInputStream().read(buf);
                                String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                                OutputStream out = sock.getOutputStream();
                                if (req.contains("GET /coldrace/index.m3u8")) {
                                    int hit = playlistHits.incrementAndGet();
                                    if (hit == 1) {
                                        firstArrived.countDown();
                                        releaseFirst.await(4L, java.util.concurrent.TimeUnit.SECONDS);
                                        String older = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:100\n"
                                                + "#EXTINF:2.0,\nseg_100.ts\n"
                                                + "#EXTINF:2.0,\nseg_101.ts\n"
                                                + "#EXTINF:2.0,\nseg_102.ts\n";
                                        writeResp(out, "application/vnd.apple.mpegurl",
                                                older.getBytes(StandardCharsets.UTF_8));
                                    } else {
                                        String newer = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:101\n"
                                                + "#EXTINF:2.0,\nseg_101.ts\n"
                                                + "#EXTINF:2.0,\nseg_102.ts\n"
                                                + "#EXTINF:2.0,\nseg_103.ts\n";
                                        writeResp(out, "application/vnd.apple.mpegurl",
                                                newer.getBytes(StandardCharsets.UTF_8));
                                    }
                                } else if (req.contains("GET /coldrace/seg_")) {
                                    writeResp(out, "video/mp2t", dummyTs);
                                } else {
                                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"
                                            .getBytes(StandardCharsets.US_ASCII));
                                }
                            } catch (Throwable ignored) {
                            }
                        });
                        worker.setDaemon(true);
                        worker.start();
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                StreamSource src = new StreamSource(
                        "coldrace_1", "ColdRace", "http://127.0.0.1:" + upPort + "/coldrace/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, false, "Test");
                String plUrl = proxy.registerSession(src, false, -6.0d);

                Future<String> f1 = pool.submit(() -> client.get(plUrl, "", "").bodyAsUtf8());
                assertTrue("First cold poll must reach upstream",
                        firstArrived.await(2L, java.util.concurrent.TimeUnit.SECONDS));

                Future<String> f2 = pool.submit(() -> client.get(plUrl, "", "").bodyAsUtf8());
                String r2 = f2.get(4L, java.util.concurrent.TimeUnit.SECONDS);
                assertTrue(r2.contains("#EXT-X-MEDIA-SEQUENCE:101"));
                assertTrue(r2.contains("seg/101.ts") && r2.contains("seg/102.ts") && r2.contains("seg/103.ts"));

                releaseFirst.countDown();
                String r1 = f1.get(4L, java.util.concurrent.TimeUnit.SECONDS);
                String r3 = client.get(plUrl, "", "").bodyAsUtf8();

                for (String body : new String[] {r1, r3}) {
                    assertTrue(body.contains("#EXT-X-MEDIA-SEQUENCE:101"));
                    assertTrue(body.contains("seg/101.ts") && body.contains("seg/102.ts") && body.contains("seg/103.ts"));
                    assertFalse("Stale seg_100 must never be appended after seg_103 as seg/104.ts:\n" + body,
                            body.contains("seg/104.ts"));
                }
            } finally {
                releaseFirst.countDown();
                pool.shutdownNow();
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void proxyServer_backgroundPollSkipsWhileSlowColdForegroundPollIsInFlight() throws Exception {
        byte[] dummyTs = buildMinimalAacTs();
        AtomicBoolean upRunning = new AtomicBoolean(true);
        AtomicInteger playlistHits = new AtomicInteger(0);

        try (ServerSocket upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int upPort = upstream.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = upstream.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /slowcold/index.m3u8")) {
                            int hit = playlistHits.incrementAndGet();
                            if (hit == 1) {
                                // Exceed the 1200ms initial background poller delay while cold poll is in flight
                                Thread.sleep(1500L);
                            }
                            String m = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:100\n"
                                    + "#EXTINF:2.0,\nseg_100.ts\n"
                                    + "#EXTINF:2.0,\nseg_101.ts\n"
                                    + "#EXTINF:2.0,\nseg_102.ts\n";
                            writeResp(out, "application/vnd.apple.mpegurl", m.getBytes(StandardCharsets.UTF_8));
                        } else if (req.contains("GET /slowcold/seg_")) {
                            writeResp(out, "video/mp2t", dummyTs);
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"
                                    .getBytes(StandardCharsets.US_ASCII));
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            DohHttpClient client = new DohHttpClient();
            LiveSyncHlsProxyServer proxy = new LiveSyncHlsProxyServer(client);
            try {
                StreamSource src = new StreamSource(
                        "slowcold_1", "SlowCold", "http://127.0.0.1:" + upPort + "/slowcold/index.m3u8",
                        "", "", StreamSource.KIND_HLS, "720p", 30f, false, "Test");
                String plUrl = proxy.registerSession(src, false, -6.0d);

                String body = client.get(plUrl, "", "").bodyAsUtf8();
                assertEquals("Background poller must skip while cold foreground poll is in flight",
                        1, playlistHits.get());
                assertTrue(body.contains("#EXT-X-MEDIA-SEQUENCE:100"));
                assertTrue(body.contains("seg/100.ts") && body.contains("seg/102.ts"));
            } finally {
                proxy.stop();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    private static String rawRequest(String request, int port) throws Exception {
        try (Socket sock = new Socket("127.0.0.1", port)) {
            sock.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            sock.getOutputStream().flush();
            ByteArrayOutputStream respBuf = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int r;
            while ((r = sock.getInputStream().read(buf)) != -1) {
                respBuf.write(buf, 0, r);
            }
            return new String(respBuf.toByteArray(), StandardCharsets.ISO_8859_1);
        }
    }
}
