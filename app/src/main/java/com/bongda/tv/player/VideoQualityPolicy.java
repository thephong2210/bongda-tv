package com.bongda.tv.player;

import java.util.List;
import java.util.Locale;

/**
 * Pure-Java 4K UHD / HDR / frame-rate policy shared across HLS variant selection, ExoPlayer
 * track selection, display-mode matching, memory budgeting, and UI quality badges.
 */
public final class VideoQualityPolicy {

    public static final int MODE_AUTO = 0;
    public static final int MODE_4K = 2160;
    public static final int MODE_1080P = 1080;
    public static final int MODE_720P = 720;

    public static final int DEFAULT_MAX_SEGMENT_BYTES = 16 * 1024 * 1024;
    public static final int UHD_MID_MAX_SEGMENT_BYTES = 24 * 1024 * 1024;
    public static final int UHD_MAX_SEGMENT_BYTES = 32 * 1024 * 1024;
    public static final long DEFAULT_MAX_VIDEO_PROXY_BYTES = 24L * 1024L * 1024L;
    public static final long UHD_MID_MAX_VIDEO_PROXY_BYTES = 32L * 1024L * 1024L;
    public static final long UHD_MAX_VIDEO_PROXY_BYTES = 64L * 1024L * 1024L;
    public static final int DEFAULT_VIDEO_TARGET_BUFFER_BYTES = 36 * 1024 * 1024;
    public static final int UHD_MID_VIDEO_TARGET_BUFFER_BYTES = 48 * 1024 * 1024;
    public static final int UHD_VIDEO_TARGET_BUFFER_BYTES = 64 * 1024 * 1024;
    public static final int DEFAULT_VIDEO_MAX_BUFFER_MS = 16_000;
    public static final int UHD_VIDEO_MAX_BUFFER_MS = 20_000;

    public static final String RANGE_SDR = "SDR";
    public static final String RANGE_HLG = "HLG";
    public static final String RANGE_HDR10 = "HDR10";
    public static final String RANGE_DOLBY_VISION = "DV";

    public static final class DeviceVideoCapabilities {
        public final boolean supports4kHevc;
        public final boolean supports4kAv1;
        public final boolean supports4kVp9;
        public final boolean supports4kAvc;
        public final boolean supports4k50;
        public final boolean supports4k60;
        public final boolean supportsHdr;
        public final boolean supportsDolbyVision;
        public final boolean supportsAc3;
        public final boolean supportsEac3;
        public final boolean supportsEac3Joc;
        public final boolean lowRamDevice;
        public final int memoryClassMb;
        public final int maxDisplayWidth;
        public final int maxDisplayHeight;

        public DeviceVideoCapabilities(
                boolean supports4kHevc,
                boolean supports4kAv1,
                boolean supports4kVp9,
                boolean supports4kAvc,
                boolean supports4k60,
                boolean supportsHdr,
                boolean lowRamDevice,
                int maxDisplayWidth,
                int maxDisplayHeight) {
            this(
                    supports4kHevc,
                    supports4kAv1,
                    supports4kVp9,
                    supports4kAvc,
                    supports4k60,
                    supports4k60,
                    supportsHdr,
                    false,
                    lowRamDevice,
                    lowRamDevice ? 64 : 256,
                    maxDisplayWidth,
                    maxDisplayHeight);
        }

        public DeviceVideoCapabilities(
                boolean supports4kHevc,
                boolean supports4kAv1,
                boolean supports4kVp9,
                boolean supports4kAvc,
                boolean supports4k60,
                boolean supportsHdr,
                boolean supportsDolbyVision,
                boolean lowRamDevice,
                int memoryClassMb,
                int maxDisplayWidth,
                int maxDisplayHeight) {
            this(
                    supports4kHevc,
                    supports4kAv1,
                    supports4kVp9,
                    supports4kAvc,
                    supports4k60,
                    supports4k60,
                    supportsHdr,
                    supportsDolbyVision,
                    lowRamDevice,
                    memoryClassMb,
                    maxDisplayWidth,
                    maxDisplayHeight);
        }

