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
        assertEquals("https://station1-global.ebaclofen.org/live/stream1.m3u8", m.videoSources.get(0).url);
        assertEquals(1, m.commentarySources.size());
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
}
