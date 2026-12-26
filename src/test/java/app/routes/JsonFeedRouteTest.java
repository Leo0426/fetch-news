package app.routes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import app.auth.UserAccount;
import app.core.FetchClient;
import app.core.FetchResponse;
import app.core.RouteContext;
import app.core.RouteError;
import app.core.RouteException;
import app.core.RouteMatch;
import app.fetch.FeedFetcher;
import app.store.FeedStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JsonFeedRouteTest {
    private static final String URL = "https://example.test/feed.json";
    private static final RouteContext CONTEXT = new RouteContext("/demo", Map.of(), Map.of(),
            Duration.ofMinutes(30), URL);

    @Test
    void normalMountPersistsTheArticleAndReusesAValidatedSnapshot(@TempDir Path directory) throws Exception {
        String body = """
                {"version":"https://jsonfeed.org/version/1.1","title":"读书",
                 "items":[{"id":"42","url":"https://example.test/posts/42","title":"故事",
                           "content_html":"<p>内容</p><img src='/cover.jpg'>"}]}
                """;
        var client = new FetchClient() {
            int requests;

            public String get(String url) {
                throw new AssertionError("Use conditional requests");
            }

            public FetchResponse fetch(String url, Map<String, String> headers) {
                assertEquals(URL, url);
                if (++requests == 1) return new FetchResponse(200, Map.of("ETag", List.of("\"v1\"")), body);
                assertEquals("\"v1\"", headers.get("If-None-Match"));
                return new FetchResponse(304, Map.of(), "");
            }
        };
        try (var store = new FeedStore(directory.resolve("feed.db"), new ObjectMapper())) {
            var match = new RouteMatch(new GenericRssRoute(client, store), CONTEXT);
            var fetcher = new FeedFetcher(store);
            var first = fetcher.fetch(match, CONTEXT, "/demo");
            assertEquals(first, fetcher.fetch(match, CONTEXT, "/demo"));
            assertEquals(2, client.requests);
            assertEquals(1, store.items().countItems("/demo"));
            var article = store.loadArticle(UserAccount.OWNER_ID, "https://example.test/posts/42");
            assertEquals("https://example.test/cover.jpg", article.item().image());
            assertEquals("故事", article.item().title());
            assertEquals(body, store.fetchState().loadHttpFeedSnapshot(URL).body());
        }
    }

    @Test
    void reportsAnEmptyFeedWhenThereAreNoUsableArticleLinks() {
        var route = new GenericRssRoute(url -> """
                {"version":"https://jsonfeed.org/version/1","title":"Feed",
                 "items":[{"id":"opaque","content_text":"Untitled"}]}
                """);
        assertEquals(RouteError.EMPTY_FEED, assertThrows(RouteException.class, () -> route.handle(CONTEXT)).error());
    }
}
