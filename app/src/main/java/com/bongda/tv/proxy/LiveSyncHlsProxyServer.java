package com.bongda.tv.proxy;

import com.bongda.tv.model.StreamSource;
import com.bongda.tv.net.DohHttpClient;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Loopback HTTP HLS proxy with rolling ~90s segment ring buffer + dynamic TS audio repackaging.
 *
 * <p>Solves three real-world football live streaming failure modes:
 * <ul>
 *   <li>Upstream 6-second live windows ({@code wecile.app}, {@code hztx2020.com}) causing Media3
 *   {@code BehindLiveWindowException} at default 3x targetDuration live offset.</li>
 *   <li>Instant +/-60s commentary sync shifting inside cached segments without stalling.</li>
 *   <li>Safe audio-only repackaging (ADTS+ID3 PRIV or PAT+PMT+Audio TS rewrite) so Media3
 *   {@code HlsSampleStreamWrapper} never stalls waiting on a missing video sample queue.</li>
 * </ul>
 */
public final class LiveSyncHlsProxyServer {

    public static final int DEFAULT_MAX_AUDIO_WINDOW_SEGMENTS = 45;
    public static final int DEFAULT_MAX_VIDEO_WINDOW_SEGMENTS = 14;
    private static final long MAX_AUDIO_PAYLOAD_BYTES = 6L * 1024L * 1024L;
    private static final long MAX_VIDEO_PAYLOAD_BYTES = 16L * 1024L * 1024L;

    private static final class CachedSegment {
        final long localSeq;
        final String upstreamUrl;
        final double durationSec;
        final boolean discontinuityBefore;
        volatile byte[] payload;
        volatile TsAudioRepackager.OutputFormat audioFormat;

        CachedSegment(long localSeq, String upstreamUrl, double durationSec, boolean discontinuityBefore) {
            this.localSeq = localSeq;
            this.upstreamUrl = upstreamUrl;
            this.durationSec = durationSec;
            this.discontinuityBefore = discontinuityBefore;
        }
    }

    public static final class SessionStats {
        public final int bufferedSegments;
        public final int maxWindowSegments;
        public final long cachedBytes;
        public final int lastHttpCode;
        public final long lastLatencyMs;
        public final String repackMode;
        public final int consecutiveErrors;

        public SessionStats(
                int bufferedSegments,
                int maxWindowSegments,
                long cachedBytes,
                int lastHttpCode,
                long lastLatencyMs,
                String repackMode,
                int consecutiveErrors) {
            this.bufferedSegments = bufferedSegments;
            this.maxWindowSegments = maxWindowSegments;
            this.cachedBytes = cachedBytes;
            this.lastHttpCode = lastHttpCode;
            this.lastLatencyMs = lastLatencyMs;
            this.repackMode = repackMode != null ? repackMode : "PASS";
            this.consecutiveErrors = consecutiveErrors;
        }
    }

    private static final class Session {
        final int token;
        final StreamSource source;
        final boolean audioOnly;
        final int maxWindowSegments;
        final long maxPayloadBytes;
        final Map<String, CachedSegment> byUrl = new LinkedHashMap<>();
        final Map<Long, CachedSegment> bySeq = new LinkedHashMap<>();
        long cachedBytes = 0L;
        volatile String mediaPlaylistUrl;
        volatile double targetDurationSec = 3.0d;
        volatile long baseMediaSequence = -1L;
        volatile long nextAssignSeq = 0L;
        volatile String segmentExtension = ".ts";
        volatile double initialStartOffsetSec = -6.0d;
        volatile long lastPollMs = 0L;
        volatile boolean formatLocked = false;
        volatile int lastHttpCode = 0;
        volatile long lastLatencyMs = 0L;
        volatile String lastRepackMode = "PASS";
        volatile int consecutiveErrors = 0;
        volatile long nextAllowedPollMs = 0L;
        volatile ScheduledFuture<?> pollerTask;

        Session(int token, StreamSource source, boolean audioOnly, int maxWindowSegments, long maxPayloadBytes) {
            this.token = token;
            this.source = source;
            this.audioOnly = audioOnly;
            this.maxWindowSegments = Math.max(8, maxWindowSegments);
            this.maxPayloadBytes = maxPayloadBytes;
            this.initialStartOffsetSec = audioOnly ? -6.0d : -8.0d;
        }
    }

    public static final class ParsedMediaLine {
        public final double durationSec;
        public final String url;
        public final boolean discontinuityBefore;

