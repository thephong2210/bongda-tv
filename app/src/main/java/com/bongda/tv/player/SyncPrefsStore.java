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
    private static final String KEY_ASPECT_MODE = "aspect_mode";

    public static final int ASPECT_FIT = 0;
    public static final int ASPECT_FILL = 1;
    public static final int ASPECT_ZOOM = 2;

    private SyncPrefsStore() {}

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
        String k = buildPairKey(videoKey, commentaryKey);
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(k, 0L);
    }

    public static void saveOffsetMs(Context ctx, String videoKey, String commentaryKey, long offsetMs) {
        if (ctx == null) return;
        String k = buildPairKey(videoKey, commentaryKey);
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(k, offsetMs).apply();
    }

    private static String buildPairKey(String videoKey, String commentaryKey) {
        String v = videoKey != null ? videoKey : "v";
        String c = commentaryKey != null ? commentaryKey : "c";
        return KEY_OFFSET_PREFIX + (v + "|" + c).hashCode();
    }

    private static int clampPct(int v) {
        return Math.max(0, Math.min(100, v));
    }
}
