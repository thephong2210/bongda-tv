package com.bongda.tv.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.bongda.tv.model.FootballMatch;
import com.bongda.tv.model.StreamSource;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class MatchFilterAndSorterTest {

    @Test
    public void normalizeAliases_andMajorLeagueRanking_workAccurately() {
        assertEquals(MatchRepository.normalizeName("Man Utd"),
                MatchRepository.normalizeName("Manchester United FC"));
        assertEquals(MatchRepository.normalizeName("PSG"),
                MatchRepository.normalizeName("Paris Saint-Germain"));
        assertEquals(MatchRepository.normalizeName("CAHN"),
                MatchRepository.normalizeName("Công An Hà Nội"));
        assertEquals(MatchRepository.normalizeName("Spurs"),
                MatchRepository.normalizeName("Tottenham Hotspur"));

        assertTrue(MatchRepository.leaguePriorityScore("UEFA Champions League")
                > MatchRepository.leaguePriorityScore("U19 Regional Cup"));
        assertTrue(MatchRepository.leaguePriorityScore("Premier League")
                > MatchRepository.leaguePriorityScore("Giải giao hữu"));
        assertTrue(MatchRepository.leaguePriorityScore("V-League 1")
                > MatchRepository.leaguePriorityScore("Reserve League"));
    }

    @Test
    public void decodeStatus_supportsAllLivePeriodsAndExcludesEnded() {
        assertEquals("H1", MatchRepository.decodeStatusLabel(2));
        assertEquals("HT", MatchRepository.decodeStatusLabel(3));
        assertEquals("H2", MatchRepository.decodeStatusLabel(4));
        assertEquals("HP", MatchRepository.decodeStatusLabel(5));
        assertEquals("PEN", MatchRepository.decodeStatusLabel(7));
        assertEquals("KT", MatchRepository.decodeStatusLabel(8));

        String gvJson = "{\n"
                + "  \"data\": {\n"
                + "    \"m-ht\": {\n"
                + "      \"sportId\": 1, \"matchId\": \"ht1\", \"homeTeamName\": \"Arsenal\", \"awayTeamName\": \"Liverpool\",\n"
                + "      \"competitionName\": \"Premier League\", \"matchStatus\": 3, \"matchTime\": 1796650000,\n"
                + "      \"homeScore\": [1, 1, 0], \"awayScore\": [2, 2, 1],\n"
                + "      \"videoUrl\": \"https://cdn.example/live/ht1.m3u8\"\n"
                + "    },\n"
                + "    \"m-ft\": {\n"
                + "      \"sportId\": 1, \"matchId\": \"ft1\", \"homeTeamName\": \"A\", \"awayTeamName\": \"B\",\n"
                + "      \"competitionName\": \"La Liga\", \"matchStatus\": 8, \"matchTime\": 1796640000,\n"
                + "      \"homeScore\": [3, 1, 0], \"awayScore\": [0, 0, 0]\n"
                + "    }\n"
                + "  }\n"
                + "}";
        List<FootballMatch> parsed = MatchRepository.parseGvapiMatchesJson(gvJson);
        assertEquals(2, parsed.size());
        FootballMatch ht = parsed.get(0).id.equals("gv:ht1") ? parsed.get(0) : parsed.get(1);
        FootballMatch ft = parsed.get(0).id.equals("gv:ft1") ? parsed.get(0) : parsed.get(1);
        assertTrue("HT match must be treated as live", ht.live);
        assertEquals("HT", ht.statusLabel);
        assertEquals("1 - 2", ht.scoreText);
        assertEquals("HT 1-2", ht.htScoreText);
        assertEquals(1, ht.awayRedCards);
        assertFalse("Ended match must not be live", ft.live);
        assertTrue(ft.ended);
        assertEquals("KT", ft.statusLabel);

        // Even with forceLiveFlag=true on Ebaclofen, ended statusId=8 must NOT be live
        String ebEnded = "{\"data\":{\"relation\":{\"teams\":[{\"id\":\"1\",\"name\":\"X\"},{\"id\":\"2\",\"name\":\"Y\"}],\"competitions\":[{\"id\":\"c\",\"name\":\"Cup\"}]},"
                + "\"matches\":[{\"id\":\"e1\",\"info\":{\"homeTeamId\":\"1\",\"awayTeamId\":\"2\",\"competitionId\":\"c\",\"statusId\":8,\"homeScores\":[1],\"awayScores\":[0]}}]}}";
        List<FootballMatch> ebList = MatchRepository.parseEbaclofenMatchesJson(ebEnded, true);
        assertEquals(1, ebList.size());
        assertFalse(ebList.get(0).live);
        assertTrue(ebList.get(0).ended);
    }

    @Test
    public void filterAndHeroSelection_pinsFavoritesAndFiltersByLeagueAndQuery() {
        FootballMatch m1 = new FootballMatch(
                "1", "Team Minor", "Team Other", "", "", "Youth Cup",
                1796650000000L, true, "0 - 0", "VeBo",
                Collections.emptyList(), Collections.emptyList());
        FootballMatch m2 = new FootballMatch(
                "2", "Arsenal", "Man Utd", "", "", "Premier League",
                1796650100000L, true, "2 - 1", "VeBo + Hoa Đào",
                Collections.singletonList(new StreamSource("v", "1080p", "https://v.example/a.m3u8", "", "", "HLS", "1080p", 50f, false, "Hoa Đào")),
                Collections.singletonList(new StreamSource("c", "BLV Sóc", "https://c.example/a.m3u8", "", "", "HLS", "720p", 30f, true, "VeBo")));
        FootballMatch m3 = new FootballMatch(
                "3", "Hà Nội FC", "CAHN", "", "", "V-League 1",
                1796660000000L, false, "", "VeBo",
                Collections.emptyList(), Collections.emptyList());

        List<FootballMatch> all = Arrays.asList(m1, m2, m3);
        Set<String> favs = new HashSet<>(Collections.singletonList(MatchFilterAndSorter.favoriteKey(m3)));

        List<FootballMatch> favOnly = MatchFilterAndSorter.filter(
                all, MatchFilterAndSorter.TAB_FAVORITES, MatchFilterAndSorter.LEAGUE_ALL, "", favs);
        assertEquals(1, favOnly.size());
        assertEquals("3", favOnly.get(0).id);

        List<FootballMatch> allPinned = MatchFilterAndSorter.filter(
                all, MatchFilterAndSorter.TAB_ALL, MatchFilterAndSorter.LEAGUE_ALL, "", favs);
        assertEquals("Favorite must pin to index 0", "3", allPinned.get(0).id);

        List<FootballMatch> searchNoAccent = MatchFilterAndSorter.filter(
                all, MatchFilterAndSorter.TAB_ALL, MatchFilterAndSorter.LEAGUE_ALL, "ha noi", favs);
        assertEquals(1, searchNoAccent.size());
        assertEquals("3", searchNoAccent.get(0).id);

        FootballMatch hero = MatchFilterAndSorter.pickHeroMatch(all, Collections.emptySet());
        assertNotNull(hero);
        assertEquals("LIVE dual-sync Premier League match should win hero slot", "2", hero.id);

        List<String> topLeagues = MatchFilterAndSorter.extractTopLeagues(all, 2);
        assertEquals("Premier League", topLeagues.get(0));
    }

    @Test
    public void countdownAndMonogramAndImagePolicy_workSafely() {
        long now = 1_796_650_000_000L;
        assertEquals("Còn 15 phút", MatchFilterAndSorter.formatKickoffCountdown(now + 15 * 60_000L, now));
        assertEquals("Còn 2g 10p", MatchFilterAndSorter.formatKickoffCountdown(now + 130 * 60_000L, now));
        assertEquals("Còn 3 giờ", MatchFilterAndSorter.formatKickoffCountdown(now + 180 * 60_000L, now));
        assertEquals("MU", MatchFilterAndSorter.extractMonogram("Man Utd"));
        assertEquals("AR", MatchFilterAndSorter.extractMonogram("Arsenal"));
        assertTrue(HttpStreamPolicy.isSafeImageUrl("https://img.cltvap.cc/football/team/abc.png!w80"));
        assertFalse(HttpStreamPolicy.isSafeImageUrl("https://example.com/logo.svg"));
        assertFalse(HttpStreamPolicy.isSafeImageUrl("javascript:alert(1)"));
        assertEquals("Real Madrid", HttpStreamPolicy.sanitizeText("  Real\n\tMadrid  "));
    }
}