        public ParsedMediaLine(double durationSec, String url, boolean discontinuityBefore) {
            this.durationSec = durationSec;
            this.url = url;
            this.discontinuityBefore = discontinuityBefore;
        }
    }

    public static final class ParsedPlaylist {
        public final long mediaSequence;
        public final double targetDurationSec;
        public final List<ParsedMediaLine> segments;

        public ParsedPlaylist(long mediaSequence, double targetDurationSec, List<ParsedMediaLine> segments) {
            this.mediaSequence = mediaSequence;
            this.targetDurationSec = targetDurationSec;
            this.segments = segments;
        }
    }

    private final DohHttpClient httpClient;
    private final Map<Integer, Session> sessions = new ConcurrentHashMap<>();
    private final AtomicInteger nextToken = new AtomicInteger(1);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private ExecutorService requestPool;
    private ScheduledExecutorService pollerPool;

    public LiveSyncHlsProxyServer(DohHttpClient httpClient) {
        this.httpClient = httpClient;
    }

    public synchronized int start() throws IOException {
        if (running.get() && serverSocket != null && !serverSocket.isClosed()) {
            return serverSocket.getLocalPort();
        }
        serverSocket = new ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"));
        running.set(true);
        requestPool = Executors.newCachedThreadPool();
        pollerPool = Executors.newScheduledThreadPool(2);
        acceptThread = new Thread(this::acceptLoop, "LiveSyncProxyAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return serverSocket.getLocalPort();
    }

    public synchronized void stop() {
        running.set(false);
        for (Session s : sessions.values()) {
            cancelSessionPoller(s);
        }
        sessions.clear();
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        if (requestPool != null) {
            requestPool.shutdownNow();
            requestPool = null;
        }
        if (pollerPool != null) {
            pollerPool.shutdownNow();
            pollerPool = null;
        }
    }

    public String registerSession(StreamSource source, boolean audioOnly, double startOffsetSec)
            throws IOException {
        int port = start();
        int tok = nextToken.getAndIncrement();
        int maxSegs = audioOnly ? DEFAULT_MAX_AUDIO_WINDOW_SEGMENTS : DEFAULT_MAX_VIDEO_WINDOW_SEGMENTS;
        long maxBytes = audioOnly ? MAX_AUDIO_PAYLOAD_BYTES : MAX_VIDEO_PAYLOAD_BYTES;
        Session sess = new Session(tok, source, audioOnly, maxSegs, maxBytes);
        sess.initialStartOffsetSec = startOffsetSec;
        sessions.put(tok, sess);

        if (pollerPool != null && !pollerPool.isShutdown()) {
            sess.pollerTask = pollerPool.scheduleWithFixedDelay(
                    () -> safeBackgroundPoll(sess), 1200L, 1800L, TimeUnit.MILLISECONDS);
        }
        return "http://127.0.0.1:" + port + "/session/" + tok + "/playlist.m3u8";
    }

    public SessionStats getSessionStats(String proxyUrl) {
        int tok = extractToken(proxyUrl);
        if (tok < 0) return null;
        Session sess = sessions.get(tok);
        if (sess == null) return null;
        synchronized (sess) {
            return new SessionStats(
                    sess.bySeq.size(),
                    sess.maxWindowSegments,
                    sess.cachedBytes,
                    sess.lastHttpCode,
                    sess.lastLatencyMs,
                    sess.lastRepackMode,
                    sess.consecutiveErrors);
        }
    }

    public void unregisterSessionByUrl(String proxyUrl) {
        int tok = extractToken(proxyUrl);
        if (tok < 0) return;
        Session removed = sessions.remove(tok);
        if (removed != null) {
            cancelSessionPoller(removed);
        }
    }

    private static int extractToken(String proxyUrl) {
        if (proxyUrl == null) return -1;
        int idx = proxyUrl.indexOf("/session/");
        if (idx < 0) return -1;
        String rest = proxyUrl.substring(idx + "/session/".length());
        int slash = rest.indexOf('/');
        if (slash <= 0) return -1;
        try {
            return Integer.parseInt(rest.substring(0, slash));
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private void cancelSessionPoller(Session s) {
        if (s.pollerTask != null) {
            s.pollerTask.cancel(false);
            s.pollerTask = null;
        }
    }

    private void safeBackgroundPoll(Session sess) {
        if (!running.get() || !sessions.containsKey(sess.token)) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now < sess.nextAllowedPollMs) {
            return;
        }
        try {
            refreshUpstreamPlaylist(sess);
            prefetchNewestSegments(sess, 2);
            sess.consecutiveErrors = 0;
            sess.nextAllowedPollMs = 0L;
        } catch (Throwable ignored) {
            int errs = Math.min(4, sess.consecutiveErrors + 1);
            sess.consecutiveErrors = errs;
            long backoffMs = Math.min(6000L, 1800L * (1L << Math.min(2, errs - 1)));
            sess.nextAllowedPollMs = System.currentTimeMillis() + backoffMs;
        }
    }

    private void acceptLoop() {
        while (running.get()) {
            ServerSocket srv = serverSocket;
            if (srv == null || srv.isClosed()) {
                break;
            }
            try {
                Socket client = srv.accept();
                ExecutorService pool = requestPool;
                if (!running.get() || pool == null || pool.isShutdown()) {
                    closeQuietly(client);
                    break;
                }
                pool.execute(() -> handleClient(client));
            } catch (IOException ignored) {
                if (!running.get()) break;
            }
        }
    }

    private void handleClient(Socket client) {
        try {
            client.setSoTimeout(20_000);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
            String reqLine = reader.readLine();
            if (reqLine == null || reqLine.isEmpty()) {
                return;
            }
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                // drain headers
            }
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) {
                writeStatus(client.getOutputStream(), 400, "text/plain", new byte[0], false);
                return;
            }
            boolean isHead = "HEAD".equalsIgnoreCase(parts[0]);
            String path = parts[1];
            int qIdx = path.indexOf('?');
            if (qIdx >= 0) {
                path = path.substring(0, qIdx);
            }
            routeRequest(path, client.getOutputStream(), isHead);
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(client);
        }
    }

