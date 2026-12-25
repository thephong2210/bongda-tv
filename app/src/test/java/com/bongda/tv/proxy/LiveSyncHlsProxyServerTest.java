package com.bongda.tv.proxy;

import static org.junit.Assert.assertEquals;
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
import java.util.concurrent.atomic.AtomicBoolean;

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
            } finally {
                proxy.stop();
                upRunning.set(false);
            }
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

    private static byte[] buildMinimalAacTs() throws Exception {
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
        audioPkt[p++] = 15;
        audioPkt[p++] = (byte) 0x80;
        audioPkt[p++] = (byte) 0x80;
        audioPkt[p++] = 0x05;
        audioPkt[p++] = 0x21;
        audioPkt[p++] = 0x00;
        audioPkt[p++] = 0x01;
        audioPkt[p++] = 0x00;
        audioPkt[p++] = 0x01;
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
}
