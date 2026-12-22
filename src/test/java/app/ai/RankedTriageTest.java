package app.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.core.FeedItem;
import app.store.FeedStore;
import app.store.PickKind;
import app.store.TriageBudget;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
            Clock clock = Clock.fixed(evening.toInstant(), ZONE);
            for (int i = 0; i < 64; i++) store.picks().budget().charge(clock, articles, true);
            add(store, "news", 6);
            scan(store, evening.plusHours(1), THREE);
            assertEquals(6, articles.size());
            assertEquals(incumbents, store.picks().labels(articles));
            add(store, "news", 10);
            scan(store, START.plusDays(1), EMPTY);
            assertEquals(12, articles.size());
            assertTrue(store.picks().labels(articles).isEmpty());
            assertEquals(new TriageBudget.Usage(0, 6, 6, 4), store.picks().budget().usage(START.plusDays(1)));
            scan(store, START.plusDays(1), EMPTY);
            assertEquals(16, articles.size());
        }
    }

    @Test
    void retriesAndFinalistsShareDistinctLimitButHaveSeparateAttemptLimits() throws Exception {
        try (var store = new FeedStore(db, MAPPER)) {
            add(store, "load", 101);
            var budget = store.picks().budget();
            var now = START.plusHours(23);
            Clock clock = Clock.fixed(now.toInstant(), ZONE);
            List<String> links = store.picks().window(START.toInstant()).stream().map(i -> i.link()).toList();
            budget.charge(clock, links.subList(0, 96), false);
            budget.charge(clock, links.subList(94, 100), true);
            assertThrows(TriageBudget.Exhausted.class, () -> budget.charge(clock, links.subList(99, 101), true));
            for (int i = 0; i < 31; i++) budget.charge(clock, links.subList(94, 100), true);
            assertThrows(TriageBudget.Exhausted.class, () -> budget.charge(clock, links.subList(0, 1), true));
            assertThrows(TriageBudget.Exhausted.class, () -> budget.charge(clock, links.subList(0, 1), false));
            assertEquals(new TriageBudget.Usage(96, 192, 100, 0), budget.usage(now));
            budget.charge(Clock.fixed(START.plusDays(1).toInstant(), ZONE), links.subList(0, 8), true);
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

    @Test
    void deferredCompatibilityRetryProgressesWithoutSharingThePlanWithOtherWork() throws Exception {
        try (var wire = new Wire(); var store = new FeedStore(db, MAPPER)) {
            add(store, "bulk", 120);
            var client = new OllamaClient(config, MAPPER);
            for (int hour = 0; hour < 24; hour++) {
                run(store, START.plusHours(hour), client);
                assertEquals(4 * (hour + 1), wire.sent.size());
                assertEquals(4 * hour, store.picks().triagedLinks(wire.sent, "/bulk").size());
            }
            assertEquals(1, wire.rejections.get());
            assertEquals(new TriageBudget.Usage(96, 0, 92, 0), store.picks().budget().usage(START.plusHours(23)));
            client.generateJson("文章：[]", config.get());
            assertEquals(2, wire.rejections.get(), "ordinary generation must negotiate independently");
            wire.configure("second");
            run(store, START.plusDays(1), client);
            assertEquals(3, wire.rejections.get(), "new model must negotiate independently");
        }
    }

    @Test
    void retryWaitingForWriterAtMidnightCannotSendUnchargedArticles() throws Exception {
        var start = START.plusHours(23).plusMinutes(58);
        var midnight = start.plusMinutes(2);
        var time = new AtomicReference<>(start);
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZONE; }
            @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
            @Override public Instant instant() { return time.get().toInstant(); }
        };
        try (var wire = new Wire(); var store = new FeedStore(db, MAPPER)) {
            wire.hold = new CountDownLatch(1);
            add(store, "bulk", 8);
            var client = new OllamaClient(config, MAPPER);
            try (var triage = new ArticleTriage(client, store, config, ROUTES, MAPPER, clock)) {
                Thread scan = Thread.ofPlatform().start(triage::runDue);
                assertTrue(wire.first.await(5, TimeUnit.SECONDS));
                synchronized (store) {
                    wire.hold.countDown();
                    for (int i = 0; i < 500 && scan.getState() != Thread.State.BLOCKED; i++) Thread.sleep(10);
                    assertTrue(Arrays.stream(scan.getStackTrace()).anyMatch(frame ->
                            frame.getClassName().equals(TriageBudget.class.getName())
                                    && frame.getMethodName().equals("charge")));
                    time.set(midnight);
                }
                scan.join(5000);
                assertFalse(scan.isAlive());
            }
            assertEquals(8, wire.sent.size());
            assertEquals(8, store.picks().budget().usage(start).screened());
            assertEquals(0, store.picks().budget().usage(midnight).screened());
            wire.sent.clear();
            add(store, "fresh", 110);
            try (var conn = DriverManager.getConnection("jdbc:sqlite:" + db);
                 var ps = conn.prepareStatement("""
                         UPDATE feed_items SET first_seen_at = ? WHERE route_path = '/fresh'
                         """)) {
                ps.setString(1, midnight.toInstant().toString());
                ps.executeUpdate();
            }
            for (int hour = 0; hour < 24; hour++) run(store, midnight.plusHours(hour), client);
            assertEquals(96, wire.sent.size());
            assertEquals(96, new HashSet<>(wire.sent).size());
            assertEquals(new TriageBudget.Usage(96, 0, 96, 0), store.picks().budget().usage(midnight.plusHours(23)));
        }
    }

    private final class Wire implements AutoCloseable {
        final HttpServer server;
        final List<String> sent = new CopyOnWriteArrayList<>();
        final AtomicInteger rejections = new AtomicInteger();
        final CountDownLatch first = new CountDownLatch(1);
        volatile CountDownLatch hold = new CountDownLatch(0);

        Wire() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                var input = MAPPER.readTree(exchange.getRequestBody());
                String prompt = input.path("messages").get(0).path("content").asText();
                MAPPER.readTree(prompt.substring(prompt.lastIndexOf("文章：") + 3))
                        .forEach(article -> sent.add(article.path("title").asText()));
                boolean reject = input.has("response_format");
                if (reject) {
                    rejections.incrementAndGet();
                    first.countDown();
                    try {
                        hold.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                String reply = reject ? """
                        {"error":{"code":"unsupported_parameter","param":"response_format"}}"""
                        : """
                        {"choices":[{"message":{"content":%s}}]}""".formatted(MAPPER.writeValueAsString(EMPTY));
                byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(reject ? 400 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            server.start();
            configure("fixture");
        }

        void configure(String model) {
            config.save(new AiConfig("http://127.0.0.1:" + server.getAddress().getPort(),
                    model, true, "openai", "", 4096, true, "max_tokens"));
        }

        @Override public void close() {
            hold.countDown();
            server.stop(0);
        }
    }

    @Test
    void amendedIncumbentCannotBlockFreshNominationsForTheDay() throws Exception {
        try (var store = new FeedStore(db, MAPPER)) {
            add(store, "bulk", 3);
            scan(store, START, THREE);
            var old = List.of("bulk 0", "bulk 1", "bulk 2");
            var labels = store.picks().labels(old);
            store.saveItems("/bulk", List.of(item("amended", "bulk 0")));
            store.saveItems("/bulk", IntStream.range(0, 120)
                    .mapToObj(i -> item("research security " + i, "fresh" + i)).toList());
            dateFixture();
            var fresh = IntStream.range(0, 120).mapToObj(i -> "fresh" + i).toList();
            scan(store, START.plusHours(1), THREE);
            assertEquals(labels, store.picks().labels(old));
            store.picks().setFeedback(1, "bulk 1", PickKind.MUST_KNOW, "down", START.toInstant());
            for (int hour = 2; hour < 24; hour++) {
                scan(store, START.plusHours(hour), THREE);
                assertFalse(store.picks().labels(fresh).isEmpty());
                assertTrue(store.picks().labels(List.of("bulk 1")).isEmpty());
                assertTrue(store.picks().evaluations(fresh).values().stream().noneMatch(e -> e.pending()));
            }
            assertTrue(articles.contains("amended"));
            var usage = store.picks().budget().usage(START.plusHours(23));
            assertEquals(96, usage.screened());
            assertEquals(95, usage.articles());
            assertTrue(usage.finalists() > 0 && usage.finalists() <= 192);
            assertEquals(usage.screened() + usage.finalists(), articles.size());
        }
    }

    @Test
    void changedReprintRetiresOnlyTheDuplicateAndCanSplitAgain() throws Exception {
        try (var store = new FeedStore(db, MAPPER)) {
            String headline = "研究团队发布新一代空间望远镜首次公开数据";
            String one = """
                    {"mustKnow":[{"id":1,"reason":"ok"}],"quality":[]}""";
            store.saveItems("/a", List.of(item(headline, "a")));
            store.saveItems("/b", List.of(item("different", "b")));
            store.saveItems("/c", List.of(item("unrelated", "c")));
            dateFixture();
            scan(store, START, one);
            store.saveItems("/b", List.of(item(headline, "b")));
            scan(store, START.plusHours(1), one);
            scan(store, START.plusHours(2), one);
            assertEquals(1, articles.stream().filter(headline::equals).count());
            var links = List.of("a", "b", "c");
            assertEquals(Set.of("a", "c"), store.picks().labels(links).keySet());
            store.saveItems("/a", List.of(new FeedItem(headline, "a", "revised", null, null, List.of())));
            scan(store, START.plusHours(3), one);
            assertEquals(2, articles.stream().filter(headline::equals).count());
            assertEquals(Set.of("a", "c"), store.picks().labels(links).keySet());
            store.saveItems("/b", List.of(item("another event", "b")));
            scan(store, START.plusHours(4), one);
            assertTrue(articles.contains("another event"));
            assertEquals(Set.copyOf(links), store.picks().labels(links).keySet());
        }
    }

    @Test
    void carryoverLeavesRoomForEveningArrivals() throws Exception {
        try (var store = new FeedStore(db, MAPPER)) {
            add(store, "prior", 20);
            scan(store, START.plusHours(23), EMPTY);
            var midnight = START.plusDays(1);
            store.picks().budget().charge(Clock.fixed(midnight.toInstant(), ZONE), articles, true);
            articles.clear();
            add(store, "today", 120);
            try (var conn = DriverManager.getConnection("jdbc:sqlite:" + db);
                 var ps = conn.prepareStatement("UPDATE feed_items SET first_seen_at = ?")) {
                ps.setString(1, midnight.toInstant().toString());
                ps.executeUpdate();
            }
            for (int hour = 0; hour < 24; hour++) {
                int before = articles.size();
                scan(store, midnight.plusHours(hour), EMPTY);
                if (hour >= 19) assertTrue(articles.size() > before);
            }
            assertEquals(80, articles.size());
            assertEquals(new TriageBudget.Usage(80, 20, 100, 0), store.picks().budget().usage(midnight.plusHours(23)));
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
