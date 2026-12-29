package com.bongda.tv.net;

import com.bongda.tv.model.FootballMatch;
import com.bongda.tv.model.StreamSource;

import java.text.Normalizer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure Java filter, league-chip extractor, search matcher, hero-match selector, and Vietnamese
 * kickoff countdown formatter for {@link FootballMatch} lists.
 */
public final class MatchFilterAndSorter {

    public static final int TAB_ALL = 0;
    public static final int TAB_LIVE = 1;
    public static final int TAB_UPCOMING = 2;
    public static final int TAB_FAVORITES = 3;

    public static final String LEAGUE_ALL = "ALL";

    private MatchFilterAndSorter() {}

    public static String favoriteKey(FootballMatch match) {
        if (match == null) return "";
        String key = MatchRepository.buildTeamMergeKey(match);
        return !key.equals("|") ? key : match.id;
    }

    public static List<FootballMatch> filter(
            List<FootballMatch> allMatches,
            int tab,
            String leagueFilter,
            String searchQuery,
            Set<String> favoriteKeys) {
        if (allMatches == null || allMatches.isEmpty()) {
            return Collections.emptyList();
        }
        String normQuery = MatchRepository.normalizeBasic(searchQuery);
        boolean hasLeague = leagueFilter != null && !leagueFilter.isEmpty()
                && !LEAGUE_ALL.equals(leagueFilter);

        List<FootballMatch> result = new ArrayList<>();
        for (FootballMatch m : allMatches) {
            if (m == null) continue;
            boolean isFav = favoriteKeys != null && favoriteKeys.contains(favoriteKey(m));
            if (tab == TAB_LIVE && !m.live) continue;
            if (tab == TAB_UPCOMING && (m.live || m.ended)) continue;
            if (tab == TAB_FAVORITES && !isFav) continue;
            if (hasLeague && !m.leagueName.equals(leagueFilter)) continue;
            if (!normQuery.isEmpty() && !matchesQuery(m, normQuery)) continue;
            result.add(m);
        }

        result.sort((a, b) -> {
            boolean fa = favoriteKeys != null && favoriteKeys.contains(favoriteKey(a));
            boolean fb = favoriteKeys != null && favoriteKeys.contains(favoriteKey(b));
            if (fa != fb) return fa ? -1 : 1;
            return MatchRepository.compareMatches(a, b);
        });
        return result;
    }