        public DeviceVideoCapabilities(
                boolean supports4kHevc,
                boolean supports4kAv1,
                boolean supports4kVp9,
                boolean supports4kAvc,
                boolean supports4k50,
                boolean supports4k60,
                boolean supportsHdr,
                boolean supportsDolbyVision,
                boolean lowRamDevice,
                int memoryClassMb,
                int maxDisplayWidth,
                int maxDisplayHeight) {
            this(
                    supports4kHevc,
                    supports4kAv1,
                    supports4kVp9,
                    supports4kAvc,
                    supports4k50,
                    supports4k60,
                    supportsHdr,
                    supportsDolbyVision,
                    true,
                    true,
                    true,
                    lowRamDevice,
                    memoryClassMb,
                    maxDisplayWidth,
                    maxDisplayHeight);
        }

        public DeviceVideoCapabilities(
                boolean supports4kHevc,
                boolean supports4kAv1,
                boolean supports4kVp9,
                boolean supports4kAvc,
                boolean supports4k50,
                boolean supports4k60,
                boolean supportsHdr,
                boolean supportsDolbyVision,
                boolean supportsAc3,
                boolean supportsEac3,
                boolean supportsEac3Joc,
                boolean lowRamDevice,
                int memoryClassMb,
                int maxDisplayWidth,
                int maxDisplayHeight) {
            this.supports4kHevc = supports4kHevc;
            this.supports4kAv1 = supports4kAv1;
            this.supports4kVp9 = supports4kVp9;
            this.supports4kAvc = supports4kAvc;
            this.supports4k50 = supports4k50 || supports4k60;
            this.supports4k60 = supports4k60;
            this.supportsHdr = supportsHdr;
            this.supportsDolbyVision = supportsDolbyVision;
            this.supportsAc3 = supportsAc3;
            this.supportsEac3 = supportsEac3;
            this.supportsEac3Joc = supportsEac3Joc;
            this.lowRamDevice = lowRamDevice;
            this.memoryClassMb = Math.max(0, memoryClassMb);
            this.maxDisplayWidth = Math.max(0, maxDisplayWidth);
            this.maxDisplayHeight = Math.max(0, maxDisplayHeight);
        }

        public static DeviceVideoCapabilities conservativeDefault() {
            return new DeviceVideoCapabilities(
                    false, false, false, false, false, false, false, false,
                    false, false, false, true, 64, 1920, 1080);
        }

        public boolean supportsAny4k() {
            return supports4kHevc || supports4kAv1 || supports4kVp9 || supports4kAvc;
        }

        public int effectiveMaxHeight(int mode) {
            if (mode == MODE_720P || mode == MODE_1080P || mode == MODE_4K) {
                return mode;
            }
            return supportsAny4k() ? MODE_4K : MODE_1080P;
        }

        public int effectiveMaxWidth(int mode) {
            int h = effectiveMaxHeight(mode);
            if (h >= MODE_4K) return 4096;
            if (h >= MODE_1080P) return 1920;
            return 1280;
        }

        public boolean supports4kCodecToken(String codecsAttr) {
            if (codecsAttr == null || codecsAttr.trim().isEmpty()) {
                return supportsAny4k();
            }
            String low = codecsAttr.toLowerCase(Locale.ROOT);
            boolean mentionsVideo = false;
            String[] tokens = low.split("[,\\s\"]+");
            for (String tok : tokens) {
                if (tok.isEmpty()) continue;
                if (tok.startsWith("hvc1") || tok.startsWith("hev1")) {
                    mentionsVideo = true;
                    if (supports4kHevc) return true;
                } else if (tok.startsWith("dvh1") || tok.startsWith("dvhe")) {
                    mentionsVideo = true;
                    if (supportsDolbyVision) return true;
                } else if (tok.startsWith("av01")) {
                    mentionsVideo = true;
                    if (supports4kAv1) return true;
                } else if (tok.startsWith("vp09") || tok.startsWith("vp9")) {
                    mentionsVideo = true;
                    if (supports4kVp9) return true;
                } else if (tok.startsWith("vp08") || tok.startsWith("vp8")) {
                    mentionsVideo = true;
                } else if (tok.startsWith("avc1") || tok.startsWith("avc3")) {
                    mentionsVideo = true;
                    if (supports4kAvc) return true;
                }
            }
            return !mentionsVideo && supportsAny4k();
        }

