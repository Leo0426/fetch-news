package app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.core.Feed;
import app.core.FeedItem;
import app.core.Route;
import app.core.RouteConfig;
import app.core.RouteConfigStore;
import app.fetch.FetchScheduler;
import app.store.FeedStore;
import app.subscriptions.OpmlImport;
import app.subscriptions.SubscriptionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.jsoup.Jsoup;
import org.jsoup.parser.Parser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConsolidatedFeedsTest {
    private final ObjectMapper mapper = new ObjectMapper();
    @TempDir Path dir;

    @Test
    void publishesOnlyCombinedFeedsAndKeepsIndependentChangelog() {
        var runtime = new AppRuntime(mapper);
        var paths = runtime.routeRegistry().paths();
        assertTrue(paths.containsAll(List.of("/36kr/news", "/solidot/news", "/github/blog", "/github/changelog")));
        for (String old : List.of("/github/open-source", "/github/security", "/github/product-news",
                "/github/engineering", "/github/ai-ml", "/36kr/newsflashes", "/telegram/solidot")) {
            assertFalse(paths.contains(old), old);
            String target = old.startsWith("/github/") ? "/github/blog"
                    : old.startsWith("/36kr/") ? "/36kr/news" : "/solidot/news";
            assertEquals(target, runtime.routeConfigStore().canonicalPath(old));
        }
        assertFalse(paths.contains("/telegram/scitech_fans"));
        assertEquals("/ruanyifeng/blog", runtime.routeConfigStore().canonicalPath("/telegram/scitech_fans"));
        assertEquals("https://github.blog/feed/", runtime.rssFeedUrl(RouteConfig.defaults("/github/blog")));
        assertEquals("https://www.36kr.com/feed", runtime.rssFeedUrl(RouteConfig.defaults("/36kr/news")));
    }

    @Test
    void directAdditionAndOpmlRejectDuplicateFeedsWhileKeepingDistinctUrls() {
        var runtime = TestPages.runtime(new RouteConfigStore(dir.resolve("routes.json"), mapper),
                new AppRuntime(mapper).routeRegistry());
        var scheduler = new FetchScheduler(runtime, null);
        try {
            var service = new SubscriptionService(runtime, null, scheduler);
            var importer = new OpmlImport(runtime);
            for (String url : List.of("https://github.blog/engineering/feed/", "https://github.blog/feed/",
                    "https://www.36kr.com/feed", "https://36kr.com/feed-newsflash",
                    "https://www.solidot.org/index.rss", "https://sspai.com/feed", "https://techcrunch.com/feed/")) {
                assertThrows(IllegalArgumentException.class, () -> service.createRss("重复", url), url);
                String opml = "<opml><body><outline xmlUrl=\"" + url + "\"/></body></opml>";
                assertEquals(0, importer.preview(1, opml.getBytes(StandardCharsets.UTF_8)).available(), url);
            }
            var other = service.createRss("另一栏目", "https://github.blog/custom/feed/");
            assertEquals("https://github.blog/custom/feed/", other.config().feedUrl());
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    void upgradePrefersRunningGitHubSectionAndKeepsExplicitSettingsAndCustomMounts() {
        Path path = dir.resolve("routes.json");
        var configs = new RouteConfigStore(path, mapper);
        var live = new RouteConfig("/github/security", "/github/security", true, 600, 1800, 90);
        var main = new RouteConfig("/36kr/news", "/36kr/news", true, 720, 900, 30);
        var custom = new RouteConfig("/telegram/solidot", "/rss", true, 600, 900, 120,
                null, "https://example.test/custom", "我的订阅");
        configs.save(RouteConfig.defaults("/github/open-source"));
        configs.save(live);
        configs.save(main);
        configs.save(RouteConfig.defaults("/36kr/newsflashes"));
        configs.save(custom);
        var registered = new AppRuntime(mapper).routeRegistry();
        for (int boot = 0; boot < 2; boot++) {
            var loaded = new RouteConfigStore(path, mapper);
            TestPages.runtime(loaded, registered).registerCombinedFeeds();
            assertEquals(main, loaded.get("/36kr/news"));
            assertEquals(custom, loaded.get("/telegram/solidot"));
            assertEquals("/telegram/solidot", loaded.canonicalPath("/telegram/solidot"));
            var blog = live.withPaths("/github/blog", "/github/blog");
            assertEquals(blog, loaded.get("/github/blog"));
            var active = loaded.list(registered.paths()).stream().filter(RouteConfig::enabled).toList();
            assertEquals(3, active.size());
            assertEquals(Set.of(main, custom, blog), Set.copyOf(active));
            loaded.save(blog);
        }
    }

    @Test
    void localMergeOnlyAppliesToRetiredMountOnThisInstallation() throws Exception {
        Path path = dir.resolve("routes.json");
        Files.writeString(path, """
                {
                  "mountRedirects": {"/cctv/news/china": "/cctv/news/news", "/bad": "//outside.example"},
                  "routes": {"/cctv/news/news": {"sourcePath": "/cctv/news/:category", "enabled": true}}
                }
                """);
        var configs = new RouteConfigStore(path, mapper);
        configs.save(RouteConfig.defaults("/rss"));
        var loaded = new RouteConfigStore(path, mapper);
        assertEquals("/cctv/news/news", loaded.canonicalPath("/cctv/news/china"));
        assertEquals("/bad", loaded.canonicalPath("/bad"));
        assertEquals("/cctv/news/china", new AppRuntime(mapper).routeConfigStore().canonicalPath("/cctv/news/china"));
        loaded.save(new RouteConfig("/cctv/news/china", "/cctv/news/:category", true, 300, 900));
        assertEquals("/cctv/news/china", loaded.canonicalPath("/cctv/news/china"));
    }

    @Test
    void deDuplicatesLinksBeforeLimitAndKeepsDifferentStoriesWithTheSameTitle() throws Exception {
        String path = "/stories";
        var configs = new RouteConfigStore(dir.resolve("routes.json"), mapper);
        configs.save(new RouteConfig(path, true, 300, 1800));
        String first = "https://example.test/first";
        String second = "https://example.test/second";
        var route = new Route(path, ctx -> new Feed("News", "https://example.test", "", List.of(
                new FeedItem("Old", first, "Text", null, null, List.of(), "https://example.test/cover"),
                new FeedItem("New", first, "Update", null, null, List.of()),
                new FeedItem("New", second, "Independent", null, null, List.of()))));
        try (var store = new FeedStore(dir.resolve("items.db"), mapper)) {
            var resource = new RssLiteResource(TestPages.runtime(configs, route), mapper, store);
            String rss = resource.get(path, "rss", "2").getBody().toString();
            var items = Jsoup.parse(rss, "", Parser.xmlParser()).select("channel > item");
            assertEquals(List.of(first, second), items.select("guid").eachText());
            assertEquals(List.of("New", "New"), items.select("title").eachText());
            assertTrue(rss.contains("https://example.test/cover"));
            assertEquals(2, store.fetchState().latestFetchLog(path).itemCount());
            assertEquals(2, store.items().countItems(path));
            for (String format : List.of("json", "jsonfeed")) {
                String json = resource.get(path, format, "2").getBody().toString();
                assertEquals(2, mapper.readTree(json).path("items").size());
                assertTrue(json.contains(second));
            }
        }
    }
}
