package app.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.core.FeedItem;
import app.store.FeedStore;
import app.store.ItemPick;
import app.store.PickKind;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TriagePublicationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String EMPTY = """
            {"mustKnow":[],"quality":[]}""";
    private static final String ONE = """
            {"mustKnow":[{"id":1,"reason":"one"}],"quality":[]}""";
    private static final String THREE = """
            {"mustKnow":[{"id":1,"reason":"a"},{"id":2,"reason":"b"},{"id":3,"reason":"c"}],"quality":[]}""";
    private static final String MIXED = """
            {"mustKnow":[{"id":1,"reason":"a"},{"id":2,"reason":"b"}],
             "quality":[{"id":3,"reason":"c"},{"id":4,"reason":"d"}]}""";
    private static final String CROSS = """
            {"mustKnow":[{"id":3,"reason":"final must"}],"quality":[{"id":1,"reason":"final quality"}]}""";

    @TempDir Path directory;
    private final List<List<String>> batches = new ArrayList<>();
    private boolean merged;
    private Clock clock = ArticleTriageTest.lateClock(Instant.now());

    @Test
    void bothContestedLabelsCanMoveAcrossTheEntireFinalistList() throws Exception {
        try (var store = new FeedStore(directory.resolve("feed.db"), MAPPER)) {
            var links = addNews(store, 34);
            scan(store, MIXED, MIXED, CROSS);
            assertEquals(List.of(30, 4, 8), batches.stream().map(List::size).toList());
            var finalists = batches.getLast();
            assertEquals(Map.of(finalists.get(2), new ItemPick("final must", null),
                    finalists.getFirst(), new ItemPick(null, "final quality")), store.picks().labels(links));
            scan(store);
        }
    }

    @Test
    void singleContestCannotReplaceAnUncontestedLabelAndInvalidFinalCanRetry() throws Exception {
        try (var store = new FeedStore(directory.resolve("feed.db"), MAPPER)) {
            var links = addNews(store, 34);
            String nominations = """
                    {"mustKnow":[{"id":1,"reason":"a"},{"id":2,"reason":"b"}],
                     "quality":[{"id":2,"reason":"keep"}]}""";
            scan(store, nominations, nominations, """
                    {"mustKnow":[{"id":0,"reason":"invalid"}],"quality":[]}""");
            assertTrue(store.picks().triagedLinks(links, "news").isEmpty());
            scan(store, CROSS);
            assertEquals(List.of(30, 4, 4, 4), batches.stream().map(List::size).toList());
            var finalists = batches.getLast();
            assertEquals(Map.of(finalists.get(2), new ItemPick("final must", null),
                    finalists.get(1), new ItemPick(null, "keep"),
                    finalists.get(3), new ItemPick(null, "keep")), store.picks().labels(links));
        }
    }

    @Test
    void emptyFinalSettlesBothContestsAndDoesNotRetry() throws Exception {
        try (var store = new FeedStore(directory.resolve("feed.db"), MAPPER)) {
            var links = addNews(store, 34);
            scan(store, MIXED, MIXED, EMPTY);
            assertTrue(store.picks().labels(links).isEmpty());
            assertEquals(34, store.picks().triagedLinks(links, "news").size());
            scan(store);
        }
    }

    @Test
    void regroupedWinnerOutsideThePoolIsRetiredAndCompetesOnlyOnReentry() throws Exception {
        var db = directory.resolve("feed.db");
        try (var store = new FeedStore(db, MAPPER)) {
            store.saveItems("/tech", List.of(item("old")));
            try (var conn = DriverManager.getConnection("jdbc:sqlite:" + db); var sql = conn.createStatement()) {
                sql.execute("UPDATE feed_items SET first_seen_at = '" + Instant.now().minusSeconds(3600) + "'");
            }
            // Leave exactly 91 slots so the regrouped story falls outside the admission pool.
            store.picks().budget().charge(ZonedDateTime.now(clock), List.of("old", "old", "old", "old", "old"), false);
            scan(store, ONE);
            var links = new ArrayList<>(addNews(store, 90));
            links.add("old");
            scan(store, THREE, EMPTY, EMPTY);
            assertEquals(4, store.picks().labels(links).size());
            merged = true;
            scan(store);
            assertEquals(3, store.picks().labels(links).size());
            assertFalse(store.picks().triagedLinks(links, "news").contains("old"));
            merged = false;
            scan(store);
            assertEquals(4, store.picks().labels(links).size());
            merged = true;
            try (var conn = DriverManager.getConnection("jdbc:sqlite:" + db); var sql = conn.createStatement()) {
                sql.execute("UPDATE feed_items SET first_seen_at = '" + Instant.now() + "' WHERE item_link = 'old'");
            }
            clock = Clock.offset(clock, Duration.ofHours(1));
            scan(store, ONE, ONE);
            assertEquals(List.of("old"), batches.get(4));
            assertEquals(4, batches.getLast().size());
            assertEquals(Map.of("old", new ItemPick("one", null)), store.picks().labels(links));
        }
    }

    @Test
    void publicationHonoursFeedbackCommittedAfterSelection() throws Exception {
        try (var store = new FeedStore(directory.resolve("feed.db"), MAPPER)) {
            var links = addNews(store, 2);
            var both = new ItemPick("must", "quality");
            var selected = Map.of("n0", both, "n1", both);
            var now = Instant.now();
            store.picks().setFeedback(1, "n0", PickKind.MUST_KNOW, "down", now);
            store.picks().setFeedback(2, "n1", PickKind.QUALITY, "down", now);
            store.picks().publish("news", links, selected, "fixture", now, now.minus(ArticleTriage.WINDOW));
            assertEquals(Map.of("n0", new ItemPick(null, "quality"), "n1", new ItemPick("must", null)),
                    store.picks().labels(links));
        }
    }

    @Test
    void pruningDropsOnlyExpiredAndOrphanedInputsIncludingPendingOnes() throws Exception {
        var db = directory.resolve("feed.db");
        try (var store = new FeedStore(db, MAPPER)) {
            var links = addNews(store, 4);
            scan(store, ONE);
            String winner = batches.getFirst().getFirst();
            store.picks().setFeedback(1, winner, PickKind.MUST_KNOW, "up", Instant.now());
            try (var conn = DriverManager.getConnection("jdbc:sqlite:" + db); var sql = conn.createStatement()) {
                sql.execute("UPDATE feed_items SET first_seen_at = '2000-01-01T00:00:00Z'");
                sql.execute("DELETE FROM feed_items WHERE item_link = '" + batches.getFirst().get(1) + "'");
                sql.execute("UPDATE triage_inputs SET pending = 1 WHERE item_link = '"
                        + batches.getFirst().get(2) + "'");
                sql.execute("UPDATE feed_items SET first_seen_at = '" + Instant.now().minusSeconds(3600)
                        + "' WHERE item_link = '" + batches.getFirst().getLast() + "'");
            }
            addMoreNews(store, 501);
            scan(store, EMPTY, EMPTY, EMPTY);
            assertEquals(Set.of(batches.getFirst().getLast()), store.picks().evaluations(links).keySet());
            assertEquals(Set.of(winner), store.picks().labels(links).keySet());
            assertTrue(store.picks().feedback(1, links).containsKey(winner));
        }
    }

    @Test
    void pruningCyclesPastLiveRowsEvenWithContinuousArrivals() throws Exception {
        var db = directory.resolve("feed.db");
        try (var store = new FeedStore(db, MAPPER);
             var conn = DriverManager.getConnection("jdbc:sqlite:" + db);
             var sql = conn.createStatement()) {
            var links = addNews(store, 513);
            sql.execute("""
                    INSERT INTO triage_inputs(item_link, fingerprint, pending)
                    SELECT item_link, 'fixture', 0 FROM feed_items ORDER BY id
                    """);
            Instant since = Instant.now().minus(ArticleTriage.WINDOW);
            sql.execute("DELETE FROM feed_items WHERE item_link = 'n512'");
            store.picks().pruneInputs(since);
            assertEquals(513, store.picks().evaluations(links).size());
            sql.execute("DELETE FROM feed_items WHERE item_link = 'n0'");
            store.picks().pruneInputs(since);
            assertEquals(512, store.picks().evaluations(links).size());
            sql.execute("INSERT INTO triage_inputs(item_link, fingerprint, pending) VALUES ('new', 'fixture', 1)");
            store.picks().pruneInputs(since);
            assertEquals(511, store.picks().evaluations(links).size());
        }
    }

    private List<String> addNews(FeedStore store, int count) throws Exception {
        var items = IntStream.range(0, count).mapToObj(i -> item("n" + i)).toList();
        store.saveItems("/news", items);
        return items.stream().map(FeedItem::link).toList();
    }

    private void addMoreNews(FeedStore store, int count) throws Exception {
        store.saveItems("/news", IntStream.range(0, count).mapToObj(i -> item("more" + i)).toList());
    }

    private static FeedItem item(String key) {
        return new FeedItem(key, key, "body", null, null, List.of());
    }

    private void scan(FeedStore store, String... answers) {
        var config = new AiConfigStore(directory.resolve("ai.json"), MAPPER);
        config.save(new AiConfig("http://127.0.0.1:1", "fixture", true));
        int start = batches.size();
        var model = new OllamaClient(config, MAPPER) {
            @Override public Generation generateJson(String prompt, AiConfig expected) throws Exception {
                var articles = MAPPER.readTree(prompt.substring(prompt.lastIndexOf("文章：") + 3));
                List<String> titles = new ArrayList<>();
                articles.forEach(article -> titles.add(article.path("title").asText()));
                batches.add(titles);
                int index = batches.size() - start - 1;
                assertTrue(index < answers.length, "unexpected model request");
                return new Generation(answers[index], "fixture");
            }
        };
        var routes = new ArticleTriage.Routes() {
            @Override public String category(String routePath) {
                return merged || routePath.equals("/news") ? "news" : "tech";
            }

            @Override public String sourceLabel(String routePath) {
                return routePath;
            }
        };
        try (var triage = new ArticleTriage(model, store, config, routes, MAPPER, clock)) {
            triage.runDue();
        }
        assertEquals(answers.length, batches.size() - start);
    }
}
