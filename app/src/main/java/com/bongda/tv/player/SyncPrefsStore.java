package com.bongda.tv.player;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Persists per-channel A/V commentary delay offsets and stadium/commentary audio mix levels.
 */
public final class SyncPrefsStore {

    private static final String PREFS = "bongda_sync_prefs";
    private static final String KEY_STADIUM_VOL = "stadium_vol_pct";
    private static final String KEY_BLV_VOL = "blv_vol_pct";
    private static final String KEY_OFFSET_PREFIX = "offset_";
    private static final String KEY_OFFSET_V2_PREFIX = "offset2_";
    private static final String KEY_ASPECT_MODE = "aspect_mode";
    private static final String KEY_MAX_QUALITY_MODE = "max_quality_mode";

    public static final int ASPECT_FIT = 0;
    public static final int ASPECT_FILL = 1;
    public static final int ASPECT_ZOOM = 2;

    private SyncPrefsStore() {}

    public static int getMaxQualityMode(Context ctx) {
        if (ctx == null) return VideoQualityPolicy.MODE_AUTO;
        int m = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(KEY_MAX_QUALITY_MODE, VideoQualityPolicy.MODE_AUTO);
        return VideoQualityPolicy.normalizeMode(m);
    }

    public static void setMaxQualityMode(Context ctx, int mode) {
        if (ctx == null) return;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_MAX_QUALITY_MODE, VideoQualityPolicy.normalizeMode(mode))
                .apply();
    }

    public static int getAspectMode(Context ctx) {
        if (ctx == null) return ASPECT_FIT;
        int m = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_ASPECT_MODE, ASPECT_FIT);
        return (m >= ASPECT_FIT && m <= ASPECT_ZOOM) ? m : ASPECT_FIT;
    }

    public static void setAspectMode(Context ctx, int mode) {
        if (ctx == null) return;
        int clamped = (mode >= ASPECT_FIT && mode <= ASPECT_ZOOM) ? mode : ASPECT_FIT;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_ASPECT_MODE, clamped)
                .apply();
    }

    public static int getStadiumVolumePercent(Context ctx) {
        if (ctx == null) return 15;
        return clampPct(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_STADIUM_VOL, 15));
    }

    public static void setStadiumVolumePercent(Context ctx, int pct) {
        if (ctx == null) return;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_STADIUM_VOL, clampPct(pct))
                .apply();
    }

    public static int getCommentaryVolumePercent(Context ctx) {
        if (ctx == null) return 100;
        return clampPct(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_BLV_VOL, 100));
    }

    public static void setCommentaryVolumePercent(Context ctx, int pct) {
        if (ctx == null) return;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_BLV_VOL, clampPct(pct))
                .apply();
    }

    public static long getSavedOffsetMs(Context ctx, String videoKey, String commentaryKey) {
        if (ctx == null) return 0L;
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String k = buildPairKeyV2(videoKey, commentaryKey);
        if (sp.contains(k)) {
            return sp.getLong(k, 0L);
        }
        return sp.getLong(buildLegacyPairKey(videoKey, commentaryKey), 0L);
    }

    public static void saveOffsetMs(Context ctx, String videoKey, String commentaryKey, long offsetMs) {
        if (ctx == null) return;
        String k = buildPairKeyV2(videoKey, commentaryKey);
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(k, offsetMs).apply();
    }

    private static String buildPairKeyV2(String videoKey, String commentaryKey) {
        String v = videoKey != null ? videoKey : "v";
        String c = commentaryKey != null ? commentaryKey : "c";
        String combined = v + "|" + c;
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < combined.length(); i++) {
            h ^= combined.charAt(i);
            h *= 0x100000001b3L;
        }
        return KEY_OFFSET_V2_PREFIX + Long.toHexString(h);
    }

    private static String buildLegacyPairKey(String videoKey, String commentaryKey) {
        String v = videoKey != null ? videoKey : "v";
        String c = commentaryKey != null ? commentaryKey : "c";
        return KEY_OFFSET_PREFIX + (v + "|" + c).hashCode();
    }

    private static int clampPct(int v) {
        return Math.max(0, Math.min(100, v));
    }
}
