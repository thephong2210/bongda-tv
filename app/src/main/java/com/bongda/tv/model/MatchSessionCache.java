package com.bongda.tv.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Lightweight in-memory snapshot shared between {@code MainActivity} and {@code PlayerActivity}
 * for instant cold-boot recovery and in-player quick match zapping without Intent size limits.
 */
public final class MatchSessionCache {

    private static volatile List<FootballMatch> latestMatches = Collections.emptyList();
    private static volatile long latestFetchMs = 0L;
    private static volatile List<String> latestSources = Collections.emptyList();

    private MatchSessionCache() {}

    public static void update(List<FootballMatch> matches, List<String> activeSources, long fetchedAtMs) {
        latestMatches = matches == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(matches));
        latestSources = activeSources == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(activeSources));
        latestFetchMs = fetchedAtMs;
    }

    public static List<FootballMatch> getLatestMatches() {
        return latestMatches;
    }

    public static List<String> getLatestSources() {
        return latestSources;
    }

    public static long getLatestFetchMs() {
        return latestFetchMs;
    }

    public static List<FootballMatch> getPlayableMatches() {
        List<FootballMatch> src = latestMatches;
        if (src.isEmpty()) return Collections.emptyList();
        List<FootballMatch> out = new ArrayList<>();
        for (FootballMatch m : src) {
            if (m != null && m.hasAnyPlayableStream()) {
                out.add(m);
            }
        }
        return out;
    }
}
