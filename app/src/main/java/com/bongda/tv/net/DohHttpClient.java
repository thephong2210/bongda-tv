package com.bongda.tv.net;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

import okhttp3.Dns;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Shared OkHttp 3.12.13 client with Cloudflare/Google DNS-over-HTTPS bypass for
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
    public static final int MAX_API_BYTES = 4 * 1024 * 1024;
    public static final int MAX_SEGMENT_BYTES = 16 * 1024 * 1024;
    public static final int MAX_IMAGE_BYTES = 2 * 1024 * 1024;

    private static final class CachedDns {
        final List<InetAddress> addresses;
        final long expiresAtMs;

        CachedDns(List<InetAddress> addresses, long expiresAtMs) {
            this.addresses = addresses;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private final OkHttpClient dohBootstrapClient;
    private final OkHttpClient mainClient;
    private final OkHttpClient fastApiClient;
    private final Map<String, CachedDns> dnsCache = new ConcurrentHashMap<>();

    public DohHttpClient() {
        this.dohBootstrapClient = new OkHttpClient.Builder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build();

        Dns smartDns = hostname -> resolveSmart(hostname);
        this.mainClient = new OkHttpClient.Builder()
                .dns(smartDns)
                .connectTimeout(7, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build();

        this.fastApiClient = this.mainClient.newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(7, TimeUnit.SECONDS)
                .build();
    }

    public FetchResult get(String url, String referer, String origin) throws IOException {
        return executeGet(mainClient, url, referer, origin, MAX_SEGMENT_BYTES);
    }

    public FetchResult getWithLimit(String url, String referer, String origin, int maxBytes) throws IOException {
        return executeGet(mainClient, url, referer, origin, maxBytes);
    }

    public FetchResult getFast(String url, String referer, String origin, int maxBytes) throws IOException {
        return executeGet(fastApiClient, url, referer, origin, maxBytes);
    }

    private FetchResult executeGet(
            OkHttpClient client, String url, String referer, String origin, int maxBytes) throws IOException {
        Request.Builder rb = new Request.Builder()
                .url(url)
                .header("User-Agent", HttpStreamPolicy.DEFAULT_USER_AGENT)
                .header("Accept", "*/*");

        String safeRef = HttpStreamPolicy.resolveSafeReferer(url, referer);
        if (!safeRef.isEmpty()) {
            rb.header("Referer", safeRef);
        }
        if (origin != null && !origin.trim().isEmpty() && !safeRef.isEmpty()) {
            rb.header("Origin", origin.trim());
        }

        try (Response resp = client.newCall(rb.build()).execute()) {
            int code = resp.code();
            String finalUrl = resp.request().url().toString();
            String ctype = resp.header("Content-Type", "");
            ResponseBody bodyObj = resp.body();
            byte[] raw = bodyObj != null ? readBounded(bodyObj.byteStream(), maxBytes) : new byte[0];
            if (HttpStreamPolicy.isGzipMagic(raw)) {
                raw = gunzipBounded(raw, maxBytes);
            }
            return new FetchResult(code, finalUrl, ctype, raw);
        }
    }

    public String getString(String url, String referer, String origin) throws IOException {
        FetchResult res = getFast(url, referer, origin, MAX_API_BYTES);
        if (!res.isSuccessful()) {
            throw new IOException("HTTP " + res.code + " for " + url);
        }
        return res.bodyAsUtf8();
    }

    private List<InetAddress> resolveSmart(String hostname) throws UnknownHostException {
        if (hostname == null || hostname.isEmpty()) {
            throw new UnknownHostException("Empty host");
        }
        String key = hostname.toLowerCase(Locale.US);
        if ("localhost".equals(key) || HttpStreamPolicy.isIpLiteral(key)) {
            return Dns.SYSTEM.lookup(hostname);
        }

        CachedDns cached = dnsCache.get(key);
        long now = System.currentTimeMillis();
        if (cached != null && now < cached.expiresAtMs && !cached.addresses.isEmpty()) {
            return cached.addresses;
        }

        List<InetAddress> rawAddrs = new ArrayList<>();
        try {
            for (InetAddress a : Dns.SYSTEM.lookup(hostname)) {
                if (!HttpStreamPolicy.isPoisonedOrLoopback(a)) {
                    rawAddrs.add(a);
                }
            }
        } catch (UnknownHostException ignored) {
        }

        List<InetAddress> sysFiltered = preferIpv4First(rawAddrs);
        if (!sysFiltered.isEmpty()) {
            dnsCache.put(key, new CachedDns(sysFiltered, now + DNS_CACHE_TTL_MS));
            return sysFiltered;
        }

        List<InetAddress> doh = preferIpv4First(queryDoh(key));
        if (!doh.isEmpty()) {
            dnsCache.put(key, new CachedDns(doh, now + DNS_CACHE_TTL_MS));
            return doh;
        }
        throw new UnknownHostException("SmartDns failed for " + hostname);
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
        String[] endpoints = {
                "https://1.1.1.1/dns-query?name=" + encodedHost + "&type=A",
                "https://8.8.8.8/resolve?name=" + encodedHost + "&type=A"
        };
        for (String endpoint : endpoints) {
            try {
                Request req = new Request.Builder()
                        .url(endpoint)
                        .header("Accept", "application/dns-json")
                        .build();
                try (Response resp = dohBootstrapClient.newCall(req).execute()) {
                    if (!resp.isSuccessful() || resp.body() == null) {
                        continue;
                    }
                    String json = resp.body().string();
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
                            if (!HttpStreamPolicy.isPoisonedOrLoopback(parsed)) {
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
        try (ByteArrayOutputStream out = new ByteArrayOutputStream(8192)) {
            byte[] buf = new byte[8192];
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
