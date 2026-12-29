package com.bongda.tv.proxy;

import com.bongda.tv.model.StreamSource;
import com.bongda.tv.net.DohHttpClient;
import com.bongda.tv.net.HttpStreamPolicy;
import com.bongda.tv.player.VideoQualityPolicy;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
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
    public static final int DEFAULT_MAX_VIDEO_WINDOW_SEGMENTS = 18;
    private static final int MAX_VOD_WINDOW_SEGMENTS = 500;
    private static final int MAX_SEEN_URLS = 512;
    private static final long MAX_AUDIO_PAYLOAD_BYTES = 6L * 1024L * 1024L;
    private static final long MAX_VIDEO_PAYLOAD_BYTES = VideoQualityPolicy.DEFAULT_MAX_VIDEO_PROXY_BYTES;
    private static final int MAX_RESOLUTION_DIM = 16_384;
    static final int MAX_SESSION_ASSETS = 64;
    static final long MAX_ASSET_PAYLOAD_BYTES = 2L * 1024L * 1024L;
    static final long MAX_SESSION_ASSET_TOTAL_BYTES = 4L * 1024L * 1024L;
    static final int MAX_REQUEST_LINE_BYTES = 4096;
    static final int MAX_HEADER_LINE_BYTES = 8192;
    static final int MAX_HEADER_COUNT = 64;

    private static final class LineTooLongException extends IOException {}

    private static final class MalformedLineException extends IOException {}

    private static final class CachedAsset {
        final Object fetchLock = new Object();
        final int id;
        final String upstreamUrl;
        final long byteRangeOffset;
        final long byteRangeLength;
        volatile AssetPayload cachedPayload;

        CachedAsset(int id, String upstreamUrl, long byteRangeOffset, long byteRangeLength) {
            this.id = id;
            this.upstreamUrl = upstreamUrl;
            this.byteRangeOffset = byteRangeOffset;
            this.byteRangeLength = byteRangeLength;
        }
    }

    private static final class AssetPayload {
        final byte[] data;
        final String contentType;

        AssetPayload(byte[] data, String contentType) {
            this.data = data;
            this.contentType = contentType;
        }
    }

    private static final class CachedSegment {
        final Object fetchLock = new Object();
        final long localSeq;
        final String upstreamUrl;
        final String cacheKey;
        final long byteRangeOffset;
        final long byteRangeLength;
        final double durationSec;
        final String keyLine;
        final String mapLine;
        final String fmp4Extension;
        volatile boolean discontinuityBefore;
        volatile String extension;
        volatile byte[] payload;
        volatile TsAudioRepackager.OutputFormat audioFormat;

        CachedSegment(
                long localSeq,
                String upstreamUrl,
                String cacheKey,
                long byteRangeOffset,
                long byteRangeLength,
                double durationSec,
                boolean discontinuityBefore,
                String keyLine,
                String mapLine,
                boolean audioOnly) {
            this.localSeq = localSeq;
            this.upstreamUrl = upstreamUrl;
            this.cacheKey = cacheKey;
            this.byteRangeOffset = byteRangeOffset;
            this.byteRangeLength = byteRangeLength;
            this.durationSec = durationSec;
            this.discontinuityBefore = discontinuityBefore;
            this.keyLine = keyLine;
            this.mapLine = mapLine;
            this.fmp4Extension = detectFmp4Extension(mapLine, upstreamUrl, null, audioOnly);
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

    public static final class SessionOptions {
        public final long maxPayloadBytes;
        public final int maxSegmentBytes;
        public final int maxHeight;
        public final VideoQualityPolicy.DeviceVideoCapabilities capabilities;
        public final boolean preferLowBandwidthForAudio;

        public SessionOptions(
                long maxPayloadBytes,
                int maxSegmentBytes,
                int maxHeight,
                VideoQualityPolicy.DeviceVideoCapabilities capabilities,
                boolean preferLowBandwidthForAudio) {
            this.maxPayloadBytes = maxPayloadBytes;
            this.maxSegmentBytes = maxSegmentBytes;
            this.maxHeight = maxHeight;
            this.capabilities = capabilities;
            this.preferLowBandwidthForAudio = preferLowBandwidthForAudio;
        }
    }

    private static final class Session {
        final Object pollLock = new Object();
        final AtomicInteger coldPollsInFlight = new AtomicInteger(0);
        final int token;
        final StreamSource source;
        final boolean externalOrigin;
        final boolean audioOnly;
        final int maxWindowSegments;
        final long maxPayloadBytes;
        final int maxSegmentBytes;
        final int maxHeight;
        final VideoQualityPolicy.DeviceVideoCapabilities capabilities;
        final boolean preferLowBandwidthForAudio;
        final Map<String, CachedSegment> byUrl = new LinkedHashMap<>();
        final Map<Long, CachedSegment> bySeq = new LinkedHashMap<>();
        // Bounded history prevents re-ingesting evicted segments when upstream window > maxWindowSegments
        final Map<String, Boolean> seenUrls = new LinkedHashMap<String, Boolean>(64, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > MAX_SEEN_URLS;
            }
        };
        final Map<String, CachedAsset> assetsByUrl = new LinkedHashMap<>(16, 0.75f, true);
        final Map<Integer, CachedAsset> assetsById = new HashMap<>();
        long cachedBytes = 0L;
        long cachedAssetBytes = 0L;
        int nextAssetId = 1;
        volatile String mediaPlaylistUrl;
        volatile double targetDurationSec = 3.0d;
        volatile long baseMediaSequence = -1L;
        volatile long lastUpstreamMediaSeq = -1L;
        volatile long nextAssignSeq = 0L;
        volatile String segmentExtension = ".ts";
        volatile double initialStartOffsetSec = -6.0d;
        volatile long lastPollMs = 0L;
        volatile boolean formatLocked = false;
        volatile boolean audioMp4Locked = false;
        volatile boolean endList = false;
        volatile int lastHttpCode = 0;
        volatile long lastLatencyMs = 0L;
        volatile String lastRepackMode = "PASS";
        volatile int consecutiveErrors = 0;
        volatile long nextAllowedPollMs = 0L;
        volatile boolean pendingDiscontinuity = false;
        volatile ScheduledFuture<?> pollerTask;
        volatile Session demuxedAudioSession;
        DemuxedAudioChoice demuxedAudioMeta;
        String demuxedVideoStreamInf;

        Session(
                int token,
                StreamSource source,
                boolean externalOrigin,
                boolean audioOnly,
                int maxWindowSegments,
                long maxPayloadBytes,
                int maxSegmentBytes,
                int maxHeight,
                VideoQualityPolicy.DeviceVideoCapabilities capabilities,
                boolean preferLowBandwidthForAudio) {
            this.token = token;
            this.source = source;
            this.externalOrigin = externalOrigin;
            this.audioOnly = audioOnly;
            this.maxWindowSegments = Math.max(8, maxWindowSegments);
            this.maxPayloadBytes = maxPayloadBytes;
            this.maxSegmentBytes = Math.max(1024 * 1024, maxSegmentBytes);
            this.maxHeight = maxHeight;
            this.capabilities = capabilities;
            this.preferLowBandwidthForAudio = preferLowBandwidthForAudio;
            this.initialStartOffsetSec = -8.0d;
        }
    }

    public static final class ParsedMediaLine {
        public final double durationSec;
        public final String url;
        public final boolean discontinuityBefore;
        public final String keyLine;
        public final String mapLine;
        public final long byteRangeOffset;
        public final long byteRangeLength;

        public ParsedMediaLine(double durationSec, String url, boolean discontinuityBefore) {
            this(durationSec, url, discontinuityBefore, null, null, -1L, -1L);
        }

        public ParsedMediaLine(
                double durationSec,
                String url,
                boolean discontinuityBefore,
                String keyLine,
                String mapLine) {
            this(durationSec, url, discontinuityBefore, keyLine, mapLine, -1L, -1L);
        }

        public ParsedMediaLine(
                double durationSec,
                String url,
                boolean discontinuityBefore,
                String keyLine,
                String mapLine,
                long byteRangeOffset,
                long byteRangeLength) {
            this.durationSec = durationSec;
            this.url = url;
            this.discontinuityBefore = discontinuityBefore;
            this.keyLine = keyLine;
            this.mapLine = mapLine;
            this.byteRangeOffset = byteRangeOffset;
            this.byteRangeLength = byteRangeLength;
        }

        public String cacheKey() {
            return buildRangeKey(url, byteRangeOffset, byteRangeLength);
        }
    }

    public static final class ParsedPlaylist {
        public final long mediaSequence;
        public final double targetDurationSec;
        public final List<ParsedMediaLine> segments;
        public final boolean endList;
        public final String keyLine;
        public final String mapLine;

        public ParsedPlaylist(long mediaSequence, double targetDurationSec, List<ParsedMediaLine> segments) {
            this(mediaSequence, targetDurationSec, segments, false, null, null);
        }

        public ParsedPlaylist(
                long mediaSequence,
                double targetDurationSec,
                List<ParsedMediaLine> segments,
                boolean endList) {
            this(mediaSequence, targetDurationSec, segments, endList, null, null);
        }

        public ParsedPlaylist(
                long mediaSequence,
                double targetDurationSec,
                List<ParsedMediaLine> segments,
                boolean endList,
                String keyLine,
                String mapLine) {
            this.mediaSequence = mediaSequence;
            this.targetDurationSec = targetDurationSec;
            this.segments = segments;
            this.endList = endList;
            this.keyLine = keyLine;
            this.mapLine = mapLine;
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
        // Bounded worker pool prevents thread spikes on low-RAM Android TVs
        requestPool = new ThreadPoolExecutor(
                2,
                12,
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(32),
                r -> {
                    Thread t = new Thread(r, "LiveSyncProxyWorker");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        pollerPool = Executors.newScheduledThreadPool(6, r -> {
            Thread t = new Thread(r, "LiveSyncProxyPoll");
            t.setDaemon(true);
            return t;
        });
        acceptThread = new Thread(this::acceptLoop, "LiveSyncProxyAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return serverSocket.getLocalPort();
    }

    public synchronized void stop() {
        running.set(false);
        for (Session s : sessions.values()) {
            cancelSessionPoller(s);
            synchronized (s) {
                s.demuxedAudioSession = null;
                s.demuxedAudioMeta = null;
                s.demuxedVideoStreamInf = null;
            }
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

    public synchronized String registerSession(StreamSource source, boolean audioOnly, double startOffsetSec)
            throws IOException {
        long maxBytes = audioOnly ? MAX_AUDIO_PAYLOAD_BYTES : MAX_VIDEO_PAYLOAD_BYTES;
        return registerSession(
                source,
                audioOnly,
                startOffsetSec,
                new SessionOptions(
                        maxBytes,
                        DohHttpClient.MAX_SEGMENT_BYTES,
                        0,
                        null,
                        false));
    }

    public synchronized String registerSession(
            StreamSource source,
            boolean audioOnly,
            double startOffsetSec,
            SessionOptions options)
            throws IOException {
        int port = start();
        int tok = nextToken.getAndIncrement();
        int maxSegs = audioOnly ? DEFAULT_MAX_AUDIO_WINDOW_SEGMENTS : DEFAULT_MAX_VIDEO_WINDOW_SEGMENTS;
        long maxBytes = options != null && options.maxPayloadBytes > 0L
                ? options.maxPayloadBytes
                : (audioOnly ? MAX_AUDIO_PAYLOAD_BYTES : MAX_VIDEO_PAYLOAD_BYTES);
        int maxSegBytes = options != null && options.maxSegmentBytes > 0
                ? options.maxSegmentBytes
                : DohHttpClient.MAX_SEGMENT_BYTES;
        int maxH = options != null ? options.maxHeight : 0;
        VideoQualityPolicy.DeviceVideoCapabilities caps = options != null ? options.capabilities : null;
        boolean lowBwAudio = options != null && options.preferLowBandwidthForAudio;
        boolean externalOrigin = source == null || !isLoopbackOrigin(source.url);
        Session sess = new Session(
                tok, source, externalOrigin, audioOnly, maxSegs, maxBytes, maxSegBytes, maxH, caps, lowBwAudio);
        sess.initialStartOffsetSec = startOffsetSec;
        sessions.put(tok, sess);

        if (pollerPool != null && !pollerPool.isShutdown()) {
            sess.pollerTask = pollerPool.scheduleWithFixedDelay(
                    () -> safeBackgroundPoll(sess), 1200L, 1800L, TimeUnit.MILLISECONDS);
        }
        return "http://127.0.0.1:" + port + "/session/" + tok + "/playlist.m3u8";
    }

    public boolean updateSessionStartOffsetSec(String proxyUrl, double startOffsetSec) {
        if (!Double.isFinite(startOffsetSec)) {
            return false;
        }
        int tok = extractToken(proxyUrl);
        if (tok < 0) {
            return false;
        }
        Session sess = sessions.get(tok);
        if (sess == null) {
            return false;
        }
        synchronized (sess) {
            sess.initialStartOffsetSec = startOffsetSec;
            Session child = sess.demuxedAudioSession;
            if (child != null) {
                synchronized (child) {
                    child.initialStartOffsetSec = startOffsetSec;
                }
            }
        }
        return true;
    }

    int getActiveSessionCount() {
        return sessions.size();
    }

    public SessionStats getSessionStats(String proxyUrl) {
        int tok = extractToken(proxyUrl);
        if (tok < 0) return null;
        Session sess = sessions.get(tok);
        return getSessionStatsForSession(sess);
    }

    public SessionStats getDemuxedAudioSessionStats(String videoProxyUrl) {
        int tok = extractToken(videoProxyUrl);
        if (tok < 0) return null;
        Session sess = sessions.get(tok);
        if (sess == null) return null;
        Session child;
        synchronized (sess) {
            child = sess.demuxedAudioSession;
        }
        return getSessionStatsForSession(child);
    }

    private static SessionStats getSessionStatsForSession(Session sess) {
        if (sess == null) return null;
        synchronized (sess) {
            return new SessionStats(
                    sess.bySeq.size(),
                    sess.maxWindowSegments,
                    sess.cachedBytes + sess.cachedAssetBytes,
                    sess.lastHttpCode,
                    sess.lastLatencyMs,
                    sess.lastRepackMode,
                    sess.consecutiveErrors);
        }
    }

    public void unregisterSessionByUrl(String proxyUrl) {
        int tok = extractToken(proxyUrl);
        if (tok < 0) return;
        synchronized (this) {
            Session removed = sessions.remove(tok);
            if (removed != null) {
                cancelSessionPoller(removed);
                Session child;
                synchronized (removed) {
                    child = removed.demuxedAudioSession;
                    removed.demuxedAudioSession = null;
                    removed.demuxedAudioMeta = null;
                    removed.demuxedVideoStreamInf = null;
                }
                if (child != null) {
                    sessions.remove(child.token);
                    cancelSessionPoller(child);
                }
            }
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
        ScheduledFuture<?> task = s.pollerTask;
        s.pollerTask = null;
        if (task != null) {
            task.cancel(false);
        }
    }

    private void safeBackgroundPoll(Session sess) {
        synchronized (sess.pollLock) {
            if (!running.get() || !sessions.containsKey(sess.token)) {
                return;
            }
            if (sess.coldPollsInFlight.get() > 0) {
                return;
            }
            long now = System.currentTimeMillis();
            if (now < sess.nextAllowedPollMs) {
                return;
            }
            try {
                refreshUpstreamPlaylist(sess);
                boolean isVod;
                synchronized (sess) {
                    isVod = sess.endList;
                }
                if (!isVod) {
                    prefetchNewestSegments(sess, 1);
                }
                synchronized (sess) {
                    sess.consecutiveErrors = 0;
                    if (sess.endList) {
                        sess.nextAllowedPollMs = Long.MAX_VALUE;
                        cancelSessionPoller(sess);
                    } else {
                        sess.nextAllowedPollMs = 0L;
                    }
                }
            } catch (Throwable ignored) {
                synchronized (sess) {
                    int errs = Math.min(4, sess.consecutiveErrors + 1);
                    sess.consecutiveErrors = errs;
                    long backoffMs = Math.min(6000L, 1800L * (1L << Math.min(2, errs - 1)));
                    sess.nextAllowedPollMs = System.currentTimeMillis() + backoffMs;
                }
            }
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
                try {
                    pool.execute(() -> handleClient(client));
                } catch (RejectedExecutionException rejected) {
                    // RFC 7230 graceful teardown: send 503, half-close output, and briefly
                    // drain the client's request bytes so Winsock/Android TCP delivers FIN
                    // instead of RST before the client reads the 503 status line.
                    writeErrorAndShutdown(client, 503, 4096);
                    closeQuietly(client);
                }
            } catch (IOException ignored) {
                if (!running.get()) break;
            }
        }
    }

    private void handleClient(Socket client) {
        try {
            client.setSoTimeout(20_000);
            BufferedInputStream in = new BufferedInputStream(client.getInputStream(), 2048);
            String reqLine;
            try {
                reqLine = readBoundedAsciiLine(in, MAX_REQUEST_LINE_BYTES, false);
            } catch (LineTooLongException tooLong) {
                writeErrorAndShutdown(client, 414, 16_384);
                return;
            } catch (MalformedLineException malformed) {
                writeErrorAndShutdown(client, 400, 4096);
                return;
            }
            if (reqLine == null) {
                return;
            }
            if (reqLine.isEmpty()) {
                writeErrorAndShutdown(client, 400, 4096);
                return;
            }
            String[] parts = reqLine.split(" ", -1);
            if (parts.length != 3
                    || parts[0].isEmpty()
                    || parts[1].isEmpty()
                    || (!"HTTP/1.1".equals(parts[2]) && !"HTTP/1.0".equals(parts[2]))) {
                writeErrorAndShutdown(client, 400, 4096);
                return;
            }
            int headerCount = 0;
            String rangeHeader = null;
            boolean sawRangeHeader = false;
            while (true) {
                String line;
                try {
                    line = readBoundedAsciiLine(in, MAX_HEADER_LINE_BYTES, true);
                } catch (LineTooLongException tooLong) {
                    writeErrorAndShutdown(client, 431, 16_384);
                    return;
                } catch (MalformedLineException malformed) {
                    writeErrorAndShutdown(client, 400, 4096);
                    return;
                }
                if (line == null || line.isEmpty()) {
                    break;
                }
                if (!isValidHeaderLine(line)) {
                    writeErrorAndShutdown(client, 400, 4096);
                    return;
                }
                if (++headerCount > MAX_HEADER_COUNT) {
                    writeErrorAndShutdown(client, 431, 16_384);
                    return;
                }
                int colon = line.indexOf(':');
                if (colon > 0 && "range".equalsIgnoreCase(line.substring(0, colon))) {
                    if (!sawRangeHeader) {
                        sawRangeHeader = true;
                        rangeHeader = line.substring(colon + 1).trim();
                    } else {
                        // Multiple Range headers are ambiguous; ignore and serve full 200
                        rangeHeader = null;
                    }
                }
            }
            String method = parts[0].toUpperCase(Locale.US);
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                writeStatus(client.getOutputStream(), 405, "text/plain", new byte[0], false, "Allow: GET, HEAD\r\n");
                return;
            }
            boolean isHead = "HEAD".equals(method);
            String path = parts[1];
            int qIdx = path.indexOf('?');
            if (qIdx >= 0) {
                path = path.substring(0, qIdx);
            }
            try {
                routeRequest(path, client.getOutputStream(), isHead, rangeHeader);
            } catch (IOException e) {
                try {
                    writeStatus(client.getOutputStream(), 502, "text/plain",
                            "Upstream unavailable".getBytes(StandardCharsets.UTF_8), isHead);
                } catch (IOException ignored) {
                }
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(client);
        }
    }

    private void routeRequest(String path, OutputStream out, boolean headOnly, String rangeHeader)
            throws IOException {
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
        if ("playlist.m3u8".equals(sub) || "video.m3u8".equals(sub)) {
            boolean isVideoSub = "video.m3u8".equals(sub);
            boolean vodComplete;
            boolean isWarm;
            synchronized (sess) {
                vodComplete = sess.endList && !sess.bySeq.isEmpty();
                isWarm = !sess.bySeq.isEmpty();
            }
            if (!vodComplete) {
                try {
                    if (isWarm) {
                        synchronized (sess.pollLock) {
                            boolean warmVodComplete;
                            synchronized (sess) {
                                warmVodComplete = sess.endList && !sess.bySeq.isEmpty();
                            }
                            if (!warmVodComplete) {
                                refreshUpstreamPlaylist(sess);
                            }
                        }
                    } else {
                        sess.coldPollsInFlight.incrementAndGet();
                        try {
                            refreshUpstreamPlaylist(sess);
                        } finally {
                            sess.coldPollsInFlight.decrementAndGet();
                        }
                    }
                    synchronized (sess) {
                        sess.consecutiveErrors = 0;
                    }
                } catch (IOException e) {
                    synchronized (sess) {
                        sess.consecutiveErrors = Math.min(4, sess.consecutiveErrors + 1);
                    }
                    writeStatus(out, 502, "text/plain", "Upstream unavailable".getBytes(StandardCharsets.UTF_8), headOnly);
                    return;
                }
            }
            String master = !isVideoSub ? buildDemuxedMasterPlaylistIfDemuxed(sess) : null;
            if (master != null) {
                writeStatus(out, 200, "application/vnd.apple.mpegurl",
                        master.getBytes(StandardCharsets.UTF_8), headOnly);
                return;
            }
            if (!sess.formatLocked) {
                prefetchInitialSegments(sess);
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
            String reqExt = dot > 0 ? filePart.substring(dot) : "";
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
            String actualExt = expectedSegmentExtension(seg, sess.segmentExtension, sess.audioMp4Locked);
            // Never serve MPEG-TS bytes inside a .aac/.m4s URI (or vice versa); prompt Media3 to reload playlist
            if (!reqExt.isEmpty() && !reqExt.equalsIgnoreCase(actualExt)) {
                writeStatus(out, 503, "text/plain", new byte[0], headOnly);
                return;
            }
            String contentType = contentTypeForExtension(actualExt);
            writeBytesWithOptionalRange(out, contentType, data, headOnly, rangeHeader);
        } else if (sub.startsWith("asset/")) {
            String idPart = sub.substring("asset/".length());
            int assetId;
            try {
                assetId = Integer.parseInt(idPart);
            } catch (NumberFormatException e) {
                writeStatus(out, 404, "text/plain", new byte[0], headOnly);
                return;
            }
            CachedAsset asset;
            synchronized (sess) {
                asset = sess.assetsById.get(assetId);
                if (asset != null) {
                    // Promote accessed asset to MRU in access-ordered map
                    sess.assetsByUrl.get(buildRangeKey(asset.upstreamUrl, asset.byteRangeOffset, asset.byteRangeLength));
                }
            }
            if (asset == null) {
                writeStatus(out, 404, "text/plain", new byte[0], headOnly);
                return;
            }
            AssetPayload data = ensureAssetBytes(sess, asset);
            if (data == null || data.data == null || data.data.length == 0) {
                writeStatus(out, 502, "text/plain", new byte[0], headOnly);
                return;
            }
            writeBytesWithOptionalRange(out, data.contentType, data.data, headOnly, rangeHeader);
        } else {
            writeStatus(out, 404, "text/plain", new byte[0], headOnly);
        }
    }

    private void refreshUpstreamPlaylist(Session sess) throws IOException {
        long now = System.currentTimeMillis();
        synchronized (sess) {
            if (sess.endList && !sess.bySeq.isEmpty()) {
                return;
            }
            if (!sess.bySeq.isEmpty() && (now - sess.lastPollMs) < 900L) {
                return;
            }
        }

        String fetchTarget;
        boolean resetFromSegmentExpiry = false;
        synchronized (sess) {
            fetchTarget = sess.mediaPlaylistUrl != null ? sess.mediaPlaylistUrl : sess.source.url;
            if (sess.mediaPlaylistUrl == null && !sess.bySeq.isEmpty()) {
                resetFromSegmentExpiry = true;
            }
        }
        long pollStartMs = System.currentTimeMillis();
        DohHttpClient.FetchResult res;
        // Self-heal expired/rotated CDN variant URLs (401/403/404/410 or dead-edge IOException) by re-resolving master once
        boolean selfHealed = resetFromSegmentExpiry;
        try {
            res = fetchUpstream(sess, fetchTarget);
            if (!res.isSuccessful()
                    && isSelfHealStatus(res.code)
                    && fetchTarget != null
                    && !fetchTarget.equals(sess.source.url)) {
                synchronized (sess) {
                    sess.mediaPlaylistUrl = null;
                }
                fetchTarget = sess.source.url;
                res = fetchUpstream(sess, fetchTarget);
                selfHealed = true;
            }
        } catch (IOException e) {
            if (fetchTarget != null && !fetchTarget.equals(sess.source.url)) {
                synchronized (sess) {
                    sess.mediaPlaylistUrl = null;
                }
                fetchTarget = sess.source.url;
                res = fetchUpstream(sess, fetchTarget);
                selfHealed = true;
            } else {
                throw e;
            }
        }
        if (!running.get() || !sessions.containsKey(sess.token)) {
            return;
        }
        synchronized (sess) {
            sess.lastHttpCode = res.code;
            sess.lastLatencyMs = Math.max(1L, System.currentTimeMillis() - pollStartMs);
        }
        if (!res.isSuccessful()) {
            throw new IOException("Playlist HTTP " + res.code);
        }
        String text = res.bodyAsUtf8();
        String baseUrl = !res.finalUrl.isEmpty() ? res.finalUrl : fetchTarget;

        // Handle master playlist variant selection (with nested-master hops and loop guard)
        int masterHops = 0;
        java.util.Set<String> visitedMasters = new java.util.HashSet<>();
        visitedMasters.add(baseUrl);
        while (hasMasterStreamInfLine(text) && masterHops < 3) {
            masterHops++;
            DemuxedAudioChoice demuxedAudio = null;
            String bestVariant = null;
            String selectedStreamInf = null;
            if (sess.audioOnly && sess.preferLowBandwidthForAudio) {
                bestVariant = pickDemuxedAudioUrl(text, baseUrl, null);
            }
            if (bestVariant == null || bestVariant.isEmpty()) {
                VariantChoice vc = pickBestVariantChoice(
                        text, baseUrl, sess.maxHeight, sess.capabilities, sess.preferLowBandwidthForAudio);
                if (vc != null) {
                    bestVariant = vc.url;
                    selectedStreamInf = vc.streamInfLine;
                    // RFC 8216: a variant with AUDIO="<group>" uses the matching #EXT-X-MEDIA URI
                    // rendition even when CODECS lists both video and audio tokens (e.g. hvc1,mp4a).
                    if (!sess.audioOnly && vc.audioGroup != null && !vc.audioGroup.isEmpty()) {
                        demuxedAudio = pickDemuxedAudioChoice(text, baseUrl, vc.audioGroup);
                    }
                }
            }
            if (bestVariant == null || bestVariant.isEmpty()) {
                throw new IOException("No variant found in master playlist");
            }
            if (!visitedMasters.add(bestVariant)) {
                throw new IOException("Master playlist loop detected");
            }
            DohHttpClient.FetchResult mediaRes = fetchUpstream(sess, bestVariant);
            if (!mediaRes.isSuccessful() && sess.preferLowBandwidthForAudio) {
                VariantChoice retryVc = pickBestVariantChoice(
                        text, baseUrl, sess.maxHeight, sess.capabilities, false);
                if (retryVc != null && !retryVc.url.isEmpty() && !retryVc.url.equals(bestVariant)) {
                    bestVariant = retryVc.url;
                    selectedStreamInf = retryVc.streamInfLine;
                    demuxedAudio = (!sess.audioOnly && retryVc.audioGroup != null && !retryVc.audioGroup.isEmpty())
                            ? pickDemuxedAudioChoice(text, baseUrl, retryVc.audioGroup)
                            : null;
                    mediaRes = fetchUpstream(sess, bestVariant);
                }
            }
            if (!running.get() || !sessions.containsKey(sess.token)) {
                return;
            }
            synchronized (sess) {
                sess.lastHttpCode = mediaRes.code;
                sess.lastLatencyMs = Math.max(1L, System.currentTimeMillis() - pollStartMs);
            }
            if (!mediaRes.isSuccessful()) {
                throw new IOException("Variant HTTP " + mediaRes.code);
            }
            String mediaBase = !mediaRes.finalUrl.isEmpty() ? mediaRes.finalUrl : bestVariant;
            baseUrl = mediaBase;
            text = mediaRes.bodyAsUtf8();
            if (!hasMasterStreamInfLine(text)) {
                synchronized (sess) {
                    if (sess.endList && !sess.bySeq.isEmpty()) {
                        return;
                    }
                }
                if (demuxedAudio != null && !demuxedAudio.url.isEmpty()
                        && !demuxedAudio.url.equals(mediaBase)) {
                    ensureDemuxedAudioSession(sess, demuxedAudio, selectedStreamInf);
                } else {
                    clearDemuxedAudioSession(sess);
                }
                synchronized (sess) {
                    if (sess.endList && !sess.bySeq.isEmpty()) {
                        return;
                    }
                    if (selfHealed && !sess.bySeq.isEmpty()) {
                        sess.pendingDiscontinuity = true;
                    }
                    sess.mediaPlaylistUrl = mediaBase;
                }
            }
        }
        if (hasMasterStreamInfLine(text)) {
            throw new IOException("Exceeded max master playlist nesting depth");
        }
        if (masterHops == 0) {
            synchronized (sess) {
                if (sess.endList && !sess.bySeq.isEmpty()) {
                    return;
                }
                if (selfHealed && !sess.bySeq.isEmpty()) {
                    sess.pendingDiscontinuity = true;
                }
                if (!res.finalUrl.isEmpty() && sess.mediaPlaylistUrl == null) {
                    sess.mediaPlaylistUrl = res.finalUrl;
                }
            }
        }

        ParsedPlaylist parsed = parseMediaPlaylist(text, baseUrl);
        if (!running.get() || !sessions.containsKey(sess.token)) {
            return;
        }
        synchronized (sess) {
            if (sess.endList && !sess.bySeq.isEmpty()) {
                return;
            }
            long parsedSeq = Math.max(0L, parsed.mediaSequence);
            if (!selfHealed
                    && !parsed.endList
                    && !sess.bySeq.isEmpty()
                    && sess.lastUpstreamMediaSeq >= 0L
                    && parsedSeq < sess.lastUpstreamMediaSeq) {
                return;
            }
            sess.lastPollMs = System.currentTimeMillis();
            sess.endList = parsed.endList;
            if (sess.endList) {
                cancelSessionPoller(sess);
            }
            if (parsed.targetDurationSec > 0d) {
                sess.targetDurationSec = parsed.targetDurationSec;
            }
            if (parsed.segments.isEmpty()) {
                return;
            }
            if (selfHealed || sess.lastUpstreamMediaSeq < 0L || parsedSeq > sess.lastUpstreamMediaSeq) {
                sess.lastUpstreamMediaSeq = parsedSeq;
            }
            if (sess.baseMediaSequence < 0L) {
                sess.baseMediaSequence = parsedSeq;
                sess.nextAssignSeq = sess.baseMediaSequence;
            }
            for (ParsedMediaLine line : parsed.segments) {
                String segKey = line.cacheKey();
                if (sess.seenUrls.containsKey(segKey)) {
                    continue;
                }
                boolean disc = line.discontinuityBefore || sess.pendingDiscontinuity;
                sess.pendingDiscontinuity = false;
                long seq = sess.nextAssignSeq++;
                CachedSegment seg = new CachedSegment(
                        seq, line.url, segKey, line.byteRangeOffset, line.byteRangeLength,
                        line.durationSec, disc, line.keyLine, line.mapLine, sess.audioOnly);
                sess.seenUrls.put(segKey, Boolean.TRUE);
                sess.byUrl.put(segKey, seg);
                sess.bySeq.put(seq, seg);
            }
            int windowCap = sess.endList ? MAX_VOD_WINDOW_SEGMENTS : sess.maxWindowSegments;
            while (sess.bySeq.size() > windowCap) {
                Iterator<Map.Entry<Long, CachedSegment>> it = sess.bySeq.entrySet().iterator();
                if (!it.hasNext()) break;
                Map.Entry<Long, CachedSegment> oldest = it.next();
                it.remove();
                byte[] oldPayload = oldest.getValue().payload;
                if (oldPayload != null) {
                    sess.cachedBytes = Math.max(0L, sess.cachedBytes - oldPayload.length);
                    oldest.getValue().payload = null;
                }
                sess.byUrl.remove(oldest.getValue().cacheKey);
                sess.baseMediaSequence = oldest.getKey() + 1L;
            }
        }
    }

    private void ensureDemuxedAudioSession(
            Session parent, DemuxedAudioChoice audioChoice, String streamInfLine) {
        // Strict lock order: this -> parent so concurrent stop()/unregisterSessionByUrl() cannot leak child
        synchronized (this) {
            if (!running.get() || !sessions.containsKey(parent.token)) {
                return;
            }
            Session oldChild;
            synchronized (parent) {
                if (parent.endList && !parent.bySeq.isEmpty()) {
                    return;
                }
                Session existing = parent.demuxedAudioSession;
                if (existing != null
                        && audioChoice.url.equals(existing.source.url)
                        && sessions.containsKey(existing.token)) {
                    parent.demuxedAudioMeta = audioChoice;
                    parent.demuxedVideoStreamInf = streamInfLine;
                    return;
                }
                oldChild = existing;
                parent.demuxedAudioSession = null;
                parent.demuxedAudioMeta = null;
                parent.demuxedVideoStreamInf = null;
            }
            if (oldChild != null) {
                sessions.remove(oldChild.token);
                cancelSessionPoller(oldChild);
            }
            StreamSource aSrc = new StreamSource(
                    parent.source.id + "_aud",
                    parent.source.label + " Audio",
                    audioChoice.url,
                    parent.source.referer,
                    parent.source.origin,
                    StreamSource.KIND_HLS,
                    "",
                    0f,
                    parent.source.vietnameseCommentator,
                    parent.source.sourceFamily);
            int tok = nextToken.getAndIncrement();
            Session child = new Session(
                    tok,
                    aSrc,
                    parent.externalOrigin || !isLoopbackOrigin(aSrc.url),
                    true,
                    DEFAULT_MAX_AUDIO_WINDOW_SEGMENTS,
                    MAX_AUDIO_PAYLOAD_BYTES,
                    VideoQualityPolicy.DEFAULT_MAX_SEGMENT_BYTES,
                    0,
                    parent.capabilities,
                    false);
            synchronized (parent) {
                if (parent.endList && !parent.bySeq.isEmpty()) {
                    return;
                }
                child.initialStartOffsetSec = parent.initialStartOffsetSec;
                sessions.put(tok, child);
                if (pollerPool != null && !pollerPool.isShutdown()) {
                    child.pollerTask = pollerPool.scheduleWithFixedDelay(
                            () -> safeBackgroundPoll(child), 1200L, 1800L, TimeUnit.MILLISECONDS);
                }
                parent.demuxedAudioSession = child;
                parent.demuxedAudioMeta = audioChoice;
                parent.demuxedVideoStreamInf = streamInfLine;
            }
        }
    }

    private void clearDemuxedAudioSession(Session parent) {
        synchronized (this) {
            Session child;
            synchronized (parent) {
                if (parent.endList && !parent.bySeq.isEmpty()) {
                    return;
                }
                child = parent.demuxedAudioSession;
                parent.demuxedAudioSession = null;
                parent.demuxedAudioMeta = null;
                parent.demuxedVideoStreamInf = null;
            }
            if (child != null) {
                sessions.remove(child.token);
                cancelSessionPoller(child);
            }
        }
    }

    private DohHttpClient.FetchResult fetchUpstream(Session sess, String url) throws IOException {
        if (sess.externalOrigin) {
            return httpClient.getExternal(url, sess.source.referer, sess.source.origin);
        }
        return httpClient.get(url, sess.source.referer, sess.source.origin);
    }

    private DohHttpClient.FetchResult fetchUpstreamRange(
            Session sess, String url, long rangeOffset, long rangeLength, int maxBytes) throws IOException {
        if (sess.externalOrigin) {
            return httpClient.getRangeExternal(
                    url, sess.source.referer, sess.source.origin, rangeOffset, rangeLength, maxBytes);
        }
        return httpClient.getRange(
                url, sess.source.referer, sess.source.origin, rangeOffset, rangeLength, maxBytes);
    }

    private static boolean isSelfHealStatus(int code) {
        return code == 401 || code == 403 || code == 404 || code == 410;
    }

    static boolean isLoopbackOrigin(String url) {
        String host = HttpStreamPolicy.extractHost(url);
        if (host.isEmpty()) {
            return false;
        }
        return "127.0.0.1".equals(host)
                || "localhost".equals(host)
                || "::1".equals(host)
                || "0:0:0:0:0:0:0:1".equals(host);
    }

    static boolean hasMasterStreamInfLine(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        int len = text.length();
        int i = 0;
        while (i < len) {
            int start = i;
            while (i < len && text.charAt(i) != '\n' && text.charAt(i) != '\r') {
                i++;
            }
            String line = text.substring(start, i).trim();
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                return true;
            }
            while (i < len && (text.charAt(i) == '\n' || text.charAt(i) == '\r')) {
                i++;
            }
        }
        return false;
    }

    private static String buildDemuxedMasterPlaylistIfDemuxed(Session sess) {
        synchronized (sess) {
            if (sess.demuxedAudioSession == null) {
                return null;
            }
            return buildDemuxedMasterPlaylistLocked(sess);
        }
    }

    static String buildDemuxedMasterPlaylist(Session sess) {
        synchronized (sess) {
            return buildDemuxedMasterPlaylistLocked(sess);
        }
    }

    private static String buildDemuxedMasterPlaylistLocked(Session sess) {
        Session child = sess.demuxedAudioSession;
        DemuxedAudioChoice meta = sess.demuxedAudioMeta;
        String rawInf = sess.demuxedVideoStreamInf != null
                ? sess.demuxedVideoStreamInf
                : "#EXT-X-STREAM-INF:BANDWIDTH=8000000";
        int[] audioAttr = findAttrValueRange(rawInf, "AUDIO", true);
        String rawGroupId = audioAttr != null ? rawInf.substring(audioAttr[0], audioAttr[1]) : "audio";
        String groupId = sanitizeQuotedAttrValue(rawGroupId);
        if (groupId.isEmpty()) {
            groupId = "audio";
        }
        String cleanInf = stripStreamInfAttrs(rawInf, child != null, groupId);
        StringBuilder sb = new StringBuilder(256);
        sb.append("#EXTM3U\n");
        sb.append("#EXT-X-VERSION:7\n");
        if (child != null) {
            String name = (meta != null && !meta.name.isEmpty()) ? sanitizeQuotedAttrValue(meta.name) : "Audio";
            if (name.isEmpty()) name = "Audio";
            sb.append("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"").append(groupId)
                    .append("\",NAME=\"").append(name).append('"');
            if (meta != null && !meta.language.isEmpty()) {
                String lang = sanitizeQuotedAttrValue(meta.language);
                if (!lang.isEmpty()) {
                    sb.append(",LANGUAGE=\"").append(lang).append('"');
                }
            }
            if (meta != null && !meta.channels.isEmpty()) {
                String ch = sanitizeQuotedAttrValue(meta.channels);
                if (!ch.isEmpty()) {
                    sb.append(",CHANNELS=\"").append(ch).append('"');
                }
            }
            if (meta != null && !meta.characteristics.isEmpty()) {
                String chr = sanitizeQuotedAttrValue(meta.characteristics);
                if (!chr.isEmpty()) {
                    sb.append(",CHARACTERISTICS=\"").append(chr).append('"');
                }
            }
            sb.append(",DEFAULT=YES,AUTOSELECT=YES,URI=\"/session/")
                    .append(child.token).append("/playlist.m3u8\"\n");
        }
        sb.append(cleanInf).append('\n');
        sb.append("/session/").append(sess.token).append("/video.m3u8\n");
        return sb.toString();
    }

    private static String sanitizeQuotedAttrValue(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String safe = HttpStreamPolicy.sanitizeHeaderValue(raw);
        return safe.replace("\"", "").trim();
    }

    static String stripStreamInfAttrs(String infLine, boolean keepAudio, String fallbackAudioGroup) {
        if (infLine == null || infLine.isEmpty()) {
            return keepAudio
                    ? "#EXT-X-STREAM-INF:BANDWIDTH=8000000,AUDIO=\"" + fallbackAudioGroup + "\""
                    : "#EXT-X-STREAM-INF:BANDWIDTH=8000000";
        }
        int colon = infLine.indexOf(':');
        if (colon < 0) {
            return infLine;
        }
        String prefix = infLine.substring(0, colon + 1);
        String body = infLine.substring(colon + 1);
        StringBuilder kept = new StringBuilder(body.length() + 24);
        int pos = 0;
        int len = body.length();
        while (pos < len) {
            while (pos < len && (body.charAt(pos) == ',' || body.charAt(pos) == ' ' || body.charAt(pos) == '\t')) {
                pos++;
            }
            if (pos >= len) break;
            int itemStart = pos;
            int eq = -1;
            while (pos < len) {
                char c = body.charAt(pos);
                if (c == '=' && eq < 0) {
                    eq = pos;
                } else if (c == ',') {
                    break;
                }
                pos++;
            }
            if (eq > itemStart) {
                String attrName = body.substring(itemStart, eq).trim();
                int valStart = eq + 1;
                int valEnd;
                if (valStart < len && body.charAt(valStart) == '"') {
                    int closeQuote = body.indexOf('"', valStart + 1);
                    if (closeQuote >= 0) {
                        pos = closeQuote + 1;
                        while (pos < len && body.charAt(pos) != ',') {
                            pos++;
                        }
                        valEnd = pos;
                    } else {
                        pos = len;
                        valEnd = len;
                    }
                } else {
                    valEnd = pos;
                }
                String attrVal = body.substring(valStart, valEnd).trim();
                boolean drop = false;
                if ("SUBTITLES".equals(attrName)) {
                    drop = true;
                } else if ("CLOSED-CAPTIONS".equals(attrName)) {
                    drop = !"NONE".equalsIgnoreCase(attrVal);
                } else if ("AUDIO".equals(attrName)) {
                    // Always replace with the sanitized GROUP-ID emitted on #EXT-X-MEDIA
                    drop = true;
                }
                if (!drop) {
                    if (kept.length() > 0) kept.append(',');
                    kept.append(body, itemStart, valEnd);
                }
            }
        }
        if (keepAudio && fallbackAudioGroup != null && !fallbackAudioGroup.isEmpty()) {
            if (kept.length() > 0) kept.append(',');
            kept.append("AUDIO=\"").append(fallbackAudioGroup).append('"');
        }
        return prefix + kept;
    }

    private void prefetchInitialSegments(Session sess) {
        CachedSegment target = null;
        synchronized (sess) {
            if (sess.bySeq.isEmpty()) {
                return;
            }
            List<CachedSegment> all = new ArrayList<>(sess.bySeq.values());
            target = sess.endList ? all.get(0) : all.get(all.size() - 1);
            double startOff = sess.initialStartOffsetSec;
            if (!sess.endList && startOff < 0d && all.size() > 1) {
                double targetFromEnd = -startOff;
                double acc = 0d;
                for (int i = all.size() - 1; i >= 0; i--) {
                    CachedSegment s = all.get(i);
                    acc += s.durationSec > 0d ? s.durationSec : 2.0d;
                    if (acc >= targetFromEnd) {
                        target = s;
                        break;
                    }
                }
            }
        }
        // Prefetch only the single startup segment synchronously so GET /playlist.m3u8 never
        // blocks on 2x 32 MB 4K downloads and never trips ExoPlayer's 18s read timeout.
        if (target != null && target.payload == null) {
            try {
                ensureSegmentBytes(sess, target);
            } catch (Throwable ignored) {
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
        // Coalesce concurrent requests (ExoPlayer + background prefetch) into one upstream fetch
        synchronized (seg.fetchLock) {
            existing = seg.payload;
            if (existing != null) {
                return existing;
            }
            return fetchAndStoreSegmentLocked(sess, seg);
        }
    }

    private byte[] fetchAndStoreSegmentLocked(Session sess, CachedSegment seg) throws IOException {
        DohHttpClient.FetchResult res = null;
        IOException lastErr = null;
        long t0 = System.currentTimeMillis();
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                res = fetchUpstreamRange(
                        sess,
                        seg.upstreamUrl,
                        seg.byteRangeOffset,
                        seg.byteRangeLength,
                        sess.maxSegmentBytes);
                synchronized (sess) {
                    sess.lastHttpCode = res.code;
                    sess.lastLatencyMs = Math.max(1L, System.currentTimeMillis() - t0);
                }
                if (res.isSuccessful()) {
                    lastErr = null;
                    break;
                }
                lastErr = new IOException("Segment HTTP " + res.code);
                if (isSelfHealStatus(res.code)) {
                    // Invalidate cached variant so the next playlist poll self-heals from master
                    synchronized (sess) {
                        sess.mediaPlaylistUrl = null;
                        sess.lastPollMs = 0L;
                    }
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
        String segExt = null;
        String fmp4Ext = detectFmp4Extension(seg.mapLine, seg.upstreamUrl, res.contentType, sess.audioOnly);
        if (fmp4Ext == null && isFmp4BoxHeader(raw)) {
            fmp4Ext = sess.audioOnly ? ".m4a" : ".m4s";
        }
        if (fmp4Ext != null) {
            // Preserve fMP4/CMAF segments untouched; never feed them into the MPEG-TS repackager
            segExt = fmp4Ext;
            synchronized (sess) {
                if (sess.audioOnly && ".m4a".equals(fmp4Ext) && ".mp4".equals(seg.fmp4Extension)) {
                    sess.audioMp4Locked = true;
                }
                if (!sess.formatLocked) {
                    sess.segmentExtension = fmp4Ext;
                    sess.lastRepackMode = sess.audioOnly ? "FMP4_PASS" : "PASS";
                    sess.formatLocked = true;
                }
                if (".aac".equals(sess.segmentExtension)) {
                    seg.discontinuityBefore = true;
                }
            }
        } else if (sess.audioOnly && !isEncryptedKeyLine(seg.keyLine)) {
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
                    if (rep.format == TsAudioRepackager.OutputFormat.AAC_PACKED) {
                        if (".aac".equals(sess.segmentExtension)) {
                            outData = rep.data;
                            outFmt = rep.format;
                            segExt = ".aac";
                        } else {
                            // Session locked to .ts: serve original valid TS bytes
                            segExt = ".ts";
                        }
                    } else {
                        outData = rep.data;
                        outFmt = rep.format;
                        segExt = ".ts";
                        if (".aac".equals(sess.segmentExtension)) {
                            seg.discontinuityBefore = true;
                        }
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
            if (segExt == null) {
                segExt = ".ts";
                if (".aac".equals(sess.segmentExtension)) {
                    seg.discontinuityBefore = true;
                }
            }
            if (seg.payload == null && outData != null && sess.bySeq.containsKey(seg.localSeq)) {
                // Evict older cached bytes BEFORE adding outData to keep peak heap bounded on 4K
                evictExcessPayloadBytesLocked(sess, seg.localSeq, outData.length);
                seg.extension = segExt;
                seg.audioFormat = outFmt;
                seg.payload = outData;
                sess.cachedBytes += outData.length;
            }
        }
        return outData;
    }

    private static void evictExcessPayloadBytesLocked(Session sess, long keepSeq, long incomingBytes) {
        long targetMax = Math.max(0L, sess.maxPayloadBytes - incomingBytes);
        if (sess.cachedBytes <= targetMax) {
            return;
        }
        for (CachedSegment s : sess.bySeq.values()) {
            if (sess.cachedBytes <= targetMax) {
                break;
            }
            if (s.localSeq != keepSeq && s.payload != null) {
                sess.cachedBytes = Math.max(0L, sess.cachedBytes - s.payload.length);
                s.payload = null;
            }
        }
    }

    private AssetPayload ensureAssetBytes(Session sess, CachedAsset asset) throws IOException {
        AssetPayload existing = asset.cachedPayload;
        if (existing != null) {
            return existing;
        }
        // Coalesce concurrent requests for the same #EXT-X-MAP / #EXT-X-KEY asset into one upstream fetch
        synchronized (asset.fetchLock) {
            existing = asset.cachedPayload;
            if (existing != null) {
                return existing;
            }
            return fetchAndStoreAssetLocked(sess, asset);
        }
    }

    private AssetPayload fetchAndStoreAssetLocked(Session sess, CachedAsset asset) throws IOException {
        DohHttpClient.FetchResult res = null;
        IOException lastErr = null;
        long t0 = System.currentTimeMillis();
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                res = fetchUpstreamRange(
                        sess,
                        asset.upstreamUrl,
                        asset.byteRangeOffset,
                        asset.byteRangeLength,
                        (int) MAX_ASSET_PAYLOAD_BYTES);
                synchronized (sess) {
                    sess.lastHttpCode = res.code;
                    sess.lastLatencyMs = Math.max(1L, System.currentTimeMillis() - t0);
                }
                if (res.isSuccessful()) {
                    lastErr = null;
                    break;
                }
                lastErr = new IOException("Asset HTTP " + res.code);
                if (isSelfHealStatus(res.code)) {
                    synchronized (sess) {
                        sess.mediaPlaylistUrl = null;
                        sess.lastPollMs = 0L;
                    }
                    break;
                }
            } catch (IOException e) {
                lastErr = e;
                String msg = e.getMessage();
                if (msg != null && msg.contains("exceeds max size")) {
                    break;
                }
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
            throw lastErr != null ? lastErr : new IOException("Asset fetch failed");
        }
        byte[] raw = res.body;
        if (raw == null || raw.length == 0 || raw.length > MAX_ASSET_PAYLOAD_BYTES) {
            return null;
        }
        String safeCt = HttpStreamPolicy.sanitizeHeaderValue(res.contentType);
        if (safeCt.isEmpty()) {
            safeCt = "application/octet-stream";
        }
        AssetPayload stored = new AssetPayload(raw, safeCt);
        synchronized (sess) {
            if (asset.cachedPayload == null && sess.assetsById.get(asset.id) == asset) {
                asset.cachedPayload = stored;
                sess.assetsByUrl.get(buildRangeKey(asset.upstreamUrl, asset.byteRangeOffset, asset.byteRangeLength));
                sess.cachedAssetBytes += raw.length;
                evictExcessAssetBytesLocked(sess, asset.id);
            }
        }
        return stored;
    }

    private static void evictExcessAssetBytesLocked(Session sess, int keepId) {
        if (sess.cachedAssetBytes <= MAX_SESSION_ASSET_TOTAL_BYTES) {
            return;
        }
        for (CachedAsset a : sess.assetsByUrl.values()) {
            if (sess.cachedAssetBytes <= MAX_SESSION_ASSET_TOTAL_BYTES) {
                break;
            }
            AssetPayload existing = a.cachedPayload;
            if (a.id != keepId && existing != null) {
                sess.cachedAssetBytes = Math.max(0L, sess.cachedAssetBytes - existing.data.length);
                a.cachedPayload = null;
            }
        }
    }

    private static int registerAssetLocked(Session sess, String upstreamUrl, long brOffset, long brLength) {
        String key = buildRangeKey(upstreamUrl, brOffset, brLength);
        CachedAsset existing = sess.assetsByUrl.get(key);
        if (existing != null) {
            return existing.id;
        }
        int id = sess.nextAssetId++;
        CachedAsset asset = new CachedAsset(id, upstreamUrl, brOffset, brLength);
        sess.assetsByUrl.put(key, asset);
        sess.assetsById.put(id, asset);
        while (sess.assetsByUrl.size() > MAX_SESSION_ASSETS) {
            Iterator<Map.Entry<String, CachedAsset>> it = sess.assetsByUrl.entrySet().iterator();
            if (!it.hasNext()) break;
            CachedAsset eldest = it.next().getValue();
            if (eldest.id == id) break;
            it.remove();
            sess.assetsById.remove(eldest.id);
            AssetPayload oldPayload = eldest.cachedPayload;
            if (oldPayload != null) {
                sess.cachedAssetBytes = Math.max(0L, sess.cachedAssetBytes - oldPayload.data.length);
                eldest.cachedPayload = null;
            }
        }
        return id;
    }

    private static String rewriteTagToProxyAssetLocked(Session sess, String tagLine, boolean isKeyTag) {
        if (tagLine == null || tagLine.isEmpty()) {
            return tagLine;
        }
        if (isKeyTag && !isEncryptedKeyLine(tagLine)) {
            return tagLine;
        }
        int[] range = findTagUriRange(tagLine);
        if (range == null) {
            return tagLine;
        }
        String rawUri = tagLine.substring(range[0], range[1]);
        if (!HttpStreamPolicy.isHttpOrHttpsUrl(rawUri)) {
            return tagLine;
        }
        long brOffset = -1L;
        long brLength = -1L;
        if (!isKeyTag) {
            int[] brRange = findAttrValueRange(tagLine, "BYTERANGE", true);
            if (brRange != null) {
                long[] parsedBr = parseByteRangeSpec(tagLine.substring(brRange[0], brRange[1]), 0L);
                if (parsedBr != null) {
                    brLength = parsedBr[0];
                    brOffset = parsedBr[1];
                }
            }
        }
        int assetId = registerAssetLocked(sess, rawUri, brOffset, brLength);
        String rewritten = tagLine.substring(0, range[0])
                + "/session/" + sess.token + "/asset/" + assetId
                + tagLine.substring(range[1]);
        if (brLength > 0L && brOffset >= 0L) {
            // Proxy /asset/{id} returns only the sliced init bytes starting at offset 0
            rewritten = rebaseByteRangeToZero(rewritten, brLength);
        }
        return rewritten;
    }

    static int[] findTagUriRange(String tagLine) {
        return findAttrValueRange(tagLine, "URI", true);
    }

    private static int[] findAttrValueRange(String tagLine, String attrName, boolean requireQuoted) {
        if (tagLine == null || tagLine.isEmpty() || attrName == null || attrName.isEmpty()) {
            return null;
        }
        int len = tagLine.length();
        int colon = tagLine.indexOf(':');
        int pos = colon >= 0 ? colon + 1 : 0;
        while (pos < len) {
            while (pos < len) {
                char c = tagLine.charAt(pos);
                if (c != ',' && c != ' ' && c != '\t') {
                    break;
                }
                pos++;
            }
            int nameStart = pos;
            while (pos < len) {
                char c = tagLine.charAt(pos);
                if (c == '=' || c == ',') {
                    break;
                }
                pos++;
            }
            if (pos >= len || tagLine.charAt(pos) != '=') {
                pos++;
                continue;
            }
            String name = tagLine.substring(nameStart, pos).trim();
            pos++;
            int valStart;
            int valEnd;
            boolean quoted = pos < len && tagLine.charAt(pos) == '"';
            if (quoted) {
                valStart = pos + 1;
                valEnd = tagLine.indexOf('"', valStart);
                if (valEnd < 0) {
                    return null;
                }
                pos = valEnd + 1;
                while (pos < len && tagLine.charAt(pos) != ',') {
                    pos++;
                }
            } else {
                valStart = pos;
                while (pos < len && tagLine.charAt(pos) != ',') {
                    pos++;
                }
                valEnd = pos;
                while (valEnd > valStart
                        && (tagLine.charAt(valEnd - 1) == ' ' || tagLine.charAt(valEnd - 1) == '\t')) {
                    valEnd--;
                }
            }
            if (name.equals(attrName)) {
                if (requireQuoted && !quoted) {
                    return null;
                }
                return valEnd > valStart ? new int[] {valStart, valEnd} : null;
            }
        }
        return null;
    }

    private static String expectedSegmentExtension(
            CachedSegment seg, String sessionExt, boolean audioMp4Locked) {
        if (seg.extension != null) {
            return seg.extension;
        }
        if (audioMp4Locked && ".mp4".equals(seg.fmp4Extension)) {
            return ".m4a";
        }
        if (seg.fmp4Extension != null) {
            return seg.fmp4Extension;
        }
        if (isEncryptedKeyLine(seg.keyLine)) {
            if (".m4s".equals(sessionExt) || ".mp4".equals(sessionExt) || ".m4a".equals(sessionExt)) {
                return sessionExt;
            }
            return ".ts";
        }
        return sessionExt;
    }

    public static String buildSlidingPlaylist(Session sess) {
        List<CachedSegment> snapshot;
        List<String> rewrittenKeys;
        List<String> rewrittenMaps;
        long mediaSeq;
        int targetDur;
        String ext;
        boolean audioMp4Locked;
        double startOffset;
        int token;
        boolean endList;
        synchronized (sess) {
            if (sess.bySeq.isEmpty()) {
                return "";
            }
            snapshot = new ArrayList<>(sess.bySeq.values());
            rewrittenKeys = new ArrayList<>(snapshot.size());
            rewrittenMaps = new ArrayList<>(snapshot.size());
            mediaSeq = sess.baseMediaSequence >= 0L ? sess.baseMediaSequence : snapshot.get(0).localSeq;
            double maxD = sess.targetDurationSec;
            for (CachedSegment seg : snapshot) {
                if (seg.durationSec > maxD) {
                    maxD = seg.durationSec;
                }
                rewrittenKeys.add(rewriteTagToProxyAssetLocked(sess, seg.keyLine, true));
                rewrittenMaps.add(rewriteTagToProxyAssetLocked(sess, seg.mapLine, false));
            }
            targetDur = Math.max(1, (int) Math.ceil(maxD));
            ext = sess.segmentExtension;
            audioMp4Locked = sess.audioMp4Locked;
            startOffset = sess.initialStartOffsetSec;
            token = sess.token;
            endList = sess.endList;
        }

        double totalDur = 0d;
        boolean hasMap = false;
        for (int i = 0; i < snapshot.size(); i++) {
            CachedSegment seg = snapshot.get(i);
            totalDur += seg.durationSec;
            String segMap = rewrittenMaps.get(i);
            if (segMap != null && !segMap.isEmpty()) {
                hasMap = true;
            }
        }
        // Clamp start offset safely within available sliding duration
        double safeStart = startOffset;
        if (safeStart < 0 && -safeStart >= totalDur && totalDur > 2.0d) {
            safeStart = -(totalDur - 1.5d);
        }

        StringBuilder sb = new StringBuilder(snapshot.size() * 64 + 192);
        sb.append("#EXTM3U\n");
        sb.append("#EXT-X-VERSION:").append(hasMap ? 7 : 3).append('\n');
        sb.append("#EXT-X-TARGETDURATION:").append(targetDur).append('\n');
        sb.append("#EXT-X-MEDIA-SEQUENCE:").append(mediaSeq).append('\n');
        if (!endList && totalDur > 2.5d) {
            sb.append("#EXT-X-START:TIME-OFFSET=")
                    .append(String.format(Locale.US, "%.1f", safeStart))
                    .append(",PRECISE=YES\n");
        }
        String lastKeyLine = null;
        String lastMapLine = null;
        String lastExt = null;
        for (int i = 0; i < snapshot.size(); i++) {
            CachedSegment seg = snapshot.get(i);
            String segExt = expectedSegmentExtension(seg, ext, audioMp4Locked);
            if (seg.discontinuityBefore || (lastExt != null && !lastExt.equals(segExt))) {
                sb.append("#EXT-X-DISCONTINUITY\n");
            }
            lastExt = segExt;
            String segKey = rewrittenKeys.get(i);
            if (segKey != null && !segKey.isEmpty()) {
                if (!segKey.equals(lastKeyLine)) {
                    sb.append(segKey).append('\n');
                    lastKeyLine = segKey;
                }
            } else if (lastKeyLine != null) {
                // RFC 8216: explicitly terminate active encryption when unencrypted segments follow
                sb.append("#EXT-X-KEY:METHOD=NONE\n");
                lastKeyLine = null;
            }
            String segMap = rewrittenMaps.get(i);
            if (segMap != null && !segMap.isEmpty() && !segMap.equals(lastMapLine)) {
                sb.append(segMap).append('\n');
                lastMapLine = segMap;
            }
            sb.append("#EXTINF:")
                    .append(String.format(Locale.US, "%.3f", seg.durationSec > 0d ? seg.durationSec : 2.0d))
                    .append(",\n");
            sb.append("/session/").append(token).append("/seg/")
                    .append(seg.localSeq).append(segExt).append('\n');
        }
        if (endList) {
            sb.append("#EXT-X-ENDLIST\n");
        }
        return sb.toString();
    }

    static boolean isEncryptedKeyLine(String keyLine) {
        int[] methodRange = findAttrValueRange(keyLine, "METHOD", false);
        if (methodRange == null) {
            return false;
        }
        String method = keyLine.substring(methodRange[0], methodRange[1]).trim();
        return !method.isEmpty() && !"NONE".equalsIgnoreCase(method);
    }

    static String detectFmp4Extension(String mapLine, String upstreamUrl, String contentType) {
        return detectFmp4Extension(mapLine, upstreamUrl, contentType, false);
    }

    static String detectFmp4Extension(
            String mapLine, String upstreamUrl, String contentType, boolean audioOnly) {
        if (contentType != null && !contentType.isEmpty()) {
            String ct = contentType.toLowerCase(Locale.US);
            if (ct.contains("audio/mp4") || ct.contains("audio/x-m4a")) return ".m4a";
        }
        if (upstreamUrl != null && !upstreamUrl.isEmpty()) {
            String path = upstreamUrl;
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            int h = path.indexOf('#');
            if (h >= 0) path = path.substring(0, h);
            String low = path.toLowerCase(Locale.US);
            if (low.endsWith(".m4a") || low.endsWith(".cmfa")) return ".m4a";
            if (low.endsWith(".mp4")) return ".mp4";
            if (low.endsWith(".m4s") || low.endsWith(".cmfv")) return ".m4s";
        }
        if (contentType != null && !contentType.isEmpty()) {
            String ct = contentType.toLowerCase(Locale.US);
            if (ct.contains("iso.segment")) return ".m4s";
            if (ct.contains("video/mp4")) return ".mp4";
        }
        if (mapLine != null && !mapLine.isEmpty()) {
            return audioOnly ? ".m4a" : ".m4s";
        }
        return null;
    }

    static boolean isFmp4BoxHeader(byte[] raw) {
        if (raw == null || raw.length < 8) {
            return false;
        }
        int b4 = raw[4] & 0xFF;
        int b5 = raw[5] & 0xFF;
        int b6 = raw[6] & 0xFF;
        int b7 = raw[7] & 0xFF;
        return (b4 == 'f' && b5 == 't' && b6 == 'y' && b7 == 'p')
                || (b4 == 's' && b5 == 't' && b6 == 'y' && b7 == 'p')
                || (b4 == 'm' && b5 == 'o' && b6 == 'o' && b7 == 'f')
                || (b4 == 's' && b5 == 'i' && b6 == 'd' && b7 == 'x');
    }

    // Keep .m4s as video/iso.segment even on audioOnly sessions (may wrap muxed A/V; Media3 1.4.1
    // FileTypes.inferFileTypeFromUri resolves .m4* URIs to MP4 regardless of Content-Type).
    static String contentTypeForExtension(String ext) {
        if (".aac".equalsIgnoreCase(ext)) return "audio/aac";
        if (".m4s".equalsIgnoreCase(ext)) return "video/iso.segment";
        if (".mp4".equalsIgnoreCase(ext)) return "video/mp4";
        if (".m4a".equalsIgnoreCase(ext)) return "audio/mp4";
        return "video/mp2t";
    }

    private static final class VariantChoice {
        final String url;
        final String streamInfLine;
        final String codecs;
        final String audioGroup;

        VariantChoice(String url, String streamInfLine, String codecs, String audioGroup) {
            this.url = url;
            this.streamInfLine = streamInfLine;
            this.codecs = codecs != null ? codecs : "";
            this.audioGroup = audioGroup != null ? audioGroup : "";
        }
    }

    static final class DemuxedAudioChoice {
        final String url;
        final String name;
        final String language;
        final String channels;
        final String characteristics;

        DemuxedAudioChoice(
                String url, String name, String language, String channels, String characteristics) {
            this.url = url != null ? url : "";
            this.name = name != null ? name : "";
            this.language = language != null ? language : "";
            this.channels = channels != null ? channels : "";
            this.characteristics = characteristics != null ? characteristics : "";
        }
    }

    static String pickDemuxedAudioUrl(String masterText, String baseUrl, String preferredGroupId) {
        DemuxedAudioChoice choice = pickDemuxedAudioChoice(masterText, baseUrl, preferredGroupId);
        return choice != null ? choice.url : null;
    }

    static DemuxedAudioChoice pickDemuxedAudioChoice(
            String masterText, String baseUrl, String preferredGroupId) {
        if (masterText == null || masterText.isEmpty()) {
            return null;
        }
        String[] lines = masterText.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        DemuxedAudioChoice best = null;
        int bestScore = -1;
        for (String raw : lines) {
            String line = raw.trim();
            if (!line.startsWith("#EXT-X-MEDIA:")) continue;
            String type = parseAttrString(line, "TYPE");
            if (!"AUDIO".equalsIgnoreCase(type)) continue;
            String group = parseAttrString(line, "GROUP-ID");
            if (preferredGroupId != null && !preferredGroupId.isEmpty()
                    && !preferredGroupId.equals(group)) {
                continue;
            }
            int[] uriRange = findTagUriRange(line);
            if (uriRange == null) continue;
            String rawUri = line.substring(uriRange[0], uriRange[1]);
            String abs = resolveRelativeUrl(baseUrl, rawUri);
            if (abs.isEmpty()) continue;
            int score = 0;
            if ("YES".equalsIgnoreCase(parseAttrString(line, "DEFAULT"))) score += 4;
            if ("YES".equalsIgnoreCase(parseAttrString(line, "AUTOSELECT"))) score += 2;
            String lang = parseAttrString(line, "LANGUAGE");
            if (lang.toLowerCase(Locale.ROOT).startsWith("vi")) score += 8;
            if (score > bestScore) {
                bestScore = score;
                best = new DemuxedAudioChoice(
                        abs,
                        parseAttrString(line, "NAME"),
                        lang,
                        parseAttrString(line, "CHANNELS"),
                        parseAttrString(line, "CHARACTERISTICS"));
            }
        }
        return best;
    }

    private static boolean hasAudioCodecToken(String codecsAttr) {
        if (codecsAttr == null || codecsAttr.isEmpty()) {
            return false;
        }
        String low = codecsAttr.toLowerCase(Locale.ROOT);
        for (String tok : low.split("[,\\s\"]+")) {
            if (tok.startsWith("mp4a") || tok.startsWith("ac-3") || tok.startsWith("ec-3")
                    || tok.startsWith("opus") || tok.startsWith("flac") || tok.startsWith("mp3")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAudioOnlyCodecString(String codecsAttr) {
        if (codecsAttr == null || codecsAttr.trim().isEmpty()) {
            return false;
        }
        String low = codecsAttr.toLowerCase(Locale.ROOT);
        boolean sawAudio = false;
        for (String tok : low.split("[,\\s\"]+")) {
            if (tok.isEmpty()) continue;
            if (tok.startsWith("avc1") || tok.startsWith("avc3")
                    || tok.startsWith("hvc1") || tok.startsWith("hev1")
                    || tok.startsWith("dvh1") || tok.startsWith("dvhe")
                    || tok.startsWith("av01") || tok.startsWith("vp09") || tok.startsWith("vp9")
                    || tok.startsWith("vp08") || tok.startsWith("vp8")) {
                return false;
            }
            if (tok.startsWith("mp4a") || tok.startsWith("ac-3") || tok.startsWith("ec-3")
                    || tok.startsWith("opus") || tok.startsWith("flac") || tok.startsWith("mp3")) {
                sawAudio = true;
            }
        }
        return sawAudio;
    }

    public static String pickBestVariantUrl(String masterText, String baseUrl) {
        return pickBestVariantUrl(masterText, baseUrl, 0, null, false);
    }

    /**
     * Hardware-aware HLS master playlist variant selector supporting 4K UHD (2160p), HDR,
     * 50/60fps tie-breaking, codec filtering, optional height capping, and low-bandwidth audio
     * mode (saves 10-30 Mbps when used purely for independent commentary).
     */
    public static String pickBestVariantUrl(
            String masterText,
            String baseUrl,
            int maxHeight,
            VideoQualityPolicy.DeviceVideoCapabilities caps,
            boolean preferLowBandwidthForAudio) {
        VariantChoice choice = pickBestVariantChoice(
                masterText, baseUrl, maxHeight, caps, preferLowBandwidthForAudio);
        return choice != null ? choice.url : null;
    }

    private static VariantChoice pickBestVariantChoice(
            String masterText,
            String baseUrl,
            int maxHeight,
            VideoQualityPolicy.DeviceVideoCapabilities caps,
            boolean preferLowBandwidthForAudio) {
        if (masterText == null || masterText.isEmpty()) {
            return null;
        }
        String[] lines = masterText.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        VariantChoice bestCap = null;
        int bestCapRank = Integer.MIN_VALUE;
        int bestCapCodecTier = -1;
        long bestCapPixels = -1L;
        float bestCapFps = -1f;
        int bestCapHdr = Integer.MIN_VALUE;
        int bestCapAudio = -1;
        long bestCapBw = preferLowBandwidthForAudio ? Long.MAX_VALUE : -1L;

        VariantChoice bestFallback = null;
        long bestFbPixels = -1L;
        float bestFbFps = -1f;
        long bestFbBw = preferLowBandwidthForAudio ? Long.MAX_VALUE : -1L;

        long pendingBw = 0L;
        long pendingPixels = 0L;
        int pendingHeight = 0;
        float pendingFps = 0f;
        String pendingCodecs = "";
        String pendingVideoRange = "";
        String pendingAudioGroup = "";
        String pendingStreamInf = "";
        boolean waitingUri = false;

        int effectiveMaxH = maxHeight > 0 ? maxHeight : 0;

        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-STREAM-INF:") && !line.startsWith("#EXT-X-I-FRAME-STREAM-INF:")) {
                pendingStreamInf = line;
                pendingBw = parseAttrLong(line, "BANDWIDTH");
                if (pendingBw <= 0L) {
                    pendingBw = parseAttrLong(line, "AVERAGE-BANDWIDTH");
                }
                int[] dims = parseResolutionDims(line);
                pendingHeight = dims != null ? dims[1] : 0;
                pendingPixels = dims != null ? ((long) dims[0] * (long) dims[1]) : 0L;
                pendingFps = parseAttrFloat(line, "FRAME-RATE");
                pendingCodecs = parseAttrString(line, "CODECS");
                pendingVideoRange = parseAttrString(line, "VIDEO-RANGE");
                pendingAudioGroup = parseAttrString(line, "AUDIO");
                waitingUri = true;
            } else if (!line.startsWith("#") && waitingUri) {
                waitingUri = false;
                String abs = resolveRelativeUrl(baseUrl, line);
                int hdrScore = isHdrRange(pendingVideoRange) ? 1 : 0;

                if (preferLowBandwidthForAudio) {
                    long effBw = pendingBw > 0L ? pendingBw : Long.MAX_VALUE - 1L;
                    // Reward genuine known-bandwidth AAC streams without penalizing 32-48 kbps HE-AAC
                    int audioRank = (hasAudioCodecToken(pendingCodecs) ? 2 : 0)
                            + (pendingBw > 0L ? 1 : 0);
                    if (bestCap == null
                            || audioRank > bestCapRank
                            || (audioRank == bestCapRank && effBw < bestCapBw)) {
                        bestCap = new VariantChoice(abs, pendingStreamInf, pendingCodecs, pendingAudioGroup);
                        bestCapRank = audioRank;
                        bestCapBw = effBw;
                    }
                    if (bestFallback == null || effBw < bestFbBw) {
                        bestFallback = new VariantChoice(abs, pendingStreamInf, pendingCodecs, pendingAudioGroup);
                        bestFbBw = effBw;
                    }
                    continue;
                }

                // Never pick an audio-only variant when selecting a video stream
                if (pendingPixels <= 0L && isAudioOnlyCodecString(pendingCodecs)) {
                    continue;
                }

                // Fallback candidate ignores caps in case every variant exceeds device/user cap
                boolean fbBetter;
                if (bestFallback == null) {
                    fbBetter = true;
                } else if (effectiveMaxH > 0) {
                    boolean candHasRes = pendingPixels > 0L;
                    boolean bestHasRes = bestFbPixels > 0L;
                    if (candHasRes != bestHasRes) {
                        fbBetter = candHasRes;
                    } else {
                        fbBetter = pendingPixels < bestFbPixels
                                || (pendingPixels == bestFbPixels && pendingBw > bestFbBw);
                    }
                } else {
                    fbBetter = pendingPixels > bestFbPixels
                            || (pendingPixels == bestFbPixels && pendingFps > bestFbFps + 1f)
                            || (pendingPixels == bestFbPixels
                                    && Math.abs(pendingFps - bestFbFps) <= 1f
                                    && pendingBw > bestFbBw);
                }
                if (fbBetter) {
                    bestFallback = new VariantChoice(abs, pendingStreamInf, pendingCodecs, pendingAudioGroup);
                    bestFbPixels = pendingPixels;
                    bestFbFps = pendingFps;
                    bestFbBw = pendingBw;
                }

                boolean heightAllowed = effectiveMaxH <= 0 || pendingHeight <= 0 || pendingHeight <= effectiveMaxH;
                boolean isDv = VideoQualityPolicy.isDolbyVisionCodecToken(pendingCodecs);
                boolean codecAllowed = true;
                if (caps != null) {
                    if (isDv && !caps.supportsDolbyVision) {
                        codecAllowed = false;
                    } else if (pendingHeight >= 1800) {
                        codecAllowed = caps.supports4kCodecToken(pendingCodecs);
                    }
                }
                boolean hdrAllowed = caps == null
                        || hdrScore == 0
                        || caps.supportsHdr
                        || (caps.supportsDolbyVision && isDv);
                if (!heightAllowed || !codecAllowed) {
                    continue;
                }
                int candidateHdr;
                if (isDv && caps != null && caps.supportsDolbyVision) {
                    candidateHdr = 2;
                } else if (hdrScore > 0) {
                    candidateHdr = hdrAllowed ? 1 : -1;
                } else {
                    candidateHdr = 0;
                }
                // Demote > 1080p tiers (e.g. 2560x1440 AV1) whose codec is unverified at 4K below
                // <= 1080p tiers, while keeping them selectable if no <= 1080p tier exists. True 4K
                // (>= 1800p) remains hard-gated above, and DV stays hard-blocked at all heights.
                int candidateCodecTier = (caps == null || pendingHeight <= 1080
                        || caps.supports4kCodecToken(pendingCodecs)) ? 1 : 0;
                int candidateAudio = (caps == null || caps.supportsAudioCodecToken(pendingCodecs)) ? 1 : 0;
                int fpsBucket = pendingFps >= 48f ? 1 : 0;
                int bestFpsBucket = bestCapFps >= 48f ? 1 : 0;
                boolean better = bestCap == null
                        || candidateCodecTier > bestCapCodecTier
                        || (candidateCodecTier == bestCapCodecTier && pendingPixels > bestCapPixels)
                        || (candidateCodecTier == bestCapCodecTier
                                && pendingPixels == bestCapPixels
                                && fpsBucket > bestFpsBucket)
                        || (candidateCodecTier == bestCapCodecTier
                                && pendingPixels == bestCapPixels
                                && fpsBucket == bestFpsBucket
                                && candidateHdr > bestCapHdr)
                        || (candidateCodecTier == bestCapCodecTier
                                && pendingPixels == bestCapPixels
                                && fpsBucket == bestFpsBucket
                                && candidateHdr == bestCapHdr
                                && candidateAudio > bestCapAudio)
                        || (candidateCodecTier == bestCapCodecTier
                                && pendingPixels == bestCapPixels
                                && fpsBucket == bestFpsBucket
                                && candidateHdr == bestCapHdr
                                && candidateAudio == bestCapAudio
                                && pendingBw > bestCapBw);
                if (better) {
                    bestCap = new VariantChoice(abs, pendingStreamInf, pendingCodecs, pendingAudioGroup);
                    bestCapCodecTier = candidateCodecTier;
                    bestCapPixels = pendingPixels;
                    bestCapFps = pendingFps;
                    bestCapHdr = candidateHdr;
                    bestCapAudio = candidateAudio;
                    bestCapBw = pendingBw;
                }
            }
        }
        return bestCap != null ? bestCap : bestFallback;
    }

    private static boolean isHdrRange(String videoRange) {
        if (videoRange == null || videoRange.isEmpty()) return false;
        String up = videoRange.toUpperCase(Locale.ROOT);
        return "PQ".equals(up) || "HLG".equals(up);
    }

    private static String parseAttrString(String line, String attr) {
        int[] range = findAttrValueRange(line, attr, false);
        return range != null ? line.substring(range[0], range[1]).trim() : "";
    }

    private static float parseAttrFloat(String line, String attr) {
        int[] range = findAttrValueRange(line, attr, false);
        if (range == null) return 0f;
        try {
            return Float.parseFloat(line.substring(range[0], range[1]).trim());
        } catch (NumberFormatException ignored) {
            return 0f;
        }
    }

    public static ParsedPlaylist parseMediaPlaylist(String playlistText, String baseUrl) {
        String[] lines = playlistText.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        long seq = 0L;
        double targetDur = 3.0d;
        double pendingDur = 2.0d;
        boolean expectSeg = false;
        boolean pendingDisc = false;
        boolean endList = false;
        String keyLine = null;
        String mapLine = null;
        long pendingBrOffset = -1L;
        long pendingBrLength = -1L;
        Map<String, Long> nextImplicitOffsetByUrl = new HashMap<>();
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
            } else if (line.startsWith("#EXT-X-KEY:")) {
                keyLine = resolveTagUri(line, baseUrl);
            } else if (line.startsWith("#EXT-X-MAP:")) {
                mapLine = resolveTagUri(line, baseUrl);
            } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                String spec = line.substring("#EXT-X-BYTERANGE:".length()).trim();
                long[] br = parseByteRangeSpec(spec, -1L);
                if (br != null) {
                    pendingBrLength = br[0];
                    pendingBrOffset = br[1];
                }
            } else if (line.startsWith("#EXT-X-ENDLIST")) {
                endList = true;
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
                long effOffset = -1L;
                long effLen = pendingBrLength;
                if (effLen > 0L) {
                    if (pendingBrOffset >= 0L) {
                        effOffset = pendingBrOffset;
                    } else {
                        Long prevEnd = nextImplicitOffsetByUrl.get(resolved);
                        effOffset = prevEnd != null ? prevEnd : 0L;
                    }
                    nextImplicitOffsetByUrl.put(resolved, effOffset + effLen);
                }
                segs.add(new ParsedMediaLine(
                        pendingDur, resolved, pendingDisc, keyLine, mapLine, effOffset, effLen));
                pendingDisc = false;
                pendingBrOffset = -1L;
                pendingBrLength = -1L;
            }
        }
        return new ParsedPlaylist(seq, targetDur, segs, endList, keyLine, mapLine);
    }

    static String buildRangeKey(String url, long offset, long length) {
        if (offset >= 0L && length > 0L) {
            return url + "#r=" + offset + "+" + length;
        }
        return url;
    }

    static long[] parseByteRangeSpec(String spec, long defaultOffset) {
        if (spec == null || spec.isEmpty()) {
            return null;
        }
        String s = spec.trim();
        int at = s.indexOf('@');
        try {
            if (at >= 0) {
                long len = Long.parseLong(s.substring(0, at).trim());
                long off = Long.parseLong(s.substring(at + 1).trim());
                if (len <= 0L || off < 0L) return null;
                return new long[] {len, off};
            }
            long len = Long.parseLong(s);
            if (len <= 0L) return null;
            return new long[] {len, defaultOffset};
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String rebaseByteRangeToZero(String tagLine, long length) {
        int[] range = findAttrValueRange(tagLine, "BYTERANGE", true);
        if (range == null) {
            return tagLine;
        }
        return tagLine.substring(0, range[0]) + length + "@0" + tagLine.substring(range[1]);
    }

    public static String resolveTagUri(String tagLine, String baseUrl) {
        int[] range = findTagUriRange(tagLine);
        if (range == null) {
            return tagLine;
        }
        String rawUri = tagLine.substring(range[0], range[1]);
        String resolved = resolveRelativeUrl(baseUrl, rawUri);
        return tagLine.substring(0, range[0]) + resolved + tagLine.substring(range[1]);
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

    public static long parseAttrLong(String line, String attr) {
        String key = attr + "=";
        int searchFrom = 0;
        int matched = -1;
        while (searchFrom < line.length()) {
            int idx = line.indexOf(key, searchFrom);
            if (idx < 0) return 0L;
            // Enforce attribute boundary so "BANDWIDTH=" does not match "AVERAGE-BANDWIDTH="
            if (idx == 0) {
                matched = idx;
                break;
            }
            char prev = line.charAt(idx - 1);
            if (prev == ':' || prev == ',' || prev == ' ' || prev == '\t') {
                matched = idx;
                break;
            }
            searchFrom = idx + key.length();
        }
        if (matched < 0) return 0L;
        int start = matched + key.length();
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

    private static int[] parseResolutionDims(String line) {
        int[] range = findAttrValueRange(line, "RESOLUTION", false);
        if (range == null) return null;
        String res = line.substring(range[0], range[1]).trim().toLowerCase(Locale.US);
        int x = res.indexOf('x');
        if (x <= 0 || x + 1 >= res.length()) return null;
        try {
            long w = Long.parseLong(res.substring(0, x));
            long h = Long.parseLong(res.substring(x + 1));
            if (w <= 0L || h <= 0L || w > MAX_RESOLUTION_DIM || h > MAX_RESOLUTION_DIM) {
                return null;
            }
            return new int[] {(int) w, (int) h};
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static boolean isValidHeaderLine(String line) {
        int colon = line.indexOf(':');
        if (colon <= 0) {
            return false;
        }
        for (int i = 0; i < colon; i++) {
            char c = line.charAt(i);
            if (c <= 0x20 || c >= 0x7F) {
                return false;
            }
        }
        return true;
    }

    static String readBoundedAsciiLine(BufferedInputStream in, int maxLen) throws IOException {
        return readBoundedAsciiLine(in, maxLen, true);
    }

    static String readBoundedAsciiLine(BufferedInputStream in, int maxLen, boolean allowTab)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(256, maxLen));
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b == '\r') {
                int next = in.read();
                if (next != '\n') {
                    throw new MalformedLineException();
                }
                break;
            }
            if ((b < 0x20 && !(allowTab && b == '\t')) || b >= 0x7F) {
                throw new MalformedLineException();
            }
            if (out.size() >= maxLen) {
                throw new LineTooLongException();
            }
            out.write(b);
        }
        if (b == -1 && out.size() == 0) {
            return null;
        }
        return new String(out.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static void writeErrorAndShutdown(Socket client, int code, int maxDrainBytes) {
        try {
            writeStatus(client.getOutputStream(), code, "text/plain", new byte[0], false);
            client.shutdownOutput();
            client.setSoTimeout(20);
            InputStream in = client.getInputStream();
            byte[] drain = new byte[1024];
            int total = 0;
            long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(25L);
            while (total < maxDrainBytes && System.nanoTime() < deadlineNs) {
                int r = in.read(drain);
                if (r <= 0) {
                    break;
                }
                total += r;
            }
        } catch (IOException ignored) {
        }
    }

    private static boolean isAsciiDigits(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    static long[] parseSingleByteRange(String rangeHeader, long totalLength) {
        if (rangeHeader == null || rangeHeader.isEmpty()) {
            return null;
        }
        String trimmed = rangeHeader.trim();
        if (trimmed.length() < 6 || !trimmed.regionMatches(true, 0, "bytes=", 0, 6)) {
            return null;
        }
        String spec = trimmed.substring(6).trim();
        if (spec.isEmpty() || spec.indexOf(',') >= 0) {
            return null;
        }
        int dash = spec.indexOf('-');
        if (dash < 0 || spec.indexOf('-', dash + 1) >= 0) {
            return null;
        }
        String left = spec.substring(0, dash).trim();
        String right = spec.substring(dash + 1).trim();
        if (left.isEmpty() && right.isEmpty()) {
            return null;
        }
        try {
            if (left.isEmpty()) {
                if (!isAsciiDigits(right)) {
                    return null;
                }
                long suffix = Long.parseLong(right);
                if (suffix <= 0L || totalLength <= 0L) {
                    return new long[] {-1L, -1L};
                }
                long start = suffix >= totalLength ? 0L : (totalLength - suffix);
                return new long[] {start, totalLength - 1L};
            }
            if (!isAsciiDigits(left)) {
                return null;
            }
            long start = Long.parseLong(left);
            if (start < 0L) {
                return null;
            }
            if (totalLength <= 0L || start >= totalLength) {
                return new long[] {-1L, -1L};
            }
            if (right.isEmpty()) {
                return new long[] {start, totalLength - 1L};
            }
            if (!isAsciiDigits(right)) {
                return null;
            }
            long end = Long.parseLong(right);
            if (end < start) {
                return null;
            }
            return new long[] {start, Math.min(end, totalLength - 1L)};
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static void writeBytesWithOptionalRange(
            OutputStream out, String contentType, byte[] data, boolean headOnly, String rangeHeader)
            throws IOException {
        long[] range = parseSingleByteRange(rangeHeader, data.length);
        if (range == null) {
            writeStatusSlice(out, 200, contentType, data, 0, data.length, headOnly, "Accept-Ranges: bytes\r\n");
            return;
        }
        if (range[0] < 0L) {
            writeStatusSlice(out, 416, "text/plain", new byte[0], 0, 0, true,
                    "Accept-Ranges: bytes\r\nContent-Range: bytes */" + data.length + "\r\n");
            return;
        }
        int start = (int) range[0];
        int len = (int) (range[1] - range[0] + 1L);
        String extra = "Accept-Ranges: bytes\r\nContent-Range: bytes "
                + range[0] + "-" + range[1] + "/" + data.length + "\r\n";
        writeStatusSlice(out, 206, contentType, data, start, len, headOnly, extra);
    }

    private static String reasonPhrase(int code) {
        switch (code) {
            case 200: return "OK";
            case 206: return "Partial Content";
            case 400: return "Bad Request";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 414: return "URI Too Long";
            case 416: return "Range Not Satisfiable";
            case 431: return "Request Header Fields Too Large";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            default: return "Error";
        }
    }

    private static void writeStatus(
            OutputStream rawOut, int code, String contentType, byte[] body, boolean headOnly)
            throws IOException {
        writeStatusSlice(rawOut, code, contentType, body, 0, body.length, headOnly, "");
    }

    private static void writeStatus(
            OutputStream rawOut,
            int code,
            String contentType,
            byte[] body,
            boolean headOnly,
            String extraHeaders)
            throws IOException {
        writeStatusSlice(rawOut, code, contentType, body, 0, body.length, headOnly, extraHeaders);
    }

    private static void writeStatusSlice(
            OutputStream rawOut,
            int code,
            String contentType,
            byte[] body,
            int offset,
            int length,
            boolean headOnly,
            String extraHeaders)
            throws IOException {
        String header = "HTTP/1.1 " + code + " " + reasonPhrase(code) + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + length + "\r\n"
                + (extraHeaders != null ? extraHeaders : "")
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        BufferedOutputStream out = new BufferedOutputStream(rawOut);
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        if (!headOnly && length > 0) {
            out.write(body, offset, length);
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
