package com.bongda.tv.net;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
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
        if (hostMatchesDomain(host, "zundrixmediapipeline.com") && refLow.contains("xoilac86")) {
            return "";
        }
        if (hostMatchesDomain(host, "hztx2020.com") || hostMatchesDomain(host, "wecile.app")) {
            return "";
        }
        return configuredReferer.trim();
    }

    public static boolean hostMatchesDomain(String host, String domain) {
        if (host == null || domain == null) {
            return false;
        }
        String h = stripIpv6Brackets(host).toLowerCase(Locale.US);
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        String d = domain.trim().toLowerCase(Locale.US);
        while (d.startsWith(".")) {
            d = d.substring(1);
        }
        while (d.endsWith(".")) {
            d = d.substring(0, d.length() - 1);
        }
        if (h.isEmpty() || d.isEmpty()) {
            return false;
        }
        return h.equals(d) || h.endsWith("." + d);
    }

    public static String stripIpv6Brackets(String host) {
        if (host == null) {
            return "";
        }
        String h = host.trim();
        if (h.startsWith("[") && h.endsWith("]") && h.length() >= 2) {
            return h.substring(1, h.length() - 1);
        }
        return h;
    }

    public static String extractHost(String url) {
        if (url == null || url.isEmpty()) {
            return "";
        }
        try {
            URI u = URI.create(url.trim());
            String host = u.getHost();
            return host == null ? "" : stripIpv6Brackets(host).toLowerCase(Locale.US);
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    public static boolean isIpLiteral(String host) {
        String h = stripIpv6Brackets(host).toLowerCase(Locale.US);
        if (h.isEmpty()) {
            return false;
        }
        if (h.matches("^\\d{1,3}(\\.\\d{1,3}){3}$")) {
            return true;
        }
        if (h.contains(":")) {
            return true;
        }
        return h.matches("^(0x[0-9a-f]+|\\d+)(\\.(0x[0-9a-f]+|\\d+)){0,3}$");
    }

    /**
     * Parses standard dotted-decimal as well as octal/hex/shorthand IPv4 literals (e.g.,
     * {@code 0177.0.0.1}, {@code 2130706433}, {@code 127.1}) per {@code inet_aton} rules.
     * Returns {@code null} if {@code host} is not a numeric IPv4 literal.
     */
    public static InetAddress parseNumericIpv4Literal(String host) {
        String h = stripIpv6Brackets(host).toLowerCase(Locale.US);
        if (h.isEmpty() || !h.matches("^(0x[0-9a-f]+|\\d+)(\\.(0x[0-9a-f]+|\\d+)){0,3}$")) {
            return null;
        }
        String[] parts = h.split("\\.", -1);
        if (parts.length < 1 || parts.length > 4) {
            return null;
        }
        long[] vals = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            try {
                if (p.startsWith("0x")) {
                    if (p.length() <= 2) return null;
                    vals[i] = Long.parseLong(p.substring(2), 16);
                } else if (p.startsWith("0") && p.length() > 1) {
                    if (!p.matches("[0-7]+")) return null;
                    vals[i] = Long.parseLong(p, 8);
                } else {
                    vals[i] = Long.parseLong(p, 10);
                }
            } catch (NumberFormatException e) {
                return null;
            }
            if (vals[i] < 0L) {
                return null;
            }
        }
        long ipv4;
        if (vals.length == 1) {
            if (vals[0] > 0xFFFFFFFFL) return null;
            ipv4 = vals[0];
        } else if (vals.length == 2) {
            if (vals[0] > 255L || vals[1] > 0xFFFFFFL) return null;
            ipv4 = (vals[0] << 24) | vals[1];
        } else if (vals.length == 3) {
            if (vals[0] > 255L || vals[1] > 255L || vals[2] > 0xFFFFL) return null;
            ipv4 = (vals[0] << 24) | (vals[1] << 16) | vals[2];
        } else {
            for (long v : vals) {
                if (v > 255L) return null;
            }
            ipv4 = (vals[0] << 24) | (vals[1] << 16) | (vals[2] << 8) | vals[3];
        }
        byte[] raw = new byte[] {
                (byte) ((ipv4 >> 24) & 0xFF),
                (byte) ((ipv4 >> 16) & 0xFF),
                (byte) ((ipv4 >> 8) & 0xFF),
                (byte) (ipv4 & 0xFF)
        };
        try {
            return InetAddress.getByAddress(raw);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    public static boolean isPoisonedOrLoopback(InetAddress addr) {
        if (addr == null) {
            return true;
        }
        if (addr.isLoopbackAddress()
                || addr.isAnyLocalAddress()
                || addr.isLinkLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        InetAddress mapped = unwrapIpv4Mapped(addr);
        if (mapped != null) {
            return isPoisonedOrLoopback(mapped);
        }
        return false;
    }

    /**
     * Returns {@code true} if {@code addr} is unsuitable for untrusted external HTTP/HLS requests
     * (loopback, any-local, link-local, multicast, site-local/RFC1918, CGNAT {@code 100.64.0.0/10},
     * {@code 0.0.0.0/8}, or IPv6 unique-local {@code fc00::/7}).
     */
    public static boolean isDisallowedExternalAddress(InetAddress addr) {
        if (isPoisonedOrLoopback(addr) || addr.isSiteLocalAddress()) {
            return true;
        }
        InetAddress mapped = unwrapIpv4Mapped(addr);
        if (mapped != null) {
            return isDisallowedExternalAddress(mapped);
        }
        byte[] bytes = addr.getAddress();
        if (bytes.length == 4) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            if (b0 == 0) {
                return true;
            }
            if (b0 == 100 && (b1 & 0xC0) == 64) {
                return true;
            }
        } else if (bytes.length == 16) {
            if ((bytes[0] & 0xFE) == 0xFC) {
                return true;
            }
        }
        return false;
    }

    private static InetAddress unwrapIpv4Mapped(InetAddress addr) {
        if (!(addr instanceof Inet6Address)) {
            return null;
        }
        byte[] b = addr.getAddress();
        if (b.length != 16) {
            return null;
        }
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                return null;
            }
        }
        boolean isIpv4Mapped = (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF;
        boolean isIpv4Compatible = b[10] == 0 && b[11] == 0;
        if (!isIpv4Mapped && !isIpv4Compatible) {
            return null;
        }
        try {
            return InetAddress.getByAddress(new byte[] {b[12], b[13], b[14], b[15]});
        } catch (UnknownHostException e) {
            return null;
        }
    }

    public static boolean isGzipMagic(byte[] data) {
        return data != null && data.length >= 2 && (data[0] & 0xFF) == 0x1F && (data[1] & 0xFF) == 0x8B;
    }

    public static boolean isSafeImageUrl(String url) {
        if (url == null) return false;
        String t = url.trim();
        if (t.length() < 12 || !isHttpOrHttpsUrl(t)) return false;
        String low = t.toLowerCase(Locale.US);
        int q = low.indexOf('?');
        int h = low.indexOf('#');
        int cut = -1;
        if (q >= 0 && h >= 0) {
            cut = Math.min(q, h);
        } else if (q >= 0) {
            cut = q;
        } else if (h >= 0) {
            cut = h;
        }
        String base = cut >= 0 ? low.substring(0, cut) : low;
        // Android BitmapFactory cannot decode SVG directly
        if (base.endsWith(".svg")) return false;
        return true;
    }

    public static String sanitizeText(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("[\\p{Cntrl}]+", " ").replaceAll("\\s+", " ").trim();
    }

    /**
     * Truncates at the first CR/LF and strips remaining control characters to prevent HTTP
     * header injection when forwarding upstream metadata such as Referer or Origin.
     */
    public static String sanitizeHeaderValue(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        int cr = t.indexOf('\r');
        int lf = t.indexOf('\n');
        int cut = -1;
        if (cr >= 0 && lf >= 0) {
            cut = Math.min(cr, lf);
        } else if (cr >= 0) {
            cut = cr;
        } else if (lf >= 0) {
            cut = lf;
        }
        if (cut >= 0) {
            t = t.substring(0, cut);
        }
        String cleaned = t.replaceAll("[\\p{Cntrl}]+", "").trim();
        return cleaned.length() > 1024 ? cleaned.substring(0, 1024) : cleaned;
    }

    public static boolean isHttpOrHttpsUrl(String url) {
        if (url == null) return false;
        String t = url.trim();
        if (t.isEmpty()) return false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                return false;
            }
        }
        String low = t.toLowerCase(Locale.ROOT);
        return low.startsWith("http://") || low.startsWith("https://");
    }
}