        public boolean supportsAudioCodecToken(String codecsAttr) {
            if (codecsAttr == null || codecsAttr.trim().isEmpty()) {
                return true;
            }
            String low = codecsAttr.toLowerCase(Locale.ROOT);
            boolean mentionsAudio = false;
            for (String tok : low.split("[,\\s\"]+")) {
                if (tok.isEmpty()) continue;
                if (tok.startsWith("mp4a") || tok.startsWith("opus")
                        || tok.startsWith("flac") || tok.startsWith("mp3")) {
                    return true;
                }
                if (tok.startsWith("ec-3")) {
                    mentionsAudio = true;
                    if (supportsEac3 || supportsEac3Joc) return true;
                } else if (tok.startsWith("ac-3")) {
                    mentionsAudio = true;
                    if (supportsAc3) return true;
                }
            }
            return !mentionsAudio;
        }

        public int maxSegmentBytes() {
            if (lowRamDevice || !supportsAny4k() || memoryClassMb < 128) {
                return DEFAULT_MAX_SEGMENT_BYTES;
            }
            return memoryClassMb >= 256 ? UHD_MAX_SEGMENT_BYTES : UHD_MID_MAX_SEGMENT_BYTES;
        }

        public long maxVideoProxyBytes() {
            if (lowRamDevice || !supportsAny4k() || memoryClassMb < 128) {
                return DEFAULT_MAX_VIDEO_PROXY_BYTES;
            }
            return memoryClassMb >= 256 ? UHD_MAX_VIDEO_PROXY_BYTES : UHD_MID_MAX_VIDEO_PROXY_BYTES;
        }

        public int videoTargetBufferBytes() {
            if (lowRamDevice || !supportsAny4k() || memoryClassMb < 128) {
                return DEFAULT_VIDEO_TARGET_BUFFER_BYTES;
            }
            return memoryClassMb >= 256 ? UHD_VIDEO_TARGET_BUFFER_BYTES : UHD_MID_VIDEO_TARGET_BUFFER_BYTES;
        }

        public int videoMaxBufferMs() {
            return (!lowRamDevice && supportsAny4k() && memoryClassMb >= 128)
                    ? UHD_VIDEO_MAX_BUFFER_MS
                    : DEFAULT_VIDEO_MAX_BUFFER_MS;
        }

        public String summarize() {
            if (!supportsAny4k()) {
                return lowRamDevice ? "1080p (RAM thấp)" : "1080p FHD";
            }
            StringBuilder sb = new StringBuilder("4K");
            boolean first = true;
            if (supports4kHevc) {
                sb.append(" HEVC");
                first = false;
            }
            if (supports4kAv1) {
                sb.append(first ? " AV1" : "/AV1");
                first = false;
            }
            if (supports4kVp9 && !supports4kHevc && !supports4kAv1) {
                sb.append(" VP9");
                first = false;
            }
            if (supports4kAvc && first) {
                sb.append(" AVC");
            }
            if (supports4k60) {
                sb.append(" 60fps");
            } else if (supports4k50) {
                sb.append(" 50fps");
            }
            if (supportsDolbyVision) {
                sb.append(" DV");
            } else if (supportsHdr) {
                sb.append(" HDR");
            }
            return sb.toString();
        }
    }

    public static final class DisplayModeSpec {
        public final int modeId;
        public final int width;
        public final int height;
        public final float refreshRateHz;

        public DisplayModeSpec(int modeId, int width, int height, float refreshRateHz) {
            this.modeId = modeId;
            this.width = width;
            this.height = height;
            this.refreshRateHz = refreshRateHz;
        }
    }

    private VideoQualityPolicy() {}

    public static int normalizeMode(int mode) {
        if (mode == MODE_4K || mode == MODE_1080P || mode == MODE_720P) {
            return mode;
        }
        return MODE_AUTO;
    }

