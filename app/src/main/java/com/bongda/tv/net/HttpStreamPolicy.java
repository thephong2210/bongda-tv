package com.bongda.tv.net;

import java.net.InetAddress;
import java.net.URI;
import java.util.Locale;

/**
 * Pure URL/header security and anti-403 policy helpers for football stream CDNs.
 */
public final class HttpStreamPolicy {

    public static final String DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private HttpStreamPolicy() {}

    /**
     * Resolves whether a Referer header should be forwarded to {@code targetUrl}.
     * Specifically suppresses outer {@code xoilac86xo.cc} Referers on
     * {@code zundrixmediapipeline.com} where outer Referers cause HTTP 403.
     */
    public static String resolveSafeReferer(String targetUrl, String configuredReferer) {
        if (configuredReferer == null || configuredReferer.trim().isEmpty()) {
            return "";
        }
        String host = extractHost(targetUrl);
        String refLow = configuredReferer.toLowerCase(Locale.US);
        if (host.contains("zundrixmediapipeline.com") && refLow.contains("xoilac86")) {
            return "";
        }
        if (host.contains("hztx2020.com") || host.contains("wecile.app")) {
            return "";
        }
        return configuredReferer.trim();
    }

    public static String extractHost(String url) {
        if (url == null || url.isEmpty()) {
            return "";
        }
        try {
            URI u = URI.create(url.trim());
            return u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.US);
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    public static boolean isIpLiteral(String host) {
        if (host == null || host.isEmpty()) {
            return false;
        }
        if (host.matches("^\\d{1,3}(\\.\\d{1,3}){3}$")) {
            return true;
        }
        return host.contains(":");
    }

    public static boolean isPoisonedOrLoopback(InetAddress addr) {
        if (addr == null) {
            return true;
        }
        return addr.isLoopbackAddress() || addr.isAnyLocalAddress();
    }

    public static boolean isGzipMagic(byte[] data) {
        return data != null && data.length >= 2 && (data[0] & 0xFF) == 0x1F && (data[1] & 0xFF) == 0x8B;
    }

    public static boolean isSafeImageUrl(String url) {
        if (url == null) return false;
        String t = url.trim();
        if (t.length() < 12 || t.contains(" ") || t.contains("\n")) return false;
        String low = t.toLowerCase(Locale.US);
        if (!low.startsWith("https://") && !low.startsWith("http://")) return false;
        // Android BitmapFactory cannot decode SVG directly
        if (low.endsWith(".svg") || low.contains(".svg?")) return false;
        return true;
    }

    public static String sanitizeText(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("[\\p{Cntrl}]+", " ").replaceAll("\\s+", " ").trim();
    }
}
