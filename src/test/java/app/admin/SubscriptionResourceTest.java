package app.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.TestPages;
import app.core.Feed;
import app.core.FeedItem;
import app.core.Route;
import app.core.RouteConfigStore;
import app.core.Topic;
import app.fetch.FetchScheduler;
import app.store.FeedStore;
import app.subscriptions.SubscriptionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class SubscriptionResourceTest {
    @TempDir Path directory;

    @Test void subscriptionReturnsPollingCardThenSavedArticlesAndReadingLink() throws Exception {
        var mapper = new ObjectMapper();
        var release = new CountDownLatch(1);
        Route route = new Route("/science", context -> {
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return new Feed("Science", "https://example.test", "Research", List.of(
                    new FeedItem("Research", "https://example.test/article", "Content", null, null, List.of())));
        }, "Science · First-hand research", Topic.SCIENCE, "RSS", "Feed", 180);
        var configs = new RouteConfigStore(directory.resolve("routes.json"), mapper);
        var runtime = TestPages.runtime(configs, route);
        try (var store = new FeedStore(directory.resolve("feeds.db"), mapper)) {
            var scheduler = new FetchScheduler(runtime, store, null, null, null);
            var service = new SubscriptionService(runtime, store, scheduler);
            var engine = TestPages.engine();
            var renderer = new AdminTemplateRenderer(engine, store, runtime, new AppInfo());
            var mvc = MockMvcBuilders.standaloneSetup(new SubscriptionResource(service, engine),
                    new AdminItemsResource(renderer, store, null, null)).build();
            try {
                String page = mvc.perform(get("/index/subscriptions").param("category", "科学"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
                assertTrue(Jsoup.parse(page).text().contains("First-hand research"));
                assertTrue(Jsoup.parse(page).select(".subscription-saved a").isEmpty());
                assertFalse(Files.exists(directory.resolve("routes.json")));
                mvc.perform(post("/index/subscriptions/start").param("path", "/missing"))
                        .andExpect(status().isNotFound());
                mvc.perform(post("/index/subscriptions/start").param("path", "/science").param("scheduleMinutes", "0"))
                        .andExpect(status().isBadRequest());
                String running = mvc.perform(post("/index/subscriptions/start").param("path", "/science")
                                .param("scheduleMinutes", "360"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
                assertTrue(Jsoup.parse(running).selectFirst(".subscription-card").attr("hx-trigger").contains("every 2s"));
                assertEquals(360, configs.get("/science").scheduleMinutes());
                assertTrue(mvc.perform(get("/index/subscriptions/card").param("path", "/science"))
                        .andReturn().getResponse().getContentAsString().contains("正在抓取"));
            } finally {
                release.countDown();
                scheduler.shutdown();
            }
            String completed = mvc.perform(get("/index/subscriptions/card").param("path", "/science"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            var card = Jsoup.parse(completed);
            assertTrue(card.text().contains("更新完成"));
            assertFalse(card.selectFirst(".subscription-card").attr("hx-trigger").contains("every"));
            String historyLink = card.selectFirst("a.subscription-read").attr("href");
            assertEquals("subscription-items=/science", URI.create(historyLink).getFragment());
            assertEquals(1, store.items().countItems("/science"));
            var paused = mvc.perform(post("/index/subscriptions/pause").param("path", "/science"))
                    .andExpect(status().isOk()).andReturn().getResponse();
            var pausedCard = Jsoup.parse(paused.getContentAsString());
            assertEquals(historyLink, pausedCard.selectFirst("a.subscription-read").attr("href"));
            assertFalse(configs.get("/science").enabled());
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("feeds.db"));
                 var statement = connection.createStatement()) {
                statement.executeUpdate("UPDATE feed_items SET first_seen_at = '2020-01-01T00:00:00Z'");
            }
            store.saveItems("/other", List.of(new FeedItem("Elsewhere", "https://example.test/other",
                    "Other source", null, null, List.of())));
            var items = mvc.perform(get("/index/items").param("path", "/science")).andExpect(status().isOk())
                    .andReturn().getResponse();
            var archive = Jsoup.parse(items.getContentAsString());
            assertEquals(List.of("Research"), archive.select(".col-title > a").eachText());
            mvc.perform(post("/index/subscriptions/refresh").param("path", "/science"))
                    .andExpect(status().isBadRequest());
        }
    }
}
