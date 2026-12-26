package app.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class JsonFeedRendererTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final JsonFeedRenderer renderer = new JsonFeedRenderer(mapper);

    @Test
    void rendersV11MetadataAndUniqueArticleUrlsWithoutChangingTheLegacyApi() throws Exception {
        var item = new FeedItem("测试", "https://news.test/42", "<p>正文 &amp; 更多</p>", Instant.EPOCH, "作者",
                List.of("杂志", "书评"), "https://cdn.test/42.png");
        var feed = new Feed("新闻", "https://news.test/", "每日", List.of(item, item));
        var root = mapper.readTree(renderer.render(feed));
        assertEquals("https://jsonfeed.org/version/1.1", root.path("version").asText());
        assertEquals("新闻", root.path("title").asText());
        assertEquals(feed.link(), root.path("home_page_url").asText());
        assertEquals(1, root.path("items").size());
        var first = root.at("/items/0");
        assertEquals(item.link(), first.path("id").asText());
        assertEquals(item.link(), first.path("url").asText());
        assertEquals(item.description(), first.path("content_html").asText());
        assertEquals(item.title(), first.path("title").asText());
        assertEquals(item.author(), first.at("/authors/0/name").asText());
        assertEquals(item.pubDate().toString(), first.path("date_published").asText());
        assertEquals(item.image(), first.path("image").asText());
        assertEquals("书评", first.at("/tags/1").asText());
        assertFalse(first.has("content_text"));
        var legacy = mapper.readTree(new JsonRenderer(mapper).render(feed));
        assertFalse(legacy.has("version"));
        assertEquals(item.link(), legacy.at("/items/0/link").asText());
        assertEquals(2, legacy.path("items").size());
    }

    @Test
    void suppliesTextForBareLinksAndOmitsMissingOrSensitiveMetadata() throws Exception {
        var feed = new Feed("Quick links", "https://feed.test/?%6bey=private", null, List.of(
                new FeedItem("A < B", "https://example.test/a", "", null, "", List.of(), "data:image/png"),
                new FeedItem(null, "https://example.test/b", null, null, null, List.of()),
                new FeedItem("bad", "javascript:void(0)", "bad", null, null, List.of()),
                new FeedItem("bad", "https://user:private@feed.test/", "bad", null, null, List.of()),
                new FeedItem("bad", "https://feed.test/?X-Goog-Signature=private", "bad", null, null, List.of()),
                new FeedItem("bad", "https://feed.test/#access_token=private", "bad", null, null, List.of()),
                new FeedItem("bad", null, "bad", null, null, List.of())));
        String body = renderer.render(feed);
        assertFalse(body.contains("private"));
        var root = mapper.readTree(body);
        assertFalse(root.has("home_page_url"));
        assertFalse(root.has("feed_url"));
        assertEquals(2, root.path("items").size());
        var first = root.at("/items/0");
        assertEquals("A < B", first.path("content_text").asText());
        for (String field : List.of("image", "authors", "tags", "date_published", "content_html")) {
            assertFalse(first.has(field));
        }
        assertTrue(root.at("/items/1/content_text").asText().startsWith("https://"));
    }
}