    private void routeRequest(String path, OutputStream out, boolean headOnly) throws IOException {
        if (!path.startsWith("/session/")) {
            writeStatus(out, 404, "text/plain", new byte[0], headOnly);
            return;
        }
        String rest = path.substring("/session/".length());
        int slash = rest.indexOf('/');
        if (slash <= 0) {
            writeStatus(out, 404, "text/plain", new byte[0], headOnly);
            return;
        }
        int token;
        try {
            token = Integer.parseInt(rest.substring(0, slash));
        } catch (NumberFormatException e) {
            writeStatus(out, 404, "text/plain", new byte[0], headOnly);
            return;
        }
        Session sess = sessions.get(token);
        if (sess == null) {
            writeStatus(out, 404, "text/plain", new byte[0], headOnly);
            return;
        }
        String sub = rest.substring(slash + 1);
        if ("playlist.m3u8".equals(sub)) {
            refreshUpstreamPlaylist(sess);
            if (!sess.formatLocked) {
                prefetchNewestSegments(sess, 1);
            }
            String manifest = buildSlidingPlaylist(sess);
            if (manifest.isEmpty()) {
                writeStatus(out, 502, "text/plain", "Upstream unavailable".getBytes(StandardCharsets.UTF_8), headOnly);
                return;
            }
            writeStatus(out, 200, "application/vnd.apple.mpegurl", manifest.getBytes(StandardCharsets.UTF_8), headOnly);
        } else if (sub.startsWith("seg/")) {
            String filePart = sub.substring("seg/".length());
            int dot = filePart.indexOf('.');
            String numPart = dot > 0 ? filePart.substring(0, dot) : filePart;
            long seq;
            try {
                seq = Long.parseLong(numPart);
            } catch (NumberFormatException e) {
                writeStatus(out, 404, "text/plain", new byte[0], headOnly);
                return;
            }
            CachedSegment seg;
            synchronized (sess) {
                seg = sess.bySeq.get(seq);
            }
            if (seg == null) {
                writeStatus(out, 404, "text/plain", new byte[0], headOnly);
                return;
            }
            byte[] data = ensureSegmentBytes(sess, seg);
            if (data == null || data.length == 0) {
                writeStatus(out, 502, "text/plain", new byte[0], headOnly);
                return;
            }
            String contentType = ".aac".equals(sess.segmentExtension) ? "audio/aac" : "video/mp2t";
            writeStatus(out, 200, contentType, data, headOnly);
        } else {
            writeStatus(out, 404, "text/plain", new byte[0], headOnly);
        }
    }

