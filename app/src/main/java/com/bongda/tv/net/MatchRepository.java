package com.bongda.tv.net;

import android.util.Log;

import com.bongda.tv.model.FootballMatch;
import com.bongda.tv.model.StreamSource;
import com.bongda.tv.player.VideoQualityPolicy;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.Normalizer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Fetches & merges live football matches and today's schedule concurrently from verified
 * Vietnamese streaming APIs ({@code api.gvapi.cc} and {@code tructiepbongda.ebaclofen.net}),
 * with accurate status decoding (H1/HT/H2/HP/PEN/KT), major-league ranking, and smart club
 * alias deduplication.
 */
public final class MatchRepository {

    public static final class FetchReport {
        public final List<FootballMatch> matches;
        public final List<String> activeSources;
        public final long fetchDurationMs;
        public final long fetchedAtMs;

        public FetchReport(
                List<FootballMatch> matches,
                List<String> activeSources,
                long fetchDurationMs,
                long fetchedAtMs) {
            this.matches = matches != null ? matches : Collections.emptyList();
            this.activeSources = activeSources != null ? activeSources : Collections.emptyList();
            this.fetchDurationMs = Math.max(0L, fetchDurationMs);
            this.fetchedAtMs = fetchedAtMs;
        }
    }

    private static final String TAG = "MatchRepository";
    private static final String[] GVAPI_MATCHES_URLS = {
            "https://api.gvapi.cc/api/matches"
    };
    private static final String[] EBACLOFEN_BASES = {
            "https://tructiepbongda.ebaclofen.net"
    };

    private static final Map<String, String> CLUB_ALIASES = buildClubAliases();
    private static final ThreadPoolExecutor FETCH_POOL = createFetchPool();

