package com.bongda.tv.net;

import com.bongda.tv.model.FootballMatch;
import com.bongda.tv.model.StreamSource;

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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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

    private static final String[] GVAPI_MATCHES_URLS = {
            "https://api.gvapi.cc/api/matches"
    };
    private static final String[] EBACLOFEN_BASES = {
            "https://tructiepbongda.ebaclofen.net"
    };

    private static final Map<String, String> CLUB_ALIASES = buildClubAliases();

    private final DohHttpClient httpClient;

    public MatchRepository(DohHttpClient httpClient) {
        this.httpClient = httpClient;
    }

    public List<FootballMatch> fetchMatches() {
        return fetchMatchesWithReport().matches;
    }

    public FetchReport fetchMatchesWithReport() {
        long startMs = System.currentTimeMillis();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        List<FootballMatch> combined = new ArrayList<>();
        List<String> activeSources = new ArrayList<>();
        try {
            Future<List<FootballMatch>> fGv = pool.submit((Callable<List<FootballMatch>>) this::fetchFromGvapi);
            Future<List<FootballMatch>> fEbLive = pool.submit(
                    (Callable<List<FootballMatch>>) () -> fetchFromEbaclofen("/api/livestream/matches/?filter=live", true));
            Future<List<FootballMatch>> fEbToday = pool.submit(
                    (Callable<List<FootballMatch>>) () -> fetchFromEbaclofen("/api/livestream/matches/?day=today", false));

            List<FootballMatch> gvMatches = awaitFuture(fGv, 9);
            List<FootballMatch> ebLive = awaitFuture(fEbLive, 8);
            List<FootballMatch> ebToday = awaitFuture(fEbToday, 8);

            if (!gvMatches.isEmpty()) {
                activeSources.add("VeBo");
                combined.addAll(gvMatches);
            }
            if (!ebLive.isEmpty() || !ebToday.isEmpty()) {
                activeSources.add("Hoa Đào");
                combined.addAll(ebLive);
                combined.addAll(ebToday);
            }
        } finally {
            pool.shutdownNow();
        }

        List<FootballMatch> merged = mergeMatches(combined);
        merged.sort(MatchRepository::compareMatches);
        long now = System.currentTimeMillis();
        return new FetchReport(merged, activeSources, now - startMs, now);
    }

    private static List<FootballMatch> awaitFuture(Future<List<FootballMatch>> future, long timeoutSec) {
        try {
            List<FootballMatch> res = future.get(timeoutSec, TimeUnit.SECONDS);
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

    private List<FootballMatch> fetchFromGvapi() {
        for (String base : GVAPI_MATCHES_URLS) {
            try {
                String url = base + "?t=" + System.currentTimeMillis();
                String body = httpClient.getString(url, "https://vebotv.show/", "https://vebotv.show");
                return parseGvapiMatchesJson(body);
            } catch (Throwable ignored) {
            }
        }
        return Collections.emptyList();
    }

    private List<FootballMatch> fetchFromEbaclofen(String path, boolean forceLiveFlag) {
        for (String base : EBACLOFEN_BASES) {
            try {
                String body = httpClient.getString(base + path, base + "/", base);
                return parseEbaclofenMatchesJson(body, forceLiveFlag);
            } catch (Throwable ignored) {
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
                String home = HttpStreamPolicy.sanitizeText(m.optString("homeTeamName", ""));
                String away = HttpStreamPolicy.sanitizeText(m.optString("awayTeamName", ""));
                if (home.isEmpty() && away.isEmpty()) {
                    continue;
                }
                String matchId = m.optString("matchId", slug);
                String league = HttpStreamPolicy.sanitizeText(m.optString("competitionName", "Bóng đá"));
                if (league.isEmpty()) league = "Bóng đá";
                String compLogo = HttpStreamPolicy.sanitizeText(m.optString("competitionLogo", ""));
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
                if (isLive || isEnded) {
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
                String videoUrl = m.optString("videoUrl", "").trim();
                if (!isValidHttpStreamUrl(videoUrl)) {
                    videoUrl = m.optString("video_url", "").trim();
                }
                if (isValidHttpStreamUrl(videoUrl)) {
                    videos.add(new StreamSource(
                            "gv_vid_" + matchId,
                            "Nguồn HD Sân (1080p)",
                            videoUrl,
                            "",
                            "",
                            inferKind(videoUrl),
                            "1080p",
                            30f,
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
                        String nick = HttpStreamPolicy.sanitizeText(anc.optString("nickName", ""));
                        if (nick.isEmpty()) {
                            nick = "BLV Tiếng Việt #" + (i + 1);
                        }
                        String uid = anc.optString("uid", String.valueOf(i));
                        boolean ancLive = anc.optInt("liveStatus", 1) == 2;
                        int viewers = anc.optInt("visitHistory", anc.optInt("fansCount", 0));
                        String avatar = anc.optString("userImage", "").trim();
                        String hls2 = anc.optString("playStreamAddress2", "").trim();
                        if (isValidHttpStreamUrl(hls2)) {
                            comms.add(new StreamSource(
                                    "gv_hls2_" + uid,
                                    nick + " (VeBo HLS)",
                                    hls2,
                                    "",
                                    "",
                                    StreamSource.KIND_HLS,
                                    "720p30",
                                    30f,
                                    true,
                                    "VeBo",
                                    ancLive,
                                    viewers,
                                    avatar));
                        }
                        JSONArray servers = anc.optJSONArray("servers");
                        if (servers != null) {
                            for (int s = 0; s < servers.length(); s++) {
                                String srvUrl = servers.optString(s, "").trim();
                                if (isValidHttpStreamUrl(srvUrl) && !srvUrl.equals(hls2)) {
                                    comms.add(new StreamSource(
                                            "gv_srv_" + uid + "_" + s,
                                            nick + " (Dự phòng TSC)",
                                            srvUrl,
                                            "",
                                            "",
                                            inferKind(srvUrl),
                                            "720p",
                                            30f,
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
                        m.optString("homeTeamLogo", "").trim(),
                        m.optString("awayTeamLogo", "").trim(),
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
        } catch (Throwable ignored) {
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

                String matchId = item.optString("id", info.optString("id", String.valueOf(i)));
                String homeId = info.optString("homeTeamId", "");
                String awayId = info.optString("awayTeamId", "");
                String compId = info.optString("competitionId", "");

                JSONObject homeObj = teamsById.get(homeId);
                JSONObject awayObj = teamsById.get(awayId);
                JSONObject compObj = compsById.get(compId);

                String homeName = HttpStreamPolicy.sanitizeText(
                        homeObj != null ? homeObj.optString("name", "") : homeId);
                String awayName = HttpStreamPolicy.sanitizeText(
                        awayObj != null ? awayObj.optString("name", "") : awayId);
                if (homeName.isEmpty() && awayName.isEmpty()) {
                    continue;
                }
                String homeLogo = homeObj != null ? homeObj.optString("logo", "").trim() : "";
                String awayLogo = awayObj != null ? awayObj.optString("logo", "").trim() : "";
                String leagueName = compObj != null
                        ? HttpStreamPolicy.sanitizeText(
                                compObj.optString("name", compObj.optString("shortName", "Bóng đá")))
                        : "Bóng đá";
                String compLogo = compObj != null ? compObj.optString("logo", "").trim() : "";

                long kickoffMs = parseIsoTimestampMs(info.optString("matchTime", ""));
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
                if (isLive || isEnded) {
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
                                lnk.optString("commentator", "BLV"));
                        if (commentName.isEmpty()) commentName = "BLV";
                        String srcType = lnk.optString("commentatorSource", "").trim().toUpperCase(Locale.US);
                        String liveId = lnk.optString("liveId", String.valueOf(j));
                        String hlsUrl = lnk.optString("linkHls", "").trim();
                        String baseUrl = lnk.optString("url", "").trim();

                        if ("NHADAI".equals(srcType)) {
                            // On NHADAI, url (station1-global.ebaclofen.org) works reliably (1080p25 / 720p60)
                            if (isValidHttpStreamUrl(baseUrl)) {
                                videos.add(new StreamSource(
                                        "eb_nhadai_" + liveId,
                                        "Nhà Đài HD (" + commentName + ")",
                                        baseUrl,
                                        "",
                                        "",
                                        StreamSource.KIND_HLS,
                                        "1080p25",
                                        25f,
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
                                comms.add(new StreamSource(
                                        "eb_vsc_" + liveId,
                                        "BLV " + commentName + " (Hoa Đào)",
                                        picked,
                                        "",
                                        "",
                                        StreamSource.KIND_HLS,
                                        "720p30",
                                        30f,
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
        } catch (Throwable ignored) {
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
        String statusLbl = !a.statusLabel.isEmpty() ? a.statusLabel : b.statusLabel;
        String ht = !a.htScoreText.isEmpty() ? a.htScoreText : b.htScoreText;
        String cLogo = !a.competitionLogo.isEmpty() ? a.competitionLogo : b.competitionLogo;
        return new FootballMatch(
                a.id,
                a.homeTeam,
                a.awayTeam,
                !a.homeLogo.isEmpty() ? a.homeLogo : b.homeLogo,
                !a.awayLogo.isEmpty() ? a.awayLogo : b.awayLogo,
                a.leagueName.length() >= b.leagueName.length() ? a.leagueName : b.leagueName,
                a.kickoffEpochMs > 0L ? a.kickoffEpochMs : b.kickoffEpochMs,
                a.live || b.live,
                !a.scoreText.isEmpty() ? a.scoreText : b.scoreText,
                srcTag,
                mergedVids,
                mergedComms,
                cLogo,
                statusLbl,
                ht,
                Math.max(a.homeRedCards, b.homeRedCards),
                Math.max(a.awayRedCards, b.awayRedCards),
                (a.ended && b.ended));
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

    public static String normalizeName(String s) {
        if (s == null) return "";
        String ascii = normalizeBasic(s);
        String[] parts = ascii.split("[^a-z0-9]+");
        StringBuilder core = new StringBuilder();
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
            }
        }
        String rawKey = core.toString();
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
        m.put("bayern", "bayernmunich");
        m.put("bayernmunchen", "bayernmunich");
        m.put("dortmund", "borussiadortmund");
        m.put("atletico", "atleticomadrid");
        m.put("cahn", "conganhanoi");
        m.put("slna", "songlamnghean");
        m.put("hagl", "hoanganhgialai");
        return m;
    }

    private static Map<String, JSONObject> indexById(JSONArray arr) {
        Map<String, JSONObject> map = new HashMap<>();
        if (arr == null) return map;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj != null) {
                String id = obj.optString("id", "");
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
        if (url == null) return false;
        String trimmed = url.trim();
        if (trimmed.contains(" ") || trimmed.contains("\n")) return false;
        String t = trimmed.toLowerCase(Locale.US);
        return (t.startsWith("http://") || t.startsWith("https://"))
                && t.length() > 14
                && !t.equals("https")
                && !t.equals("http")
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
                Date d = noTz.parse(clean);
                return d != null ? d.getTime() : 0L;
            } catch (Throwable ignored2) {
                return 0L;
            }
        }
    }
}
