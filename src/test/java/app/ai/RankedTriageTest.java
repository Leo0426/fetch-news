package app.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.core.FeedItem;
import app.store.FeedStore;
import app.store.TriageBudget;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RankedTriageTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final ZonedDateTime START = ZonedDateTime.parse("2026-01-02T00:01:00+08:00[Asia/Shanghai]");
    private static final String EMPTY = """
            {"mustKnow":[],"quality":[]}""";
    private static final String THREE = """
            {"mustKnow":[{"id":1,"reason":"a"},{"id":2,"reason":"b"},{"id":3,"reason":"c"}],"quality":[]}""";
    private static final ArticleTriage.Routes ROUTES = new ArticleTriage.Routes() {
        @Override public String category(String path) {
            return path;
        }

        @Override public String sourceLabel(String path) {
            return path;
        }
    };
    @TempDir Path directory;
    private Path db;
    private AiConfigStore config;
    private final List<String> articles = new ArrayList<>();

    @BeforeEach
    void setup() {
        db = directory.resolve("test.db");
        config = new AiConfigStore(directory.resolve("fixture.json"), MAPPER);
        config.save(new AiConfig("http://127.0.0.1:1", "fixture", true));
    }

    @Test
    void dayOfSkewedTrafficSharesNinetySixSlotsAndDoesNotRepayAcrossMidnight() throws Exception {
        try (var store = new FeedStore(db, MAPPER)) {
            for (int i = 0; i < 11; i++) add(store, "topic" + i, i < 3 ? 120 : 5);
            for (int hour = 0; hour < 24; hour++) {
                var at = START.plusHours(hour);
                scan(store, at, EMPTY);
                scan(store, at.plusMinutes(31), EMPTY);
                assertEquals(4 * (hour + 1), articles.size());
                if (hour == 0) assertEquals(4, topics());
            }
            assertEquals(11, topics());
            assertEquals(96, new HashSet<>(articles).size());
            assertEquals(new TriageBudget.Usage(96, 0, 96, 0), store.picks().budget().usage(START.plusHours(23)));
        }
        try (var store = new FeedStore(db, MAPPER)) {
            scan(store, START.plusHours(23), EMPTY);
            assertEquals(96, articles.size());
            add(store, "late", 6);
            scan(store, START.plusDays(1), EMPTY);
            assertEquals(100, articles.size());
            assertEquals(100, new HashSet<>(articles).size());
        }
    }

    private long topics() {
        return articles.stream().map(title -> title.split(" ")[0]).distinct().count();
    }

    @Test
    void rankedWinnerBeyondNinetySurvivesLaterPartialWindowsAndEmptyChoices() throws Exception {
        try (var store = new FeedStore(db, MAPPER)) {
            store.saveItems("/bulk", List.of(item("security research", "important")));
            add(store, "bulk", 120);
            scan(store, START, THREE);
            assertEquals("security research", articles.getFirst());
            add(store, "flood", 501);
            add(store, "bulk", 4);
            var labels = store.picks().labels(List.of("important"));
            assertFalse(labels.isEmpty());
            scan(store, START.plusHours(2), EMPTY);
            assertEquals(labels, store.picks().labels(List.of("important")));
        }
    }

    @Test
    void crossDayFinalsChargeIncumbentsOnlyOnceAndDoNotRepeatOnIdleScans() throws Exception {
        try (var store = new FeedStore(db, MAPPER)) {
            add(store, "news", 3);
            scan(store, START.plusHours(23), THREE);
            add(store, "news", 6);
            var midnight = START.plusDays(1);
            scan(store, midnight, THREE);
            assertEquals(new TriageBudget.Usage(3, 6, 6, 1), store.picks().budget().usage(midnight));
            assertEquals(12, articles.size());
            assertEquals(3, store.picks().labels(articles).size());
            scan(store, midnight, THREE);
            assertEquals(12, articles.size());
        }
    }

    @Test
    void changingInputsSpendInitialCreditAndHeatCanPromoteAnUnscreenedStory() throws Exception {
        try (var store = new FeedStore(db, MAPPER)) {
            String title = "Research observatory publishes a new set of images";
            store.saveItems("/news", List.of(item(title, "a")));
            for (int i = 0; i < 4; i++) {
                store.saveItems("/news", List.of(item("security research " + i, "win" + i)));
            }
            dateFixture();
            scan(store, START, EMPTY);
            assertFalse(articles.contains(title));
            store.saveItems("/news", List.of(item("security research revised", "win0")));
            store.saveItems("/other", List.of(item(title, "b")));
            dateFixture();
            scan(store, START.plusHours(1), EMPTY);
            assertEquals(1, articles.stream().filter(title::equals).count());
            assertTrue(articles.contains("security research revised"));
            assertEquals(new TriageBudget.Usage(6, 0, 5, 2), store.picks().budget().usage(START.plusHours(1)));
            scan(store, START.plusHours(2), EMPTY);
            assertEquals(6, articles.size());
        }
    }

    @Test
    void fullRunoffLedgerPreservesWinnersThenResumesStagedNominationsAfterMidnight() throws Exception {
        try (var store = new FeedStore(db, MAPPER)) {
            var evening = START.plusHours(22);
            add(store, "news", 3);
            scan(store, evening, THREE);
            var incumbents = store.picks().labels(articles);
            for (int i = 0; i < 64; i++) store.picks().budget().charge(evening, articles, true);
            add(store, "news", 6);
            scan(store, evening.plusHours(1), THREE);
            assertEquals(6, articles.size());
            assertEquals(incumbents, store.picks().labels(articles));
            scan(store, START.plusDays(1), EMPTY);
            assertEquals(12, articles.size());
            assertTrue(store.picks().labels(articles).isEmpty());
            assertEquals(new TriageBudget.Usage(0, 6, 6, 4), store.picks().budget().usage(START.plusDays(1)));
        }
    }

    @Test
    void retriesAndFinalistsShareDistinctLimitButHaveSeparateAttemptLimits() throws Exception {
        try (var store = new FeedStore(db, MAPPER)) {
            add(store, "load", 101);
            var budget = store.picks().budget();
            var now = START.plusHours(23);
            List<String> links = store.picks().window(START.toInstant()).stream().map(i -> i.link()).toList();
            budget.charge(now, links.subList(0, 96), false);
            budget.charge(now, links.subList(94, 100), true);
            assertThrows(TriageBudget.Exhausted.class, () -> budget.charge(now, links.subList(99, 101), true));
            for (int i = 0; i < 31; i++) budget.charge(now, links.subList(94, 100), true);
            assertThrows(TriageBudget.Exhausted.class, () -> budget.charge(now, links.subList(0, 1), true));
            assertThrows(TriageBudget.Exhausted.class, () -> budget.charge(now, links.subList(0, 1), false));
            assertEquals(new TriageBudget.Usage(96, 192, 100, 0), budget.usage(now));
            budget.charge(START.plusDays(1), links.subList(0, 8), true);
            assertEquals(4, budget.usage(START.plusDays(1)).available());
            assertEquals(92, budget.usage(now.plusDays(1)).available());
        }
    }

    @Test
    void failedConcurrentAttemptsAreChargedAndNeverPublishNegatives() throws Exception {
        try (var store = new FeedStore(db, MAPPER);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            add(store, "news", 3);
            var first = pool.submit(() -> scan(store, START, "bad"));
            var second = pool.submit(() -> scan(store, START, "bad"));
            first.get();
            second.get();
            assertEquals(4, articles.size());
            assertTrue(store.picks().evaluations(articles).isEmpty());
        }
        try (var store = new FeedStore(db, MAPPER)) {
            scan(store, START, EMPTY);
            assertEquals(4, articles.size());
            scan(store, START.plusHours(1), EMPTY);
            assertEquals(7, articles.size());
            assertEquals(3, store.picks().evaluations(articles).size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"type", "code", "rate"})
    void providerBackoffStopsOtherCategoriesAndSurvivesRestart(String field) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int attempt = calls.incrementAndGet();
            String body = attempt == 1 ? """
                    {"error":{"code":"unsupported_parameter","param":"response_format"}}"""
                    : field.equals("rate") ? "{}" : "{\"error\":{\"" + field + "\":\"insufficient_quota\"}}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(attempt == 1 ? 400 : 429, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            config.save(new AiConfig("http://127.0.0.1:" + server.getAddress().getPort(),
                    "fixture", true, "openai", "", 4096, true, "max_tokens"));
            try (var store = new FeedStore(db, MAPPER)) {
                add(store, "one", 1);
                add(store, "two", 1);
                run(store, START, new OllamaClient(config, MAPPER));
                assertEquals(2, calls.get());
                assertEquals(new TriageBudget.Usage(2, 0, 1, 2), store.picks().budget().usage(START));
                assertTrue(store.picks().evaluations(List.of("one 0", "two 0")).isEmpty());
            }
            try (var store = new FeedStore(db, MAPPER)) {
                var until = START.plusHours(field.equals("rate") ? 1 : 24);
                scan(store, until.minusMinutes(1), EMPTY);
                assertTrue(articles.isEmpty());
                scan(store, until, EMPTY);
                assertEquals(2, articles.size());
            }
        } finally {
            server.stop(0);
        }
    }

    private void add(FeedStore store, String topic, int count) throws Exception {
        store.saveItems("/" + topic, IntStream.range(0, count).mapToObj(i -> topic + " " + i)
                .map(title -> item(title, title)).toList());
        dateFixture();
    }

    private void dateFixture() throws Exception {
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + db);
             var ps = conn.prepareStatement("UPDATE feed_items SET first_seen_at = ?")) {
            ps.setString(1, START.toInstant().toString());
            ps.executeUpdate();
        }
    }

    private static FeedItem item(String title, String link) {
        return new FeedItem(title, link, "body", null, null, List.of());
    }

    private void scan(FeedStore store, ZonedDateTime now, String answer) {
        run(store, now, new OllamaClient(config, MAPPER) {
            @Override public Generation generateJson(String prompt, AiConfig expected) throws Exception {
                var batch = MAPPER.readTree(prompt.substring(prompt.lastIndexOf("文章：") + 3));
                batch.forEach(item -> articles.add(item.path("title").asText()));
                return new Generation(answer, "fixture");
            }
        });
    }

    private void run(FeedStore store, ZonedDateTime now, OllamaClient client) {
        var clock = Clock.fixed(now.toInstant(), ZONE);
        try (var triage = new ArticleTriage(client, store, config, ROUTES, MAPPER, clock)) {
            triage.runDue();
        }
    }
}