    private void refreshUpstreamPlaylist(Session sess) throws IOException {
        long now = System.currentTimeMillis();
        synchronized (sess) {
            if (!sess.bySeq.isEmpty() && (now - sess.lastPollMs) < 900L) {
                return;
            }
        }

        String fetchTarget = sess.mediaPlaylistUrl != null ? sess.mediaPlaylistUrl : sess.source.url;
        DohHttpClient.FetchResult res = httpClient.get(
                fetchTarget, sess.source.referer, sess.source.origin);
        if (!res.isSuccessful()) {
            throw new IOException("Playlist HTTP " + res.code);
        }
        String text = res.bodyAsUtf8();
        String baseUrl = !res.finalUrl.isEmpty() ? res.finalUrl : fetchTarget;

        // Handle master playlist variant selection once
        if (text.contains("#EXT-X-STREAM-INF")) {
            String bestVariant = pickBestVariantUrl(text, baseUrl);
            if (bestVariant == null || bestVariant.isEmpty()) {
                throw new IOException("No variant found in master playlist");
            }
            DohHttpClient.FetchResult mediaRes = httpClient.get(
                    bestVariant, sess.source.referer, sess.source.origin);
            if (!mediaRes.isSuccessful()) {
                throw new IOException("Variant HTTP " + mediaRes.code);
            }
            String mediaBase = !mediaRes.finalUrl.isEmpty() ? mediaRes.finalUrl : bestVariant;
            synchronized (sess) {
                sess.mediaPlaylistUrl = mediaBase;
            }
            baseUrl = mediaBase;
            text = mediaRes.bodyAsUtf8();
        } else if (sess.mediaPlaylistUrl == null && !res.finalUrl.isEmpty()) {
            synchronized (sess) {
                sess.mediaPlaylistUrl = res.finalUrl;
            }
        }

        ParsedPlaylist parsed = parseMediaPlaylist(text, baseUrl);
        synchronized (sess) {
            sess.lastPollMs = System.currentTimeMillis();
            if (parsed.targetDurationSec > 0d) {
                sess.targetDurationSec = parsed.targetDurationSec;
            }
            if (parsed.segments.isEmpty()) {
                return;
            }
            if (sess.baseMediaSequence < 0L) {
                sess.baseMediaSequence = Math.max(0L, parsed.mediaSequence);
                sess.nextAssignSeq = sess.baseMediaSequence;
            }
            for (ParsedMediaLine line : parsed.segments) {
                if (sess.byUrl.containsKey(line.url)) {
                    continue;
                }
                long seq = sess.nextAssignSeq++;
                CachedSegment seg = new CachedSegment(
                        seq, line.url, line.durationSec, line.discontinuityBefore);
                sess.byUrl.put(line.url, seg);
                sess.bySeq.put(seq, seg);
            }
            while (sess.bySeq.size() > sess.maxWindowSegments) {
                Iterator<Map.Entry<Long, CachedSegment>> it = sess.bySeq.entrySet().iterator();
                if (!it.hasNext()) break;
                Map.Entry<Long, CachedSegment> oldest = it.next();
                it.remove();
                byte[] oldPayload = oldest.getValue().payload;
                if (oldPayload != null) {
                    sess.cachedBytes = Math.max(0L, sess.cachedBytes - oldPayload.length);
                    oldest.getValue().payload = null;
                }
                sess.byUrl.remove(oldest.getValue().upstreamUrl);
                sess.baseMediaSequence = oldest.getKey() + 1L;
            }
        }
    }

    private void prefetchNewestSegments(Session sess, int count) {
        List<CachedSegment> targets = new ArrayList<>();
        synchronized (sess) {
            List<CachedSegment> all = new ArrayList<>(sess.bySeq.values());
            int start = Math.max(0, all.size() - count);
            for (int i = start; i < all.size(); i++) {
                CachedSegment seg = all.get(i);
                if (seg.payload == null) {
                    targets.add(seg);
                }
            }
        }
        for (CachedSegment seg : targets) {
            try {
                ensureSegmentBytes(sess, seg);
            } catch (Throwable ignored) {
            }
        }
    }

