package com.bongda.tv.net;

import com.bongda.tv.model.FootballMatch;
import com.bongda.tv.model.StreamSource;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Lightweight atomic JSON disk cache for instant 0 ms cold-boot match rendering and
 * graceful offline browsing on Android TV.
 */
public final class MatchDiskCache {

    public static final class Snapshot {
        public final List<FootballMatch> matches;
        public final List<String> activeSources;
        public final long fetchedAtMs;

        public Snapshot(List<FootballMatch> matches, List<String> activeSources, long fetchedAtMs) {
            this.matches = matches != null ? matches : Collections.emptyList();
            this.activeSources = activeSources != null ? activeSources : Collections.emptyList();
            this.fetchedAtMs = fetchedAtMs;
        }
    }

    private static final int SCHEMA_VERSION = 1;
    private static final int MAX_CACHE_BYTES = 1024 * 1024; // 1 MB guard
    private static final Object SAVE_LOCK = new Object();

    private MatchDiskCache() {}

    public static boolean save(File cacheFile, List<FootballMatch> matches, List<String> activeSources, long fetchedAtMs) {
        if (cacheFile == null) {
            return false;
        }
        synchronized (SAVE_LOCK) {
            File tmp = null;
            try {
                File parent = cacheFile.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    return false;
                }
                String encoded = encode(matches, activeSources, fetchedAtMs);
                if (encoded == null || encoded.isEmpty()) {
                    return false;
                }
                byte[] bytes = encoded.getBytes(StandardCharsets.UTF_8);
                if (bytes.length > MAX_CACHE_BYTES) {
                    return false;
                }
                tmp = File.createTempFile(cacheFile.getName() + ".", ".tmp", parent);
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(bytes);
                    fos.getFD().sync();
                }
                if (!tmp.renameTo(cacheFile)) {
                    // Atomic rename can fail on rare filesystems if target exists; remove and retry once
                    if (cacheFile.exists() && cacheFile.delete() && tmp.renameTo(cacheFile)) {
                        tmp = null;
                        return true;
                    }
                    try (FileOutputStream fos = new FileOutputStream(cacheFile)) {
                        fos.write(bytes);
                        fos.getFD().sync();
                    }
                } else {
                    tmp = null;
                }
                return true;
            } catch (Throwable ignored) {
                return false;
            } finally {
                if (tmp != null && tmp.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
        }
    }

    public static Snapshot load(File cacheFile) {
        if (cacheFile == null || !cacheFile.isFile() || cacheFile.length() <= 0L
                || cacheFile.length() > MAX_CACHE_BYTES) {
            return null;
        }
        try (FileInputStream fis = new FileInputStream(cacheFile);
             ByteArrayOutputStream out = new ByteArrayOutputStream((int) cacheFile.length())) {
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = fis.read(buf)) >= 0) {
                total += n;
                if (total > MAX_CACHE_BYTES) {
                    return null;
                }
                out.write(buf, 0, n);
            }
            return decode(new String(out.toByteArray(), StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            return null;
        }
    }