    /**
     * Ranks quality labels so 4K/UHD/2160p &gt; 1440p/2K &gt; 1080p/FHD &gt; 720p/HD &gt; unknown.
     */
    public static int inferQualityTierScore(String qualityLabel, String label, String url) {
        String combined = ((qualityLabel != null ? qualityLabel : "") + " "
                + (label != null ? label : "") + " "
                + (url != null ? url : "")).toLowerCase(Locale.ROOT);
        if (containsResolutionToken(combined, "2160")
                || containsCompoundQualityToken(combined, "4k")
                || containsCompoundQualityToken(combined, "uhd")) {
            return 4;
        }
        if (containsResolutionToken(combined, "1440")
                || containsCompoundQualityToken(combined, "2k")
                || containsCompoundQualityToken(combined, "qhd")) {
            return 3;
        }
        if (containsResolutionToken(combined, "1080")
                || containsCompoundQualityToken(combined, "fhd")) {
            return 2;
        }
        if (containsResolutionToken(combined, "720")
                || containsAnyWord(combined, "hd")) {
            return 1;
        }
        return 0;
    }

    public static boolean is4kSource(String qualityLabel, String label, String url) {
        return inferQualityTierScore(qualityLabel, label, url) >= 4;
    }

    public static boolean isDolbyVisionCodecToken(String codecsAttr) {
        if (codecsAttr == null || codecsAttr.trim().isEmpty()) {
            return false;
        }
        String low = codecsAttr.toLowerCase(Locale.ROOT);
        for (String tok : low.split("[,\\s\"]+")) {
            if (tok.startsWith("dvh1") || tok.startsWith("dvhe")) {
                return true;
            }
        }
        return false;
    }

    public static String inferQualityLabel(String declared, String label, String url, float fps) {
        int tier = inferQualityTierScore(declared, label, url);
        String base;
        if (tier >= 4) {
            base = "4K";
        } else if (tier == 3) {
            base = "1440p";
        } else if (declared != null && !declared.trim().isEmpty()) {
            base = declared.trim();
        } else if (tier == 2) {
            base = "1080p";
        } else if (tier == 1) {
            base = "720p";
        } else {
            return "";
        }
        if (tier >= 3) {
            String metaLabel = ((declared != null ? declared : "") + " "
                    + (label != null ? label : "")).trim();
            String combined = (metaLabel + " " + (url != null ? url : "")).toLowerCase(Locale.ROOT);
            int roundedFps = Math.round(fps);
            if (roundedFps < 48) {
                roundedFps = Math.round(inferFpsHint(0f, metaLabel, url));
            }
            if (roundedFps >= 48 && !base.contains(String.valueOf(roundedFps))) {
                base = base + roundedFps;
            }
            boolean isDv = containsAnyWord(combined, "dv", "dovi", "dolbyvision")
                    || combined.contains("dolby vision")
                    || combined.contains("dvh1")
                    || combined.contains("dvhe")
                    || combined.contains("4kdv")
                    || combined.contains("uhddv");
            if (isDv) {
                if (!base.contains("DV")) {
                    base = base + " DV";
                }
            } else if ((containsAnyWord(combined, "hdr", "hdr10", "hlg")
                    || combined.contains("4khdr") || combined.contains("uhdhdr"))
                    && !base.contains("HDR")) {
                base = base + " HDR";
            }
        }
        return base;
    }

    public static float inferFpsHint(float fallbackFps, String label, String url) {
        String combined = ((label != null ? label : "") + " "
                + (url != null ? url : "")).toLowerCase(Locale.ROOT);
        if (matchesFpsToken(combined, "60") || combined.contains("59.94")) {
            return 60f;
        }
        if (matchesFpsToken(combined, "50")) {
            return 50f;
        }
        return fallbackFps;
    }

