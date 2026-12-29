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

    @Test
    public void shortenLeagueLabel_andAgeLabel_andExpandedAliases_workCleanly() {
        assertEquals("AFC Champions", MatchFilterAndSorter.shortenLeagueLabel("AFC Giải vô địch Champions League Elite"));
        assertEquals("Cúp C1", MatchFilterAndSorter.shortenLeagueLabel("UEFA Champions League"));
        assertEquals("V-League", MatchFilterAndSorter.shortenLeagueLabel("VĐQG Việt Nam"));
        assertFalse(MatchFilterAndSorter.shortenLeagueLabel("VĐQG Bồ Đào Nha Mùa Giải Mới").contains("Giả…"));

        long now = 1_796_650_000_000L;
        assertEquals("Vừa xong", MatchFilterAndSorter.formatAgeLabel(now - 20_000L, now));
        assertEquals("5p trước", MatchFilterAndSorter.formatAgeLabel(now - 5 * 60_000L, now));
        assertEquals("2g trước", MatchFilterAndSorter.formatAgeLabel(now - 2 * 3600_000L, now));
        assertEquals("", MatchFilterAndSorter.formatAgeLabel(0L, now));

        assertEquals(MatchRepository.normalizeName("Man United"),
                MatchRepository.normalizeName("Man Utd"));
        assertEquals(MatchRepository.normalizeName("Juve"),
                MatchRepository.normalizeName("Juventus FC"));
        assertEquals(MatchRepository.normalizeName("LPBank HAGL"),
                MatchRepository.normalizeName("Hoàng Anh Gia Lai"));
        assertEquals(MatchRepository.normalizeName("Viettel"),
                MatchRepository.normalizeName("Thể Công Viettel"));
    }

    @Test
    public void mergeMatches_prefersLiveScoreAndStatusOverStaleNonLiveDuplicate() {
        FootballMatch stale = new FootballMatch(
                "eb:1", "Arsenal", "Chelsea", "", "", "Premier League",
                1796650000000L, false, "0 - 0", "Hoa Đào",
                Collections.emptyList(), Collections.emptyList(),
                "", "", "", 0, 0, false);
        FootballMatch live = new FootballMatch(
                "gv:1", "Arsenal", "Chelsea", "", "", "Premier League",
                1796650000000L, true, "2 - 1", "VeBo",
                Collections.emptyList(), Collections.emptyList(),
                "", "H2", "HT 1-0", 1, 0, false);

        List<FootballMatch> merged = MatchRepository.mergeMatches(Arrays.asList(stale, live));
        assertEquals(1, merged.size());
        assertTrue(merged.get(0).live);
        assertEquals("2 - 1", merged.get(0).scoreText);
        assertEquals("H2", merged.get(0).statusLabel);
        assertEquals("HT 1-0", merged.get(0).htScoreText);
        assertEquals(1, merged.get(0).homeRedCards);
    }

    @Test
    public void countdownAndMonogram_coverBoundaryStates() {
        long now = 1_796_650_000_000L;
        assertEquals("Chờ lịch", MatchFilterAndSorter.formatKickoffCountdown(0L, now));
        assertEquals("Sắp bắt đầu", MatchFilterAndSorter.formatKickoffCountdown(now - 60_000L, now));
        assertEquals("MU", MatchFilterAndSorter.extractMonogram("CLB MU"));
        assertEquals("BD", MatchFilterAndSorter.extractMonogram("   "));
    }

    @Test
    public void shortenLeagueLabel_stripsVietnamesePrefixesAndCapitalizesFirstLetter() {
        assertEquals("U19 Việt Nam", MatchFilterAndSorter.shortenLeagueLabel("Giải vô địch bóng đá U19 Việt Nam"));
        assertEquals("Bóng đá U19 Việt Nam", MatchFilterAndSorter.shortenLeagueLabel("bóng đá U19 Việt Nam"));
        assertEquals("VĐQG Bồ Đào Nha", MatchFilterAndSorter.shortenLeagueLabel("Giải Bóng đá Vô địch Quốc gia Bồ Đào Nha"));
        assertEquals("Nữ Úc", MatchFilterAndSorter.shortenLeagueLabel("Giải bóng đá nữ Úc"));
        assertEquals("Chuyên nghiệp Jordan", MatchFilterAndSorter.shortenLeagueLabel("Giải bóng đá chuyên nghiệp Jordan"));
        assertEquals("U19 Việt Nam", MatchFilterAndSorter.shortenLeagueLabel("Gia\u0309i v\u00f4 \u0111i\u0323ch bo\u0301ng \u0111a\u0301 U19 Vi\u1ec7t Nam"));
        assertEquals("U19 Việt Nam", MatchFilterAndSorter.shortenLeagueLabel("Giải\u00A0vô\u00A0địch\u00A0bóng\u00A0đá\u00A0U19\u00A0Việt\u00A0Nam"));
        assertEquals("Đầu mùa giải", MatchFilterAndSorter.shortenLeagueLabel("đầu mùa giải"));
        assertEquals("Ngoại hạng Ai Cập", MatchFilterAndSorter.shortenLeagueLabel("Giải Ngoại hạng Ai Cập"));
        assertEquals("Hạng Hai Bồ Đào Nha", MatchFilterAndSorter.shortenLeagueLabel("Giải hạng Hai Bồ Đào Nha"));
        assertEquals("Hạng hai bồ đào nha", MatchFilterAndSorter.shortenLeagueLabel("giải hạng hai bồ đào nha"));
        assertEquals("Ngoại hạng Ai Cập", MatchFilterAndSorter.shortenLeagueLabel("Gia\u0309i\u00A0Ngoa\u0323i ha\u0323ng Ai C\u00e2\u0323p"));
        assertEquals("VĐQG Bồ Đào Nha", MatchFilterAndSorter.shortenLeagueLabel("Giải VĐQG Bồ Đào Nha"));
        assertEquals("Giải đấu mùa xuân", MatchFilterAndSorter.shortenLeagueLabel("Giải đấu mùa xuân"));
        assertEquals("Giải đấu, mùa 2026", MatchFilterAndSorter.shortenLeagueLabel("Giải đấu, mùa 2026"));
        assertEquals("Giải đấu", MatchFilterAndSorter.shortenLeagueLabel("Giải đấu"));
        assertEquals("Đầu mùa", MatchFilterAndSorter.shortenLeagueLabel("Giải đầu mùa"));
        assertEquals("Giải", MatchFilterAndSorter.shortenLeagueLabel("Giải"));
        assertEquals("V-League", MatchFilterAndSorter.shortenLeagueLabel("Giải bóng đá Vô địch Quốc gia Việt Nam"));
        assertEquals("Cúp QG Bồ Đào Nha", MatchFilterAndSorter.shortenLeagueLabel("Cúp Quốc gia Bồ Đào Nha"));
        assertEquals("Cúp Quốc gia Bỉ", MatchFilterAndSorter.shortenLeagueLabel("Cúp Quốc gia Bỉ"));
        assertEquals("Hạng nhất Ả Rập Xê Út", MatchFilterAndSorter.shortenLeagueLabel("Giải bóng đá Hạng nhất Ả Rập Xê Út"));
        assertEquals("Ngoại hạng Iraq", MatchFilterAndSorter.shortenLeagueLabel("Giải Ngoại hạng Iraq"));
        assertEquals("Liga 1 Indonesia", MatchFilterAndSorter.shortenLeagueLabel("Giải bóng đá Liga 1 Indonesia"));
        assertEquals("Serie B Italia", MatchFilterAndSorter.shortenLeagueLabel("Giải bóng đá Serie B Italia"));
        assertFalse(MatchFilterAndSorter.shortenLeagueLabel("Giải hạng Hai Bồ Đào Nha").contains("…"));
        assertFalse(MatchFilterAndSorter.shortenLeagueLabel("Giải Ngoại hạng Ai Cập").contains("Giải"));
    }

    @Test
    public void shouldShowHtScore_hidesHtDuringFirstHalfAndUpcoming() {
        FootballMatch h1 = new FootballMatch("1", "A", "B", "", "", "L", 1L, true, "1 - 0", "X",
                Collections.emptyList(), Collections.emptyList(), "", "H1", "HT 0-0", 0, 0, false);
        FootballMatch ht = new FootballMatch("2", "A", "B", "", "", "L", 1L, true, "1 - 0", "X",
                Collections.emptyList(), Collections.emptyList(), "", "HT", "HT 1-0", 0, 0, false);
        FootballMatch h2 = new FootballMatch("3", "A", "B", "", "", "L", 1L, true, "2 - 0", "X",
                Collections.emptyList(), Collections.emptyList(), "", "H2", "HT 0-0", 0, 0, false);
        FootballMatch kt = new FootballMatch("4", "A", "B", "", "", "L", 1L, false, "2 - 1", "X",
                Collections.emptyList(), Collections.emptyList(), "", "KT", "HT 1-0", 0, 0, true);
        FootballMatch upcoming = new FootballMatch("5", "A", "B", "", "", "L", 1L, false, "", "X",
                Collections.emptyList(), Collections.emptyList(), "", "", "HT 0-0", 0, 0, false);
        FootballMatch emptyHt = new FootballMatch("6", "A", "B", "", "", "L", 1L, true, "2 - 0", "X",
                Collections.emptyList(), Collections.emptyList(), "", "H2", "", 0, 0, false);

        assertFalse(MatchFilterAndSorter.shouldShowHtScore(null));
        assertFalse(MatchFilterAndSorter.shouldShowHtScore(h1));
        assertTrue(MatchFilterAndSorter.shouldShowHtScore(ht));
        assertTrue(MatchFilterAndSorter.shouldShowHtScore(h2));
        assertTrue(MatchFilterAndSorter.shouldShowHtScore(kt));
        assertFalse(MatchFilterAndSorter.shouldShowHtScore(upcoming));
        assertFalse(MatchFilterAndSorter.shouldShowHtScore(emptyHt));
    }
}
