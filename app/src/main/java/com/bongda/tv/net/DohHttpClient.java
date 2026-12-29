package com.bongda.tv.net;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;

import okhttp3.ConnectionPool;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Shared OkHttp 4.12.0 client with Cloudflare/Google DNS-over-HTTPS bypass for
 * poisoned ISP DNS ({@code 127.0.0.1}/{@code ::1}), transparent gzip handling,
 * per-CDN Referer filtering, and resolved-redirect final URL reporting.
 */
public final class DohHttpClient {

    public static final class FetchResult {
        public final int code;
        public final String finalUrl;
        public final String contentType;
        public final byte[] body;

        public FetchResult(int code, String finalUrl, String contentType, byte[] body) {
            this.code = code;
            this.finalUrl = finalUrl != null ? finalUrl : "";
            this.contentType = contentType != null ? contentType : "";
            this.body = body != null ? body : new byte[0];
        }

        public boolean isSuccessful() {
            return code >= 200 && code < 300;
        }

        public String bodyAsUtf8() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    private static final long DNS_CACHE_TTL_MS = 10L * 60L * 1000L;
    private static final long SYSTEM_DNS_TIMEOUT_MS = 2500L;
    private static final int SYSTEM_DNS_CIRCUIT_THRESHOLD = 3;
    private static final long SYSTEM_DNS_CIRCUIT_OPEN_MS = 45_000L;
    private static final int MAX_DNS_CACHE_ENTRIES = 256;
    private static final int MAX_DOH_RESPONSE_BYTES = 64 * 1024;
    private static final int MAX_REDIRECT_HOPS = 5;
    public static final int MAX_API_BYTES = 4 * 1024 * 1024;
    public static final int MAX_SEGMENT_BYTES = 32 * 1024 * 1024;
    public static final int MAX_IMAGE_BYTES = 2 * 1024 * 1024;

    private static final ThreadLocal<Boolean> CURRENT_CALL_STRICT_EXTERNAL = new ThreadLocal<>();

    private static volatile DohHttpClient sharedInstance;

    public static DohHttpClient getShared() {
        DohHttpClient cur = sharedInstance;
        if (cur != null) {
            return cur;
        }
        synchronized (DohHttpClient.class) {
            if (sharedInstance == null) {
                sharedInstance = new DohHttpClient();
            }
            return sharedInstance;
        }
    }

    private static final class CachedDns {
        final List<InetAddress> addresses;
        final long expiresAtMs;