    public static String encode(List<FootballMatch> matches, List<String> activeSources, long fetchedAtMs) {
        try {
            JSONObject root = new JSONObject();
            root.put("v", SCHEMA_VERSION);
            root.put("fetchedAtMs", fetchedAtMs);

            JSONArray srcArr = new JSONArray();
            if (activeSources != null) {
                for (String s : activeSources) {
                    if (s != null && !s.isEmpty()) srcArr.put(s);
                }
            }
            root.put("sources", srcArr);

            JSONArray matchArr = new JSONArray();
            if (matches != null) {
                for (FootballMatch m : matches) {
                    if (m == null) continue;
                    JSONObject o = new JSONObject();
                    o.put("id", m.id);
                    o.put("homeTeam", m.homeTeam);
                    o.put("awayTeam", m.awayTeam);
                    o.put("homeLogo", m.homeLogo);
                    o.put("awayLogo", m.awayLogo);
                    o.put("leagueName", m.leagueName);
                    o.put("kickoffEpochMs", m.kickoffEpochMs);
                    o.put("live", m.live);
                    o.put("scoreText", m.scoreText);
                    o.put("sourceTag", m.sourceTag);
                    o.put("competitionLogo", m.competitionLogo);
                    o.put("statusLabel", m.statusLabel);
                    o.put("htScoreText", m.htScoreText);
                    o.put("homeRedCards", m.homeRedCards);
                    o.put("awayRedCards", m.awayRedCards);
                    o.put("ended", m.ended);
                    o.put("videoSources", encodeSources(m.videoSources));
                    o.put("commentarySources", encodeSources(m.commentarySources));
                    matchArr.put(o);
                }
            }
            root.put("matches", matchArr);
            return root.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static Snapshot decode(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) {
            return null;
        }
        try {
            JSONObject root = new JSONObject(rawJson);
            if (root.optInt("v", 0) != SCHEMA_VERSION) {
                return null;
            }
            long fetchedAtMs = root.optLong("fetchedAtMs", 0L);

            List<String> sources = new ArrayList<>();
            JSONArray srcArr = root.optJSONArray("sources");
            if (srcArr != null) {
                for (int i = 0; i < srcArr.length(); i++) {
                    String s = HttpStreamPolicy.sanitizeText(safeOptString(srcArr, i, ""));
                    if (!s.isEmpty()) sources.add(s);
                }
            }

            List<FootballMatch> matches = new ArrayList<>();
            JSONArray matchArr = root.optJSONArray("matches");
            if (matchArr != null) {
                for (int i = 0; i < matchArr.length(); i++) {
                    JSONObject o = matchArr.optJSONObject(i);
                    if (o == null) continue;
                    String league = HttpStreamPolicy.sanitizeText(safeOptString(o, "leagueName", "Bóng đá"));
                    if (league.isEmpty()) league = "Bóng đá";
                    String homeLogo = safeOptString(o, "homeLogo", "").trim();
                    if (!HttpStreamPolicy.isHttpOrHttpsUrl(homeLogo)) homeLogo = "";
                    String awayLogo = safeOptString(o, "awayLogo", "").trim();
                    if (!HttpStreamPolicy.isHttpOrHttpsUrl(awayLogo)) awayLogo = "";
                    String compLogo = safeOptString(o, "competitionLogo", "").trim();
                    if (!HttpStreamPolicy.isHttpOrHttpsUrl(compLogo)) compLogo = "";
                    matches.add(new FootballMatch(
                            HttpStreamPolicy.sanitizeText(safeOptString(o, "id", "")),
                            HttpStreamPolicy.sanitizeText(safeOptString(o, "homeTeam", "")),
                            HttpStreamPolicy.sanitizeText(safeOptString(o, "awayTeam", "")),
                            homeLogo,
                            awayLogo,
                            league,
                            o.optLong("kickoffEpochMs", 0L),
                            o.optBoolean("live", false),
                            HttpStreamPolicy.sanitizeText(safeOptString(o, "scoreText", "")),
                            HttpStreamPolicy.sanitizeText(safeOptString(o, "sourceTag", "")),
                            decodeSources(o.optJSONArray("videoSources")),
                            decodeSources(o.optJSONArray("commentarySources")),
                            compLogo,
                            HttpStreamPolicy.sanitizeText(safeOptString(o, "statusLabel", "")),
                            HttpStreamPolicy.sanitizeText(safeOptString(o, "htScoreText", "")),
                            o.optInt("homeRedCards", 0),
                            o.optInt("awayRedCards", 0),
                            o.optBoolean("ended", false)));
                }
            }
            return new Snapshot(matches, sources, fetchedAtMs);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String safeOptString(JSONObject obj, String key, String fallback) {
        if (obj == null || key == null || obj.isNull(key)) {
            return fallback != null ? fallback : "";
        }
        String val = obj.optString(key, fallback);
        return val != null ? val : (fallback != null ? fallback : "");
    }

    private static String safeOptString(JSONArray arr, int idx, String fallback) {
        if (arr == null || idx < 0 || idx >= arr.length() || arr.isNull(idx)) {
            return fallback != null ? fallback : "";
        }
        String val = arr.optString(idx, fallback);
        return val != null ? val : (fallback != null ? fallback : "");
    }

    private static JSONArray encodeSources(List<StreamSource> list) throws Exception {
        JSONArray arr = new JSONArray();
        if (list == null) return arr;
        for (StreamSource s : list) {
            if (s == null) continue;
            JSONObject o = new JSONObject();
            o.put("id", s.id);
            o.put("label", s.label);
            o.put("url", s.url);
            o.put("referer", s.referer);
            o.put("origin", s.origin);
            o.put("kind", s.kind);
            o.put("qualityLabel", s.qualityLabel);
            o.put("fpsHint", s.fpsHint);
            o.put("vietnameseCommentator", s.vietnameseCommentator);
            o.put("sourceFamily", s.sourceFamily);
            o.put("streamLive", s.streamLive);
            o.put("viewerCount", s.viewerCount);
            o.put("avatarUrl", s.avatarUrl);
            arr.put(o);
        }
        return arr;
    }

    private static List<StreamSource> decodeSources(JSONArray arr) {
        if (arr == null || arr.length() == 0) {
            return Collections.emptyList();
        }
        List<StreamSource> out = new ArrayList<>(arr.length());
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String url = safeOptString(o, "url", "").trim();
            if (!HttpStreamPolicy.isHttpOrHttpsUrl(url)) continue;
            String label = HttpStreamPolicy.sanitizeText(safeOptString(o, "label", "Nguồn phát"));
            if (label.isEmpty()) label = "Nguồn phát";
            String kind = HttpStreamPolicy.sanitizeText(safeOptString(o, "kind", StreamSource.KIND_HLS));
            if (kind.isEmpty()) kind = StreamSource.KIND_HLS;
            String avatar = safeOptString(o, "avatarUrl", "").trim();
            if (!HttpStreamPolicy.isSafeImageUrl(avatar)) avatar = "";
            out.add(new StreamSource(
                    HttpStreamPolicy.sanitizeText(safeOptString(o, "id", "")),
                    label,
                    url,
                    HttpStreamPolicy.sanitizeHeaderValue(safeOptString(o, "referer", "")),
                    HttpStreamPolicy.sanitizeHeaderValue(safeOptString(o, "origin", "")),
                    kind,
                    HttpStreamPolicy.sanitizeText(safeOptString(o, "qualityLabel", "")),
                    (float) o.optDouble("fpsHint", 0.0),
                    o.optBoolean("vietnameseCommentator", false),
                    HttpStreamPolicy.sanitizeText(safeOptString(o, "sourceFamily", "")),
                    o.optBoolean("streamLive", true),
                    o.optInt("viewerCount", 0),
                    avatar));
        }
        return out;
    }
}
