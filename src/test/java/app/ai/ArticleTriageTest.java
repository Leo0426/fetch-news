package app.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.core.FeedItem;
import app.store.FeedStore;
import app.store.ItemPick;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ArticleTriageTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ArticleTriage.Routes ROUTES = new ArticleTriage.Routes() {
        @Override public String category(String routePath) {
            return routePath.startsWith("/tech") ? "科技" : "新闻";
        }

        @Override public String sourceLabel(String routePath) {
            return routePath;
        }
    };

    @TempDir Path directory;

    @Test
    void parsesFencedJsonAndKeepsAtMostThreeValidPicks() {
        var triage = triage(null, prompt -> "", Instant.now());
        var batch = List.of(candidate("a"), candidate("b"), candidate("c"), candidate("d"), candidate("e"));
        var picks = triage.parsePicks("""
                ```json
                {"mustKnow":[{"id":9,"reason":"越界"},{"id":1,"reason":" "},{"id":2,"reason":"影响大"},
                             {"id":2,"reason":"重复"},{"id":3,"reason":"三"},{"id":4,"reason":"四"},{"id":5,"reason":"五"}],
                 "quality":[]}
                ```""", batch);

        assertEquals(Map.of(link("b"), "影响大", link("c"), "三", link("d"), "四"), picks.mustKnow());
        assertTrue(picks.quality().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> triage.parsePicks("{\"mustKnow\":{}}", batch));
        assertThrows(IllegalArgumentException.class, () -> triage.parsePicks("no json here", batch));
        assertThrows(IllegalArgumentException.class, () -> triage.parsePicks(
                "{\"mustKnow\":[],\"quality\":[],\"quality\":[]} ", batch));
        assertThrows(IllegalArgumentException.class, () -> triage.parsePicks(
                "{\"mustKnow\":[],\"quality\":[]} trailing", batch));
    }

    @Test
    void onlyScreensNewArticlesAfterTheQuietPeriodAndPreservesWinnersOnEmptySelection() throws Exception {
        Instant now = Instant.now();
        List<String> prompts = new ArrayList<>();
        try (FeedStore store = new FeedStore(directory.resolve("feed.db"), MAPPER)) {
            store.saveItems("/tech", List.of(item("t1"), item("t2")));
            store.saveItems("/news", List.of(item("n1")));
            var answer = new String[]{"""
                    {"mustKnow":[{"id":1,"reason":"重大发布"}],"quality":[{"id":1,"reason":"深度分析"}]}"""};
            var clock = new MutableClock(now);
            var triage = new ArticleTriage(model(prompt -> {
                prompts.add(prompt);
                return answer[0];
            }), store, aiConfig(true), ROUTES, MAPPER, clock);

            triage.runDue();

            assertEquals(2, prompts.size());
            List<String> all = List.of(link("t1"), link("t2"), link("n1"));
            assertEquals(2, store.picks().triagedLinks(List.of(link("t1"), link("t2")), "科技").size());
            assertEquals(1, store.picks().triagedLinks(List.of(link("n1")), "新闻").size());
            Map<String, ItemPick> picks = store.picks().labels(all);
            assertEquals(2, picks.size());
            ItemPick first = picks.values().iterator().next();
            assertEquals("重大发布", first.mustKnowReason());
            assertEquals("深度分析", first.qualityReason());

            triage.runDue();
            assertEquals(2, prompts.size(), "fully triaged categories are skipped");

            store.saveItems("/tech", List.of(item("t3")));
            triage.runDue();
            assertEquals(2, prompts.size(), "a category waits for the quiet period");

            clock.now = now.plus(ArticleTriage.MIN_INTERVAL).plusSeconds(1);
            answer[0] = "{\"mustKnow\":[],\"quality\":[]}";
            triage.runDue();
            assertEquals(3, prompts.size());
            assertTrue(prompts.getLast().contains("科技"));
            assertEquals(1, countArticles(prompts.getLast()));
            assertEquals(1, idOf(prompts.getLast(), "Title t3"));
            assertEquals(picks, store.picks().labels(all));
            clock.now = clock.now.plus(ArticleTriage.MIN_INTERVAL);
            triage.runDue();
            assertEquals(3, prompts.size());
        }
    }

    @Test
    void largeCategoriesRunATournamentAndLabelTheFinalPicks() throws Exception {
        List<String> prompts = new ArrayList<>();
        try (FeedStore store = new FeedStore(directory.resolve("feed.db"), MAPPER)) {
            List<FeedItem> items = new ArrayList<>();
            for (int i = 0; i < ArticleTriage.BATCH_SIZE + 5; i++) items.add(item("x" + i));
            store.saveItems("/news", items);
            var triage = triage(store, prompt -> {
                prompts.add(prompt);
                if (prompts.size() < 3) return THREE;
                return "{\"mustKnow\":[{\"id\":1,\"reason\":\"第" + prompts.size() + "轮\"}],\"quality\":[]}";
            }, Instant.now());

            triage.runDue();

            assertEquals(3, prompts.size());
            assertEquals(6, countArticles(prompts.getLast()));
            Map<String, ItemPick> picks = store.picks().labels(items.stream().map(FeedItem::link).toList());
            assertEquals(1, picks.values().stream().filter(ItemPick::mustKnow).count());
            assertEquals(2, picks.values().stream().filter(ItemPick::quality).count());
            assertTrue(picks.values().stream().anyMatch(p -> "第3轮".equals(p.mustKnowReason())));
        }
    }

    @Test
    void reTriagesArticlesWhoseCategoryChanged() throws Exception {
        List<String> prompts = new ArrayList<>();
        try (FeedStore store = new FeedStore(directory.resolve("feed.db"), MAPPER)) {
            store.saveItems("/news", List.of(item("n1")));
            store.picks().saveTriage("旧分类", List.of(link("n1")), Map.of(link("n1"), new ItemPick("旧理由", null)),
                    "fixture", Instant.now());
            var triage = triage(store, prompt -> {
                prompts.add(prompt);
                return "{\"mustKnow\":[],\"quality\":[]}";
            }, Instant.now());

            triage.runDue();

            assertEquals(1, prompts.size());
            assertTrue(store.picks().labels(List.of(link("n1"))).isEmpty(), "labels from the old category are replaced");
        }
    }

    @Test
    void showsReaderTasteToTheModelAndNeverReturnsARejectedLabel() throws Exception {
        List<String> prompts = new ArrayList<>();
        try (FeedStore store = new FeedStore(directory.resolve("feed.db"), MAPPER)) {
            Instant now = Instant.now();
            store.saveItems("/news", List.of(item("n1"), item("n2")));
            store.picks().saveTriage("新闻", List.of(link("n1"), link("n2")),
                    Map.of(link("n1"), new ItemPick("旧理由", null)), "fixture", now.minusSeconds(3600));
            store.picks().setFeedback(1, link("n1"), app.store.PickKind.MUST_KNOW, "down", now);
            store.saveItems("/news", List.of(item("n3")));
            var triage = triage(store, prompt -> {
                prompts.add(prompt);
                // The model insists on the rejected article.
                return "{\"mustKnow\":[{\"id\":" + idOf(prompt, "Title n1") + ",\"reason\":\"还是它\"}],\"quality\":[]}";
            }, now);

            triage.runDue();

            assertEquals(1, prompts.size());
            assertTrue(prompts.getFirst().contains("读者认为不该入选的必知：「Title n1」"));
            assertTrue(store.picks().labels(List.of(link("n1"), link("n2"), link("n3"))).isEmpty());
        }
    }

    private static final String EMPTY = """
            {"mustKnow":[],"quality":[]}""";
    private static final String ONE = """
            {"mustKnow":[{"id":1,"reason":"one"}],"quality":[]}""";
    private static final String THREE = """
            {"mustKnow":[{"id":1,"reason":"one"},{"id":2,"reason":"two"},{"id":3,"reason":"three"}],
             "quality":[{"id":2,"reason":"quality"}]}""";

    @Test
    void upgradesLegacyDatabaseAndCachesOnlyModelVisibleInputsAcrossRestarts() throws Exception {
        Path db = directory.resolve("feed.db");
        var prompts = new ArrayList<String>();
        Function<String, String> empty = prompt -> {
            prompts.add(prompt);
            return EMPTY;
        };
        try (var store = new FeedStore(db, MAPPER)) {
            store.saveItems("/news", List.of(item("a"), item("b")));
            store.picks().saveTriage("新闻", List.of(link("a"), link("b")),
                    Map.of(link("a"), new ItemPick("legacy", null)), "fixture", Instant.now());
        }
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + db); var sql = conn.createStatement()) {
            sql.execute("DROP TABLE triage_inputs");
        }
        try (var store = new FeedStore(db, MAPPER)) {
            triage(store, p -> "{}", Instant.now()).runDue();
            assertEquals("legacy", store.picks().labels(List.of(link("a"))).get(link("a")).mustKnowReason());
            triage(store, empty, Instant.now()).runDue();
            assertEquals(2, countArticles(prompts.getFirst()));
        }
        try (var store = new FeedStore(db, MAPPER)) {
            store.saveItems("/news", List.of(new FeedItem("Title a", link("a"), "<b>Body a</b>",
                    Instant.now(), "author", List.of())));
            triage(store, empty, Instant.now()).runDue();
            assertEquals(1, prompts.size());
            store.saveItems("/news", List.of(new FeedItem("Title a", link("a"), "Body c", null, null, List.of())));
            triage(store, empty, Instant.now()).runDue();
            assertEquals(2, prompts.size());
            assertEquals(1, countArticles(prompts.getLast()));
            assertTrue(prompts.getLast().contains("Body c"));
            store.saveItems("/news", List.of(new FeedItem("changed", link("a"), "Body c", null, null, List.of())));
            triage(store, empty, Instant.now()).runDue();
            assertEquals(3, prompts.size());
            assertEquals(1, idOf(prompts.getLast(), "changed"));
            var config = aiConfig(true);
            var client = model(empty);
            config.save(new AiConfig("http://127.0.0.1:1", "other", true));
            new ArticleTriage(client, store, config, ROUTES, MAPPER, lateClock(Instant.now())).runDue();
            assertEquals(4, prompts.size());
            assertEquals(2, countArticles(prompts.getLast()));
        }
    }

    @Test
    void resumesFailedBatchesAndFinalsWithoutRepayingForSuccesses() throws Exception {
        Path db = directory.resolve("feed.db");
        List<String> prompts = new ArrayList<>();
        Function<String, String> answers = prompt -> {
            prompts.add(prompt);
            return switch (prompts.size()) {
                case 1, 3 -> THREE;
                case 2 -> """
                        {"mustKnow":[{"id":99,"reason":"invalid"}],"quality":[]}""";
                case 4 -> "bad final";
                default -> ONE;
            };
        };
        var items = IntStream.range(0, 35).mapToObj(i -> item("x" + i)).toList();
        var links = items.stream().map(FeedItem::link).toList();
        try (var store = new FeedStore(db, MAPPER)) {
            store.saveItems("/news", items);
            triage(store, answers, Instant.now()).runDue();
            assertTrue(store.picks().triagedLinks(links, "新闻").isEmpty());
            assertEquals(List.of(30, 5), prompts.stream().map(ArticleTriageTest::countArticles).toList());
        }
        try (var store = new FeedStore(db, MAPPER)) {
            triage(store, answers, Instant.now()).runDue();
            assertTrue(store.picks().labels(links).isEmpty());
            assertEquals(List.of(30, 5, 5, 6), prompts.stream().map(ArticleTriageTest::countArticles).toList());
        }
        try (var store = new FeedStore(db, MAPPER)) {
            triage(store, answers, Instant.now()).runDue();
            triage(store, answers, Instant.now()).runDue();
            assertEquals(List.of(30, 5, 5, 6, 6), prompts.stream().map(ArticleTriageTest::countArticles).toList());
            assertEquals(35, store.picks().triagedLinks(links, "新闻").size());
            assertEquals(1, store.picks().labels(links).values().stream().filter(ItemPick::mustKnow).count());
            assertEquals(2, store.picks().labels(links).values().stream().filter(ItemPick::quality).count());
        }
    }

    @Test
    void repeatedArrivalsCompeteOnlyWithIncumbentsAndFailedFinalKeepsLabels() throws Exception {
        try (var store = new FeedStore(directory.resolve("feed.db"), MAPPER)) {
            var links = new ArrayList<String>();
            for (int i = 0; i < 8; i++) {
                String id = "arrival" + i;
                store.saveItems("/news", List.of(item(id)));
                links.add(link(id));
                var before = store.picks().labels(links);
                var prompts = new ArrayList<String>();
                boolean fail = i == 3;
                triage(store, prompt -> {
                    prompts.add(prompt);
                    if (prompts.size() == 1) return ONE;
                    return fail ? "invalid" : THREE;
                }, Instant.now()).runDue();
                assertEquals(1, countArticles(prompts.getFirst()));
                assertEquals(1, idOf(prompts.getFirst(), "Title " + id));
                assertEquals(i < 3 ? 1 : 2, prompts.size());
                if (i >= 3) {
                    assertEquals(4, countArticles(prompts.getLast()));
                    for (String winner : before.keySet()) {
                        idOf(prompts.getLast(), "Title " + winner.substring(link("").length()));
                    }
                }
                if (fail) {
                    assertEquals(before, store.picks().labels(links));
                    triage(store, prompt -> {
                        assertEquals(4, countArticles(prompt));
                        return THREE;
                    }, Instant.now()).runDue();
                }
                assertEquals(Math.min(3, i + 1), store.picks().labels(links).size());
            }
        }
    }

    @Test
    void onlyActualCandidatesAreEvaluatedAndReorderingDoesNotInvalidateThem() throws Exception {
        try (var store = new FeedStore(directory.resolve("feed.db"), MAPPER)) {
            var items = IntStream.range(0, 91).mapToObj(i -> item("x" + i)).toList();
            store.saveItems("/news", items);
            var window = store.items().loadRecentItems(ArticleTriage.WINDOW);
            var links = window.stream().map(i -> i.link()).toList();
            // Anchor lateClock at 23:00 after ingestion so the first scan cannot roll into the next quota day.
            Instant now = window.getFirst().firstSeenAt().truncatedTo(ChronoUnit.HOURS).plus(Duration.ofHours(1));
            var prompts = new ArrayList<String>();
            var triage = triage(store, prompt -> {
                prompts.add(prompt);
                return EMPTY;
            }, now);
            triage.process(Map.of("新闻", window), now.plus(Duration.ofMinutes(30)));
            assertEquals(90, store.picks().triagedLinks(links, "新闻").size());
            assertTrue(store.picks().triagedLinks(List.of(link("x0")), "新闻").isEmpty());
            triage.process(Map.of("新闻", window.reversed()), now.plus(Duration.ofMinutes(60)));
            triage.process(Map.of("新闻", window), now.plus(Duration.ofMinutes(90)));
            assertEquals(List.of(30, 30, 30, 1), prompts.stream().map(ArticleTriageTest::countArticles).toList());
            triage.process(Map.of("科技", window.subList(0, 1)), now.plus(Duration.ofMinutes(120)));
            assertEquals(5, prompts.size());
        }
    }

    @Test
    void concurrentScansOfOneStoreShareTheCompletedInput() throws Exception {
        try (var store = new FeedStore(directory.resolve("feed.db"), MAPPER);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            store.saveItems("/news", List.of(item("a")));
            var prompts = new ArrayList<String>();
            Function<String, String> answers = p -> {
                prompts.add(p);
                return EMPTY;
            };
            var first = triage(store, answers, Instant.now());
            var second = triage(store, answers, Instant.now());
            var one = executor.submit(first::runDue);
            var two = executor.submit(second::runDue);
            one.get();
            two.get();
            assertEquals(1, prompts.size());
        }
    }

    @Test
    void displacedWinnerReturnsWithoutScreeningAgainButChangedWinnerLosesItsLabel() throws Exception {
        try (var store = new FeedStore(directory.resolve("feed.db"), MAPPER)) {
            store.saveItems("/news", List.of(item("a"), item("b")));
            var window = store.items().loadRecentItems(ArticleTriage.WINDOW);
            var winner = window.getFirst();
            var links = List.of(winner.link());
            var prompts = new ArrayList<String>();
            var triage = triage(store, prompt -> {
                prompts.add(prompt);
                return prompts.size() == 1 ? ONE : EMPTY;
            }, Instant.now());
            triage.process(Map.of("新闻", window.subList(0, 1)), Instant.now().plus(Duration.ofMinutes(30)));
            assertEquals(1, store.picks().labels(links).size());
            triage.process(Map.of("新闻", window.subList(1, 2)), Instant.now().plus(Duration.ofMinutes(60)));
            assertTrue(store.picks().labels(links).isEmpty());
            triage.process(Map.of("新闻", window), Instant.now().plus(Duration.ofMinutes(90)));
            assertEquals(1, store.picks().labels(links).size());
            assertEquals(2, prompts.size());
            store.saveItems("/news", List.of(new FeedItem("updated", winner.link(), "new", null, null, List.of())));
            triage.process(Map.of("新闻", store.items().loadRecentItems(ArticleTriage.WINDOW)),
                    Instant.now().plus(Duration.ofMinutes(120)));
            assertEquals(3, prompts.size());
            assertEquals(1, idOf(prompts.getLast(), "updated"));
            assertTrue(store.picks().labels(links).isEmpty());
        }
    }

    @Test
    void globalLimitExcludesOlderArticlesBeforeGrouping() throws Exception {
        try (var store = new FeedStore(directory.resolve("feed.db"), MAPPER)) {
            store.saveItems("/tech", List.of(item("old"), item("expired")));
            try (var conn = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("feed.db"));
                 var sql = conn.createStatement()) {
                sql.execute("UPDATE feed_items SET first_seen_at = '" + Instant.now().minusSeconds(3600) + "'");
                sql.execute("""
                        UPDATE feed_items SET first_seen_at = '2000-01-01T00:00:00Z' WHERE title = 'Title expired'
                        """);
            }
            assertEquals(1, store.items().loadRecentItems(ArticleTriage.WINDOW).size());
            store.saveItems("/news", IntStream.range(0, 500).mapToObj(i -> item("n" + i)).toList());
            var prompts = new ArrayList<String>();
            triage(store, prompt -> {
                prompts.add(prompt);
                return EMPTY;
            }, Instant.now()).runDue();
            assertEquals(List.of(30, 30, 30), prompts.stream().map(ArticleTriageTest::countArticles).toList());
            assertTrue(store.picks().triagedLinks(List.of(link("old")), "科技").isEmpty());
        }
    }

    @Test
    void failedPublicationRollsBackLabelsAndKeepsTheBatchForRetry() throws Exception {
        Path db = directory.resolve("feed.db");
        try (var store = new FeedStore(db, MAPPER);
             var conn = DriverManager.getConnection("jdbc:sqlite:" + db);
             var sql = conn.createStatement()) {
            store.saveItems("/news", List.of(item("a")));
            triage(store, p -> ONE, Instant.now()).runDue();
            store.saveItems("/news", List.of(item("b")));
            sql.execute("""
                    CREATE TRIGGER fail_publish BEFORE INSERT ON item_picks
                    BEGIN SELECT RAISE(ABORT, 'failed'); END""");
            triage(store, p -> ONE, Instant.now()).runDue();
            var links = List.of(link("a"), link("b"));
            assertEquals(Map.of(link("a"), new ItemPick("one", null)), store.picks().labels(links));
            sql.execute("DROP TRIGGER fail_publish");
            triage(store, p -> { throw new AssertionError("batch already saved"); }, Instant.now()).runDue();
            assertEquals(2, store.picks().labels(links).size());
        }
    }

    private static int idOf(String prompt, String title) {
        try {
            for (var article : MAPPER.readTree(prompt.substring(prompt.indexOf("文章：") + 3).strip())) {
                if (article.path("title").asText().equals(title)) return article.path("id").asInt();
            }
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        throw new AssertionError("article not in prompt: " + title);
    }

    @Test
    void doesNothingWhileAiIsDisabled() throws Exception {
        try (FeedStore store = new FeedStore(directory.resolve("feed.db"), MAPPER)) {
            store.saveItems("/news", List.of(item("n1")));
            var triage = new ArticleTriage(model(prompt -> { throw new AssertionError("AI is off"); }),
                    store, aiConfig(false), ROUTES, MAPPER, Clock.systemUTC());

            triage.runDue();

            assertTrue(store.picks().triagedLinks(List.of(link("n1")), "新闻").isEmpty());
        }
    }

    private ArticleTriage triage(FeedStore store, Function<String, String> answers, Instant now) {
        return new ArticleTriage(model(answers), store, aiConfig(true), ROUTES, MAPPER, lateClock(now));
    }

    // Keep the 24-hour fixture window intact while releasing the full daily allowance.
    static Clock lateClock(Instant now) {
        int offset = 23 - now.atZone(ZoneOffset.UTC).getHour();
        return Clock.fixed(now, ZoneOffset.ofHours(offset > 12 ? offset - 24 : offset));
    }

    private AiConfigStore aiConfig(boolean enabled) {
        var config = new AiConfigStore(directory.resolve("ai.json"), MAPPER);
        config.save(new AiConfig("http://127.0.0.1:1", "fixture", enabled));
        return config;
    }

    private OllamaClient model(Function<String, String> answers) {
        return new OllamaClient(aiConfig(true), MAPPER) {
            @Override public Generation generateJson(String prompt, AiConfig expected) {
                return new Generation(answers.apply(prompt), "fixture");
            }
        };
    }

    private static int countArticles(String prompt) {
        Matcher matcher = Pattern.compile("\"id\":\\d+").matcher(prompt.substring(prompt.indexOf("文章：")));
        int count = 0;
        while (matcher.find()) count++;
        return count;
    }

    private static ArticleTriage.Candidate candidate(String id) {
        return new ArticleTriage.Candidate(link(id), "/news", "Title " + id, "", 0);
    }

    private static FeedItem item(String id) {
        return new FeedItem("Title " + id, link(id), "<p>Body " + id + "</p>", null, null, List.of());
    }

    private static String link(String id) {
        return "https://example.com/" + id;
    }

    private static final class MutableClock extends Clock {
        Instant now;

        MutableClock(Instant now) { this.now = now; }

        @Override public Instant instant() { return now; }
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }
}
