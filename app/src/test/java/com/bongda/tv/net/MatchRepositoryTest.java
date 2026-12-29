package com.bongda.tv.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.bongda.tv.model.FootballMatch;
import com.bongda.tv.model.StreamSource;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public final class MatchRepositoryTest {

    @Test
    public void parseGvapiJson_ignoresStaleHouseNameAndBogusHttpsVideoUrl() {
        String json = "{\n"
                + "  \"code\": 0,\n"
                + "  \"data\": {\n"
                + "    \"arsenal-vs-chelsea\": {\n"
                + "      \"sportId\": 1,\n"
                + "      \"matchId\": \"m100\",\n"
                + "      \"competitionName\": \"Premier League\",\n"
                + "      \"homeTeamName\": \"Arsenal\",\n"
                + "      \"awayTeamName\": \"Chelsea\",\n"
                + "      \"matchTime\": 1796650000,\n"
                + "      \"matchStatus\": 2,\n"
                + "      \"homeScore\": [2, 1],\n"
                + "      \"awayScore\": [1, 0],\n"
                + "      \"videoUrl\": \"https\",\n"
                + "      \"anchorAppointmentVoList\": [\n"
                + "        {\n"
                + "          \"uid\": \"777\",\n"
                + "          \"nickName\": \"BLV Captain\",\n"
                + "          \"houseName\": \"Lao Chong vs Thai Lan\",\n"
                + "          \"playStreamAddress2\": \"https://live.example.com/777/index.m3u8\",\n"
                + "          \"servers\": [\"https://pull.example.com/live/777.flv\"]\n"
                + "        }\n"
                + "      ]\n"
                + "    },\n"
                + "    \"lakers-vs-heat\": {\n"
                + "      \"sportId\": 2,\n"
                + "      \"homeTeamName\": \"Lakers\",\n"
                + "      \"awayTeamName\": \"Heat\"\n"
                + "    }\n"
                + "  }\n"
                + "}";

        List<FootballMatch> matches = MatchRepository.parseGvapiMatchesJson(json);
        assertEquals(1, matches.size());

        FootballMatch m = matches.get(0);
        assertEquals("Arsenal vs Chelsea", m.getTitle());
        assertTrue(m.live);
        assertTrue(m.hasAnyPlayableStream());
        assertEquals("2 - 1", m.scoreText);
        assertTrue("Bogus 'https' videoUrl must be filtered out", m.videoSources.isEmpty());
        assertEquals(2, m.commentarySources.size());
        StreamSource primaryBlv = m.getBestCommentarySource();
        assertTrue(primaryBlv.label.contains("BLV Captain"));
        assertFalse(primaryBlv.label.contains("Lao Chong"));
        assertEquals(StreamSource.KIND_HLS, primaryBlv.kind);
    }

    @Test
    public void parseEbaclofenJson_handlesArrayRelationsAndNhadaiVsVscStreams() {
        String json = "{\n"
                + "  \"data\": {\n"
                + "    \"relation\": {\n"
                + "      \"teams\": [\n"
                + "        {\"id\": \"t1\", \"name\": \"Real Madrid\", \"logo\": \"\"},\n"
                + "        {\"id\": \"t2\", \"name\": \"Barcelona\", \"logo\": \"\"}\n"
                + "      ],\n"
                + "      \"competitions\": [\n"
                + "        {\"id\": \"c1\", \"name\": \"La Liga\", \"shortName\": \"LL\"}\n"
                + "      ]\n"
                + "    },\n"
                + "    \"matches\": [\n"
                + "      {\n"
                + "        \"id\": \"eb1\",\n"
                + "        \"info\": {\n"
                + "          \"homeTeamId\": \"t1\",\n"
                + "          \"awayTeamId\": \"t2\",\n"
                + "          \"competitionId\": \"c1\",\n"
                + "          \"matchTime\": \"2026-12-07T20:00:00.000Z\",\n"
                + "          \"statusId\": 2,\n"
                + "          \"homeScores\": [1],\n"
                + "          \"awayScores\": [1]\n"
                + "        },\n"
                + "        \"livestreams\": {\n"
                + "          \"links\": [\n"
                + "            {\n"
                + "              \"liveId\": \"v1\",\n"
                + "              \"isStreaming\": true,\n"
                + "              \"commentator\": \"Nhà Đài 1080\",\n"
                + "              \"commentatorSource\": \"NHADAI\",\n"
                + "              \"url\": \"https://station1-global.ebaclofen.org/live/stream1.m3u8\",\n"
                + "              \"linkHls\": \"https://bad-broken.example/stream1.m3u8\"\n"
                + "            },\n"
                + "            {\n"
                + "              \"liveId\": \"v2\",\n"
                + "              \"isStreaming\": true,\n"
                + "              \"commentator\": \"BLV Sóc Nâu\",\n"
                + "              \"commentatorSource\": \"VSC\",\n"
                + "              \"url\": \"https://forbidden-url.example/stream2.m3u8\",\n"
                + "              \"linkHls\": \"https://wncdnhls-global.losartang.org/live/stream2.m3u8\"\n"
                + "            }\n"
                + "          ]\n"
                + "        }\n"
                + "      }\n"
                + "    ]\n"
                + "  }\n"
                + "}";

        List<FootballMatch> matches = MatchRepository.parseEbaclofenMatchesJson(json, true);
        assertEquals(1, matches.size());
        FootballMatch m = matches.get(0);
        assertEquals("Real Madrid vs Barcelona", m.getTitle());
        assertEquals("La Liga", m.leagueName);
        assertTrue(m.kickoffEpochMs > 0L);
        assertEquals(1, m.videoSources.size());
        assertEquals("Nhà Đài HD (1080)", m.videoSources.get(0).label);
        assertEquals("https://station1-global.ebaclofen.org/live/stream1.m3u8", m.videoSources.get(0).url);
        assertEquals(1, m.commentarySources.size());
        assertEquals("BLV Sóc Nâu (Hoa Đào)", m.commentarySources.get(0).label);
        assertEquals("https://wncdnhls-global.losartang.org/live/stream2.m3u8", m.commentarySources.get(0).url);
    }

    @Test
    public void mergeMatches_combinesAccentNormalizedAndAgeTokenFixturesFromMultipleApis() {
        FootballMatch gv = new FootballMatch(
                "gv:1", "Hà Nội FC", "Công An Hà Nội", "", "", "V-League",
                1796650000000L, true, "1 - 0", "VeBo",
                List.of(),
                List.of(new StreamSource("c1", "BLV A", "https://c1.example/a.m3u8", "", "", "HLS", "720p", 30f, true, "VeBo")));
        FootballMatch eb = new FootballMatch(
                "eb:1", "Ha Noi FC", "Cong An Ha Noi", "", "", "V.League 1",
                1796650100000L, true, "", "Hoa Đào",
                List.of(new StreamSource("v1", "Sân 1080p", "https://v1.example/v.m3u8", "", "", "HLS", "1080p25", 25f, false, "Hoa Đào")),
                List.of(new StreamSource("c2", "BLV B", "https://c2.example/b.m3u8", "", "", "HLS", "720p", 30f, true, "Hoa Đào")));

        List<FootballMatch> merged = MatchRepository.mergeMatches(Arrays.asList(gv, eb));
        assertEquals(1, merged.size());
        assertEquals(1, merged.get(0).videoSources.size());
        assertEquals(2, merged.get(0).commentarySources.size());
        assertEquals("VeBo + Hoa Đào", merged.get(0).sourceTag);

        FootballMatch u23Gv = new FootballMatch(
                "gv:u23", "Gil Vicente U23", "Leixoes U23", "", "", "U23 Bồ Đào Nha",
                1796655600000L, true, "0 - 0", "VeBo", List.of(), List.of());
        FootballMatch u23Eb = new FootballMatch(
                "eb:u23", "U23 Gil Vicente", "U23 Leixoes", "", "", "U23",
                0L, true, "", "Hoa Đào", List.of(), List.of());
        assertEquals(1, MatchRepository.mergeMatches(Arrays.asList(u23Gv, u23Eb)).size());
    }

    @Test
    public void parseJson_handlesMalformedAndSortsLiveAnchorsByViewers() {
        assertTrue(MatchRepository.parseGvapiMatchesJson("{bad").isEmpty());
        assertTrue(MatchRepository.parseEbaclofenMatchesJson("null", true).isEmpty());

        String json = "{\"data\":{\"a-vs-b\":{\"sportId\":1,\"matchId\":\"x1\","
                + "\"homeTeamName\":\"A\",\"awayTeamName\":\"B\",\"matchStatus\":2,"
                + "\"anchorAppointmentVoList\":["
                + "{\"uid\":\"1\",\"nickName\":\"LowLive\",\"liveStatus\":2,\"visitHistory\":50,\"playStreamAddress2\":\"https://a.example/1.m3u8\"},"
                + "{\"uid\":\"2\",\"nickName\":\"OfflineHigh\",\"liveStatus\":1,\"visitHistory\":9000,\"playStreamAddress2\":\"https://a.example/2.m3u8\"},"
                + "{\"uid\":\"3\",\"nickName\":\"TopLive\",\"liveStatus\":2,\"visitHistory\":5000,\"playStreamAddress2\":\"https://a.example/3.m3u8\"}"
                + "]}}}";
        List<FootballMatch> parsed = MatchRepository.parseGvapiMatchesJson(json);
        assertEquals(1, parsed.size());
        assertEquals("TopLive (VeBo HLS)", parsed.get(0).commentarySources.get(0).label);
        assertEquals("LowLive (VeBo HLS)", parsed.get(0).commentarySources.get(1).label);
        assertEquals("OfflineHigh (VeBo HLS)", parsed.get(0).commentarySources.get(2).label);
    }

    @Test
    public void parseEbaclofenJson_parsesNoTimezoneIsoAsUtcDeterministically() {
        String eb = "{\"data\":{\"relation\":{\"teams\":[{\"id\":\"1\",\"name\":\"T1\"},{\"id\":\"2\",\"name\":\"T2\"}],\"competitions\":[{\"id\":\"c\",\"name\":\"Cup\"}]},"
                + "\"matches\":[{\"id\":\"e1\",\"info\":{\"homeTeamId\":\"1\",\"awayTeamId\":\"2\",\"competitionId\":\"c\","
                + "\"matchTime\":\"2026-12-07T20:00:00\",\"statusId\":1}}]}}";
        List<FootballMatch> list = MatchRepository.parseEbaclofenMatchesJson(eb, false);
        assertEquals(1, list.size());
        // 2026-12-07T20:00:00Z = 1796673600000 ms
        assertEquals(1796673600000L, list.get(0).kickoffEpochMs);
    }

    @Test
    public void mergeMatches_prefersSafeRasterLogoOverSvg() {
        FootballMatch a = new FootballMatch(
                "gv:l1", "Arsenal", "Chelsea",
                "https://cdn.example/arsenal.svg", "https://cdn.example/chelsea.png",
                "Premier League", 1796650000000L, true, "1 - 0", "VeBo",
                List.of(), List.of(), "https://cdn.example/pl.svg", "H1", "", 0, 0, false);
        FootballMatch b = new FootballMatch(
                "eb:l1", "Arsenal", "Chelsea",
                "https://cdn.example/arsenal.png", "https://cdn.example/chelsea.svg",
                "Premier League", 1796650000000L, true, "1 - 0", "Hoa Đào",
                List.of(), List.of(), "https://cdn.example/pl.png", "H1", "", 0, 0, false);

        List<FootballMatch> merged = MatchRepository.mergeMatches(Arrays.asList(a, b));
        assertEquals(1, merged.size());
        assertEquals("https://cdn.example/arsenal.png", merged.get(0).homeLogo);
        assertEquals("https://cdn.example/chelsea.png", merged.get(0).awayLogo);
        assertEquals("https://cdn.example/pl.png", merged.get(0).competitionLogo);
    }

    @Test
    public void parseJson_handlesEndedStatusesMissingFieldsAndInvalidLinksSafely() {
        assertTrue(MatchRepository.parseGvapiMatchesJson("").isEmpty());
        assertTrue(MatchRepository.parseGvapiMatchesJson("{}").isEmpty());
        assertTrue(MatchRepository.parseEbaclofenMatchesJson("{\"data\":{}}", true).isEmpty());

        String gvEdge = "{\"data\":{"
                + "\"null-entry\":null,"
                + "\"no-teams\":{\"sportId\":1,\"matchId\":\"nt\",\"homeTeamName\":\"\",\"awayTeamName\":\"\"},"
                + "\"postponed\":{\"sportId\":1,\"matchId\":\"pp\",\"homeTeamName\":\"Team P\",\"awayTeamName\":\"Team Q\",\"matchStatus\":9,\"homeScore\":[0],\"awayScore\":[0]},"
                + "\"cancelled\":{\"sportId\":1,\"matchId\":\"cx\",\"homeTeamName\":\"Team C\",\"awayTeamName\":\"Team D\",\"matchStatus\":10}"
                + "}}";
        List<FootballMatch> gvList = MatchRepository.parseGvapiMatchesJson(gvEdge);
        assertEquals(2, gvList.size());
        for (FootballMatch m : gvList) {
            assertFalse("Postponed/cancelled status must never be live", m.live);
            assertTrue("Postponed/cancelled status must be marked ended", m.ended);
        }

        String ebEdge = "{\"data\":{\"matches\":["
                + "null,"
                + "{\"id\":\"noinfo\"},"
                + "{\"id\":\"e9\",\"info\":{\"homeTeamId\":\"H1\",\"awayTeamId\":\"A1\",\"statusId\":9,\"matchTime\":\"not-a-date\"},"
                + "\"livestreams\":{\"links\":["
                + "{\"liveId\":\"off\",\"isStreaming\":false,\"linkHls\":\"https://cdn.example/off.m3u8\"},"
                + "{\"liveId\":\"bad\",\"isStreaming\":true,\"linkHls\":\"javascript:alert(1)\"}"
                + "]}}"
                + "]}}";
        List<FootballMatch> ebList = MatchRepository.parseEbaclofenMatchesJson(ebEdge, true);
        assertEquals(1, ebList.size());
        FootballMatch e9 = ebList.get(0);
        assertFalse("Ended status 9 must stay non-live even when forceLiveFlag=true", e9.live);
        assertTrue(e9.ended);
        assertEquals("HOÃN", e9.statusLabel);
        assertEquals(0L, e9.kickoffEpochMs);
        assertTrue("Non-streaming and non-http links must be skipped", e9.videoSources.isEmpty() && e9.commentarySources.isEmpty());
    }

    @Test
    public void formatNhadaiLabel_avoidsRedundantSuffixAndPreservesChannelNames() {
        assertEquals("Nhà Đài HD", MatchRepository.formatNhadaiLabel("Nhà Đài"));
        assertEquals("Nhà Đài HD", MatchRepository.formatNhadaiLabel("nhà  đài"));
        assertEquals("Nhà Đài HD", MatchRepository.formatNhadaiLabel("Nhà\u00A0Đài"));
        assertEquals("Nhà Đài HD", MatchRepository.formatNhadaiLabel("Nha\u0300 \u0110a\u0300i"));
        assertEquals("Nhà Đài HD", MatchRepository.formatNhadaiLabel("Nhà Đài HD"));
        assertEquals("Nhà Đài HD", MatchRepository.formatNhadaiLabel("Nhà Đài (Nhà Đài)"));
        assertEquals("Nhà Đài HD", MatchRepository.formatNhadaiLabel("Nhà Đài HD (Nhà Đài)"));
        assertEquals("Nhà Đài HD", MatchRepository.formatNhadaiLabel("Nhà Đài - "));
        assertEquals("Nhà Đài HD", MatchRepository.formatNhadaiLabel("BLV"));
        assertEquals("Nhà Đài HD", MatchRepository.formatNhadaiLabel(""));
        assertEquals("Nhà Đài HD", MatchRepository.formatNhadaiLabel(null));
        assertEquals("Nhà Đài HD (1080)", MatchRepository.formatNhadaiLabel("Nhà Đài 1080"));
        assertEquals("Nhà Đài HD (1080)", MatchRepository.formatNhadaiLabel("NhaDai 1080"));
        assertEquals("Nhà Đài HD (1080)", MatchRepository.formatNhadaiLabel("Nhà Đài - 1080"));
        assertEquals("Nhà Đài HD (1080)", MatchRepository.formatNhadaiLabel("Nhà\u00A0Đài\u00A01080"));
        assertEquals("Nhà Đài HD (1080)", MatchRepository.formatNhadaiLabel("Nhà Đài (1080)"));
        assertEquals("Nhà Đài HD (2)", MatchRepository.formatNhadaiLabel("Nha Dai 2"));
        assertEquals("Nhà Đài HD (2)", MatchRepository.formatNhadaiLabel("Nhà Đài HD 2"));
        assertEquals("Nhà Đài HD (K+1)", MatchRepository.formatNhadaiLabel("Nhà Đài: K+1"));
        assertEquals("Nhà Đài HD (K+ Sport 1)", MatchRepository.formatNhadaiLabel("K+ Sport 1"));
        assertEquals("Nhà Đài HD ((K+ Sport 1) (2))", MatchRepository.formatNhadaiLabel("(K+ Sport 1) (2)"));
    }

    @Test
    public void formatVscLabel_avoidsDuplicateBlvPrefixAndHandlesUnicodeWhitespace() {
        assertEquals("BLV Nguyễn Đảm (Hoa Đào)", MatchRepository.formatVscLabel("Nguyễn Đảm"));
        assertEquals("BLV Sóc Nâu (Hoa Đào)", MatchRepository.formatVscLabel("BLV Sóc Nâu"));
        assertEquals("BLV Sóc Nâu (Hoa Đào)", MatchRepository.formatVscLabel("blv\u00A0 Sóc Nâu"));
        assertEquals("BLV Tiếng Việt (Hoa Đào)", MatchRepository.formatVscLabel("BLV"));
        assertEquals("BLV Tiếng Việt (Hoa Đào)", MatchRepository.formatVscLabel(""));
        assertEquals("BLV Tiếng Việt (Hoa Đào)", MatchRepository.formatVscLabel(null));
    }

    @Test
    public void mergeMatches_mergesBelgianPrefixesAndDinamoCityWithoutAmateurCollisions() {
        FootballMatch ebMechelen = new FootballMatch(
                "eb:mec", "KV Mechelen", "Zulte-Waregem", "", "", "VĐQG Bỉ",
                1798395300000L, true, "0 - 0", "Hoa Đào",
                List.of(new StreamSource("v1", "Nhà Đài HD", "https://v1.example/m.m3u8", "", "", "HLS", "1080p25", 25f, false, "Hoa Đào")),
                List.of(new StreamSource("c1", "BLV Trần Hoàng (Hoa Đào)", "https://c1.example/m.m3u8", "", "", "HLS", "720p30", 30f, true, "Hoa Đào")));
        FootballMatch gvMechelen = new FootballMatch(
                "gv:mec", "Mechelen", "Zulte Waregem", "", "", "Giải vô địch quốc gia Bỉ",
                1798395300000L, true, "0 - 0", "VeBo",
                List.of(),
                List.of(new StreamSource("c2", "BLV WARRIOR (VeBo HLS)", "https://c2.example/m2.m3u8", "", "", "HLS", "720p30", 30f, true, "VeBo")));
        List<FootballMatch> mecMerged = MatchRepository.mergeMatches(Arrays.asList(ebMechelen, gvMechelen));
        assertEquals(1, mecMerged.size());
        assertEquals("Hoa Đào + VeBo", mecMerged.get(0).sourceTag);
        assertEquals(2, mecMerged.get(0).commentarySources.size());

        FootballMatch ebEgnatia = new FootballMatch(
                "eb:egn", "Egnatia", "FC Dinamo City", "", "", "Siêu cúp Albania",
                1798392600000L, true, "1 - 1", "Hoa Đào",
                List.of(), List.of(), "", "HT", "HT 1-1", 0, 0, false);
        FootballMatch gvEgnatia = new FootballMatch(
                "gv:egn", "Egnatia", "Dinamo Tirana", "", "", "Siêu cúp Albania",
                1798392600000L, true, "1 - 1", "VeBo",
                List.of(), List.of(), "", "H1", "", 0, 0, false);
        List<FootballMatch> egnMerged = MatchRepository.mergeMatches(Arrays.asList(gvEgnatia, ebEgnatia));
        assertEquals(1, egnMerged.size());
        assertEquals("HT", egnMerged.get(0).statusLabel);
        assertEquals("HT 1-1", egnMerged.get(0).htScoreText);

        assertEquals(MatchRepository.normalizeName("KV Mechelen U23"),
                MatchRepository.normalizeName("Mechelen U23"));
        assertFalse(MatchRepository.normalizeName("KV Mechelen")
                .equals(MatchRepository.normalizeName("KRC Mechelen")));
        assertEquals(MatchRepository.normalizeName("KAA Gent"),
                MatchRepository.normalizeName("Gent"));
        assertFalse(MatchRepository.normalizeName("KAA Gent")
                .equals(MatchRepository.normalizeName("KRC Gent")));
        assertEquals(MatchRepository.normalizeName("KRC Genk"),
                MatchRepository.normalizeName("Genk"));
        assertEquals(MatchRepository.normalizeName("RSC Anderlecht"),
                MatchRepository.normalizeName("Anderlecht"));
    }

    @Test
    public void mergeMatches_mergesRoyalHonorificPrefixSafely() {
        FootballMatch eb = new FootballMatch(
                "eb:gent", "KAA Gent", "Royal Antwerp", "", "", "VĐQG Bỉ",
                1798392600000L, true, "1 - 0", "Hoa Đào",
                List.of(new StreamSource("v1", "Nhà Đài HD", "https://v1.example/a.m3u8", "", "", "HLS", "1080p25", 25f, false, "Hoa Đào")),
                List.of(new StreamSource("c1", "BLV Nguyễn Đảm (Hoa Đào)", "https://c1.example/a.m3u8", "", "", "HLS", "720p30", 30f, true, "Hoa Đào")));
        FootballMatch gv = new FootballMatch(
                "gv:gent", "KAA Gent", "Antwerp", "", "", "Giải vô địch quốc gia Bỉ",
                1798392600000L, true, "1 - 0", "VeBo",
                List.of(),
                List.of(new StreamSource("c2", "BLV X (VeBo HLS)", "https://c2.example/b.m3u8", "", "", "HLS", "720p30", 30f, true, "VeBo")));

        List<FootballMatch> merged = MatchRepository.mergeMatches(Arrays.asList(eb, gv));
        assertEquals(1, merged.size());
        assertEquals("Hoa Đào + VeBo", merged.get(0).sourceTag);
        assertEquals(1, merged.get(0).videoSources.size());
        assertEquals(2, merged.get(0).commentarySources.size());

        assertEquals(MatchRepository.normalizeName("Royal Antwerp U23"),
                MatchRepository.normalizeName("Antwerp U23"));
        assertFalse(MatchRepository.normalizeName("Royal Antwerp")
                .equals(MatchRepository.normalizeName("Antwerp U23")));
        assertEquals("royal", MatchRepository.normalizeName("Royal"));
        assertEquals("royal", MatchRepository.normalizeName("Royal FC"));
        assertEquals("realmadrid", MatchRepository.normalizeName("Real Madrid"));
    }

    @Test
    public void mergeMatches_prefersAdvancedLivePeriodAndClearsHtDuringH1() {
        FootballMatch h1Stale = new FootballMatch(
                "gv:mu", "Manchester United", "Nottingham Forest", "", "", "Premier League",
                1798389000000L, true, "2 - 0", "VeBo",
                List.of(), List.of(), "", "H1", "", 0, 0, false);
        FootballMatch h2Fresh = new FootballMatch(
                "eb:mu", "Manchester United", "Nottingham Forest", "", "", "Ngoại hạng Anh",
                1798389000000L, true, "2 - 0", "Hoa Đào",
                List.of(), List.of(), "", "H2", "HT 0-0", 0, 0, false);

        List<FootballMatch> m1 = MatchRepository.mergeMatches(Arrays.asList(h1Stale, h2Fresh));
        assertEquals(1, m1.size());
        assertEquals("H2", m1.get(0).statusLabel);
        assertEquals("HT 0-0", m1.get(0).htScoreText);

        List<FootballMatch> m2 = MatchRepository.mergeMatches(Arrays.asList(h2Fresh, h1Stale));
        assertEquals(1, m2.size());
        assertEquals("H2", m2.get(0).statusLabel);
        assertEquals("HT 0-0", m2.get(0).htScoreText);

        FootballMatch h1BogusHt = new FootballMatch(
                "gv:b1", "A", "B", "", "", "League",
                1798392600000L, true, "1 - 0", "VeBo",
                List.of(), List.of(), "", "H1", "HT 0-0", 0, 0, false);
        FootballMatch ktStale = new FootballMatch(
                "eb:b1", "A", "B", "", "", "League",
                1798392600000L, false, "1 - 0", "Hoa Đào",
                List.of(), List.of(), "", "KT", "HT 0-0", 0, 0, true);
        List<FootballMatch> m3 = MatchRepository.mergeMatches(Arrays.asList(ktStale, h1BogusHt));
        assertEquals(1, m3.size());
        assertEquals("H1", m3.get(0).statusLabel);
        assertEquals("", m3.get(0).htScoreText);

        FootballMatch ht = new FootballMatch(
                "eb:ht", "Egnatia", "Dinamo", "", "", "Siêu cúp",
                1798392600000L, true, "1 - 1", "Hoa Đào",
                List.of(), List.of(), "", "HT", "HT 1-1", 0, 0, false);
        FootballMatch h1 = new FootballMatch(
                "gv:ht", "Egnatia", "Dinamo", "", "", "Siêu cúp",
                1798392600000L, true, "1 - 1", "VeBo",
                List.of(), List.of(), "", "H1", "", 0, 0, false);
        List<FootballMatch> m4 = MatchRepository.mergeMatches(Arrays.asList(h1, ht));
        assertEquals("HT", m4.get(0).statusLabel);
        assertEquals("HT 1-1", m4.get(0).htScoreText);

        FootballMatch h2NoHt = new FootballMatch(
                "eb:h2", "Team X", "Team Y", "", "", "League",
                1798392600000L, true, "1 - 0", "Hoa Đào",
                List.of(), List.of(), "", "H2", "", 0, 0, false);
        FootballMatch h1WithBogusHt = new FootballMatch(
                "gv:h1", "Team X", "Team Y", "", "", "League",
                1798392600000L, true, "1 - 0", "VeBo",
                List.of(), List.of(), "", "H1", "HT 0-0", 0, 0, false);
        List<FootballMatch> m5 = MatchRepository.mergeMatches(Arrays.asList(h2NoHt, h1WithBogusHt));
        assertEquals("H2", m5.get(0).statusLabel);
        assertEquals("", m5.get(0).htScoreText);

        FootballMatch upcomingBogusHt = new FootballMatch(
                "eb:up", "Team U", "Team V", "", "", "League",
                1798499999000L, false, "", "Hoa Đào",
                List.of(), List.of(), "", "", "HT 0-0", 0, 0, false);
        FootballMatch upcomingClean = new FootballMatch(
                "gv:up", "Team U", "Team V", "", "", "League",
                1798499999000L, false, "", "VeBo",
                List.of(), List.of(), "", "", "", 0, 0, false);
        List<FootballMatch> m6 = MatchRepository.mergeMatches(Arrays.asList(upcomingBogusHt, upcomingClean));
        assertEquals("", m6.get(0).htScoreText);
    }

    @Test
    public void mergeMatches_preservesEndedStateWhenMergedWithStaleNonEndedDuplicate() {
        FootballMatch endedKt = new FootballMatch(
                "gv:kt", "Arsenal", "Everton", "", "", "Premier League",
                1798389000000L, false, "2 - 1", "VeBo",
                List.of(), List.of(), "", "KT", "HT 1-0", 0, 1, true);
        FootballMatch staleNonEnded = new FootballMatch(
                "eb:kt", "Arsenal", "Everton", "", "", "Ngoại hạng Anh",
                1798389000000L, false, "0 - 0", "Hoa Đào",
                List.of(), List.of(), "", "", "", 0, 0, false);

        List<FootballMatch> endedFirst = MatchRepository.mergeMatches(Arrays.asList(endedKt, staleNonEnded));
        assertEquals(1, endedFirst.size());
        assertFalse(endedFirst.get(0).live);
        assertTrue(endedFirst.get(0).ended);
        assertEquals("KT", endedFirst.get(0).statusLabel);
        assertEquals("2 - 1", endedFirst.get(0).scoreText);
        assertEquals("HT 1-0", endedFirst.get(0).htScoreText);
        assertEquals(1, endedFirst.get(0).awayRedCards);

        List<FootballMatch> staleFirst = MatchRepository.mergeMatches(Arrays.asList(staleNonEnded, endedKt));
        assertEquals(1, staleFirst.size());
        assertFalse(staleFirst.get(0).live);
        assertTrue(staleFirst.get(0).ended);
        assertEquals("KT", staleFirst.get(0).statusLabel);
        assertEquals("2 - 1", staleFirst.get(0).scoreText);
        assertEquals("HT 1-0", staleFirst.get(0).htScoreText);
        assertTrue(MatchFilterAndSorter.filter(
                staleFirst, MatchFilterAndSorter.TAB_UPCOMING, MatchFilterAndSorter.LEAGUE_ALL, "", null).isEmpty());

        // Live match with empty statusLabel must not inherit ended "KT" statusLabel
        FootballMatch liveNoLabel = new FootballMatch(
                "eb:live", "Team L", "Team M", "", "", "League",
                1798389000000L, true, "1 - 0", "Hoa Đào",
                List.of(), List.of(), "", "", "HT 0-0", 0, 0, false);
        FootballMatch endedOther = new FootballMatch(
                "gv:live", "Team L", "Team M", "", "", "League",
                1798389000000L, false, "1 - 0", "VeBo",
                List.of(), List.of(), "", "KT", "HT 0-0", 0, 0, true);
        List<FootballMatch> liveWon = MatchRepository.mergeMatches(Arrays.asList(endedOther, liveNoLabel));
        assertTrue(liveWon.get(0).live);
        assertFalse(liveWon.get(0).ended);
        assertEquals("", liveWon.get(0).statusLabel);
        assertEquals("", liveWon.get(0).htScoreText);

        // Two ended matches prefer higher-rank terminal status ("KT" over "HOÃN")
        FootballMatch postponed = new FootballMatch(
                "eb:pp", "Team P", "Team R", "", "", "League",
                1798389000000L, false, "", "Hoa Đào",
                List.of(), List.of(), "", "HOÃN", "", 0, 0, true);
        FootballMatch finished = new FootballMatch(
                "gv:pp", "Team P", "Team R", "", "", "League",
                1798389000000L, false, "3 - 0", "VeBo",
                List.of(), List.of(), "", "KT", "HT 2-0", 0, 0, true);
        List<FootballMatch> bothEnded = MatchRepository.mergeMatches(Arrays.asList(postponed, finished));
        assertTrue(bothEnded.get(0).ended);
        assertEquals("KT", bothEnded.get(0).statusLabel);
        assertEquals("3 - 0", bothEnded.get(0).scoreText);
        assertEquals("HT 2-0", bothEnded.get(0).htScoreText);

        // Non-ended entry carrying terminal statusLabel="KT" still resolves to ended=true
        FootballMatch ktUnflagged = new FootballMatch(
                "x:kt", "Team K", "Team T", "", "", "League",
                1798389000000L, false, "1 - 0", "VeBo",
                List.of(), List.of(), "", "KT", "HT 1-0", 0, 0, false);
        FootballMatch emptyNonEnded = new FootballMatch(
                "y:kt", "Team K", "Team T", "", "", "League",
                1798389000000L, false, "", "Hoa Đào",
                List.of(), List.of(), "", "", "", 0, 0, false);
        List<FootballMatch> unflaggedMerged = MatchRepository.mergeMatches(Arrays.asList(emptyNonEnded, ktUnflagged));
        assertFalse(unflaggedMerged.get(0).live);
        assertTrue(unflaggedMerged.get(0).ended);
        assertEquals("KT", unflaggedMerged.get(0).statusLabel);
        assertEquals("HT 1-0", unflaggedMerged.get(0).htScoreText);

        // Live match with empty statusLabel must not inherit unflagged terminal "KT"
        FootballMatch liveNoLbl = new FootballMatch(
                "eb:ln", "Team A1", "Team B1", "", "", "League",
                1798389000000L, true, "1 - 0", "Hoa Đào",
                List.of(), List.of(), "", "", "", 0, 0, false);
        FootballMatch unflaggedKt = new FootballMatch(
                "gv:ln", "Team A1", "Team B1", "", "", "League",
                1798389000000L, false, "1 - 0", "VeBo",
                List.of(), List.of(), "", "KT", "", 0, 0, false);
        List<FootballMatch> liveVsUnflagged = MatchRepository.mergeMatches(Arrays.asList(unflaggedKt, liveNoLbl));
        assertTrue(liveVsUnflagged.get(0).live);
        assertFalse(liveVsUnflagged.get(0).ended);
        assertEquals("", liveVsUnflagged.get(0).statusLabel);

        // Ended match with empty statusLabel must not inherit stale live "H1" label
        FootballMatch endedNoLbl = new FootballMatch(
                "eb:en", "Team E1", "Team F1", "", "", "League",
                1798389000000L, false, "2 - 0", "Hoa Đào",
                List.of(), List.of(), "", "", "", 0, 0, true);
        FootballMatch staleH1 = new FootballMatch(
                "gv:en", "Team E1", "Team F1", "", "", "League",
                1798389000000L, false, "1 - 0", "VeBo",
                List.of(), List.of(), "", "H1", "", 0, 0, false);
        List<FootballMatch> endedVsStaleH1 = MatchRepository.mergeMatches(Arrays.asList(staleH1, endedNoLbl));
        assertFalse(endedVsStaleH1.get(0).live);
        assertTrue(endedVsStaleH1.get(0).ended);
        assertEquals("", endedVsStaleH1.get(0).statusLabel);
    }

    @Test
    public void parseGvapiAndEbaclofen_infer4kLabelsAndRejectControlCharsInStreamUrls() {
        String gvJson = "{\"data\":{\"m1\":{\"sportId\":1,\"matchId\":\"101\","
                + "\"homeTeamName\":\"Arsenal\",\"awayTeamName\":\"Chelsea\","
                + "\"competitionName\":\"Premier League\",\"matchStatus\":2,"
                + "\"videoUrl\":\"https://cdn.example/live/2160p_60fps/index.m3u8\","
                + "\"anchorAppointmentVoList\":[{\"uid\":\"u1\",\"nickName\":\"BLV A\","
                + "\"liveStatus\":2,\"playStreamAddress2\":\"https://cdn.example/live/a.m3u8\\r\\nbad\"}]}}}";
        List<FootballMatch> gv = MatchRepository.parseGvapiMatchesJson(gvJson);
        assertEquals(1, gv.size());
        assertTrue(gv.get(0).has4kStream());
        assertEquals("4K60", gv.get(0).videoSources.get(0).qualityLabel);
        assertEquals(60f, gv.get(0).videoSources.get(0).fpsHint, 0.1f);
        assertTrue("URL containing CR/LF must be rejected", gv.get(0).commentarySources.isEmpty());

        String ebJson = "{\"data\":{\"relation\":{"
                + "\"teams\":[{\"id\":\"t1\",\"name\":\"Real Madrid\"},{\"id\":\"t2\",\"name\":\"Barca\"}],"
                + "\"competitions\":[{\"id\":\"c1\",\"name\":\"La Liga\"}]},"
                + "\"matches\":[{\"id\":\"e1\",\"info\":{\"homeTeamId\":\"t1\",\"awayTeamId\":\"t2\","
                + "\"competitionId\":\"c1\",\"statusId\":2,\"matchTime\":\"2026-12-28T12:00:00Z\"},"
                + "\"livestreams\":{\"links\":["
                + "{\"liveId\":\"l1\",\"isStreaming\":true,\"commentator\":\"4K HDR 50fps\","
                + "\"commentatorSource\":\"NHADAI\",\"url\":\"https://cdn.example/uhd/live.m3u8\"},"
                + "{\"liveId\":\"l2\",\"isStreaming\":true,\"commentator\":\"BLV B\","
                + "\"commentatorSource\":\"VSC\",\"linkHls\":\"https://cdn.example/live\\tbad.m3u8\"}"
                + "]}}]}}";
        List<FootballMatch> eb = MatchRepository.parseEbaclofenMatchesJson(ebJson, true);
        assertEquals(1, eb.size());
        assertTrue(eb.get(0).has4kStream());
        assertEquals("4K50 HDR", eb.get(0).videoSources.get(0).qualityLabel);
        assertTrue("URL containing TAB must be rejected", eb.get(0).commentarySources.isEmpty());
    }

    @Test
    public void parseJson_guardsNullValuesAndSuppressesZeroScoreForPostponedCancelledMatches() {
        String gvJson = "{\"data\":{\"m1\":{\"sportId\":1,\"matchId\":\"pp1\","
                + "\"homeTeamName\":\"Arsenal\",\"awayTeamName\":\"Chelsea\","
                + "\"competitionName\":null,\"homeTeamLogo\":null,\"awayTeamLogo\":null,\"competitionLogo\":null,"
                + "\"matchStatus\":9,\"homeScore\":[0],\"awayScore\":[0],"
                + "\"anchorAppointmentVoList\":[{\"uid\":\"u1\",\"nickName\":null,\"userImage\":null,"
                + "\"liveStatus\":2,\"playStreamAddress2\":\"https://cdn.example/live/1.m3u8\","
                + "\"servers\":[null,\"https://cdn.example/live/2.m3u8\"]}]}}}";
        List<FootballMatch> gv = MatchRepository.parseGvapiMatchesJson(gvJson);
        assertEquals(1, gv.size());
        FootballMatch g = gv.get(0);
        assertEquals("Bóng đá", g.leagueName);
        assertEquals("", g.homeLogo);
        assertEquals("", g.awayLogo);
        assertEquals("", g.competitionLogo);
        assertEquals("HOÃN", g.statusLabel);
        assertEquals("", g.scoreText);
        assertTrue(g.ended);
        assertFalse(g.live);
        assertFalse(g.commentarySources.get(0).label.contains("null"));
        assertEquals("", g.commentarySources.get(0).avatarUrl);
        assertEquals(2, g.commentarySources.size());

        String ebJson = "{\"data\":{\"relation\":{"
                + "\"teams\":[{\"id\":\"t1\",\"name\":\"Real\",\"logo\":null},{\"id\":\"t2\",\"name\":\"Barca\",\"logo\":null}],"
                + "\"competitions\":[{\"id\":\"c1\",\"name\":null,\"shortName\":\"La Liga\",\"logo\":null}]},"
                + "\"matches\":[{\"id\":\"e1\",\"info\":{\"homeTeamId\":\"t1\",\"awayTeamId\":\"t2\","
                + "\"competitionId\":\"c1\",\"statusId\":10,\"matchTime\":null,\"homeScores\":[0],\"awayScores\":[0]},"
                + "\"livestreams\":{\"links\":[{\"liveId\":\"l1\",\"isStreaming\":true,\"commentator\":null,"
                + "\"commentatorSource\":\"VSC\",\"linkHls\":\"https://cdn.example/live/a.m3u8\"}]}}]}}";
        List<FootballMatch> eb = MatchRepository.parseEbaclofenMatchesJson(ebJson, true);
        assertEquals(1, eb.size());
        FootballMatch e = eb.get(0);
        assertEquals("La Liga", e.leagueName);
        assertEquals("", e.homeLogo);
        assertEquals("", e.awayLogo);
        assertEquals("HỦY", e.statusLabel);
        assertEquals("", e.scoreText);
        assertTrue(e.ended);
        assertFalse(e.live);
        assertFalse(e.commentarySources.get(0).label.contains("null"));
    }

    @Test
    public void mergeMatches_combinePairIsDeterministicForIdLeagueAndTeamNames() {
        FootballMatch defaultLeagueEb = new FootballMatch(
                "eb:100", "Man Utd", "Arsenal", "", "", "Bóng đá",
                1796650000000L, true, "1 - 0", "Hoa Đào", List.of(), List.of());
        FootballMatch realLeagueGv = new FootballMatch(
                "gv:100", "Manchester United", "Arsenal", "", "", "La Liga",
                1796650000000L, true, "1 - 0", "VeBo", List.of(), List.of());

        List<FootballMatch> ebFirst = MatchRepository.mergeMatches(Arrays.asList(defaultLeagueEb, realLeagueGv));
        List<FootballMatch> gvFirst = MatchRepository.mergeMatches(Arrays.asList(realLeagueGv, defaultLeagueEb));

        assertEquals(1, ebFirst.size());
        assertEquals(1, gvFirst.size());
        assertEquals("gv:100", ebFirst.get(0).id);
        assertEquals("gv:100", gvFirst.get(0).id);
        assertEquals("La Liga", ebFirst.get(0).leagueName);
        assertEquals("La Liga", gvFirst.get(0).leagueName);
        assertEquals("Manchester United", ebFirst.get(0).homeTeam);
        assertEquals("Manchester United", gvFirst.get(0).homeTeam);
    }

    @Test
    public void fetchPool_usesDaemonThreadsWithCoreTimeout() {
        java.util.concurrent.ThreadPoolExecutor pool = MatchRepository.getFetchPoolForTest();
        assertTrue(pool.allowsCoreThreadTimeOut());
        Thread sample = pool.getThreadFactory().newThread(() -> {});
        assertTrue(sample.isDaemon());
    }
}
