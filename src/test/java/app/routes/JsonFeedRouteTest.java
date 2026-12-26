package app.routes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.auth.UserAccount;
import app.core.FetchClient;
import app.core.FetchResponse;
import app.core.RouteContext;
import app.core.RouteError;
import app.core.RouteException;
import app.core.RouteMatch;
import app.fetch.FeedFetcher;
import app.store.FeedStore;
import app.store.HttpFeedSnapshot;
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
    void dropsPrivateSnapshotsIncludingUrlsInUnselectedFieldsAndKeepsUsableArticles(@TempDir Path path)
            throws Exception {
        String privateDoc = """
                {"version":"https://jsonfeed.org/version/1.1","title":"News",
                 "items":[{"id":"p","url":"https://example.test/news",
                           "external_url":"https://example.test/ref?access_token=private",
                           "title":"Public article","content_text":"Available"}]}
                """;
        var client = new FetchClient() {
            public String get(String url) {
                throw new AssertionError("Use the shared conditional fetch path");
            }

            public FetchResponse fetch(String url, Map<String, String> headers) {
                assertTrue(headers.isEmpty());
                return new FetchResponse(200, Map.of("ETag", List.of("\"new\"")), privateDoc);
            }
        };
        try (var store = new FeedStore(path.resolve("feed.db"), new ObjectMapper())) {
            store.fetchState().saveHttpFeedSnapshot(new HttpFeedSnapshot(URL, privateDoc, "\"old\"", null));
            var match = new RouteMatch(new GenericRssRoute(client, store), CONTEXT);
            var fetcher = new FeedFetcher(store);
            for (int i = 0; i < 2; i++) {
                fetcher.fetch(match, CONTEXT, "/demo");
                assertNull(store.fetchState().loadHttpFeedSnapshot(URL));
            }
            assertEquals(1, store.items().countItems("/demo"));
            var saved = store.loadArticle(UserAccount.OWNER_ID, "https://example.test/news");
            assertEquals("Public article", saved.item().title());
        }
    }

    @Test
    void nestedSignedAttachmentInvalidatesAPreviouslyPublicSnapshot(@TempDir Path path) throws Exception {
        String published = """
                {"version":"https://jsonfeed.org/version/1.1","title":"News",
                 "items":[{"id":"a","url":"https://example.test/a","title":"Story"}]}
                """;
        String changed = published.replace("\"title\":\"Story\"", """
                "title":"Story","attachments":[{"url":"media.mp3?%73ig=private","mime_type":"audio/mpeg"}]
                """);
        try (var store = new FeedStore(path.resolve("feed.db"), new ObjectMapper())) {
            store.fetchState().saveHttpFeedSnapshot(new HttpFeedSnapshot(URL, published, "\"old\"", null));
            var route = new GenericRssRoute(url -> changed, store);
            assertEquals("Story", route.handle(CONTEXT).items().getFirst().title());
            assertNull(store.fetchState().loadHttpFeedSnapshot(URL));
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