    public static boolean matchesQuery(FootballMatch m, String normalizedQuery) {
        if (normalizedQuery == null || normalizedQuery.isEmpty()) return true;
        if (MatchRepository.normalizeBasic(m.homeTeam).contains(normalizedQuery)) return true;
        if (MatchRepository.normalizeBasic(m.awayTeam).contains(normalizedQuery)) return true;
        if (MatchRepository.normalizeBasic(m.leagueName).contains(normalizedQuery)) return true;
        if (MatchRepository.normalizeBasic(m.sourceTag).contains(normalizedQuery)) return true;
        for (StreamSource s : m.commentarySources) {
            if (s != null && MatchRepository.normalizeBasic(s.label).contains(normalizedQuery)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns top distinct leagues ranked by live count and priority score (up to {@code maxLeagues}).
     */
    public static List<String> extractTopLeagues(List<FootballMatch> matches, int maxLeagues) {
        if (matches == null || matches.isEmpty() || maxLeagues <= 0) {
            return Collections.emptyList();
        }
        Map<String, Integer> scoreMap = new LinkedHashMap<>();
        for (FootballMatch m : matches) {
            if (m == null || m.leagueName == null || m.leagueName.trim().isEmpty()) continue;
            String name = m.leagueName.trim();
            int base = MatchRepository.leaguePriorityScore(name);
            int bonus = m.live ? 30 : (m.hasAnyPlayableStream() ? 8 : 2);
            Integer prev = scoreMap.get(name);
            scoreMap.put(name, (prev == null ? base * 2 : prev) + bonus);
        }
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(scoreMap.entrySet());
        entries.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        List<String> out = new ArrayList<>(Math.min(maxLeagues, entries.size()));
        for (int i = 0; i < entries.size() && i < maxLeagues; i++) {
            out.add(entries.get(i).getKey());
        }
        return out;
    }

    /**
     * Picks the single best match to spotlight in the Hero banner:
     * prefers LIVE playable marquee matches, falling back to the top upcoming fixture.
     */
    public static FootballMatch pickHeroMatch(List<FootballMatch> filtered, Set<String> favoriteKeys) {
        if (filtered == null || filtered.isEmpty()) return null;
        FootballMatch best = null;
        int bestScore = Integer.MIN_VALUE;
        for (FootballMatch m : filtered) {
            if (m == null || m.ended) continue;
            int score = 0;
            if (m.live && m.hasDualSyncStreams()) score += 2200;
            else if (m.live && m.hasAnyPlayableStream()) score += 1800;
            else if (m.hasDualSyncStreams()) score += 1200;
            else if (m.hasAnyPlayableStream()) score += 900;
            else if (m.live) score += 700;
            if (favoriteKeys != null && favoriteKeys.contains(favoriteKey(m))) score += 300;
            score += MatchRepository.leaguePriorityScore(m.leagueName);
            if (best == null || score > bestScore) {
                best = m;
                bestScore = score;
            }
        }
        return best != null ? best : filtered.get(0);
    }

    public static String shortenLeagueLabel(String leagueName) {
        if (leagueName == null) return "";
        String s = Normalizer.normalize(leagueName, Normalizer.Form.NFC)
                .replaceAll("[\\s\\p{Z}]+", " ")
                .trim();
        if (s.isEmpty()) return "";
        String low = MatchRepository.normalizeBasic(s);
        if (low.contains("afc") && low.contains("champions")) return "AFC Champions";
        if (low.contains("uefa champions") || low.contains("cup c1")) return "Cúp C1";
        if (low.contains("europa league") || low.contains("cup c2")) return "Cúp C2";
        if (low.contains("conference league")) return "Cúp C3";
        if (low.contains("ngoai hang anh") || low.contains("premier league")) return "Ngoại hạng Anh";
        if (low.contains("la liga")) return "La Liga";
        if (low.contains("serie a")) return "Serie A";
        if (low.contains("bundesliga")) return "Bundesliga";
        if (low.contains("ligue 1")) return "Ligue 1";
        if (low.contains("v-league") || low.contains("v.league")
                || low.contains("vdqg viet nam") || low.contains("vo dich quoc gia viet nam")) {
            return "V-League";
        }
        s = s.replaceFirst("(?iu)^Giải\\s+bóng\\s+đá\\s+vô\\s+địch\\s+quốc\\s+gia\\s+", "VĐQG ");
        s = s.replaceFirst("(?iu)^Giải\\s+vô\\s+địch\\s+quốc\\s+gia\\s+", "VĐQG ");
        s = s.replaceFirst("(?iu)^Giải\\s+vô\\s+địch\\s+bóng\\s+đá\\s+", "");
        s = s.replaceFirst("(?iu)^Giải\\s+bóng\\s+đá\\s+", "");
        s = s.replaceFirst("(?iu)^Giải\\s+vô\\s+địch\\s+", "");
        s = s.replaceFirst("(?iu)^Giải\\s+(?!đấu(?:[^\\p{L}\\p{N}]|$))", "");
        s = s.trim();
        if (s.length() > 22) {
            s = s.replaceFirst("(?iu)^Cúp\\s+quốc\\s+gia\\s+", "Cúp QG ");
        }
        if (!s.isEmpty()) {
            s = s.substring(0, 1).toUpperCase(new Locale("vi", "VN")) + s.substring(1);
        }
        if (s.length() > 22) {
            int cut = s.lastIndexOf(' ', 21);
            if (cut >= 10) {
                return s.substring(0, cut).trim() + "…";
            }
            return s.substring(0, 21).trim() + "…";
        }
        return s;
    }

    public static boolean shouldShowHtScore(FootballMatch match) {
        if (match == null) return false;
        if (!match.live && !match.ended) return false;
        if (match.htScoreText == null || match.htScoreText.trim().isEmpty()) return false;
        String status = match.statusLabel == null ? "" : match.statusLabel.trim();
        return !"H1".equalsIgnoreCase(status);
    }

    public static String formatAgeLabel(long fetchedAtMs, long nowEpochMs) {
        if (fetchedAtMs <= 0L) return "";
        long diffSec = Math.max(0L, (nowEpochMs - fetchedAtMs) / 1000L);
        if (diffSec < 60L) return "Vừa xong";
        long mins = diffSec / 60L;
        if (mins < 60L) return mins + "p trước";
        long hrs = mins / 60L;
        return hrs + "g trước";
    }

    public static String formatKickoffCountdown(long kickoffEpochMs, long nowEpochMs) {
        if (kickoffEpochMs <= 0L) return "Chờ lịch";
        long diffMs = kickoffEpochMs - nowEpochMs;
        if (diffMs <= 0L && diffMs > -15L * 60_000L) {
            return "Sắp bắt đầu";
        }
        if (diffMs > 0L && diffMs < 60L * 60_000L) {
            long mins = Math.max(1L, diffMs / 60_000L);
            return "Còn " + mins + " phút";
        }
        if (diffMs >= 60L * 60_000L && diffMs < 6L * 3600_000L) {
            long hrs = diffMs / 3600_000L;
            long mins = (diffMs % 3600_000L) / 60_000L;
            return mins > 0 ? ("Còn " + hrs + "g " + mins + "p") : ("Còn " + hrs + " giờ");
        }
        SimpleDateFormat hhmm = new SimpleDateFormat("HH:mm", Locale.getDefault());
        Calendar calNow = Calendar.getInstance();
        calNow.setTimeInMillis(nowEpochMs);
        Calendar calKo = Calendar.getInstance();
        calKo.setTimeInMillis(kickoffEpochMs);
        String timeStr = hhmm.format(new Date(kickoffEpochMs));
        if (calNow.get(Calendar.YEAR) == calKo.get(Calendar.YEAR)
                && calNow.get(Calendar.DAY_OF_YEAR) == calKo.get(Calendar.DAY_OF_YEAR)) {
            return "Hôm nay · " + timeStr;
        }
        Calendar calTmr = (Calendar) calNow.clone();
        calTmr.add(Calendar.DAY_OF_YEAR, 1);
        if (calTmr.get(Calendar.YEAR) == calKo.get(Calendar.YEAR)
                && calTmr.get(Calendar.DAY_OF_YEAR) == calKo.get(Calendar.DAY_OF_YEAR)) {
            return "Ngày mai · " + timeStr;
        }
        SimpleDateFormat full = new SimpleDateFormat("HH:mm · dd/MM", Locale.getDefault());
        return full.format(new Date(kickoffEpochMs));
    }

    public static String extractMonogram(String teamName) {
        if (teamName == null || teamName.trim().isEmpty()) return "BD";
        String clean = MatchRepository.normalizeBasic(teamName)
                .replaceAll("^(clb|fc|cf|sc|doi bong|ac)\\s+", "")
                .trim();
        if (clean.isEmpty()) return "BD";
        String[] parts = clean.split("[^a-z0-9]+");
        if (parts.length >= 2 && !parts[0].isEmpty() && !parts[1].isEmpty()) {
            return ("" + parts[0].charAt(0) + parts[1].charAt(0)).toUpperCase(Locale.US);
        }
        String single = parts[0];
        return single.length() >= 2
                ? single.substring(0, 2).toUpperCase(Locale.US)
                : single.toUpperCase(Locale.US);
    }
}
