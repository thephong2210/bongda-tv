package com.bongda.tv.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPOutputStream;

import okhttp3.Dns;

public final class DohHttpClientTest {

    @Test
    public void resolveSmart_timesOutHangingSystemDnsAndFallsBackToDoh() throws Exception {
        AtomicBoolean upRunning = new AtomicBoolean(true);
        try (ServerSocket doh = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            int port = doh.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = doh.accept()) {
                        byte[] buf = new byte[1024];
                        s.getInputStream().read(buf);
                        String json = "{\"Answer\":[{\"type\":1,\"data\":\"127.0.0.1\"},{\"type\":1,\"data\":\"93.184.216.34\"}]}";
                        byte[] body = json.getBytes(StandardCharsets.UTF_8);
                        OutputStream out = s.getOutputStream();
                        String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/dns-json\r\nContent-Length: "
                                + body.length + "\r\nConnection: close\r\n\r\n";
                        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                        out.write(body);
                        out.flush();
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            Dns hangingDns = hostname -> {
                try {
                    Thread.sleep(4000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return Collections.singletonList(InetAddress.getByName("127.0.0.1"));
            };
            String[] endpoints = {"http://127.0.0.1:" + port + "/dns-query?name=%s&type=A"};
            DohHttpClient client = new DohHttpClient(hangingDns, 150L, endpoints);
            try {
                long start = System.currentTimeMillis();
                List<InetAddress> addrs = client.resolveSmart("blocked.example.invalid");
                long elapsed = System.currentTimeMillis() - start;

                assertTrue("Hanging system DNS should fall back fast, elapsed=" + elapsed + "ms", elapsed < 1800L);
                assertEquals(1, addrs.size());
                assertEquals("93.184.216.34", addrs.get(0).getHostAddress());
            } finally {
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void shutdown_clearsSharedSingletonSoFutureCallsGetFreshClient() {
        DohHttpClient first = DohHttpClient.getShared();
        first.shutdown();
        DohHttpClient second = DohHttpClient.getShared();
        assertNotSame(first, second);
        second.shutdown();
    }

    @Test
    public void dnsCache_prunesOldestHalfInsteadOfWipingAllEntries() throws Exception {
        DohHttpClient client = new DohHttpClient();
        try {
            long now = System.currentTimeMillis();
            List<InetAddress> addr = Collections.singletonList(InetAddress.getByName("93.184.216.34"));
            for (int i = 0; i < 256; i++) {
                client.putDnsCacheForTest("h" + i + ".example", addr, now + 60_000L + (i * 1000L));
            }
            client.putDnsCacheForTest("newest.example", addr, now + 900_000L);
            assertEquals(129, client.getDnsCacheSize());
        } finally {
            client.shutdown();
        }
    }

    @Test
    public void getWithLimit_capsGzipBombAndPreservesOkHttp4Redirects() throws Exception {
        byte[] bombRaw = gzipBytes(new byte[256 * 1024]);
        byte[] smallGz = gzipBytes("{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
        AtomicBoolean upRunning = new AtomicBoolean(true);
        try (ServerSocket srv = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int port = srv.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = srv.accept()) {
                        byte[] buf = new byte[1024];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /raw-gz")) {
                            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: "
                                    + bombRaw.length + "\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                            out.write(bombRaw);
                        } else if (req.contains("GET /http-gz-bomb")) {
                            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Encoding: gzip\r\nContent-Length: "
                                    + bombRaw.length + "\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                            out.write(bombRaw);
                        } else if (req.contains("GET /http-gz-ok")) {
                            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Encoding: gzip\r\nContent-Length: "
                                    + smallGz.length + "\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                            out.write(smallGz);
                        } else if (req.contains("GET /redir")) {
                            String hdr = "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:" + port
                                    + "/http-gz-ok\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        }
                        out.flush();
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            DohHttpClient client = new DohHttpClient();
            try {
                try {
                    client.getWithLimit("http://127.0.0.1:" + port + "/raw-gz", "", "", 16 * 1024);
                    fail("Raw gzip bomb exceeding maxBytes must throw IOException");
                } catch (IOException expected) {
                    assertTrue(expected.getMessage().contains("max size"));
                }

                try {
                    client.getWithLimit("http://127.0.0.1:" + port + "/http-gz-bomb", "", "", 16 * 1024);
                    fail("HTTP Content-Encoding: gzip bomb exceeding maxBytes must throw IOException");
                } catch (IOException expected) {
                    assertTrue(expected.getMessage().contains("max size"));
                }

                DohHttpClient.FetchResult res = client.getWithLimit(
                        "http://127.0.0.1:" + port + "/redir", "", "", 16 * 1024);
                assertEquals(200, res.code);
                assertEquals("{\"ok\":true}", res.bodyAsUtf8());
                assertTrue(res.finalUrl.endsWith("/http-gz-ok"));
            } finally {
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void resolveSmart_usesAllFourThreadsAndRejectsOverflowStraightToDoh() throws Exception {
        AtomicBoolean upRunning = new AtomicBoolean(true);
        java.util.concurrent.CountDownLatch releaseHung = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch twoHungStarted = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch fourHungStarted = new java.util.concurrent.CountDownLatch(4);
        java.util.concurrent.ExecutorService callers = java.util.concurrent.Executors.newFixedThreadPool(10);
        try (ServerSocket doh = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))) {
            int port = doh.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = doh.accept()) {
                        byte[] buf = new byte[1024];
                        s.getInputStream().read(buf);
                        String json = "{\"Answer\":[{\"type\":1,\"data\":\"93.184.216.34\"}]}";
                        byte[] body = json.getBytes(StandardCharsets.UTF_8);
                        OutputStream out = s.getOutputStream();
                        String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/dns-json\r\nContent-Length: "
                                + body.length + "\r\nConnection: close\r\n\r\n";
                        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                        out.write(body);
                        out.flush();
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            Dns selectiveDns = hostname -> {
                if (hostname.startsWith("hung-")) {
                    twoHungStarted.countDown();
                    fourHungStarted.countDown();
                    try {
                        releaseHung.await(5L, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    return Collections.singletonList(InetAddress.getByName("127.0.0.1"));
                }
                return Collections.singletonList(InetAddress.getByName("93.184.216.35"));
            };
            String[] endpoints = {"http://127.0.0.1:" + port + "/dns-query?name=%s&type=A"};
            DohHttpClient client = new DohHttpClient(selectiveDns, 400L, endpoints);
            try {
                java.util.List<java.util.concurrent.Future<List<InetAddress>>> hungFutures = new java.util.ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    final int idx = i;
                    hungFutures.add(callers.submit(() -> client.resolveSmart("hung-" + idx + ".example.invalid")));
                }
                assertTrue(twoHungStarted.await(2L, java.util.concurrent.TimeUnit.SECONDS));

                // With core=4, a healthy lookup must use thread 3 immediately rather than queueing behind hung 1 & 2
                long t0 = System.currentTimeMillis();
                List<InetAddress> healthy = client.resolveSmart("healthy.example.invalid");
                long healthyElapsed = System.currentTimeMillis() - t0;
                assertEquals("93.184.216.35", healthy.get(0).getHostAddress());
                assertTrue("Healthy DNS must not stall behind 2 hung lookups, elapsed=" + healthyElapsed + "ms",
                        healthyElapsed < 300L);

                for (int i = 2; i < 4; i++) {
                    final int idx = i;
                    hungFutures.add(callers.submit(() -> client.resolveSmart("hung-" + idx + ".example.invalid")));
                }
                assertTrue(fourHungStarted.await(2L, java.util.concurrent.TimeUnit.SECONDS));

                // 4 pinned + 4 queued + 1 immediate AbortPolicy rejection -> all fall back cleanly to DoH
                java.util.List<java.util.concurrent.Future<List<InetAddress>>> overflowFutures = new java.util.ArrayList<>();
                for (int i = 4; i < 9; i++) {
                    final int idx = i;
                    overflowFutures.add(callers.submit(() -> client.resolveSmart("hung-" + idx + ".example.invalid")));
                }
                for (java.util.concurrent.Future<List<InetAddress>> f : overflowFutures) {
                    List<InetAddress> res = f.get(3L, java.util.concurrent.TimeUnit.SECONDS);
                    assertEquals("93.184.216.34", res.get(0).getHostAddress());
                }
                for (java.util.concurrent.Future<List<InetAddress>> f : hungFutures) {
                    List<InetAddress> res = f.get(3L, java.util.concurrent.TimeUnit.SECONDS);
                    assertEquals("93.184.216.34", res.get(0).getHostAddress());
                }
            } finally {
                releaseHung.countDown();
                callers.shutdownNow();
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    private static byte[] gzipBytes(byte[] plain) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzos = new GZIPOutputStream(baos)) {
            gzos.write(plain);
        }
        return baos.toByteArray();
    }

    @Test
    public void getWithLimit_failsFastOnContentLengthAndPreservesBinaryGzipMagic() throws Exception {
        byte[] fakeAesKey = new byte[] {
                0x1F, (byte) 0x8B, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66,
                0x77, 0x08, 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E
        };
        byte[] fakePng = new byte[] {0x1F, (byte) 0x8B, 0x08, 0x00, 0x01, 0x02, 0x03, 0x04};
        AtomicBoolean upRunning = new AtomicBoolean(true);
        try (ServerSocket srv = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int port = srv.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = srv.accept()) {
                        byte[] buf = new byte[1024];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /too-big-header")) {
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nContent-Length: 99999999\r\nConnection: close\r\n\r\n"
                                    .getBytes(StandardCharsets.US_ASCII));
                            out.flush();
                        } else if (req.contains("GET /aes-key")) {
                            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: "
                                    + fakeAesKey.length + "\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                            out.write(fakeAesKey);
                            out.flush();
                        } else if (req.contains("GET /png-magic")) {
                            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: "
                                    + fakePng.length + "\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                            out.write(fakePng);
                            out.flush();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            DohHttpClient client = new DohHttpClient();
            try {
                try {
                    client.getWithLimit("http://127.0.0.1:" + port + "/too-big-header", "", "", 1024);
                    fail("Expected Content-Length > maxBytes to fail fast");
                } catch (IOException expected) {
                    assertTrue(expected.getMessage().contains("exceeds max size"));
                }

                DohHttpClient.FetchResult keyRes =
                        client.getWithLimit("http://127.0.0.1:" + port + "/aes-key", "", "", 1024);
                assertEquals(200, keyRes.code);
                assertEquals(fakeAesKey.length, keyRes.body.length);
                assertEquals((byte) 0x1F, keyRes.body[0]);
                assertEquals((byte) 0x8B, keyRes.body[1]);

                DohHttpClient.FetchResult pngRes =
                        client.getWithLimit("http://127.0.0.1:" + port + "/png-magic", "", "", 1024);
                assertEquals(200, pngRes.code);
                assertEquals(fakePng.length, pngRes.body.length);
            } finally {
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void getRange_supports206SlicesAnd200FallbackAndCapsOversizedRanges() throws Exception {
        byte[] full = "0123456789ABCDEF".getBytes(StandardCharsets.US_ASCII);
        AtomicBoolean upRunning = new AtomicBoolean(true);
        try (ServerSocket srv = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int port = srv.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = srv.accept()) {
                        byte[] buf = new byte[1024];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /range-206") && req.contains("bytes=4-9")) {
                            byte[] slice = java.util.Arrays.copyOfRange(full, 4, 10);
                            String hdr = "HTTP/1.1 206 Partial Content\r\nContent-Type: video/iso.segment\r\nContent-Length: "
                                    + slice.length + "\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                            out.write(slice);
                            out.flush();
                        } else if (req.contains("GET /range-ignore")) {
                            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: video/iso.segment\r\nContent-Length: "
                                    + full.length + "\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                            out.write(full);
                            out.flush();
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
            try {
                DohHttpClient.FetchResult r206 = client.getRange(
                        "http://127.0.0.1:" + port + "/range-206", "", "", 4L, 6L, 1024);
                assertEquals(206, r206.code);
                assertEquals("456789", r206.bodyAsUtf8());

                DohHttpClient.FetchResult r200Fallback = client.getRange(
                        "http://127.0.0.1:" + port + "/range-ignore", "", "", 10L, 4L, 1024);
                assertEquals(206, r200Fallback.code);
                assertEquals("ABCD", r200Fallback.bodyAsUtf8());

                try {
                    client.getRange("http://127.0.0.1:" + port + "/range-206", "", "", 0L, 2048L, 1024);
                    fail("Expected rangeLength > maxBytes to throw IOException");
                } catch (IOException expected) {
                    assertTrue(expected.getMessage().contains("exceeds max size"));
                }
            } finally {
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void getRange_rejectsOverflowAndGzipEncodedResponsesButAllowsNonGzipMagic() throws Exception {
        byte[] gzData = gzipBytes("0123456789ABCDEF".getBytes(StandardCharsets.UTF_8));
        byte[] fakeAesKey = new byte[] {
                0x1F, (byte) 0x8B, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66,
                0x77, 0x08, 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E
        };
        byte[] overrunBody = "0123456789ABCDEF".getBytes(StandardCharsets.US_ASCII);
        byte[] largeNonGzip = new byte[16 * 1024];
        largeNonGzip[0] = 0x1F;
        largeNonGzip[1] = (byte) 0x8B;
        largeNonGzip[2] = 0x11;
        largeNonGzip[3] = 0x22;
        largeNonGzip[4] = 0x33;
        largeNonGzip[5] = 0x44;
        byte[] largeRawGz = gzipBytes(new byte[32 * 1024]);
        AtomicBoolean upRunning = new AtomicBoolean(true);
        try (ServerSocket srv = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int port = srv.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = srv.accept()) {
                        byte[] buf = new byte[1024];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /range-gz-200")) {
                            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\nContent-Encoding: gzip\r\nContent-Length: "
                                    + gzData.length + "\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                            out.write(gzData);
                            out.flush();
                        } else if (req.contains("GET /range-gz-206")) {
                            String hdr = "HTTP/1.1 206 Partial Content\r\nContent-Type: video/mp4\r\nContent-Encoding: gzip\r\nContent-Length: "
                                    + gzData.length + "\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                            out.write(gzData);
                            out.flush();
                        } else if (req.contains("GET /range-raw-gz")) {
                            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: "
                                    + gzData.length + "\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                            out.write(gzData);
                            out.flush();
                        } else if (req.contains("GET /range-aes-magic")) {
                            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: "
                                    + fakeAesKey.length + "\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                            out.write(fakeAesKey);
                            out.flush();
                        } else if (req.contains("GET /range-large-nongz")) {
                            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: "
                                    + largeNonGzip.length + "\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                            out.write(largeNonGzip);
                            out.flush();
                        } else if (req.contains("GET /range-large-raw-gz")) {
                            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: "
                                    + largeRawGz.length + "\r\nConnection: close\r\n\r\n";
                            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                            out.write(largeRawGz);
                            out.flush();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            DohHttpClient client = new DohHttpClient();
            try {
                try {
                    client.getRange("http://127.0.0.1:" + port + "/range-aes-magic", "", "", Long.MAX_VALUE - 2L, 10L, 1024);
                    fail("Expected byte range overflow to throw IOException");
                } catch (IOException expected) {
                    assertTrue(expected.getMessage().toLowerCase(java.util.Locale.ROOT).contains("overflow"));
                }

                try {
                    client.getRange("http://127.0.0.1:" + port + "/range-gz-200", "", "", 0L, 6L, 1024);
                    fail("Expected Content-Encoding: gzip on 200 Range fallback to throw IOException");
                } catch (IOException expected) {
                    assertTrue(expected.getMessage().toLowerCase(java.util.Locale.ROOT).contains("gzip"));
                }

                try {
                    client.getRange("http://127.0.0.1:" + port + "/range-gz-206", "", "", 0L, 6L, 1024);
                    fail("Expected Content-Encoding: gzip on 206 Range response to throw IOException");
                } catch (IOException expected) {
                    assertTrue(expected.getMessage().toLowerCase(java.util.Locale.ROOT).contains("gzip"));
                }

                try {
                    client.getRange("http://127.0.0.1:" + port + "/range-raw-gz", "", "", 0L, 6L, 1024);
                    fail("Expected valid raw gzip stream on 200 Range fallback to throw IOException");
                } catch (IOException expected) {
                    assertTrue(expected.getMessage().toLowerCase(java.util.Locale.ROOT).contains("gzip"));
                }

                DohHttpClient.FetchResult aesSlice = client.getRange(
                        "http://127.0.0.1:" + port + "/range-aes-magic", "", "", 2L, 4L, 1024);
                assertEquals(206, aesSlice.code);
                assertEquals(4, aesSlice.body.length);
                assertEquals(0x11, aesSlice.body[0]);
                assertEquals(0x44, aesSlice.body[3]);

                // Large (> maxBytes) non-gzip binary starting with 0x1F 0x8B still slices cleanly on 200 fallback
                DohHttpClient.FetchResult largeSlice = client.getRange(
                        "http://127.0.0.1:" + port + "/range-large-nongz", "", "", 2L, 4L, 1024);
                assertEquals(206, largeSlice.code);
                assertEquals(4, largeSlice.body.length);
                assertEquals(0x11, largeSlice.body[0]);
                assertEquals(0x44, largeSlice.body[3]);

                // Large (> maxBytes) genuine raw gzip stream still fails with gzip error (not size error)
                try {
                    client.getRange("http://127.0.0.1:" + port + "/range-large-raw-gz", "", "", 0L, 6L, 1024);
                    fail("Expected large raw gzip 200 Range fallback to throw gzip IOException");
                } catch (IOException expected) {
                    assertTrue(expected.getMessage().toLowerCase(java.util.Locale.ROOT).contains("gzip"));
                }

                // Direct unit test of readBounded in-place array growth when stream exceeds declared Content-Length
                byte[] overOk = DohHttpClient.readBounded(
                        new java.io.ByteArrayInputStream(overrunBody), 6L, 16);
                assertEquals("0123456789ABCDEF", new String(overOk, StandardCharsets.US_ASCII));

                // When overrun exceeds maxBytes, throws IOException cleanly
                try {
                    DohHttpClient.readBounded(
                            new java.io.ByteArrayInputStream(overrunBody), 6L, 10);
                    fail("Expected overrun past maxBytes to throw IOException");
                } catch (IOException expected) {
                    assertTrue(expected.getMessage().contains("exceeds max size"));
                }

                // Exact-boundary overrun (len == maxBytes == 16) with declared Content-Length=15
                byte[] exactBoundary = DohHttpClient.readBounded(
                        new java.io.ByteArrayInputStream(overrunBody), 15L, 16);
                assertEquals("0123456789ABCDEF", new String(exactBoundary, StandardCharsets.US_ASCII));

                // Over-cap by 1 byte at Content-Length == maxBytes
                try {
                    DohHttpClient.readBounded(
                            new java.io.ByteArrayInputStream(overrunBody), 15L, 15);
                    fail("Expected overrun past exact Content-Length == maxBytes to throw IOException");
                } catch (IOException expected) {
                    assertTrue(expected.getMessage().contains("exceeds max size"));
                }
            } finally {
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void getExternal_blocksLoopbackPrivateLinkLocalOctalDecimalIpv6MappedAndDnsRebinding() throws Exception {
        AtomicBoolean upRunning = new AtomicBoolean(true);
        try (ServerSocket srv = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            int port = srv.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = srv.accept()) {
                        byte[] buf = new byte[1024];
                        s.getInputStream().read(buf);
                        s.getOutputStream().write(
                                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK"
                                        .getBytes(StandardCharsets.US_ASCII));
                        s.getOutputStream().flush();
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            Dns rebindingDns = hostname -> {
                if ("rebind-private.example".equalsIgnoreCase(hostname)) {
                    return Collections.singletonList(InetAddress.getByName("10.0.0.1"));
                }
                if ("rebind-linklocal.example".equalsIgnoreCase(hostname)) {
                    return Collections.singletonList(InetAddress.getByName("169.254.169.254"));
                }
                return Collections.singletonList(InetAddress.getByName("127.0.0.1"));
            };
            DohHttpClient client = new DohHttpClient(rebindingDns, 300L, new String[] {"http://127.0.0.1:" + port + "/dns"});
            try {
                // Direct get() allows loopback 127.0.0.1 for local proxy/unit tests
                DohHttpClient.FetchResult localOk = client.get(
                        "http://127.0.0.1:" + port + "/local", "", "");
                assertEquals(200, localOk.code);
                assertEquals("OK", localOk.bodyAsUtf8());

                String[] blockedUrls = {
                        "http://127.0.0.1:" + port + "/secret",
                        "http://localhost:" + port + "/secret",
                        "http://0.0.0.0:" + port + "/secret",
                        "http://169.254.169.254/latest/meta-data",
                        "http://10.0.0.1/admin",
                        "http://192.168.1.1/router",
                        "http://[::1]:" + port + "/secret",
                        "http://[::127.0.0.1]:" + port + "/secret",
                        "http://[::ffff:127.0.0.1]:" + port + "/secret",
                        "http://[fc00::1]/ula",
                        "http://0177.0.0.1:" + port + "/octal",
                        "http://2130706433:" + port + "/decimal",
                        "http://127.1:" + port + "/shorthand",
                        "http://rebind-private.example/a.m3u8",
                        "http://rebind-linklocal.example/a.m3u8"
                };
                for (String blocked : blockedUrls) {
                    try {
                        client.getExternal(blocked, "", "");
                        fail("getExternal must block SSRF target: " + blocked);
                    } catch (IOException expected) {
                        assertTrue("Must fail at pre-flight validation rather than socket connect: " + expected,
                                !(expected instanceof java.net.SocketException)
                                        && !(expected instanceof java.net.ConnectException));
                    }
                    try {
                        client.getRangeExternal(blocked, "", "", 0L, 16L, 1024);
                        fail("getRangeExternal must block SSRF target: " + blocked);
                    } catch (IOException expected) {
                        assertTrue("Must fail at pre-flight validation rather than socket connect: " + expected,
                                !(expected instanceof java.net.SocketException)
                                        && !(expected instanceof java.net.ConnectException));
                    }
                }
                try {
                    client.getFastExternal("http://127.0.0.1:" + port + "/logo.png", "", "", 4096);
                    fail("getFastExternal must block loopback logo URL");
                } catch (IOException expected) {
                    assertTrue(expected.getMessage().contains("Blocked disallowed external address"));
                }
            } finally {
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void executeGet_handlesBoundedRedirectsRelativeLocationCrossHostOriginStripAndBlocksSsrfRedirect()
            throws Exception {
        AtomicBoolean upRunning = new AtomicBoolean(true);
        java.util.List<String> capturedRequests = Collections.synchronizedList(new java.util.ArrayList<>());
        try (ServerSocket srv = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int port = srv.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = srv.accept()) {
                        byte[] buf = new byte[2048];
                        int n = s.getInputStream().read(buf);
                        String req = n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII) : "";
                        capturedRequests.add(req);
                        OutputStream out = s.getOutputStream();
                        if (req.contains("GET /rel-start")) {
                            out.write(("HTTP/1.1 302 Found\r\nLocation: /sub/hop2\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII));
                        } else if (req.contains("GET /sub/hop2")) {
                            out.write(("HTTP/1.1 307 Temporary Redirect\r\nLocation: http://localhost:" + port
                                    + "/final-target\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII));
                        } else if (req.contains("GET /final-target")) {
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 4\r\nConnection: close\r\n\r\nDONE"
                                    .getBytes(StandardCharsets.US_ASCII));
                        } else if (req.contains("GET /redir-ssrf")) {
                            out.write("HTTP/1.1 302 Found\r\nLocation: http://169.254.169.254/latest/meta-data\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                    .getBytes(StandardCharsets.US_ASCII));
                        } else if (req.contains("GET /redir-private")) {
                            out.write("HTTP/1.1 301 Moved\r\nLocation: http://10.0.0.1/secret\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                    .getBytes(StandardCharsets.US_ASCII));
                        } else if (req.contains("GET /loop-")) {
                            int idx = Integer.parseInt(req.split("GET /loop-")[1].split(" ")[0]);
                            out.write(("HTTP/1.1 302 Found\r\nLocation: /loop-" + (idx + 1)
                                    + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII));
                        } else {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                    .getBytes(StandardCharsets.US_ASCII));
                        }
                        out.flush();
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            DohHttpClient client = new DohHttpClient();
            try {
                DohHttpClient.FetchResult res = client.getWithLimit(
                        "http://127.0.0.1:" + port + "/rel-start",
                        "https://trusted-ref.example/",
                        "https://trusted-ref.example",
                        4096);
                assertEquals(200, res.code);
                assertEquals("DONE", res.bodyAsUtf8());
                assertEquals("http://localhost:" + port + "/final-target", res.finalUrl);

                // First two hops on 127.0.0.1 carry Origin; cross-host hop to localhost strips Origin
                String hop0Req = capturedRequests.get(0);
                String hop2Req = capturedRequests.get(2);
                assertTrue(hop0Req.contains("Origin: https://trusted-ref.example"));
                assertTrue(hop2Req.contains("Referer: https://trusted-ref.example/"));
                assertTrue("Cross-host redirect must strip Origin header", !hop2Req.contains("Origin:"));

                try {
                    client.getWithLimit("http://127.0.0.1:" + port + "/redir-ssrf", "", "", 4096);
                    fail("Redirect to link-local metadata IP must be blocked");
                } catch (IOException expected) {
                    // expected
                }

                try {
                    client.getWithLimit("http://127.0.0.1:" + port + "/redir-private", "", "", 4096);
                    fail("Redirect to private RFC1918 IP must be blocked");
                } catch (IOException expected) {
                    // expected
                }

                try {
                    client.getWithLimit("http://127.0.0.1:" + port + "/loop-0", "", "", 4096);
                    fail("More than 5 redirect hops must throw IOException");
                } catch (IOException expected) {
                    assertTrue(expected.getMessage().contains("Too many redirects"));
                }
            } finally {
                client.shutdown();
                upRunning.set(false);
            }
        }
    }

    @Test
    public void resolveSmart_coalescesConcurrentSameHostAndIsolatesInterruptedWaiter() throws Exception {
        java.util.concurrent.atomic.AtomicInteger lookupCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.CountDownLatch lookupEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseLookup = new java.util.concurrent.CountDownLatch(1);
        Dns singleFlightDns = hostname -> {
            lookupCalls.incrementAndGet();
            lookupEntered.countDown();
            try {
                releaseLookup.await(3L, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return Collections.singletonList(InetAddress.getByName("93.184.216.34"));
        };

        DohHttpClient client = new DohHttpClient(
                singleFlightDns, 2000L, new String[] {"http://127.0.0.1:9/unused"});
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            java.util.concurrent.Future<List<InetAddress>> leader =
                    pool.submit(() -> client.resolveSmart("coalesce.example"));
            assertTrue(lookupEntered.await(2L, java.util.concurrent.TimeUnit.SECONDS));

            java.util.concurrent.CountDownLatch followerDone = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.atomic.AtomicBoolean interruptedFlagPreserved =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            Thread interruptedFollower = new Thread(() -> {
                try {
                    client.resolveSmart("coalesce.example");
                } catch (IOException e) {
                    interruptedFlagPreserved.set(Thread.currentThread().isInterrupted());
                } finally {
                    followerDone.countDown();
                }
            });
            interruptedFollower.setDaemon(true);
            interruptedFollower.start();

            java.util.concurrent.Future<List<InetAddress>> siblingFollower =
                    pool.submit(() -> client.resolveSmart("coalesce.example"));

            // Give follower a moment to park on shared.get(), then interrupt only that follower
            Thread.sleep(60L);
            interruptedFollower.interrupt();
            assertTrue(followerDone.await(2L, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue("Interrupted waiter must restore its interrupt flag", interruptedFlagPreserved.get());

            releaseLookup.countDown();

            assertEquals("93.184.216.34", leader.get(3L, java.util.concurrent.TimeUnit.SECONDS).get(0).getHostAddress());
            assertEquals("93.184.216.34", siblingFollower.get(3L, java.util.concurrent.TimeUnit.SECONDS).get(0).getHostAddress());
            assertEquals("Single-flight coalescing must invoke systemDns only once", 1, lookupCalls.get());
            assertEquals(0, client.getInFlightDnsCount());

            // Failed lookups must evict cleanly from inFlightDns so subsequent retries run
            DohHttpClient failingClient = new DohHttpClient(
                    hostname -> {
                        throw new java.net.UnknownHostException(hostname);
                    },
                    100L,
                    new String[] {"http://127.0.0.1:9/unused"});
            try {
                try {
                    failingClient.resolveSmart("missing.example");
                    fail("Expected UnknownHostException");
                } catch (java.net.UnknownHostException expected) {
                    // expected
                }
                assertEquals("Failed future must be evicted", 0, failingClient.getInFlightDnsCount());
            } finally {
                failingClient.shutdown();
            }
        } finally {
            releaseLookup.countDown();
            pool.shutdownNow();
            client.shutdown();
        }
    }

    @Test
    public void resolveSmart_evictsFailedFutureAndOpensCircuitBreakerAfterThreeTimeouts() throws Exception {
        AtomicBoolean upRunning = new AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicInteger systemDnsCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        try (ServerSocket doh = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            int port = doh.getLocalPort();
            Thread t = new Thread(() -> {
                while (upRunning.get()) {
                    try (Socket s = doh.accept()) {
                        byte[] buf = new byte[1024];
                        s.getInputStream().read(buf);
                        String json = "{\"Answer\":[{\"type\":1,\"data\":\"93.184.216.34\"}]}";
                        byte[] body = json.getBytes(StandardCharsets.UTF_8);
                        OutputStream out = s.getOutputStream();
                        String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/dns-json\r\nContent-Length: "
                                + body.length + "\r\nConnection: close\r\n\r\n";
                        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                        out.write(body);
                        out.flush();
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            Dns hangingDns = hostname -> {
                systemDnsCalls.incrementAndGet();
                try {
                    Thread.sleep(2000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return Collections.singletonList(InetAddress.getByName("127.0.0.1"));
            };
            String[] endpoints = {"http://127.0.0.1:" + port + "/dns-query?name=%s&type=A"};
            DohHttpClient client = new DohHttpClient(hangingDns, 60L, endpoints);
            try {
                // Timeouts 1 & 2 do NOT open circuit yet
                assertEquals("93.184.216.34", client.resolveSmart("t1.example").get(0).getHostAddress());
                assertTrue(!client.isSystemDnsCircuitOpen());
                assertEquals("93.184.216.34", client.resolveSmart("t2.example").get(0).getHostAddress());
                assertTrue(!client.isSystemDnsCircuitOpen());
                // Timeout 3 opens circuit
                assertEquals("93.184.216.34", client.resolveSmart("t3.example").get(0).getHostAddress());
                assertTrue(client.isSystemDnsCircuitOpen());
                assertEquals(3, systemDnsCalls.get());

                // 4th distinct host fast-skips systemDns straight to DoH
                long start = System.currentTimeMillis();
                assertEquals("93.184.216.34", client.resolveSmart("t4.example").get(0).getHostAddress());
                long elapsed = System.currentTimeMillis() - start;
                assertEquals("Circuit breaker must fast-skip systemDns", 3, systemDnsCalls.get());
                assertTrue("Fast-skip to DoH should be quick, elapsed=" + elapsed + "ms", elapsed < 500L);
                assertEquals(0, client.getInFlightDnsCount());
            } finally {
                client.shutdown();
                upRunning.set(false);
            }
        }
    }
}
