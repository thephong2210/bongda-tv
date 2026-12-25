package com.bongda.tv.player;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashSet;
import java.util.Set;

/**
 * Persists favorite matches/teams, last-watched match ID, and last successful sync timestamp
 * for instant cache-first TV startup and personalized match pinning.
 */
public final class MatchPrefsStore {

    private static final String PREFS = "bongda_match_prefs";
    private static final String KEY_FAVORITES = "favorite_match_keys";
    private static final String KEY_LAST_WATCHED_ID = "last_watched_match_id";
    private static final String KEY_LAST_FETCH_MS = "last_fetch_epoch_ms";

    private MatchPrefsStore() {}

    public static Set<String> getFavoriteKeys(Context ctx) {
        if (ctx == null) return new HashSet<>();
        Set<String> stored = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getStringSet(KEY_FAVORITES, null);
        return stored != null ? new HashSet<>(stored) : new HashSet<>();
    }

    public static boolean isFavorite(Context ctx, String matchKey) {
        if (matchKey == null || matchKey.isEmpty()) return false;
        return getFavoriteKeys(ctx).contains(matchKey);
    }

    public static boolean toggleFavorite(Context ctx, String matchKey) {
        if (ctx == null || matchKey == null || matchKey.isEmpty()) return false;
        Set<String> set = getFavoriteKeys(ctx);
        boolean added;
        if (set.contains(matchKey)) {
            set.remove(matchKey);
            added = false;
        } else {
            set.add(matchKey);
            added = true;
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putStringSet(KEY_FAVORITES, set)
                .apply();
        return added;
    }

    public static void setLastWatchedMatchId(Context ctx, String matchId) {
        if (ctx == null || matchId == null) return;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_WATCHED_ID, matchId)
                .apply();
    }

    public static String getLastWatchedMatchId(Context ctx) {
        if (ctx == null) return "";
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_LAST_WATCHED_ID, "");
    }

    public static void setLastFetchMs(Context ctx, long epochMs) {
        if (ctx == null) return;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_FETCH_MS, epochMs)
                .apply();
    }

    public static long getLastFetchMs(Context ctx) {
        if (ctx == null) return 0L;
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return sp.getLong(KEY_LAST_FETCH_MS, 0L);
    }
}
