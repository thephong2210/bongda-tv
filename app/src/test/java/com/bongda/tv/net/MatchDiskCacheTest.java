package com.bongda.tv.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.bongda.tv.model.FootballMatch;
import com.bongda.tv.model.StreamSource;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class MatchDiskCacheTest {

    @Rule
    public TemporaryFolder tmpFolder = new TemporaryFolder();

    @Test
    public void saveAndLoad_roundTripsMatchesSourcesAndMetadata() throws Exception {
        File cacheFile = new File(tmpFolder.getRoot(), "matches_cache.json");
        StreamSource vid = new StreamSource(
                "v1", "1080p Sân", "https://cdn.example/v1.m3u8", "", "", "HLS", "1080p", 50f, false, "Hoa Đào");
        StreamSource blv = new StreamSource(
                "c1", "BLV Sóc", "https://cdn.example/c1.m3u8", "", "", "HLS", "720p", 30f, true, "VeBo", true, 1234, "");
        FootballMatch match = new FootballMatch(
                "gv:1", "Arsenal", "Chelsea", "https://img.example/a.png", "https://img.example/c.png",
                "Premier League", 1796650000000L, true, "2 - 1", "VeBo + Hoa Đào",
                Collections.singletonList(vid), Collections.singletonList(blv),
                "https://img.example/pl.png", "H2", "HT 1-0", 0, 1, false);

        assertTrue(MatchDiskCache.save(cacheFile, Collections.singletonList(match), Arrays.asList("VeBo", "Hoa Đào"), 1796651000000L));

        MatchDiskCache.Snapshot loaded = MatchDiskCache.load(cacheFile);
        assertNotNull(loaded);
        assertEquals(1796651000000L, loaded.fetchedAtMs);
        assertEquals(Arrays.asList("VeBo", "Hoa Đào"), loaded.activeSources);
        assertEquals(1, loaded.matches.size());

        FootballMatch restored = loaded.matches.get(0);
        assertEquals("Arsenal vs Chelsea", restored.getTitle());
        assertTrue(restored.live);
        assertEquals("2 - 1", restored.scoreText);
        assertEquals("HT 1-0", restored.htScoreText);
        assertEquals(1, restored.awayRedCards);
        assertEquals(1, restored.videoSources.size());
        assertEquals(1, restored.commentarySources.size());
        assertEquals(1234, restored.commentarySources.get(0).viewerCount);
    }

    @Test
    public void decode_rejectsCorruptJsonWrongVersionAndUnsafeStreamUrls() {
        assertNull(MatchDiskCache.decode("not json{{{"));
        assertNull(MatchDiskCache.decode("{\"v\":999,\"matches\":[]}"));
        assertNull(MatchDiskCache.decode(""));

        String jsonWithBadUrl = "{"
                + "\"v\":1,\"fetchedAtMs\":100,\"sources\":[\"VeBo\"],"
                + "\"matches\":[{\"id\":\"m1\",\"homeTeam\":\"A\",\"awayTeam\":\"B\","
                + "\"videoSources\":[{\"url\":\"javascript:alert(1)\"},{\"url\":\"https://ok.example/a.m3u8\"}],"
                + "\"commentarySources\":[]}]"
                + "}";
        MatchDiskCache.Snapshot snap = MatchDiskCache.decode(jsonWithBadUrl);
        assertNotNull(snap);
        assertEquals(1, snap.matches.get(0).videoSources.size());
        assertEquals("https://ok.example/a.m3u8", snap.matches.get(0).videoSources.get(0).url);
    }

    @Test
    public void load_handlesMissingFileAndOversizedFileGracefully() throws Exception {
        assertNull(MatchDiskCache.load(new File(tmpFolder.getRoot(), "missing.json")));

        File huge = new File(tmpFolder.getRoot(), "huge.json");
        byte[] junk = new byte[1024 * 1024 + 16];
        Arrays.fill(junk, (byte) 'a');
        Files.write(huge.toPath(), junk);
        assertNull(MatchDiskCache.load(huge));
        assertFalse(MatchDiskCache.save(null, Collections.emptyList(), Collections.emptyList(), 0L));
    }

    @Test
    public void save_overwritesPreviousSnapshotAtomically() throws Exception {
        File cacheFile = new File(tmpFolder.getRoot(), "atomic.json");
        assertTrue(MatchDiskCache.save(cacheFile, Collections.emptyList(), Collections.singletonList("A"), 10L));
        assertTrue(MatchDiskCache.save(cacheFile, Collections.emptyList(), Collections.singletonList("B"), 20L));
        MatchDiskCache.Snapshot snap = MatchDiskCache.load(cacheFile);
        assertNotNull(snap);
        assertEquals(20L, snap.fetchedAtMs);
        assertEquals(Collections.singletonList("B"), snap.activeSources);
        assertEquals("atomic.json", cacheFile.getName());
        assertFalse(new File(tmpFolder.getRoot(), "atomic.json.tmp").exists());
    }

    @Test
    public void save_concurrentWritersProduceValidCacheWithoutLeftoverTempFiles() throws Exception {
        File cacheFile = new File(tmpFolder.getRoot(), "concurrent.json");
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            List<java.util.concurrent.Future<Boolean>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < 16; i++) {
                final long ts = 1000L + i;
                final String src = "S" + i;
                futures.add(pool.submit(() -> MatchDiskCache.save(
                        cacheFile, Collections.emptyList(), Collections.singletonList(src), ts)));
            }
            for (java.util.concurrent.Future<Boolean> f : futures) {
                assertTrue(f.get());
            }
        } finally {
            pool.shutdownNow();
        }
        MatchDiskCache.Snapshot snap = MatchDiskCache.load(cacheFile);
        assertNotNull(snap);
        assertTrue(snap.fetchedAtMs >= 1000L && snap.fetchedAtMs < 1016L);
        String[] leftovers = tmpFolder.getRoot().list((dir, name) -> name.endsWith(".tmp"));
        assertTrue(leftovers == null || leftovers.length == 0);
    }

    @Test
    public void decode_sanitizesControlCharsAndGuardsNullJsonFields() {
        String dirtyJson = "{"
                + "\"v\":1,\"fetchedAtMs\":42,\"sources\":[\"Ve\\nBo\",null],"
                + "\"matches\":[{\"id\":\"m\\t1\",\"homeTeam\":\"Ars\\u0007enal\\r\\nFC\","
                + "\"awayTeam\":\"Chel\\nsea\",\"leagueName\":null,"
                + "\"homeLogo\":\"javascript:alert(1)\",\"awayLogo\":null,"
                + "\"scoreText\":\"2\\t-\\n1\",\"sourceTag\":\"Ve\\nBo\",\"statusLabel\":\"H2\\u0000\","
                + "\"htScoreText\":\"HT\\n1-0\","
                + "\"videoSources\":[{\"id\":\"v1\",\"label\":\"HD\\r\\nSân\",\"url\":\"https://ok.example/a.m3u8\","
                + "\"referer\":\"https://ref.example/\\r\\nEvil: 1\",\"origin\":\"https://orig.example\\nEvil: 2\","
                + "\"qualityLabel\":\"1080p\\t60\",\"sourceFamily\":\"Ve\\nBo\",\"avatarUrl\":\"https://cdn.example/a.svg#x\"}],"
                + "\"commentarySources\":[]}]"
                + "}";
        MatchDiskCache.Snapshot snap = MatchDiskCache.decode(dirtyJson);
        assertNotNull(snap);
        assertEquals(Collections.singletonList("Ve Bo"), snap.activeSources);
        FootballMatch m = snap.matches.get(0);
        assertEquals("m 1", m.id);
        assertEquals("Ars enal FC", m.homeTeam);
        assertEquals("Chel sea", m.awayTeam);
        assertEquals("Bóng đá", m.leagueName);
        assertEquals("", m.homeLogo);
        assertEquals("", m.awayLogo);
        assertEquals("2 - 1", m.scoreText);
        assertEquals("Ve Bo", m.sourceTag);
        assertEquals("H2", m.statusLabel);
        assertEquals("HT 1-0", m.htScoreText);
        assertEquals("HD Sân", m.videoSources.get(0).label);
        assertEquals("https://ref.example/", m.videoSources.get(0).referer);
        assertEquals("https://orig.example", m.videoSources.get(0).origin);
        assertEquals("1080p 60", m.videoSources.get(0).qualityLabel);
        assertEquals("Ve Bo", m.videoSources.get(0).sourceFamily);
        assertEquals("", m.videoSources.get(0).avatarUrl);
    }
}
