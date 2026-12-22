package app.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.TestPages;
import app.core.FeedItem;
import app.core.Route;
import app.core.RouteConfig;
import app.core.RouteConfigStore;
import app.core.Topic;
import app.fetch.FetchScheduler;
import app.store.FeedStore;
import app.store.FetchLogEntry;
import app.subscriptions.SubscriptionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class SubscriptionManagementTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();

    private Route route(String path) {
        return new Route(path, context -> { throw new AssertionError("Unexpected fetch"); }, "Demo", Topic.SCIENCE);
    }

    @Test
    void overviewAndDiagnosticsPointToTheRightTools() {
        var runtime = TestPages.runtime(new RouteConfigStore(directory.resolve("routes.json"), mapper), route("/demo"));
        var renderer = new AdminTemplateRenderer(TestPages.engine(), null, runtime, new AppInfo());
        var page = Jsoup.parse(renderer.page(List.of(RouteConfig.defaults("/demo"))));
        var sidebar = page.select(".sb-nav");
        assertTrue(sidebar.text().contains("运行诊断"));
        assertTrue(sidebar.text().contains("订阅管理"));
        assertTrue(sidebar.select("[href*=logs], [href*=cat]").isEmpty());
        assertTrue(page.select("[data-route]").isEmpty());
        var health = Jsoup.parse(renderer.healthSection(List.of(), Map.of()));
        var logs = Jsoup.parse(renderer.logsPage(List.of(), 51, 0, 50, "x&y", 0, 0));
        assertEquals("健康概览", health.select(".diagnostics [aria-current]").text());
        assertEquals("抓取日志", logs.select(".diagnostics [aria-current]").text());
        assertEquals("/index/logs?page=1&q=x%26y", logs.select("button[hx-get]").last().attr("hx-get"));
    }

    @Test
    void onlyLogPaginationBringsTheNewResultsIntoView() {
        var runtime = TestPages.runtime(new RouteConfigStore(directory.resolve("routes.json"), mapper));
        var renderer = new AdminTemplateRenderer(TestPages.engine(), null, runtime, new AppInfo());
        var entry = new FetchLogEntry(1, "/demo", Instant.EPOCH, 10, 0, 0, "error", "long error ".repeat(50));
        for (int page : List.of(0, 1)) {
            var logs = Jsoup.parse(renderer.logsPage(List.of(entry), 63, page, 50, "/demo", 63, 63));
            assertEquals(1, logs.select("#log-results tbody tr").size());
            var buttons = logs.select("button[hx-get]");
            assertEquals(4, buttons.size());
            for (var button : buttons) {
                assertEquals("innerHTML show:#log-results:top", button.closest("[hx-swap]").attr("hx-swap"));
            }
            assertEquals("innerHTML", logs.select("form[hx-get]").attr("hx-swap"));
            assertEquals("innerHTML", logs.select("a[hx-get]").attr("hx-swap"));
        }
    }

    @Test
    void groupedHistoryCountsPreviousPathsAndKeepsSuccessWhenTheLatestRunFailed() throws Exception {
        var configs = new RouteConfigStore(directory.resolve("routes.json"), mapper);
        var routes = IntStream.range(0, 34).mapToObj(i -> route("/source/" + i)).toArray(Route[]::new);
        var runtime = TestPages.runtime(configs, routes);
        String path = "/source/32";
        configs.save(new RouteConfig(path, path, true, 300, 1800, 4320, null, null, "Alias"));
        try (var store = new FeedStore(directory.resolve("feeds.db"), mapper)) {
            store.items().setPreviousPaths(Map.of(path, "/previous"));
            store.saveItems("/previous", List.of(new FeedItem("Post", "https://example.test/one", "Body",
                    null, null, List.of())));
            store.fetchState().logFetch(path, Instant.parse("2026-01-01T00:00:00Z"), 10, 1, 1, null);
            store.fetchState().logFetch(path, Instant.parse("2026-01-02T00:00:00Z"), 10, 0, 0, "failed");
            var service = new SubscriptionService(runtime, store, mock(FetchScheduler.class));
            var last = service.page("科学", "", "all", Integer.MAX_VALUE);
            assertEquals(1, last.page());
            assertEquals(4, last.sources().size());
            var saved = service.page("alias", "科学", "saved").sources().getFirst();
            assertEquals(1, saved.articleCount());
            assertEquals("error", saved.status().kind());
            assertEquals(service.source(path), saved);
            assertFalse(saved.lastFetched().equals(saved.status().checkedAt()));
            assertEquals(List.of(saved), service.page(null, null, "enabled").sources());
            assertEquals("每 3 天更新", saved.scheduleLabel());
            var resource = new SubscriptionResource(service, TestPages.engine());
            var card = Jsoup.parse(resource.page("Alias", "科学", "saved", 0)).selectFirst(".subscription-card");
            assertEquals("科学", card.select(".subscription-category").text());
            assertEquals("1", card.select(".subscription-read strong").text());
            assertTrue(card.select(".subscription-last").text().contains(saved.lastFetched()));
            assertEquals("每 3 天更新", card.select(".subscription-schedule").text());
            assertTrue(card.select(".subscription-read").attr("href").contains("#subscription-items="));
        }
    }

    @Test
    void editingAndResumingPreserveCustomIntervalsAndCron() throws Exception {
        var configs = new RouteConfigStore(directory.resolve("routes.json"), mapper);
        var runtime = TestPages.runtime(configs, route("/demo"), route("/news/:uid"));
        var scheduler = mock(FetchScheduler.class);
        var service = new SubscriptionService(runtime, null, scheduler);
        var engine = TestPages.engine();
        var renderer = new AdminTemplateRenderer(engine, null, runtime, new AppInfo());
        var mvc = MockMvcBuilders.standaloneSetup(new AdminResource(runtime, mapper, renderer, null, scheduler)).build();
        var list = Jsoup.parse(new SubscriptionResource(service, engine).page(null, null, null, 0));
        assertEquals(1, list.select(".subscription-card").size());
        assertEquals(1, list.select("details:not([open]) a[href*=cat]").size());
        assertEquals(List.of("每天一次", "每 3 天更新"),
                list.select("option[value=1440], option[value=4320]").eachText());
        for (int minutes : List.of(1440, 4320, 123, 0)) {
            String cron = minutes == 0 ? "0 5 6 * * *" : null;
            var original = new RouteConfig("/demo", "/demo", true, 300, 1800, minutes, cron);
            configs.save(original);
            var modal = Jsoup.parse(renderer.routeModal(List.of(original), "/demo", false, null, null));
            assertEquals(List.of("每天一次", "每 3 天"), modal.select(".interval-options button").eachText());
            mvc.perform(post("/index/routes").contentType("application/x-www-form-urlencoded;charset=UTF-8")
                    .param("path", "/demo").param("enabled", "true").param("alias", "新别名")
                    .param("routeCacheTtlSeconds", "300").param("detailCacheTtlSeconds", "1800")
                    .param("scheduleMinutes", modal.select("#modal-scheduleMinutes").val())
                    .param("scheduleCron", modal.select("#modal-scheduleCron").val())).andExpect(status().isOk());
            service.pause("/demo");
            service.start("/demo", 60);
            var updated = configs.get("/demo");
            assertEquals("新别名", updated.alias());
            assertEquals(minutes, updated.scheduleMinutes());
            assertEquals(cron, updated.scheduleCron());
        }
    }
}