    private byte[] ensureSegmentBytes(Session sess, CachedSegment seg) throws IOException {
        byte[] existing = seg.payload;
        if (existing != null) {
            return existing;
        }
        DohHttpClient.FetchResult res = null;
        IOException lastErr = null;
        long t0 = System.currentTimeMillis();
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                res = httpClient.get(seg.upstreamUrl, sess.source.referer, sess.source.origin);
                sess.lastHttpCode = res.code;
                sess.lastLatencyMs = Math.max(1L, System.currentTimeMillis() - t0);
                if (res.isSuccessful()) {
                    lastErr = null;
                    break;
                }
                lastErr = new IOException("Segment HTTP " + res.code);
                if (res.code == 403 || res.code == 404 || res.code == 410) {
                    break;
                }
            } catch (IOException e) {
                lastErr = e;
            }
            if (attempt == 0) {
                try {
                    Thread.sleep(220L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (res == null || !res.isSuccessful()) {
            throw lastErr != null ? lastErr : new IOException("Segment fetch failed");
        }
        byte[] raw = res.body;
        byte[] outData = raw;
        TsAudioRepackager.OutputFormat outFmt = null;
        if (sess.audioOnly) {
            TsAudioRepackager.RepackagedAudio rep = TsAudioRepackager.repackageAudio(raw);
            if (rep != null && rep.data != null && rep.data.length > 0) {
                synchronized (sess) {
                    if (!sess.formatLocked) {
                        sess.segmentExtension = (rep.format == TsAudioRepackager.OutputFormat.AAC_PACKED)
                                ? ".aac"
                                : ".ts";
                        sess.lastRepackMode = rep.format.name();
                        sess.formatLocked = true;
                    }
                    if (!(rep.format == TsAudioRepackager.OutputFormat.AAC_PACKED
                            && !".aac".equals(sess.segmentExtension))) {
                        outData = rep.data;
                        outFmt = rep.format;
                    }
                }
            }
        }
        synchronized (sess) {
            if (!sess.formatLocked) {
                sess.segmentExtension = ".ts";
                sess.lastRepackMode = sess.audioOnly ? "TS_RAW" : "PASS";
                sess.formatLocked = true;
            }
            if (seg.payload == null && outData != null) {
                seg.audioFormat = outFmt;
                seg.payload = outData;
                sess.cachedBytes += outData.length;
                evictExcessPayloadBytesLocked(sess, seg.localSeq);
            }
        }
        return outData;
    }

    private static void evictExcessPayloadBytesLocked(Session sess, long keepSeq) {
        if (sess.cachedBytes <= sess.maxPayloadBytes) {
            return;
        }
        for (CachedSegment s : sess.bySeq.values()) {
            if (sess.cachedBytes <= sess.maxPayloadBytes) {
                break;
            }
            if (s.localSeq != keepSeq && s.payload != null) {
                sess.cachedBytes = Math.max(0L, sess.cachedBytes - s.payload.length);
                s.payload = null;
            }
        }
    }

    public static String buildSlidingPlaylist(Session sess) {
        List<CachedSegment> snapshot;
        long mediaSeq;
        int targetDur;
        String ext;
        double startOffset;
        int token;
        synchronized (sess) {
            if (sess.bySeq.isEmpty()) {
                return "";
            }
            snapshot = new ArrayList<>(sess.bySeq.values());
            mediaSeq = sess.baseMediaSequence >= 0L ? sess.baseMediaSequence : snapshot.get(0).localSeq;
            double maxD = sess.targetDurationSec;
            for (CachedSegment seg : snapshot) {
                if (seg.durationSec > maxD) {
                    maxD = seg.durationSec;
                }
            }
            targetDur = Math.max(1, (int) Math.ceil(maxD));
            ext = sess.segmentExtension;
            startOffset = sess.initialStartOffsetSec;
            token = sess.token;
        }

        double totalDur = 0d;
        for (CachedSegment seg : snapshot) {
            totalDur += seg.durationSec;
        }
        // Clamp start offset safely within available sliding duration
        double safeStart = startOffset;
        if (safeStart < 0 && -safeStart >= totalDur && totalDur > 2.0d) {
            safeStart = -(totalDur - 1.5d);
        }

        StringBuilder sb = new StringBuilder(snapshot.size() * 64 + 128);
        sb.append("#EXTM3U\n");
        sb.append("#EXT-X-VERSION:3\n");
        sb.append("#EXT-X-TARGETDURATION:").append(targetDur).append('\n');
        sb.append("#EXT-X-MEDIA-SEQUENCE:").append(mediaSeq).append('\n');
        if (totalDur > 2.5d) {
            sb.append("#EXT-X-START:TIME-OFFSET=")
                    .append(String.format(Locale.US, "%.1f", safeStart))
                    .append(",PRECISE=YES\n");
        }
        for (CachedSegment seg : snapshot) {
            if (seg.discontinuityBefore) {
                sb.append("#EXT-X-DISCONTINUITY\n");
            }
            sb.append("#EXTINF:")
                    .append(String.format(Locale.US, "%.3f", seg.durationSec > 0d ? seg.durationSec : 2.0d))
                    .append(",\n");
            sb.append("/session/").append(token).append("/seg/")
                    .append(seg.localSeq).append(ext).append('\n');
        }
        return sb.toString();
    }

    public static String pickBestVariantUrl(String masterText, String baseUrl) {
        String[] lines = masterText.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        String bestUrl = null;
        long bestScore = -1L;

        long pendingBw = 0L;
        long pendingPixels = 0L;
        boolean waitingUri = false;

        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pendingBw = parseAttrLong(line, "BANDWIDTH");
                pendingPixels = parseResolutionPixels(line);
                waitingUri = true;
            } else if (!line.startsWith("#") && waitingUri) {
                waitingUri = false;
                String abs = resolveRelativeUrl(baseUrl, line);
                long score = pendingPixels > 0 ? (pendingPixels * 1_000_000L + pendingBw) : pendingBw;
                if (bestUrl == null || score > bestScore) {
                    bestScore = score;
                    bestUrl = abs;
                }
            }
        }
        return bestUrl;
    }