        CachedDns(List<InetAddress> addresses, long expiresAtMs) {
            this.addresses = addresses;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static final String[] DEFAULT_DOH_ENDPOINTS = {
            "https://1.1.1.1/dns-query?name=%s&type=A",
            "https://8.8.8.8/resolve?name=%s&type=A"
    };

    private final OkHttpClient dohBootstrapClient;
    private final OkHttpClient mainClient;
    private final OkHttpClient fastApiClient;
    private final ThreadPoolExecutor dnsLookupExecutor;
    private final Dns systemDns;
    private final long systemDnsTimeoutMs;
    private final String[] dohEndpoints;
    private final Map<String, CachedDns> dnsCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<List<InetAddress>>> inFlightDns =
            new ConcurrentHashMap<>();
    private final AtomicInteger consecutiveSystemDnsTimeouts = new AtomicInteger(0);
    private volatile long systemDnsSkipUntilMs = 0L;

    public DohHttpClient() {
        this(Dns.SYSTEM, SYSTEM_DNS_TIMEOUT_MS, DEFAULT_DOH_ENDPOINTS);
    }

    DohHttpClient(Dns systemDns, long systemDnsTimeoutMs, String[] dohEndpoints) {
        this.systemDns = systemDns != null ? systemDns : Dns.SYSTEM;
        this.systemDnsTimeoutMs = Math.max(50L, systemDnsTimeoutMs);
        this.dohEndpoints = (dohEndpoints != null && dohEndpoints.length > 0)
                ? dohEndpoints.clone()
                : DEFAULT_DOH_ENDPOINTS;
        // Keep core == max with allowCoreThreadTimeOut so threads 3 & 4 start immediately
        // instead of idling behind queued callers when 2 ISP DNS lookups hang.
        this.dnsLookupExecutor = new ThreadPoolExecutor(
                4,
                4,
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(4),
                r -> {
                    Thread t = new Thread(r, "SmartDnsLookup");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        this.dnsLookupExecutor.allowCoreThreadTimeOut(true);
        this.dohBootstrapClient = new OkHttpClient.Builder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build();

        Dns smartDns = hostname -> {
            List<InetAddress> addrs = resolveSmart(hostname);
            if (Boolean.TRUE.equals(CURRENT_CALL_STRICT_EXTERNAL.get())) {
                for (InetAddress a : addrs) {
                    if (HttpStreamPolicy.isDisallowedExternalAddress(a)) {
                        throw new UnknownHostException(
                                "Blocked disallowed address for external URL: " + hostname);
                    }
                }
            }
            return addrs;
        };
        this.mainClient = new OkHttpClient.Builder()
                .dns(smartDns)
                .connectionPool(new ConnectionPool(8, 2, TimeUnit.MINUTES))
                .connectTimeout(7, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build();

        this.fastApiClient = this.mainClient.newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(7, TimeUnit.SECONDS)
                .build();
    }

    public FetchResult get(String url, String referer, String origin) throws IOException {
        return executeGet(mainClient, url, referer, origin, MAX_SEGMENT_BYTES, -1L, -1L, true);
    }

    public FetchResult getExternal(String url, String referer, String origin) throws IOException {
        return executeGet(mainClient, url, referer, origin, MAX_SEGMENT_BYTES, -1L, -1L, false);
    }

    public FetchResult getWithLimit(String url, String referer, String origin, int maxBytes) throws IOException {
        return executeGet(mainClient, url, referer, origin, maxBytes, -1L, -1L, true);
    }

    public FetchResult getRange(
            String url,
            String referer,
            String origin,
            long rangeOffset,
            long rangeLength,
            int maxBytes) throws IOException {
        if (rangeOffset < 0L || rangeLength <= 0L) {
            return getWithLimit(url, referer, origin, maxBytes);
        }
        if (rangeLength > maxBytes) {
            throw new IOException("Byte range exceeds max size (" + maxBytes + " bytes)");
        }
        return executeGet(mainClient, url, referer, origin, maxBytes, rangeOffset, rangeLength, true);
    }

    public FetchResult getRangeExternal(
            String url,
            String referer,
            String origin,
            long rangeOffset,
            long rangeLength,
            int maxBytes) throws IOException {
        if (rangeOffset < 0L || rangeLength <= 0L) {
            return executeGet(mainClient, url, referer, origin, maxBytes, -1L, -1L, false);
        }
        if (rangeLength > maxBytes) {
            throw new IOException("Byte range exceeds max size (" + maxBytes + " bytes)");
        }
        return executeGet(mainClient, url, referer, origin, maxBytes, rangeOffset, rangeLength, false);
    }

    public FetchResult getFast(String url, String referer, String origin, int maxBytes) throws IOException {
        return executeGet(fastApiClient, url, referer, origin, maxBytes, -1L, -1L, true);
    }

    public FetchResult getFastExternal(String url, String referer, String origin, int maxBytes) throws IOException {
        return executeGet(fastApiClient, url, referer, origin, maxBytes, -1L, -1L, false);
    }

    private FetchResult executeGet(
            OkHttpClient client,
            String url,
            String referer,
            String origin,
            int maxBytes,
            long rangeOffset,
            long rangeLength,
            boolean allowLoopback) throws IOException {
        if (!HttpStreamPolicy.isHttpOrHttpsUrl(url)) {
            throw new IOException("Unsupported or invalid URL: " + url);
        }
        boolean hasRange = rangeOffset >= 0L && rangeLength > 0L;
        if (hasRange) {
            if (rangeLength > maxBytes) {
                throw new IOException("Byte range exceeds max size (" + maxBytes + " bytes)");
            }
            if (rangeLength - 1L > Long.MAX_VALUE - rangeOffset) {
                throw new IOException("Byte range overflow");
            }
        }

        String currentUrl = url.trim();
        boolean startedOnLoopback = allowLoopback && isLoopbackTarget(currentUrl);
        String currentOrigin = HttpStreamPolicy.sanitizeHeaderValue(origin);

        for (int hop = 0; hop <= MAX_REDIRECT_HOPS; hop++) {
            if (!HttpStreamPolicy.isHttpOrHttpsUrl(currentUrl)) {
                throw new IOException("Unsupported or invalid URL: " + currentUrl);
            }
            boolean allowLoopbackThisHop = allowLoopback
                    && (hop == 0 ? isLoopbackTarget(currentUrl)
                    : (startedOnLoopback && isLoopbackTarget(currentUrl)));

            validateHopTarget(currentUrl, allowLoopbackThisHop);

            Request.Builder rb;
            try {
                rb = new Request.Builder()
                        .url(currentUrl)
                        .header("User-Agent", HttpStreamPolicy.DEFAULT_USER_AGENT)
                        .header("Accept", "*/*");
            } catch (IllegalArgumentException e) {
                throw new IOException("Malformed URL: " + currentUrl, e);
            }

            String safeRef = HttpStreamPolicy.sanitizeHeaderValue(
                    HttpStreamPolicy.resolveSafeReferer(currentUrl, referer));
            if (!safeRef.isEmpty()) {
                rb.header("Referer", safeRef);
            }
            if (!currentOrigin.isEmpty() && !safeRef.isEmpty()) {
                rb.header("Origin", currentOrigin);
            }
            if (hasRange) {
                long endInclusive = rangeOffset + (rangeLength - 1L);
                rb.header("Accept-Encoding", "identity");
                rb.header("Range", "bytes=" + rangeOffset + "-" + endInclusive);
            }

            String redirectLocation = null;
            CURRENT_CALL_STRICT_EXTERNAL.set(!allowLoopbackThisHop);
            try (Response resp = client.newCall(rb.build()).execute()) {
                int code = resp.code();
                if (isRedirectCode(code)) {
                    String loc = resp.header("Location", "");
                    if (loc != null && !loc.trim().isEmpty()) {
                        if (hop >= MAX_REDIRECT_HOPS) {
                            throw new IOException("Too many redirects (>" + MAX_REDIRECT_HOPS + ") for " + url);
                        }
                        redirectLocation = loc.trim();
                    }
                }
                if (redirectLocation == null) {
                    String finalUrl = resp.request().url().toString();
                    String ctype = resp.header("Content-Type", "");
                    String ctypeLow = ctype != null ? ctype.toLowerCase(Locale.ROOT) : "";
                    String cEnc = resp.header("Content-Encoding", "");
                    String cEncLow = cEnc != null ? cEnc.toLowerCase(Locale.ROOT) : "";
                    ResponseBody bodyObj = resp.body();
                    long contentLen = bodyObj != null ? bodyObj.contentLength() : -1L;
                    if (hasRange && (code == 200 || code == 206)
                            && (cEncLow.contains("gzip") || (code == 200 && ctypeLow.contains("gzip")))) {
                        throw new IOException("Upstream returned gzip-encoded response for Range request");
                    }
                    if (hasRange && code == 200) {
                        if (bodyObj == null) {
                            return new FetchResult(code, finalUrl, ctype, new byte[0]);
                        }
                        // Upstream ignored Range header; overflow-safe size check before bounded slicing
                        boolean totalNeededExceedsMax = rangeOffset > (long) maxBytes - rangeLength;
                        if (contentLen > maxBytes && totalNeededExceedsMax) {
                            throw new IOException("Response exceeds max size (" + maxBytes + " bytes)");
                        }
                        int markLimit = 8192;
                        java.io.BufferedInputStream bis = new java.io.BufferedInputStream(bodyObj.byteStream(), markLimit);
                        bis.mark(markLimit);
                        int b0 = bis.read();
                        int b1 = bis.read();
                        bis.reset();
                        if (b0 == 0x1F && b1 == 0x8B) {
                            // Peek up to 8 KB to reject genuine raw gzip streams (without Content-Encoding)
                            // without buffering/rejecting huge uncompressed non-gzip binaries > maxBytes.
                            byte[] peek = new byte[markLimit];
                            int peekLen = 0;
                            while (peekLen < peek.length) {
                                int r = bis.read(peek, peekLen, peek.length - peekLen);
                                if (r < 0) {
                                    break;
                                }
                                peekLen += r;
                            }
                            bis.reset();
                            if (isValidGzipPrefix(peek, peekLen)) {
                                throw new IOException("Upstream returned gzip-compressed 200 response for Range request");
                            }
                        }
                        byte[] sliced = readSliceBounded(bis, rangeOffset, (int) rangeLength, maxBytes);
                        return new FetchResult(206, finalUrl, ctype, sliced);
                    }
                    if (contentLen > maxBytes) {
                        throw new IOException("Response exceeds max size (" + maxBytes + " bytes)");
                    }
                    byte[] raw = bodyObj != null ? readBounded(bodyObj.byteStream(), contentLen, maxBytes) : new byte[0];
                    if (!hasRange && HttpStreamPolicy.isGzipMagic(raw)) {
                        try {
                            raw = gunzipBounded(raw, maxBytes);
                        } catch (ZipException | EOFException ze) {
                            // Random binary payloads (e.g. AES-128 keys, PNGs, encrypted media) can start
                            // with 0x1F 0x8B by chance; only fail if Content-Type explicitly claims gzip.
                            if (ctypeLow.contains("gzip")) {
                                throw ze;
                            }
                        }
                    }
                    return new FetchResult(code, finalUrl, ctype, raw);
                }
            } catch (UnknownHostException | ConnectException | SocketTimeoutException e) {
                // Drop stale DNS entry so next attempt re-resolves via system DNS / DoH
                String host = HttpStreamPolicy.extractHost(currentUrl);
                if (!host.isEmpty()) {
                    dnsCache.remove(host);
                }
                throw e;
            } finally {
                CURRENT_CALL_STRICT_EXTERNAL.remove();
            }

            String nextUrl;
            try {
                URI baseUri = URI.create(currentUrl);
                URI resolved = baseUri.resolve(redirectLocation);
                nextUrl = resolved.toString();
            } catch (IllegalArgumentException e) {
                throw new IOException("Malformed redirect Location: " + redirectLocation, e);
            }
            if (!HttpStreamPolicy.isHttpOrHttpsUrl(nextUrl)) {
                throw new IOException("Blocked non-HTTP redirect target: " + nextUrl);
            }
            String prevHost = HttpStreamPolicy.extractHost(currentUrl);
            String nextHost = HttpStreamPolicy.extractHost(nextUrl);
            if (!prevHost.equals(nextHost)) {
                currentOrigin = "";
            }
            currentUrl = nextUrl;
        }
        throw new IOException("Too many redirects (>" + MAX_REDIRECT_HOPS + ") for " + url);
    }

    private static boolean isRedirectCode(int code) {
        return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }

    private static boolean isLoopbackTarget(String url) {
        HttpUrl parsed = HttpUrl.parse(url != null ? url.trim() : "");
        String host = parsed != null
                ? HttpStreamPolicy.stripIpv6Brackets(parsed.host()).toLowerCase(Locale.US)
                : HttpStreamPolicy.extractHost(url);
        if (host.isEmpty()) {
            return false;
        }
        if ("localhost".equals(host)) {
            return true;
        }
        if (!HttpStreamPolicy.isIpLiteral(host)) {
            return false;
        }
        InetAddress v4 = HttpStreamPolicy.parseNumericIpv4Literal(host);
        if (v4 != null) {
            return v4.isLoopbackAddress();
        }
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            if (addrs.length == 0) {
                return false;
            }
            for (InetAddress a : addrs) {
                if (a == null || !a.isLoopbackAddress()) {
                    return false;
                }
            }
            return true;
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private void validateHopTarget(String hopUrl, boolean allowLoopbackThisHop) throws IOException {
        HttpUrl parsed = HttpUrl.parse(hopUrl);
        if (parsed == null) {
            throw new IOException("Malformed URL: " + hopUrl);
        }
        String canonicalHost = HttpStreamPolicy.stripIpv6Brackets(parsed.host()).toLowerCase(Locale.US);
        String rawHost = HttpStreamPolicy.extractHost(hopUrl);
        if (canonicalHost.isEmpty()) {
            throw new IOException("Empty host in URL: " + hopUrl);
        }
        if ("localhost".equals(canonicalHost) || canonicalHost.endsWith(".localhost")
                || "localhost".equals(rawHost) || rawHost.endsWith(".localhost")) {
            if (!allowLoopbackThisHop) {
                throw new IOException("Blocked loopback host for external URL: " + hopUrl);
            }
            return;
        }
        if (!rawHost.isEmpty() && HttpStreamPolicy.isIpLiteral(rawHost)) {
            InetAddress rawV4 = HttpStreamPolicy.parseNumericIpv4Literal(rawHost);
            if (rawV4 != null) {
                checkTargetAddress(rawV4, allowLoopbackThisHop, hopUrl);
                return;
            }
        }
        if (HttpStreamPolicy.isIpLiteral(canonicalHost)) {
            InetAddress v4 = HttpStreamPolicy.parseNumericIpv4Literal(canonicalHost);
            if (v4 != null) {
                checkTargetAddress(v4, allowLoopbackThisHop, hopUrl);
                return;
            }
            InetAddress[] addrs = InetAddress.getAllByName(canonicalHost);
            if (addrs.length == 0) {
                throw new UnknownHostException("Unable to parse IP literal: " + canonicalHost);
            }
            for (InetAddress a : addrs) {
                checkTargetAddress(a, allowLoopbackThisHop, hopUrl);
            }
            return;
        }
        List<InetAddress> resolved = resolveSmart(canonicalHost);
        for (InetAddress a : resolved) {
            checkTargetAddress(a, allowLoopbackThisHop, hopUrl);
        }
    }

    private static void checkTargetAddress(
            InetAddress addr, boolean allowLoopbackThisHop, String url) throws IOException {
        if (addr == null) {
            throw new IOException("Blocked null address for URL: " + url);
        }
        if (allowLoopbackThisHop) {
            if (!addr.isLoopbackAddress() && HttpStreamPolicy.isDisallowedExternalAddress(addr)) {
                throw new IOException("Blocked disallowed target address for URL: " + url);
            }
        } else {
            if (HttpStreamPolicy.isDisallowedExternalAddress(addr)) {
                throw new IOException("Blocked disallowed external address for URL: " + url);
            }
        }
    }

    public void evictDnsCache() {
        dnsCache.clear();
    }

    public void shutdown() {
        synchronized (DohHttpClient.class) {
            if (sharedInstance == this) {
                sharedInstance = null;
            }
        }
        dnsCache.clear();
        for (CompletableFuture<List<InetAddress>> pending : inFlightDns.values()) {
            pending.cancel(true);
        }
        inFlightDns.clear();
        dnsLookupExecutor.shutdownNow();
        dohBootstrapClient.dispatcher().executorService().shutdown();
        dohBootstrapClient.connectionPool().evictAll();
        mainClient.dispatcher().executorService().shutdown();
        mainClient.connectionPool().evictAll();
    }

    public String getString(String url, String referer, String origin) throws IOException {
        FetchResult res = getFast(url, referer, origin, MAX_API_BYTES);
        if (!res.isSuccessful()) {
            throw new IOException("HTTP " + res.code + " for " + url);
        }
        return res.bodyAsUtf8();
    }

    List<InetAddress> resolveSmart(String hostname) throws UnknownHostException {
        if (hostname == null || hostname.isEmpty()) {
            throw new UnknownHostException("Empty host");
        }
        String cleanHost = HttpStreamPolicy.stripIpv6Brackets(hostname);
        String key = cleanHost.toLowerCase(Locale.US);
        if ("localhost".equals(key) || HttpStreamPolicy.isIpLiteral(key)) {
            InetAddress numericV4 = HttpStreamPolicy.parseNumericIpv4Literal(key);
            if (numericV4 != null) {
                return Collections.singletonList(numericV4);
            }
            return systemDns.lookup(cleanHost);
        }

        CachedDns cached = dnsCache.get(key);
        long now = System.currentTimeMillis();
        if (cached != null && now < cached.expiresAtMs && !cached.addresses.isEmpty()) {
            return cached.addresses;
        }

        CompletableFuture<List<InetAddress>> created = new CompletableFuture<>();
        CompletableFuture<List<InetAddress>> existing = inFlightDns.putIfAbsent(key, created);
        CompletableFuture<List<InetAddress>> shared = existing != null ? existing : created;
        if (existing == null) {
            created.whenComplete((res, err) -> inFlightDns.remove(key, created));
            try {
                List<InetAddress> resolved = resolveSmartUncached(cleanHost, key);
                created.complete(resolved);
                return resolved;
            } catch (Throwable t) {
                created.completeExceptionally(t);
                if (t instanceof UnknownHostException) {
                    throw (UnknownHostException) t;
                }
                UnknownHostException uhe = new UnknownHostException("SmartDns failed for " + hostname);
                uhe.initCause(t);
                throw uhe;
            }
        } else {
            try {
                return shared.get();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                UnknownHostException uhe = new UnknownHostException("SmartDns interrupted for " + hostname);
                uhe.initCause(ie);
                throw uhe;
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof UnknownHostException) {
                    throw (UnknownHostException) cause;
                }
                UnknownHostException uhe = new UnknownHostException("SmartDns failed for " + hostname);
                if (cause != null) {
                    uhe.initCause(cause);
                }
                throw uhe;
            }
        }
    }

    private List<InetAddress> resolveSmartUncached(String hostname, String key)
            throws UnknownHostException {
        long now = System.currentTimeMillis();
        CachedDns cached = dnsCache.get(key);
        if (cached != null && now < cached.expiresAtMs && !cached.addresses.isEmpty()) {
            return cached.addresses;
        }

        List<InetAddress> rawAddrs = new ArrayList<>();
        boolean skipSystemDns = now < systemDnsSkipUntilMs;
        if (!skipSystemDns) {
            // Bound blocking system DNS so poisoned/blackholed ISP resolvers cannot stall for 15-30s
            Future<List<InetAddress>> sysFuture = null;
            try {
                if (!dnsLookupExecutor.isShutdown()) {
                    sysFuture = dnsLookupExecutor.submit(() -> systemDns.lookup(hostname));
                    List<InetAddress> lookedUp = sysFuture.get(systemDnsTimeoutMs, TimeUnit.MILLISECONDS);
                    consecutiveSystemDnsTimeouts.set(0);
                    systemDnsSkipUntilMs = 0L;
                    if (lookedUp != null) {
                        for (InetAddress a : lookedUp) {
                            if (!HttpStreamPolicy.isPoisonedOrLoopback(a)) {
                                rawAddrs.add(a);
                            }
                        }
                    }
                }
            } catch (TimeoutException ignored) {
                if (sysFuture != null) {
                    sysFuture.cancel(true);
                }
                dnsLookupExecutor.purge();
                int timeouts = consecutiveSystemDnsTimeouts.incrementAndGet();
                if (timeouts >= SYSTEM_DNS_CIRCUIT_THRESHOLD) {
                    systemDnsSkipUntilMs = System.currentTimeMillis() + SYSTEM_DNS_CIRCUIT_OPEN_MS;
                }
            } catch (InterruptedException ie) {
                if (sysFuture != null) {
                    sysFuture.cancel(true);
                }
                dnsLookupExecutor.purge();
                Thread.currentThread().interrupt();
            } catch (Throwable ignored) {
                if (sysFuture != null) {
                    sysFuture.cancel(true);
                }
                consecutiveSystemDnsTimeouts.set(0);
            }
        }

        List<InetAddress> sysFiltered = preferIpv4First(rawAddrs);
        if (!sysFiltered.isEmpty()) {
            putDnsCacheEntry(key, sysFiltered, System.currentTimeMillis() + DNS_CACHE_TTL_MS);
            return sysFiltered;
        }

        List<InetAddress> doh = preferIpv4First(queryDoh(key));
        if (!doh.isEmpty()) {
            putDnsCacheEntry(key, doh, System.currentTimeMillis() + DNS_CACHE_TTL_MS);
            return doh;
        }
        throw new UnknownHostException("SmartDns failed for " + hostname);
    }

    boolean isSystemDnsCircuitOpen() {
        return System.currentTimeMillis() < systemDnsSkipUntilMs;
    }

    int getInFlightDnsCount() {
        return inFlightDns.size();
    }

    int getDnsCacheSize() {
        return dnsCache.size();
    }

    void putDnsCacheForTest(String host, List<InetAddress> addrs, long expiresAtMs) {
        putDnsCacheEntry(host.toLowerCase(Locale.US), addrs, expiresAtMs);
    }

    private void putDnsCacheEntry(String host, List<InetAddress> addrs, long expiresAtMs) {
        if (dnsCache.size() >= MAX_DNS_CACHE_ENTRIES) {
            pruneDnsCache(System.currentTimeMillis());
        }
        dnsCache.put(host, new CachedDns(addrs, expiresAtMs));
    }

    private void pruneDnsCache(long now) {
        Iterator<Map.Entry<String, CachedDns>> it = dnsCache.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, CachedDns> e = it.next();
            if (e.getValue() == null || now >= e.getValue().expiresAtMs) {
                it.remove();
            }
        }
        if (dnsCache.size() >= MAX_DNS_CACHE_ENTRIES) {
            // Evict the oldest-expiry half instead of wiping active CDN lookups
            List<Map.Entry<String, CachedDns>> entries = new ArrayList<>(dnsCache.entrySet());
            entries.sort(Comparator.comparingLong(e -> e.getValue().expiresAtMs));
            int toDrop = entries.size() / 2;
            for (int i = 0; i < toDrop; i++) {
                dnsCache.remove(entries.get(i).getKey());
            }
        }
    }

    private static List<InetAddress> preferIpv4First(List<InetAddress> addrs) {
        if (addrs == null || addrs.isEmpty()) {
            return new ArrayList<>();
        }
        List<InetAddress> v4 = new ArrayList<>(addrs.size());
        List<InetAddress> v6 = new ArrayList<>();
        for (InetAddress a : addrs) {
            if (a instanceof java.net.Inet4Address) {
                v4.add(a);
            } else if (a != null) {
                v6.add(a);
            }
        }
        v4.addAll(v6);
        return v4;
    }

    private List<InetAddress> queryDoh(String hostname) {
        String encodedHost;
        try {
            encodedHost = java.net.URLEncoder.encode(hostname, "UTF-8");
        } catch (Throwable ignored) {
            encodedHost = hostname;
        }
        for (String endpointTemplate : dohEndpoints) {
            String endpoint = endpointTemplate.contains("%s")
                    ? String.format(Locale.US, endpointTemplate, encodedHost)
                    : endpointTemplate;
            if (dohBootstrapClient.dispatcher().executorService().isShutdown()) {
                return new ArrayList<>();
            }
            try {
                Request req = new Request.Builder()
                        .url(endpoint)
                        .header("Accept", "application/dns-json")
                        .build();
                try (Response resp = dohBootstrapClient.newCall(req).execute()) {
                    if (!resp.isSuccessful() || resp.body() == null) {
                        continue;
                    }
                    byte[] rawJson = readBounded(resp.body().byteStream(), MAX_DOH_RESPONSE_BYTES);
                    String json = new String(rawJson, StandardCharsets.UTF_8);
                    JSONObject obj = new JSONObject(json);
                    JSONArray answers = obj.optJSONArray("Answer");
                    if (answers == null) {
                        continue;
                    }
                    List<InetAddress> out = new ArrayList<>();
                    for (int i = 0; i < answers.length(); i++) {
                        JSONObject ans = answers.optJSONObject(i);
                        if (ans == null || ans.optInt("type", -1) != 1) {
                            continue;
                        }
                        String ip = ans.optString("data", "").trim();
                        if (!ip.isEmpty()) {
                            InetAddress parsed = InetAddress.getByName(ip);
                            if (!HttpStreamPolicy.isDisallowedExternalAddress(parsed)) {
                                out.add(parsed);
                            }
                        }
                    }
                    if (!out.isEmpty()) {
                        return out;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return new ArrayList<>();
    }

    private static byte[] readBounded(java.io.InputStream is, int maxBytes) throws IOException {
        return readBounded(is, -1L, maxBytes);
    }

    static byte[] readBounded(java.io.InputStream is, long contentLength, int maxBytes)
            throws IOException {
        // Fast zero-copy path when Content-Length is known: avoids ByteArrayOutputStream.toByteArray()
        // doubling heap usage on 24-32 MB 4K video segments.
        if (contentLength > 0L && contentLength <= maxBytes) {
            int expected = (int) contentLength;
            byte[] exact = new byte[expected];
            int total = 0;
            while (total < expected) {
                int n = is.read(exact, total, expected - total);
                if (n < 0) {
                    return java.util.Arrays.copyOf(exact, total);
                }
                total += n;
            }
            int extra = is.read();
            if (extra < 0) {
                return exact;
            }
            if (total + 1 > maxBytes) {
                throw new IOException("Response exceeds max size (" + maxBytes + " bytes)");
            }
            // Grow the single backing array in place instead of keeping exact + ByteArrayOutputStream alive together
            long initCap = Math.min((long) maxBytes, (long) exact.length + Math.max(4096L, exact.length / 2L));
            exact = java.util.Arrays.copyOf(exact, (int) initCap);
            exact[total++] = (byte) extra;
            while (true) {
                int avail = exact.length - total;
                if (avail == 0) {
                    int peek = is.read();
                    if (peek < 0) {
                        break;
                    }
                    if (total >= maxBytes) {
                        throw new IOException("Response exceeds max size (" + maxBytes + " bytes)");
                    }
                    long nextCap = Math.min((long) maxBytes, (long) exact.length + Math.max(32_768L, exact.length / 2L));
                    exact = java.util.Arrays.copyOf(exact, (int) nextCap);
                    exact[total++] = (byte) peek;
                    continue;
                }
                int n = is.read(exact, total, avail);
                if (n < 0) {
                    break;
                }
                total += n;
            }
            return total == exact.length ? exact : java.util.Arrays.copyOf(exact, total);
        }
        try (ByteArrayOutputStream out = new ByteArrayOutputStream(8192)) {
            byte[] buf = new byte[maxBytes > 262_144 ? 32_768 : 8192];
            int total = 0;
            int n;
            while ((n = is.read(buf)) >= 0) {
                if (total + n > maxBytes) {
                    throw new IOException("Response exceeds max size (" + maxBytes + " bytes)");
                }
                out.write(buf, 0, n);
                total += n;
            }
            return out.toByteArray();
        }
    }

    private static byte[] readSliceBounded(
            java.io.InputStream is, long offset, int length, int maxBytes) throws IOException {
        if (offset > 64L * 1024L * 1024L) {
            throw new IOException("Upstream ignored Range header for large offset");
        }
        byte[] skipBuf = new byte[32_768];
        long skipped = 0L;
        while (skipped < offset) {
            long rem = offset - skipped;
            int n = is.read(skipBuf, 0, (int) Math.min(skipBuf.length, rem));
            if (n < 0) {
                return new byte[0];
            }
            skipped += n;
        }
        int cap = Math.min(length, maxBytes);
        byte[] out = new byte[cap];
        int total = 0;
        while (total < cap) {
            int n = is.read(out, total, cap - total);
            if (n < 0) {
                return java.util.Arrays.copyOf(out, total);
            }
            total += n;
        }
        return out;
    }

    private static boolean isValidGzipPrefix(byte[] candidate, int length) {
        if (candidate == null || length < 2 || candidate[0] != 0x1F || (candidate[1] & 0xFF) != 0x8B) {
            return false;
        }
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(candidate, 0, length))) {
            byte[] probe = new byte[256];
            gis.read(probe);
            return true;
        } catch (ZipException | EOFException notGzip) {
            return false;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static byte[] gunzipBounded(byte[] gz, int maxBytes) throws IOException {
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(gz));
             ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, gz.length * 2))) {
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = gis.read(buf)) >= 0) {
                if (total + n > maxBytes) {
                    throw new IOException("Decompressed response exceeds max size");
                }
                out.write(buf, 0, n);
                total += n;
            }
            return out.toByteArray();
        }
    }
}
