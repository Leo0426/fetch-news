package app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.core.FeedItem;
import app.core.Route;
import app.core.RouteConfig;
import app.core.RouteConfigStore;
import app.core.Topic;
import app.fetch.FetchScheduler;
import app.routes.hot.HotBoards;
import app.routes.hot.HotRoute;
import app.store.FeedStore;
import app.subscriptions.SubscriptionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HotUpgradeTest {
    private final ObjectMapper mapper = new ObjectMapper();
    @TempDir Path dir;

    @Test
    void readsOriginalAndNewRowsTogetherWithoutRewritingOwnersOrIncludingAliases() throws Exception {
        String old = "/newsnow/baidu";
        String current = "/trending/baidu";
        var configs = configs();
        configs.save(new RouteConfig(old, true, 600, 1200));
        configs.save(new RouteConfig(current, true, 300, 900));
        configs.save(new RouteConfig("/custom", old, true, 300, 900));
        try (var store = open()) {
            store.saveItems(old, List.of(item("old")));
            store.saveItems(current, List.of(item("new"), item("old")));
            store.saveItems("/custom", List.of(item("other")));
            store.reading().saveBookmark(1, item("old").link(), "old", old);
            store.reading().markRead(1, item("old").link());
        }

        for (int boot = 0; boot < 2; boot++) {
            try (var store = open()) {
                var runtime = upgrade(store, "baidu");
                var scheduler = new FetchScheduler(runtime, store, null, null, null);
                try {
                    var service = new SubscriptionService(runtime, store, scheduler);
                    assertEquals(2, service.source(current).articleCount());
                    assertEquals(1, service.source("/custom").articleCount());
                    assertEquals(300, runtime.routeConfigStore().get(current).routeCacheTtlSeconds());
                    assertEquals(1, store.items().browseItems(current, 1, 1).size());
                    assertEquals(old, store.loadArticle(1, item("old").link()).routePath());
                    assertTrue(store.reading().isBookmarked(1, item("old").link()));
                    assertTrue(store.reading().isRead(1, item("old").link()));
                    var feeds = new RssLiteResource(runtime, mapper, store);
                    for (String path : List.of(old, current)) {
                        for (String format : List.of("rss", "json")) {
                            var response = feeds.get(path, format, null);
                            assertEquals(200, response.getStatusCode().value());
                            String body = response.getBody().toString();
                            assertTrue(body.contains("example.org/old"), body);
                            assertTrue(body.contains("example.org/new"), body);
                            assertFalse(body.contains("example.org/other"), body);
                        }
                    }
                    runtime.routeConfigStore().save(runtime.routeConfigStore().get(current));
                } finally {
                    scheduler.shutdown();
                }
            }
        }
    }

    @Test
    void legacyExternalOnlySchedulesRemainReadableAndNeverRun() throws Exception {
        String old = "/newsnow/coolapk";
        String current = "/trending/coolapk";
        var configs = configs();
        configs.save(new RouteConfig(old, old, true, 300, 900, 15));
        configs.save(new RouteConfig("/mine", old, true, 300, 900, 15));
        try (var store = open()) {
            store.saveItems(old, List.of(item("archive")));
            store.saveItems("/mine", List.of(item("mine")));
            var runtime = upgrade(store, "coolapk");
            var scheduler = new FetchScheduler(runtime, store, null, null, null);
            try {
                scheduler.tick();
                for (String path : List.of(current, "/mine")) {
                    var config = runtime.routeConfigStore().get(path);
                    assertTrue(config.enabled() && config.hasSchedule());
                    scheduler.triggerFetch(path);
                    scheduler.fetchNow(config);
                    assertNull(scheduler.progress(path));
                    var source = new SubscriptionService(runtime, store, scheduler).source(path);
                    assertEquals("external", source.status().kind());
                    assertEquals(1, source.articleCount());
                    var response = new RssLiteResource(runtime, mapper, store).get(path, "rss", null);
                    assertEquals(200, response.getStatusCode().value());
                    assertTrue(response.getBody().toString().contains(path.equals(current) ? "/archive" : "/mine"));
                    assertNull(store.fetchState().latestFetchLog(path));
                }
            } finally {
                scheduler.shutdown();
            }
        }
    }

    @Test
    void customMountAtEitherReservedKeyKeepsItsHistorySeparate() throws Exception {
        String old = "/newsnow/baidu";
        String current = "/trending/baidu";
        try (var store = open()) {
            store.saveItems(old, List.of(item("old")));
            store.saveItems(current, List.of(item("new")));
            for (String alias : List.of(old, current)) {
                var configs = configs();
                configs.save(new RouteConfig(old, true, 300, 900));
                configs.save(new RouteConfig(current, true, 300, 900));
                configs.save(new RouteConfig(alias, "/rss", true, 300, 900));
                var runtime = upgrade(store, "baidu");
                assertEquals(old, runtime.routeConfigStore().canonicalPath(old));
                assertEquals("/rss", runtime.routeConfigStore().get(alias).sourcePath());
                assertEquals(1, store.items().countItems(current));
                assertEquals("new", store.loadItems(current).getFirst().title());
                assertEquals("old", store.loadItems(old).getFirst().title());
            }
        }
    }

    private RouteConfigStore configs() {
        return new RouteConfigStore(dir.resolve("routes.json"), mapper);
    }

    private FeedStore open() throws Exception {
        return new FeedStore(dir.resolve("legacy.db"), mapper);
    }

    private AppRuntime upgrade(FeedStore store, String id) {
        var boards = new HotBoards(url -> "<html>Access denied</html>", mapper);
        var handler = new HotRoute(boards, id, id, "https://example.org/");
        var runtime = TestPages.runtime(configs(), new Route("/trending/" + id, handler, id, Topic.NEWS));
        runtime.registerRankingPaths(store);
        return runtime;
    }

    private static FeedItem item(String title) {
        return new FeedItem(title, "https://example.org/" + title, null, null, null, List.of());
    }
}