    public static ParsedPlaylist parseMediaPlaylist(String playlistText, String baseUrl) {
        String[] lines = playlistText.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        long seq = 0L;
        double targetDur = 3.0d;
        double pendingDur = 2.0d;
        boolean expectSeg = false;
        boolean pendingDisc = false;
        List<ParsedMediaLine> segs = new ArrayList<>();

        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                try {
                    seq = Long.parseLong(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()).trim());
                } catch (NumberFormatException ignored) {
                }
            } else if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                try {
                    targetDur = Double.parseDouble(line.substring("#EXT-X-TARGETDURATION:".length()).trim());
                } catch (NumberFormatException ignored) {
                }
            } else if (line.startsWith("#EXT-X-DISCONTINUITY")) {
                pendingDisc = true;
            } else if (line.startsWith("#EXTINF:")) {
                String num = line.substring("#EXTINF:".length());
                int comma = num.indexOf(',');
                if (comma >= 0) num = num.substring(0, comma);
                try {
                    pendingDur = Double.parseDouble(num.trim());
                } catch (NumberFormatException ignored) {
                    pendingDur = 2.0d;
                }
                expectSeg = true;
            } else if (!line.startsWith("#") && expectSeg) {
                expectSeg = false;
                String resolved = resolveRelativeUrl(baseUrl, line);
                segs.add(new ParsedMediaLine(pendingDur, resolved, pendingDisc));
                pendingDisc = false;
            }
        }
        return new ParsedPlaylist(seq, targetDur, segs);
    }

    public static String resolveRelativeUrl(String baseUrl, String ref) {
        if (ref == null || ref.trim().isEmpty()) return "";
        String r = ref.trim();
        if (r.startsWith("http://") || r.startsWith("https://")) {
            return r;
        }
        try {
            return URI.create(baseUrl).resolve(r).toString();
        } catch (IllegalArgumentException ignored) {
            return r;
        }
    }

    private static long parseAttrLong(String line, String attr) {
        String key = attr + "=";
        int idx = line.indexOf(key);
        if (idx < 0) return 0L;
        int start = idx + key.length();
        int end = start;
        while (end < line.length() && Character.isDigit(line.charAt(end))) {
            end++;
        }
        try {
            return Long.parseLong(line.substring(start, end));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static long parseResolutionPixels(String line) {
        int idx = line.indexOf("RESOLUTION=");
        if (idx < 0) return 0L;
        int start = idx + "RESOLUTION=".length();
        int end = start;
        while (end < line.length() && (Character.isDigit(line.charAt(end)) || line.charAt(end) == 'x' || line.charAt(end) == 'X')) {
            end++;
        }
        String res = line.substring(start, end).toLowerCase(Locale.US);
        int x = res.indexOf('x');
        if (x <= 0 || x + 1 >= res.length()) return 0L;
        try {
            long w = Long.parseLong(res.substring(0, x));
            long h = Long.parseLong(res.substring(x + 1));
            return w * h;
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static void writeStatus(
            OutputStream rawOut, int code, String contentType, byte[] body, boolean headOnly)
            throws IOException {
        String reason = (code == 200) ? "OK" : (code == 404 ? "Not Found" : (code == 400 ? "Bad Request" : "Bad Gateway"));
        String header = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        BufferedOutputStream out = new BufferedOutputStream(rawOut);
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        if (!headOnly && body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    private static void closeQuietly(Socket sock) {
        if (sock != null) {
            try {
                sock.close();
            } catch (IOException ignored) {
            }
        }
    }
}
