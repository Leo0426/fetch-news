package app.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.store.StoredItem;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class LocalRankingTest {
    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");
    private final LocalRanking ranking = new LocalRanking("漏洞,security,研究", "/a=2,/b=-7");

    @Test
    void foldsLongHeadlinesAcrossTopicsButPreservesShortTitlesAndNumericEvents() {
        String chinese = "研究团队发布新一代空间望远镜，首次公开数据";
        String english = "New Observatory Releases First Set Of Images";
        assertEquals(key(chinese, "a"), key(chinese.replace("，", "  "), "b"));
        assertEquals(key(english, "a"), key(" NEW observatory: releases FIRST set of images!", "b"));
        assertNotEquals(key("今日快讯", "a"), key("今日快讯", "b"));
        assertNotEquals(key("News update", "a"), key("News update", "b"));
        assertNotEquals(key(chinese + "1.2", "a"), key(chinese + "12", "b"));
        assertNotEquals(key(english + " 10%", "a"), key(english + " 11%", "b"));
        assertNotEquals(key(english + " 1,200", "a"), key(english + " 1 200", "b"));
        var a = entry(chinese, "a", "science");
        var b = entry(chinese, "b", "news");
        assertEquals(List.of(a.item()), ranking.select(List.of(b, a), 4, NOW));
        var screened = new LocalRanking.Entry(b.item(), "news", true, false);
        assertTrue(ranking.select(List.of(screened, a), 4, NOW).isEmpty());
    }

    @Test
    void clampsSignalsAndLetsHeatChangeTheWinnerWithoutCountingCopiesFromOneHost() {
        var title = "An observatory publishes its first set of images";
        var original = entry(title, "c", "news");
        var duplicate = new StoredItem("/alias", title, "https://c.test/copy", null, null, NOW, null);
        var same = new LocalRanking.Entry(duplicate, "news", false, true);
        var other = entry("security", "d", "news");
        var entries = new ArrayList<>(List.of(original, same, other));
        assertEquals(List.of(other.item()), ranking.select(entries, 1, NOW));
        entries.add(entry(title, "e", "science"));
        var hot = ranking.select(entries, 1, NOW);
        assertEquals(title, hot.getFirst().title());
        assertEquals(hot, ranking.select(entries.reversed(), 1, NOW));
        assertEquals(4 + 6 + 2 + 8, ranking.score(item("研究漏洞 security", "a"), 50, NOW));
        assertEquals(0, ranking.score(item("neutral", "b"), 1, NOW));
        assertEquals(2, ranking.score(original.item(), 1, NOW.plusSeconds(12 * 3600)));
    }

    @Test
    void reranksBeforeTheCategoryLimitAndMakesRoomForNewSources() {
        List<LocalRanking.Entry> entries = new ArrayList<>();
        for (int i = 0; i < 150; i++) entries.add(entry("post " + i, "bulk" + i, "news"));
        entries.add(entry("研究漏洞", "a", "news"));
        assertEquals("研究漏洞", ranking.select(entries, 1, NOW).getFirst().title());
        var seen = new LocalRanking.Entry(item("previous", "c"), "news", true, false);
        var fresh = entry("today", "d", "news");
        assertEquals(List.of(fresh.item()), ranking.select(List.of(seen, entry("next", "c", "news"), fresh),
                1, NOW));
    }

    private static String key(String title, String host) {
        return LocalRanking.event(item(title, host));
    }

    private static LocalRanking.Entry entry(String title, String host, String category) {
        return new LocalRanking.Entry(item(title, host), category, false, true);
    }

    private static StoredItem item(String title, String host) {
        return new StoredItem("/" + host, title, "https://" + host + ".test/story", null, null, NOW, null);
    }
}