    public static String formatResolutionBadge(int width, int height, float fps, String colorRange) {
        String tier;
        int longEdge = Math.max(width, height);
        int shortEdge = Math.min(width, height);
        if (longEdge >= 3200 || shortEdge >= 1800) {
            tier = "4K UHD";
        } else if (longEdge >= 2400 || shortEdge >= 1300) {
            tier = "2K QHD";
        } else if (longEdge >= 1700 || shortEdge >= 960) {
            tier = "1080p";
        } else if (longEdge >= 1100 || shortEdge >= 640) {
            tier = "720p";
        } else if (width > 16 && height > 9) {
            tier = width + "x" + height;
        } else {
            tier = "";
        }
        StringBuilder sb = new StringBuilder(tier);
        if (fps > 1f) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(Math.round(fps)).append("fps");
        }
        if (colorRange != null && !colorRange.isEmpty() && !RANGE_SDR.equals(colorRange)) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(colorRange);
        }
        return sb.toString();
    }

    /**
     * Picks the best physical {@link DisplayModeSpec} for smooth 4K/1080p football playback.
     *
     * <p>Prefers native/sufficient resolution first (never downshifting a 4K TV panel below 4K
     * for 4K content), then exact integer cadence multiple (e.g. 50 Hz / 100 Hz for 50 fps,
     * 60 Hz / 120 Hz for 60 fps, 59.94 Hz for 59.94 fps), breaking ties by lowest rate error.
     */
    public static int computeBestDisplayModeId(
            List<DisplayModeSpec> modes,
            int videoWidth,
            int videoHeight,
            float videoFps,
            int currentModeId) {
        if (modes == null || modes.isEmpty()) {
            return currentModeId;
        }
        boolean want4k = Math.max(videoWidth, videoHeight) >= 3200
                || Math.min(videoWidth, videoHeight) >= 1800;
        long maxPanelPixels = 0L;
        for (DisplayModeSpec m : modes) {
            if (m != null && m.width > 0 && m.height > 0) {
                long px = (long) m.width * (long) m.height;
                if (px > maxPanelPixels) maxPanelPixels = px;
            }
        }
        DisplayModeSpec best = null;
        int bestScore = Integer.MIN_VALUE;
        double bestErr = Double.MAX_VALUE;
        for (DisplayModeSpec m : modes) {
            if (m == null || m.width <= 0 || m.height <= 0 || m.refreshRateHz <= 10f) {
                continue;
            }
            int score = 0;
            long px = (long) m.width * (long) m.height;
            boolean modeIs4k = Math.max(m.width, m.height) >= 3200;
            if (want4k) {
                if (modeIs4k) score += 1000;
                else if (px >= maxPanelPixels) score += 400;
            } else if (px >= maxPanelPixels) {
                // Keep native panel resolution so TV hardware upscaler operates cleanly without flicker
                score += 600;
            } else if (videoWidth > 0 && videoHeight > 0 && m.width >= videoWidth && m.height >= videoHeight) {
                score += 300;
            }

            double err = 999.0d;
            if (videoFps > 10f && videoFps < 130f) {
                double ratio = m.refreshRateHz / videoFps;
                long mult = Math.max(1L, Math.round(ratio));
                double idealHz = videoFps * mult;
                err = Math.abs(m.refreshRateHz - idealHz);
                if (mult == 1L && err <= 0.15d) {
                    score += 500; // Exact 1:1 frame lock (e.g. 50fps -> 50Hz, 60fps -> 60Hz)
                } else if (mult >= 2L && mult <= 5L && err <= 0.25d) {
                    score += 450; // Clean integer pulldown (e.g. 25fps -> 50Hz, 50fps -> 100Hz, 60fps -> 120Hz)
                } else if (err <= 0.6d) {
                    score += 200;
                }
            }
            if (m.modeId == currentModeId) {
                score += 5; // Avoid unnecessary mode-switch flicker on ties
            }
            if (best == null || score > bestScore || (score == bestScore && err < bestErr)) {
                best = m;
                bestScore = score;
                bestErr = err;
            }
        }
        return best != null ? best.modeId : currentModeId;
    }

    private static boolean containsResolutionToken(String haystack, String digits) {
        int idx = haystack.indexOf(digits);
        while (idx >= 0) {
            boolean leftOk = idx == 0 || !Character.isDigit(haystack.charAt(idx - 1));
            int end = idx + digits.length();
            boolean rightOk;
            if (end >= haystack.length()) {
                rightOk = true;
            } else {
                char c = haystack.charAt(end);
                if (!Character.isLetterOrDigit(c)) {
                    rightOk = true;
                } else if (c == 'p' || c == 'i') {
                    // Allow "2160p", "2160p60", "2160p50fps", "1080i" without matching "2160pro"
                    int next = end + 1;
                    rightOk = next >= haystack.length()
                            || !Character.isLetterOrDigit(haystack.charAt(next))
                            || Character.isDigit(haystack.charAt(next));
                } else {
                    rightOk = false;
                }
            }
            if (leftOk && rightOk) {
                return true;
            }
            idx = haystack.indexOf(digits, idx + 1);
        }
        return false;
    }

    private static boolean containsCompoundQualityToken(String haystack, String tok) {
        int idx = haystack.indexOf(tok);
        while (idx >= 0) {
            boolean leftOk = idx == 0 || !Character.isLetterOrDigit(haystack.charAt(idx - 1));
            int end = idx + tok.length();
            boolean rightOk;
            if (end >= haystack.length() || !Character.isLetterOrDigit(haystack.charAt(end))) {
                rightOk = true;
            } else {
                String tail = haystack.substring(end);
                rightOk = tail.startsWith("hdr")
                        || tail.startsWith("uhd")
                        || tail.startsWith("hlg")
                        || tail.startsWith("60")
                        || tail.startsWith("50")
                        || tail.startsWith("30")
                        || tail.startsWith("25")
                        || tail.startsWith("24");
                if (rightOk) {
                    int suffixLen = (tail.startsWith("hdr") || tail.startsWith("uhd") || tail.startsWith("hlg")) ? 3 : 2;
                    int after = end + suffixLen;
                    if (after < haystack.length() && Character.isLetterOrDigit(haystack.charAt(after))) {
                        String rest = haystack.substring(after);
                        rightOk = rest.startsWith("fps") || rest.startsWith("hz")
                                || rest.startsWith("hdr") || rest.startsWith("10")
                                || rest.startsWith("p");
                    }
                }
            }
            if (leftOk && rightOk) {
                return true;
            }
            idx = haystack.indexOf(tok, idx + 1);
        }
        return false;
    }

    private static boolean matchesFpsToken(String combined, String fpsDigits) {
        if (combined.contains(fpsDigits + "fps") || combined.contains(fpsDigits + " fps")
                || combined.contains(fpsDigits + "hz")) {
            return true;
        }
        String[] prefixes = {
                "2160p", "1440p", "1080p", "720p", "4k", "2k", "uhd", "qhd",
                "2160_", "1440_", "1080_", "720_", "4k_", "2k_", "uhd_", "qhd_",
                "2160-", "1440-", "1080-", "720-", "4k-", "2k-", "uhd-", "qhd-"
        };
        for (String p : prefixes) {
            int idx = combined.indexOf(p + fpsDigits);
            if (idx >= 0) {
                int end = idx + p.length() + fpsDigits.length();
                if (end >= combined.length() || !Character.isDigit(combined.charAt(end))) {
                    return true;
                }
            }
        }
        return combined.contains("_" + fpsDigits + ".")
                || combined.contains("_" + fpsDigits + "_")
                || combined.contains("-" + fpsDigits + "-")
                || combined.contains("/" + fpsDigits + "/");
    }

    private static boolean containsAnyWord(String haystack, String... tokens) {
        if (haystack == null || haystack.isEmpty()) return false;
        for (String tok : tokens) {
            int idx = haystack.indexOf(tok);
            while (idx >= 0) {
                boolean leftOk = idx == 0 || !Character.isLetterOrDigit(haystack.charAt(idx - 1));
                int end = idx + tok.length();
                boolean rightOk = end >= haystack.length()
                        || !Character.isLetterOrDigit(haystack.charAt(end));
                if (leftOk && rightOk) {
                    return true;
                }
                idx = haystack.indexOf(tok, idx + 1);
            }
        }
        return false;
    }
}