    private static ThreadPoolExecutor createFetchPool() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                3,
                3,
                30L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(32),
                r -> {
                    Thread t = new Thread(r, "MatchRepoFetch");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.CallerRunsPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    static ThreadPoolExecutor getFetchPoolForTest() {
        return FETCH_POOL;
    }

    private final DohHttpClient httpClient;

    public MatchRepository(DohHttpClient httpClient) {
        this.httpClient = httpClient;
    }

    public List<FootballMatch> fetchMatches() {
        return fetchMatchesWithReport().matches;
    }

    public FetchReport fetchMatchesWithReport() {
        long startMs = System.currentTimeMillis();
        List<FootballMatch> combined = new ArrayList<>();
        List<String> activeSources = new ArrayList<>();
        Future<List<FootballMatch>> fGv = FETCH_POOL.submit((Callable<List<FootballMatch>>) this::fetchFromGvapi);
        Future<List<FootballMatch>> fEbLive = FETCH_POOL.submit(
                (Callable<List<FootballMatch>>) () -> fetchFromEbaclofen("/api/livestream/matches/?filter=live", true));
        Future<List<FootballMatch>> fEbToday = FETCH_POOL.submit(
                (Callable<List<FootballMatch>>) () -> fetchFromEbaclofen("/api/livestream/matches/?day=today", false));

        long deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
        List<FootballMatch> gvMatches = awaitFuture(fGv, deadlineNs);
        List<FootballMatch> ebLive = awaitFuture(fEbLive, deadlineNs);
        List<FootballMatch> ebToday = awaitFuture(fEbToday, deadlineNs);

        if (!gvMatches.isEmpty()) {
            activeSources.add("VeBo");
            combined.addAll(gvMatches);
        }
        if (!ebLive.isEmpty() || !ebToday.isEmpty()) {
            activeSources.add("Hoa Đào");
            combined.addAll(ebLive);
            combined.addAll(ebToday);
        }

        List<FootballMatch> merged = mergeMatches(combined);
        merged.sort(MatchRepository::compareMatches);
        long now = System.currentTimeMillis();
        return new FetchReport(merged, activeSources, now - startMs, now);
    }

    private static List<FootballMatch> awaitFuture(Future<List<FootballMatch>> future, long deadlineNs) {
        try {
            long remMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()));
            List<FootballMatch> res = future.get(remMs, TimeUnit.MILLISECONDS);
            return res != null ? res : Collections.emptyList();
        } catch (Throwable ignored) {
            future.cancel(true);
            return Collections.emptyList();
        }
    }

    public static int compareMatches(FootballMatch a, FootballMatch b) {
        if (a.live != b.live) {
            return a.live ? -1 : 1;
        }
        if (a.ended != b.ended) {
            return a.ended ? 1 : -1;
        }
        if (a.live) {
            int tierA = a.hasDualSyncStreams() ? 0 : (a.hasAnyPlayableStream() ? 1 : 2);
            int tierB = b.hasDualSyncStreams() ? 0 : (b.hasAnyPlayableStream() ? 1 : 2);
            if (tierA != tierB) return Integer.compare(tierA, tierB);
            int leagueDiff = Integer.compare(leaguePriorityScore(b.leagueName), leaguePriorityScore(a.leagueName));
            if (leagueDiff != 0) return leagueDiff;
            return Long.compare(b.kickoffEpochMs, a.kickoffEpochMs);
        }
        // Upcoming: prioritize major leagues starting soon (within same 3h bucket) or plain chronological
        long bucketA = a.kickoffEpochMs > 0L ? (a.kickoffEpochMs / (3L * 3600_000L)) : Long.MAX_VALUE;
        long bucketB = b.kickoffEpochMs > 0L ? (b.kickoffEpochMs / (3L * 3600_000L)) : Long.MAX_VALUE;
        if (bucketA != bucketB) return Long.compare(bucketA, bucketB);
        int leagueDiff = Integer.compare(leaguePriorityScore(b.leagueName), leaguePriorityScore(a.leagueName));
        if (leagueDiff != 0) return leagueDiff;
        return Long.compare(a.kickoffEpochMs, b.kickoffEpochMs);
    }

    public static int leaguePriorityScore(String leagueName) {
        String low = normalizeBasic(leagueName);
        if (low.isEmpty()) return 0;
        if (low.contains("world cup") || low.contains("the gioi") || low.contains("euro")
                || low.contains("champions league") || low.contains("c1") || low.contains("ucl")) {
            return 100;
        }
        if (low.contains("ngoai hang anh") || low.contains("premier league") || low.contains("epl")) {
            return 95;
        }
        if (low.contains("viet nam") || low.contains("vietnam") || low.contains("aff")
                || low.contains("asean") || low.contains("v-league") || low.contains("v.league")
                || low.contains("vleague") || low.contains("seagames") || low.contains("sea games")) {
            return 92;
        }
        if (low.contains("la liga") || low.contains("tay ban nha") || low.contains("primera")) {
            return 88;
        }
        if (low.contains("serie a") || low.contains("bong da y")) {
            return 85;
        }
        if (low.contains("bundesliga") || low.contains("duc")) {
            return 82;
        }
        if (low.contains("ligue 1") || low.contains("phap")) {
            return 78;
        }
        if (low.contains("europa") || low.contains("c2") || low.contains("conference")
                || low.contains("fa cup") || low.contains("carabao") || low.contains("copa del rey")) {
            return 74;
        }
        if (low.contains("afc") || low.contains("saudi") || low.contains("j-league")
                || low.contains("j.league") || low.contains("k-league") || low.contains("mls")) {
            return 55;
        }
        if (low.contains("u19") || low.contains("u20") || low.contains("u17")
                || low.contains("reserve") || low.contains("du bi") || low.contains("nu ")) {
            return 5;
        }
        return 25;
    }

    public static String decodeStatusLabel(int statusId) {
        switch (statusId) {
            case 2:
                return "H1";
            case 3:
                return "HT";
            case 4:
                return "H2";
            case 5:
                return "HP";
            case 6:
                return "HP2";
            case 7:
                return "PEN";
            case 8:
                return "KT";
            case 9:
                return "HOÃN";
            case 10:
            case 12:
                return "HỦY";
            default:
                return "";
        }
    }

    private static boolean isEndedStatus(int statusId) {
        return statusId == 8 || statusId == 9 || statusId == 10 || statusId == 12 || statusId == 13;
    }

    private static boolean isLiveStatus(int statusId) {
        return statusId >= 2 && statusId <= 7;
    }

    private static boolean isPostponedOrCancelledStatus(int statusId) {
        return statusId == 9 || statusId == 10 || statusId == 12;
    }

    static String safeOptString(JSONObject obj, String key, String fallback) {
        if (obj == null || key == null || obj.isNull(key)) {
            return fallback != null ? fallback : "";
        }
        String val = obj.optString(key, fallback);
        return val != null ? val : (fallback != null ? fallback : "");
    }

    static String safeOptString(JSONArray arr, int idx, String fallback) {
        if (arr == null || idx < 0 || idx >= arr.length() || arr.isNull(idx)) {
            return fallback != null ? fallback : "";
        }
        String val = arr.optString(idx, fallback);
        return val != null ? val : (fallback != null ? fallback : "");
    }

    private List<FootballMatch> fetchFromGvapi() {
        for (String base : GVAPI_MATCHES_URLS) {
            try {
                String url = base + "?t=" + System.currentTimeMillis();
                String body = httpClient.getString(url, "https://vebotv.show/", "https://vebotv.show");
                return parseGvapiMatchesJson(body);
            } catch (Throwable t) {
                Log.w(TAG, "VeBo feed fetch failed: " + t.getClass().getSimpleName());
            }
        }
        return Collections.emptyList();
    }

    private List<FootballMatch> fetchFromEbaclofen(String path, boolean forceLiveFlag) {
        for (String base : EBACLOFEN_BASES) {
            try {
                String body = httpClient.getString(base + path, base + "/", base);
                return parseEbaclofenMatchesJson(body, forceLiveFlag);
            } catch (Throwable t) {
                Log.w(TAG, "HoaDao feed fetch failed: " + t.getClass().getSimpleName());
            }
        }
        return Collections.emptyList();
    }

    public static List<FootballMatch> parseGvapiMatchesJson(String rawJson) {
        List<FootballMatch> out = new ArrayList<>();
        if (rawJson == null || rawJson.trim().isEmpty()) {
            return out;
        }
        try {
            JSONObject root = new JSONObject(rawJson);
            JSONObject dataObj = root.optJSONObject("data");
            if (dataObj == null) {
                return out;
            }
            Iterator<String> keys = dataObj.keys();
            while (keys.hasNext()) {
                String slug = keys.next();
                JSONObject m = dataObj.optJSONObject(slug);
                if (m == null) {
                    continue;
                }
                int sportId = m.optInt("sportId", m.optInt("sport_id", 1));
                if (sportId != 1) {
                    continue; // Football only
                }
                String home = HttpStreamPolicy.sanitizeText(safeOptString(m, "homeTeamName", ""));
                String away = HttpStreamPolicy.sanitizeText(safeOptString(m, "awayTeamName", ""));
                if (home.isEmpty() && away.isEmpty()) {
                    continue;
                }
                String matchId = safeOptString(m, "matchId", slug);
                if (matchId.isEmpty()) matchId = slug;
                String league = HttpStreamPolicy.sanitizeText(safeOptString(m, "competitionName", "Bóng đá"));
                if (league.isEmpty()) league = "Bóng đá";
                String compLogo = safeOptString(m, "competitionLogo", "").trim();
                long kickoffSec = m.optLong("matchTime", m.optLong("match_time", 0L));
                long kickoffMs = kickoffSec > 1_000_000_000_000L ? kickoffSec : kickoffSec * 1000L;
                int status = m.optInt("matchStatus", m.optInt("match_status", 0));
                boolean isEnded = isEndedStatus(status);
                boolean isLive = isLiveStatus(status);
                String statusLabel = decodeStatusLabel(status);

                JSONArray hArr = m.optJSONArray("homeScore");
                JSONArray aArr = m.optJSONArray("awayScore");
                String score = "";
                String htScore = "";
                int homeRed = extractScoreAt(hArr, 2, 0);
                int awayRed = extractScoreAt(aArr, 2, 0);
                if ((isLive || isEnded) && !isPostponedOrCancelledStatus(status)) {
                    int hs = extractFirstScore(hArr);
                    int as = extractFirstScore(aArr);
                    if (hs >= 0 && as >= 0) {
                        score = hs + " - " + as;
                    }
                    int hht = extractScoreAt(hArr, 1, -1);
                    int aht = extractScoreAt(aArr, 1, -1);
                    if (hht >= 0 && aht >= 0 && (status >= 3)) {
                        htScore = "HT " + hht + "-" + aht;
                    }
                }

                List<StreamSource> videos = new ArrayList<>();
                String videoUrl = safeOptString(m, "videoUrl", "").trim();
                if (!isValidHttpStreamUrl(videoUrl)) {
                    videoUrl = safeOptString(m, "video_url", "").trim();
                }
                if (isValidHttpStreamUrl(videoUrl)) {
                    float fps = VideoQualityPolicy.inferFpsHint(30f, "", videoUrl);
                    String qLabel = VideoQualityPolicy.inferQualityLabel("1080p", "", videoUrl, fps);
                    String srcLabel = VideoQualityPolicy.is4kSource(qLabel, "", videoUrl)
                            ? "Nguồn 4K UHD Sân"
                            : "Nguồn HD Sân (1080p)";
                    videos.add(new StreamSource(
                            "gv_vid_" + matchId,
                            srcLabel,
                            videoUrl,
                            "",
                            "",
                            inferKind(videoUrl),
                            qLabel,
                            fps,
                            false,
                            "VeBo HD",
                            isLive,
                            0,
                            ""));
                }

                List<StreamSource> comms = new ArrayList<>();
                JSONArray anchors = m.optJSONArray("anchorAppointmentVoList");
                if (anchors != null) {
                    List<JSONObject> sortedAnchors = new ArrayList<>(anchors.length());
                    for (int i = 0; i < anchors.length(); i++) {
                        JSONObject anc = anchors.optJSONObject(i);
                        if (anc != null) sortedAnchors.add(anc);
                    }
                    sortedAnchors.sort((x, y) -> {
                        boolean lx = x.optInt("liveStatus", 0) == 2;
                        boolean ly = y.optInt("liveStatus", 0) == 2;
                        if (lx != ly) return lx ? -1 : 1;
                        return Integer.compare(y.optInt("visitHistory", 0), x.optInt("visitHistory", 0));
                    });
                    for (int i = 0; i < sortedAnchors.size(); i++) {
                        JSONObject anc = sortedAnchors.get(i);
                        // Deliberately ignore anc.optString("houseName") as it often holds stale titles
                        String nick = HttpStreamPolicy.sanitizeText(safeOptString(anc, "nickName", ""));
                        if (nick.isEmpty()) {
                            nick = "BLV Tiếng Việt #" + (i + 1);
                        }
                        String uid = safeOptString(anc, "uid", String.valueOf(i));
                        if (uid.isEmpty()) uid = String.valueOf(i);
                        boolean ancLive = anc.optInt("liveStatus", 1) == 2;
                        int viewers = anc.optInt("visitHistory", anc.optInt("fansCount", 0));
                        String avatar = safeOptString(anc, "userImage", "").trim();
                        String hls2 = safeOptString(anc, "playStreamAddress2", "").trim();
                        if (isValidHttpStreamUrl(hls2)) {
                            float hlsFps = VideoQualityPolicy.inferFpsHint(30f, nick, hls2);
                            String hlsQuality = VideoQualityPolicy.inferQualityLabel("720p30", nick, hls2, hlsFps);
                            comms.add(new StreamSource(
                                    "gv_hls2_" + uid,
                                    nick + " (VeBo HLS)",
                                    hls2,
                                    "",
                                    "",
                                    StreamSource.KIND_HLS,
                                    hlsQuality,
                                    hlsFps,
                                    true,
                                    "VeBo",
                                    ancLive,
                                    viewers,
                                    avatar));
                        }
                        JSONArray servers = anc.optJSONArray("servers");
                        if (servers != null) {
                            for (int s = 0; s < servers.length(); s++) {
                                String srvUrl = safeOptString(servers, s, "").trim();
                                if (isValidHttpStreamUrl(srvUrl) && !srvUrl.equals(hls2)) {
                                    float srvFps = VideoQualityPolicy.inferFpsHint(30f, nick, srvUrl);
                                    String srvQuality = VideoQualityPolicy.inferQualityLabel("720p", nick, srvUrl, srvFps);
                                    comms.add(new StreamSource(
                                            "gv_srv_" + uid + "_" + s,
                                            nick + " (Dự phòng TSC)",
                                            srvUrl,
                                            "",
                                            "",
                                            inferKind(srvUrl),
                                            srvQuality,
                                            srvFps,
                                            true,
                                            "VeBo",
                                            ancLive,
                                            viewers,
                                            avatar));
                                }
                            }
                        }
                    }
                }

                out.add(new FootballMatch(
                        "gv:" + matchId,
                        home,
                        away,
                        safeOptString(m, "homeTeamLogo", "").trim(),
                        safeOptString(m, "awayTeamLogo", "").trim(),
                        league,
                        kickoffMs,
                        isLive,
                        score,
                        "VeBo",
                        videos,
                        comms,
                        compLogo,
                        statusLabel,
                        htScore,
                        homeRed,
                        awayRed,
                        isEnded));
            }
        } catch (Throwable t) {
            Log.w(TAG, "VeBo JSON parse failed: " + t.getClass().getSimpleName());
        }
        return out;
    }

    public static List<FootballMatch> parseEbaclofenMatchesJson(String rawJson, boolean forceLiveFlag) {
        List<FootballMatch> out = new ArrayList<>();
        if (rawJson == null || rawJson.trim().isEmpty()) {
            return out;
        }
        try {
            JSONObject root = new JSONObject(rawJson);
            JSONObject data = root.optJSONObject("data");
            if (data == null) {
                return out;
            }
            JSONObject rel = data.optJSONObject("relation");
            Map<String, JSONObject> teamsById = indexById(rel != null ? rel.optJSONArray("teams") : null);
            Map<String, JSONObject> compsById = indexById(rel != null ? rel.optJSONArray("competitions") : null);

            JSONArray matches = data.optJSONArray("matches");
            if (matches == null) {
                return out;
            }
            for (int i = 0; i < matches.length(); i++) {
                JSONObject item = matches.optJSONObject(i);
                if (item == null) continue;
                JSONObject info = item.optJSONObject("info");
                if (info == null) continue;

                String matchId = safeOptString(item, "id", "");
                if (matchId.isEmpty()) matchId = safeOptString(info, "id", String.valueOf(i));
                if (matchId.isEmpty()) matchId = String.valueOf(i);
                String homeId = safeOptString(info, "homeTeamId", "");
                String awayId = safeOptString(info, "awayTeamId", "");
                String compId = safeOptString(info, "competitionId", "");

                JSONObject homeObj = teamsById.get(homeId);
                JSONObject awayObj = teamsById.get(awayId);
                JSONObject compObj = compsById.get(compId);

                String homeName = HttpStreamPolicy.sanitizeText(
                        homeObj != null ? safeOptString(homeObj, "name", "") : homeId);
                String awayName = HttpStreamPolicy.sanitizeText(
                        awayObj != null ? safeOptString(awayObj, "name", "") : awayId);
                if (homeName.isEmpty() && awayName.isEmpty()) {
                    continue;
                }
                String homeLogo = homeObj != null ? safeOptString(homeObj, "logo", "").trim() : "";
                String awayLogo = awayObj != null ? safeOptString(awayObj, "logo", "").trim() : "";
                String leagueName = "Bóng đá";
                if (compObj != null) {
                    String rawLeague = safeOptString(compObj, "name", "");
                    if (rawLeague.isEmpty()) {
                        rawLeague = safeOptString(compObj, "shortName", "");
                    }
                    String sanitizedLeague = HttpStreamPolicy.sanitizeText(rawLeague);
                    if (!sanitizedLeague.isEmpty()) {
                        leagueName = sanitizedLeague;
                    }
                }
                String compLogo = compObj != null ? safeOptString(compObj, "logo", "").trim() : "";

                long kickoffMs = parseIsoTimestampMs(safeOptString(info, "matchTime", ""));
                int statusId = info.optInt("statusId", 1);
                boolean isEnded = isEndedStatus(statusId);
                boolean isLive = !isEnded && (isLiveStatus(statusId) || (forceLiveFlag && statusId != 1));
                String statusLabel = decodeStatusLabel(statusId);
                if (statusLabel.isEmpty() && isLive) {
                    statusLabel = "LIVE";
                }

                JSONArray hScores = info.optJSONArray("homeScores");
                JSONArray aScores = info.optJSONArray("awayScores");
                String score = "";
                String htScore = "";
                int homeRed = extractScoreAt(hScores, 2, 0);
                int awayRed = extractScoreAt(aScores, 2, 0);
                if ((isLive || isEnded) && !isPostponedOrCancelledStatus(statusId)) {
                    int hs = extractFirstScore(hScores);
                    int as = extractFirstScore(aScores);
                    if (hs >= 0 && as >= 0) {
                        score = hs + " - " + as;
                    }
                    int hht = extractScoreAt(hScores, 1, -1);
                    int aht = extractScoreAt(aScores, 1, -1);
                    if (hht >= 0 && aht >= 0 && statusId >= 3) {
                        htScore = "HT " + hht + "-" + aht;
                    }
                }

                List<StreamSource> videos = new ArrayList<>();
                List<StreamSource> comms = new ArrayList<>();
                JSONObject ls = item.optJSONObject("livestreams");
                JSONArray links = ls != null ? ls.optJSONArray("links") : null;
                if (links != null) {
                    for (int j = 0; j < links.length(); j++) {
                        JSONObject lnk = links.optJSONObject(j);
                        if (lnk == null || !lnk.optBoolean("isStreaming", true)) continue;
                        String commentName = HttpStreamPolicy.sanitizeText(
                                safeOptString(lnk, "commentator", "BLV"));
                        if (commentName.isEmpty()) commentName = "BLV";
                        String srcType = safeOptString(lnk, "commentatorSource", "").trim().toUpperCase(Locale.US);
                        String liveId = safeOptString(lnk, "liveId", String.valueOf(j));
                        if (liveId.isEmpty()) liveId = String.valueOf(j);
                        String hlsUrl = safeOptString(lnk, "linkHls", "").trim();
                        String baseUrl = safeOptString(lnk, "url", "").trim();

                        if ("NHADAI".equals(srcType)) {
                            // On NHADAI, url (station1-global.ebaclofen.org) works reliably (1080p25 / 720p60 / 4K if provided)
                            if (isValidHttpStreamUrl(baseUrl)) {
                                float fps = VideoQualityPolicy.inferFpsHint(25f, commentName, baseUrl);
                                String qLabel = VideoQualityPolicy.inferQualityLabel("1080p25", commentName, baseUrl, fps);
                                videos.add(new StreamSource(
                                        "eb_nhadai_" + liveId,
                                        formatNhadaiLabel(commentName),
                                        baseUrl,
                                        "",
                                        "",
                                        StreamSource.KIND_HLS,
                                        qLabel,
                                        fps,
                                        false,
                                        "Hoa Đào",
                                        true,
                                        0,
                                        ""));
                            }
                        } else {
                            // On VSC, linkHls (wncdnhls-global.losartang.org) returns 200 OK; url returns 403
                            String picked = isValidHttpStreamUrl(hlsUrl) ? hlsUrl : baseUrl;
                            if (isValidHttpStreamUrl(picked)) {
                                float fps = VideoQualityPolicy.inferFpsHint(30f, commentName, picked);
                                String qLabel = VideoQualityPolicy.inferQualityLabel("720p30", commentName, picked, fps);
                                comms.add(new StreamSource(
                                        "eb_vsc_" + liveId,
                                        formatVscLabel(commentName),
                                        picked,
                                        "",
                                        "",
                                        StreamSource.KIND_HLS,
                                        qLabel,
                                        fps,
                                        true,
                                        "Hoa Đào",
                                        true,
                                        0,
                                        ""));
                            }
                        }
                    }
                }

                out.add(new FootballMatch(
                        "eb:" + matchId,
                        homeName,
                        awayName,
                        homeLogo,
                        awayLogo,
                        leagueName,
                        kickoffMs,
                        isLive,
                        score,
                        "Hoa Đào",
                        videos,
                        comms,
                        compLogo,
                        statusLabel,
                        htScore,
                        homeRed,
                        awayRed,
                        isEnded));
            }
        } catch (Throwable t) {
            Log.w(TAG, "HoaDao JSON parse failed: " + t.getClass().getSimpleName());
        }
        return out;
    }

    public static List<FootballMatch> mergeMatches(List<FootballMatch> rawList) {
        Map<String, List<FootballMatch>> buckets = new LinkedHashMap<>();
        for (FootballMatch m : rawList) {
            if (m == null) continue;
            String key = buildTeamMergeKey(m);
            List<FootballMatch> group = buckets.get(key);
            if (group == null) {
                group = new ArrayList<>();
                group.add(m);
                buckets.put(key, group);
                continue;
            }
            boolean merged = false;
            for (int i = 0; i < group.size(); i++) {
                FootballMatch existing = group.get(i);
                if (isSameFixtureTimeWindow(existing, m)) {
                    group.set(i, combinePair(existing, m));
                    merged = true;
                    break;
                }
            }
            if (!merged) {
                group.add(m);
            }
        }
        List<FootballMatch> out = new ArrayList<>();
        for (List<FootballMatch> g : buckets.values()) {
            out.addAll(g);
        }
        return out;
    }

    public static String buildTeamMergeKey(FootballMatch m) {
        return normalizeName(m.homeTeam) + "|" + normalizeName(m.awayTeam);
    }

    private static boolean isSameFixtureTimeWindow(FootballMatch a, FootballMatch b) {
        if (a.live && b.live) {
            return true;
        }
        if (a.kickoffEpochMs <= 0L || b.kickoffEpochMs <= 0L) {
            return true;
        }
        return Math.abs(a.kickoffEpochMs - b.kickoffEpochMs) <= 2L * 3600_000L;
    }

    private static FootballMatch combinePair(FootballMatch a, FootballMatch b) {
        List<StreamSource> mergedVids = new ArrayList<>(a.videoSources);
        for (StreamSource v : b.videoSources) {
            if (!containsUrl(mergedVids, v.url)) {
                mergedVids.add(v);
            }
        }
        List<StreamSource> mergedComms = new ArrayList<>(a.commentarySources);
        for (StreamSource c : b.commentarySources) {
            if (!containsUrl(mergedComms, c.url)) {
                mergedComms.add(c);
            }
        }
        String srcTag = a.sourceTag.contains(b.sourceTag) || b.sourceTag.isEmpty()
                ? a.sourceTag
                : (a.sourceTag.isEmpty() ? b.sourceTag : a.sourceTag + " + " + b.sourceTag);
        // Prefer live over non-live; when both are live, prefer the more advanced match period
        // (e.g., H2/HT over a stale H1 feed) so statusLabel and htScoreText stay consistent.
        // When neither is live, prefer ended (KT/HOÃN/HỦY) over a stale non-ended duplicate.
        boolean mergedLive = a.live || b.live;
        boolean aEnded = a.ended || (!a.live && isTerminalStatusLabel(a.statusLabel));
        boolean bEnded = b.ended || (!b.live && isTerminalStatusLabel(b.statusLabel));
        boolean mergedEnded = !mergedLive && (aEnded || bEnded);
        FootballMatch primary;
        if (!a.live && b.live) {
            primary = b;
        } else if (a.live && !b.live) {
            primary = a;
        } else if (a.live && b.live
                && statusProgressRank(b.statusLabel) > statusProgressRank(a.statusLabel)) {
            primary = b;
        } else if (!mergedLive && !aEnded && bEnded) {
            primary = b;
        } else if (!mergedLive && aEnded && !bEnded) {
            primary = a;
        } else if (aEnded && bEnded
                && statusProgressRank(b.statusLabel) > statusProgressRank(a.statusLabel)) {
            primary = b;
        } else {
            primary = a;
        }
        FootballMatch secondary = (primary == a) ? b : a;
        boolean primaryEnded = (primary == a) ? aEnded : bEnded;
        boolean secondaryEnded = (secondary == a) ? aEnded : bEnded;
        String statusLbl;
        if (!primary.statusLabel.isEmpty()) {
            statusLbl = primary.statusLabel;
        } else if ((mergedLive && (secondaryEnded || isTerminalStatusLabel(secondary.statusLabel)))
                || (mergedEnded && isLiveStatusLabel(secondary.statusLabel))) {
            statusLbl = "";
        } else {
            statusLbl = secondary.statusLabel;
        }
        String primaryHt = isHtAllowedForState(primary.live, primaryEnded, primary.statusLabel)
                ? primary.htScoreText : "";
        String secondaryHt = isHtAllowedForState(secondary.live, secondaryEnded, secondary.statusLabel)
                ? secondary.htScoreText : "";
        String ht = !primaryHt.isEmpty() ? primaryHt : secondaryHt;
        if ("H1".equalsIgnoreCase(statusLbl)
                || (mergedLive && statusLbl.isEmpty())
                || (!mergedLive && !mergedEnded)) {
            ht = "";
        }
        String score = !primary.scoreText.isEmpty() ? primary.scoreText : secondary.scoreText;
        String homeLogo = HttpStreamPolicy.isSafeImageUrl(a.homeLogo) ? a.homeLogo : b.homeLogo;
        String awayLogo = HttpStreamPolicy.isSafeImageUrl(a.awayLogo) ? a.awayLogo : b.awayLogo;
        String cLogo = HttpStreamPolicy.isSafeImageUrl(a.competitionLogo) ? a.competitionLogo : b.competitionLogo;
        return new FootballMatch(
                pickCanonicalMatchId(a.id, b.id),
                pickBetterTeamName(a.homeTeam, b.homeTeam),
                pickBetterTeamName(a.awayTeam, b.awayTeam),
                homeLogo,
                awayLogo,
                pickBetterLeagueName(a.leagueName, b.leagueName),
                a.kickoffEpochMs > 0L && b.kickoffEpochMs > 0L
                        ? Math.min(a.kickoffEpochMs, b.kickoffEpochMs)
                        : (a.kickoffEpochMs > 0L ? a.kickoffEpochMs : b.kickoffEpochMs),
                mergedLive,
                score,
                srcTag,
                mergedVids,
                mergedComms,
                cLogo,
                statusLbl,
                ht,
                Math.max(a.homeRedCards, b.homeRedCards),
                Math.max(a.awayRedCards, b.awayRedCards),
                mergedEnded);
    }

    private static String pickCanonicalMatchId(String idA, String idB) {
        String a = idA != null ? idA.trim() : "";
        String b = idB != null ? idB.trim() : "";
        if (a.isEmpty()) return b;
        if (b.isEmpty()) return a;
        boolean aGv = a.startsWith("gv:");
        boolean bGv = b.startsWith("gv:");
        if (aGv != bGv) {
            return aGv ? a : b;
        }
        return a.compareTo(b) <= 0 ? a : b;
    }

    private static boolean isDefaultLeagueName(String league) {
        if (league == null || league.trim().isEmpty()) {
            return true;
        }
        return "bong da".equals(normalizeBasic(league));
    }

    private static String pickBetterLeagueName(String leagueA, String leagueB) {
        String a = leagueA != null ? leagueA.trim() : "";
        String b = leagueB != null ? leagueB.trim() : "";
        boolean defA = isDefaultLeagueName(a);
        boolean defB = isDefaultLeagueName(b);
        if (defA != defB) {
            return defA ? (b.isEmpty() ? "Bóng đá" : b) : (a.isEmpty() ? "Bóng đá" : a);
        }
        if (a.isEmpty()) return b.isEmpty() ? "Bóng đá" : b;
        if (b.isEmpty()) return a;
        int scoreDiff = Integer.compare(leaguePriorityScore(a), leaguePriorityScore(b));
        if (scoreDiff != 0) {
            return scoreDiff > 0 ? a : b;
        }
        if (a.length() != b.length()) {
            return a.length() > b.length() ? a : b;
        }
        return a.compareTo(b) <= 0 ? a : b;
    }

    private static String pickBetterTeamName(String teamA, String teamB) {
        String a = teamA != null ? teamA.trim() : "";
        String b = teamB != null ? teamB.trim() : "";
        if (a.isEmpty()) return b;
        if (b.isEmpty()) return a;
        if (a.length() != b.length()) {
            return a.length() > b.length() ? a : b;
        }
        int nonAsciiA = countNonAscii(a);
        int nonAsciiB = countNonAscii(b);
        if (nonAsciiA != nonAsciiB) {
            return nonAsciiA > nonAsciiB ? a : b;
        }
        return a.compareTo(b) <= 0 ? a : b;
    }

    private static int countNonAscii(String s) {
        int count = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x7F) {
                count++;
            }
        }
        return count;
    }

    private static boolean containsUrl(List<StreamSource> list, String url) {
        for (StreamSource s : list) {
            if (s.url.equals(url)) return true;
        }
        return false;
    }

    public static String normalizeBasic(String s) {
        if (s == null) return "";
        String nfd = Normalizer.normalize(s, Normalizer.Form.NFD);
        return nfd.replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ', 'd')
                .replace('Đ', 'd')
                .toLowerCase(Locale.US)
                .trim();
    }

    static int statusProgressRank(String statusLabel) {
        if (statusLabel == null) return 0;
        switch (statusLabel.trim().toUpperCase(Locale.US)) {
            case "LIVE":
                return 1;
            case "H1":
                return 2;
            case "HT":
                return 3;
            case "H2":
                return 4;
            case "HP":
                return 5;
            case "HP2":
                return 6;
            case "PEN":
                return 7;
            case "KT":
                return 8;
            default:
                return 0;
        }
    }

    private static boolean isTerminalStatusLabel(String statusLabel) {
        if (statusLabel == null) return false;
        String up = statusLabel.trim().toUpperCase(new Locale("vi", "VN"));
        return "KT".equals(up) || "HOÃN".equals(up) || "HỦY".equals(up);
    }

    private static boolean isLiveStatusLabel(String statusLabel) {
        if (statusLabel == null) return false;
        switch (statusLabel.trim().toUpperCase(Locale.US)) {
            case "LIVE":
            case "H1":
            case "HT":
            case "H2":
            case "HP":
            case "HP2":
            case "PEN":
                return true;
            default:
                return false;
        }
    }

    private static boolean isHtAllowedForState(boolean live, boolean ended, String statusLabel) {
        if (!live && !ended) {
            return false;
        }
        String status = statusLabel == null ? "" : statusLabel.trim();
        if ("H1".equalsIgnoreCase(status)) {
            return false;
        }
        return !live || !status.isEmpty();
    }

    static String formatVscLabel(String commentName) {
        String clean = commentName == null
                ? ""
                : Normalizer.normalize(commentName, Normalizer.Form.NFC)
                        .replaceAll("[\\s\\p{Z}]+", " ")
                        .trim();
        if (clean.isEmpty() || "blv".equals(normalizeBasic(clean))) {
            return "BLV Tiếng Việt (Hoa Đào)";
        }
        if (clean.regionMatches(true, 0, "BLV ", 0, 4)) {
            String rest = clean.substring(4).trim();
            if (rest.isEmpty()) {
                return "BLV Tiếng Việt (Hoa Đào)";
            }
            return "BLV " + rest + " (Hoa Đào)";
        }
        return "BLV " + clean + " (Hoa Đào)";
    }

    static String formatNhadaiLabel(String commentName) {
        String clean = commentName == null
                ? ""
                : Normalizer.normalize(commentName, Normalizer.Form.NFC)
                        .replaceAll("[\\s\\p{Z}]+", " ")
                        .trim();
        if (clean.isEmpty()) {
            return "Nhà Đài HD";
        }
        String stripped = clean;
        while (true) {
            String prev = stripped;
            String norm = normalizeBasic(stripped).replaceAll("[\\s\\p{Z}]+", " ");
            if ("blv".equals(norm) || "nha dai".equals(norm) || "nhadai".equals(norm)
                    || "nha dai hd".equals(norm) || "nhadai hd".equals(norm)) {
                return "Nhà Đài HD";
            }
            stripped = stripped.replaceFirst(
                    "(?iu)^nh[àáảãạa](?:[\\s\\p{Z}]+[đd][àáảãạa]i|[đd][àáảãạa]i)(?:[\\s\\p{Z}]+hd)?(?=[\\s\\p{Z}\\-:–—(]|$)",
                    "").trim();
            stripped = stripped.replaceFirst("^[\\s\\p{Z}\\-:–—]+", "").trim();
            if (stripped.length() >= 2 && stripped.charAt(0) == '('
                    && stripped.charAt(stripped.length() - 1) == ')'
                    && stripped.lastIndexOf('(') == 0
                    && stripped.indexOf(')') == stripped.length() - 1) {
                stripped = stripped.substring(1, stripped.length() - 1).trim();
            }
            if (stripped.equals(prev)) {
                break;
            }
        }
        if (stripped.isEmpty()) {
            return "Nhà Đài HD";
        }
        String normStripped = normalizeBasic(stripped).replaceAll("[\\s\\p{Z}]+", " ");
        if ("hd".equals(normStripped) || "blv".equals(normStripped)
                || "nha dai".equals(normStripped) || "nhadai".equals(normStripped)
                || "nha dai hd".equals(normStripped) || "nhadai hd".equals(normStripped)) {
            return "Nhà Đài HD";
        }
        return "Nhà Đài HD (" + stripped + ")";
    }

    public static String normalizeName(String s) {
        if (s == null) return "";
        String ascii = normalizeBasic(s);
        String[] parts = ascii.split("[^a-z0-9]+");
        StringBuilder core = new StringBuilder();
        StringBuilder coreWithoutHonorific = new StringBuilder();
        StringBuilder ageSuffix = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty() || "fc".equals(p) || "cf".equals(p) || "sc".equals(p)
                    || "clb".equals(p) || "afc".equals(p)) {
                continue;
            }
            if ("u17".equals(p) || "u19".equals(p) || "u20".equals(p)
                    || "u21".equals(p) || "u22".equals(p) || "u23".equals(p)) {
                ageSuffix.append(p);
            } else {
                core.append(p);
                if (!"royal".equals(p)) {
                    coreWithoutHonorific.append(p);
                }
            }
        }
        String rawKey = coreWithoutHonorific.length() > 0
                ? coreWithoutHonorific.toString()
                : core.toString();
        String canonical = CLUB_ALIASES.get(rawKey);
        if (canonical != null) {
            return canonical + ageSuffix;
        }
        return rawKey + ageSuffix;
    }

    private static Map<String, String> buildClubAliases() {
        Map<String, String> m = new HashMap<>();
        m.put("manutd", "manchesterunited");
        m.put("mu", "manchesterunited");
        m.put("manunited", "manchesterunited");
        m.put("manchesterutd", "manchesterunited");
        m.put("mancity", "manchestercity");
        m.put("spurs", "tottenhamhotspur");
        m.put("tottenham", "tottenhamhotspur");
        m.put("wolves", "wolverhamptonwanderers");
        m.put("wolverhampton", "wolverhamptonwanderers");
        m.put("nottmforest", "nottinghamforest");
        m.put("brighton", "brightonhovealbion");
        m.put("westham", "westhamunited");
        m.put("newcastle", "newcastleunited");
        m.put("psg", "parissaintgermain");
        m.put("barca", "barcelona");
        m.put("inter", "intermilan");
        m.put("internazionale", "intermilan");
        m.put("juve", "juventus");
        m.put("bayern", "bayernmunich");
        m.put("bayernmunchen", "bayernmunich");
        m.put("dortmund", "borussiadortmund");
        m.put("gladbach", "borussiamonchengladbach");
        m.put("leverkusen", "bayerleverkusen");
        m.put("atletico", "atleticomadrid");
        m.put("athleticclub", "athleticbilbao");
        m.put("cahn", "conganhanoi");
        m.put("slna", "songlamnghean");
        m.put("hagl", "hoanganhgialai");
        m.put("lpbankhagl", "hoanganhgialai");
        m.put("tcviettel", "thecongviettel");
        m.put("viettel", "thecongviettel");
        m.put("becamexbd", "becamexbinhduong");
        m.put("tphcm", "hochiminhcity");
        m.put("kvmechelen", "mechelen");
        m.put("kaagent", "gent");
        m.put("krcgenk", "genk");
        m.put("rscanderlecht", "anderlecht");
        m.put("kvkortrijk", "kortrijk");
        m.put("kvcwesterlo", "westerlo");
        m.put("kvoostende", "oostende");
        m.put("clubbruggekv", "clubbrugge");
        m.put("dinamotirana", "dinamocity");
        return m;
    }

    private static Map<String, JSONObject> indexById(JSONArray arr) {
        Map<String, JSONObject> map = new HashMap<>();
        if (arr == null) return map;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj != null) {
                String id = safeOptString(obj, "id", "");
                if (!id.isEmpty()) map.put(id, obj);
            }
        }
        return map;
    }

    private static int extractFirstScore(JSONArray arr) {
        return extractScoreAt(arr, 0, -1);
    }

    private static int extractScoreAt(JSONArray arr, int idx, int fallback) {
        if (arr == null || arr.length() <= idx) return fallback;
        return arr.optInt(idx, fallback);
    }

    private static boolean isValidHttpStreamUrl(String url) {
        if (!HttpStreamPolicy.isHttpOrHttpsUrl(url)) {
            return false;
        }
        String t = url.trim().toLowerCase(Locale.US);
        return t.length() > 14
                && (t.contains(".m3u8") || t.contains(".flv") || t.contains("/live/"));
    }

    private static String inferKind(String url) {
        String low = url.toLowerCase(Locale.US);
        return low.contains(".flv") && !low.contains(".m3u8")
                ? StreamSource.KIND_FLV
                : StreamSource.KIND_HLS;
    }

    private static long parseIsoTimestampMs(String iso) {
        if (iso == null || iso.trim().isEmpty()) return 0L;
        String clean = iso.trim().replace(' ', 'T');
        clean = clean.replaceAll("\\.\\d+(?=[Z+-]|$)", "");
        if (clean.endsWith("Z")) {
            clean = clean.substring(0, clean.length() - 1) + "+0000";
        } else if (clean.length() > 6 && clean.charAt(clean.length() - 3) == ':'
                && (clean.charAt(clean.length() - 6) == '+' || clean.charAt(clean.length() - 6) == '-')) {
            clean = clean.substring(0, clean.length() - 3) + clean.substring(clean.length() - 2);
        }
        try {
            SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US);
            Date d = sdf.parse(clean);
            return d != null ? d.getTime() : 0L;
        } catch (Throwable ignored) {
            try {
                SimpleDateFormat noTz = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
                noTz.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
                Date d = noTz.parse(clean);
                return d != null ? d.getTime() : 0L;
            } catch (Throwable ignored2) {
                return 0L;
            }
        }
    }
}
