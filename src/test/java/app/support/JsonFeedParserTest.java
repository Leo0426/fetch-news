package app.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.core.FeedItem;
import app.core.RouteError;
import app.core.RouteException;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class JsonFeedParserTest {
    private static final String BASE = "https://magazine.test/feeds/latest.json";

    @Test
    void supportsV11AuthorsBodyMediaAndRelativeUrls() {
        var feed = FeedParser.parse("\uFEFF  " + """
                {
                  "version":"https://jsonfeed.org/version/1.1",
                  "title":"月刊",
                  "home_page_url":"https://magazine.test/blog/",
                  "description":"日常",
                  "authors":[{"name":"编辑部"}],
                  "items":[
                    {"id":"p1","url":"../posts/1","external_url":"https://external.test/",
                     "title":" 保留标题空格 ","content_html":"<p>正文</p>","content_text":"不要重复",
                     "author":{"name":"旧字段"},"authors":[{"name":"甲"},{"name":"乙"}],
                     "date_published":"2026-02-01T19:15:00+08:00","date_modified":"2026-03-01T01:00:00Z",
                     "image":"/images/1.jpg","tags":["专栏","专栏",false,"","随笔"]},
                    {"id":"p2","external_url":"https://external.test/news","content_text":"短讯",
                     "date_modified":"2026-03-01T01:00:00Z","banner_image":"cover.jpg"}
                  ]
                }
                """, BASE);
        assertEquals("月刊", feed.title());
        assertEquals("https://magazine.test/blog/", feed.link());
        assertEquals("日常", feed.description());
        assertEquals(2, feed.items().size());
        assertEquals(new FeedItem(" 保留标题空格 ", "https://magazine.test/posts/1", "<p>正文</p>",
                Instant.parse("2026-02-01T11:15:00Z"), "甲, 乙", List.of("专栏", "随笔"),
                "https://magazine.test/images/1.jpg"), feed.items().getFirst());
        assertEquals(new FeedItem("短讯", "https://external.test/news", "短讯", Instant.parse("2026-03-01T01:00:00Z"),
                "编辑部", List.of(), "https://magazine.test/feeds/cover.jpg"), feed.items().getLast());
    }

    @Test
    void handlesLegacyAuthorsEscapesPlainTextAndDoesNotPersistOpaqueIdsOrDuplicateLinks() {
        var feed = FeedParser.parse("""
                {"version":"https://jsonfeed.org/version/1","title":"Shorts","author":{"name":"Author"},
                 "items":[
                   {"id":"https://post.test/1","content_text":"<script>test</script> & more\\nsecond line",
                    "date_published":"not a date","image":"javascript:bad"},
                   {"id":"2","url":"https://post.test/1","content_text":"duplicate"},
                   {"id":"3","url":"javascript:bad","content_text":"bad"},
                   {"id":"opaque","content_text":"no link"},
                   {"id":"4","url":"https://user:pass@post.test/","content_text":"credentials"},
                   {"id":"5","url":"https://magazine.test/feeds/latest.json","content_text":"feed URL"},
                   {"id":"6","url":"https://post.test/6","author":{"name":"Guest"},"summary":"A < B"}
                 ]}
                """, BASE);
        assertEquals("https://magazine.test/", feed.link());
        assertEquals(2, feed.items().size());
        var first = feed.items().getFirst();
        assertEquals("Author", first.author());
        assertNull(first.pubDate());
        assertNull(first.image());
        assertTrue(first.description().contains("&lt;script&gt;test&lt;/script&gt; &amp; more<br>second line"));
        assertEquals("Guest", feed.items().getLast().author());
        assertEquals("A &lt; B", feed.items().getLast().description());
    }

    @Test
    void usesSafeFallbacksForLinksAndImagesAndKeepsPublicParametersAndAnchors() {
        var feed = FeedParser.parse("""
                {"version":"https://jsonfeed.org/version/1.1","title":"Links",
                 "home_page_url":"https://magazine.test/about?%54oken=private",
                 "items":[
                   {"id":"42","url":"/profile?AUTH_TOKEN=private","external_url":"/story?keyword=key#section",
                    "image":"photo.jpg?X-Amz-Signature=private","banner_image":"public.jpg"},
                   {"id":"https://magazine.test/post#access_token=private","content_text":"Private"},
                   {"id":"opaque","url":"//user:private@magazine.test/posts","content_text":"Private"},
                   {"id":"44","url":"/safe?sort=key&tokenizer=lower","content_text":"Public"}
                 ]}
                """, BASE);
        assertFalse(feed.toString().contains("private"));
        assertEquals("https://magazine.test/", feed.link());
        assertEquals(2, feed.items().size());
        assertEquals("https://magazine.test/story?keyword=key#section", feed.items().getFirst().link());
        assertEquals("https://magazine.test/feeds/public.jpg", feed.items().getFirst().image());
        assertEquals("https://magazine.test/safe?sort=key&tokenizer=lower", feed.items().getLast().link());
    }

    @Test
    void invalidDocumentsUseTheExistingRouteErrorAndDoNotExposeSourceContent() {
        for (String invalid : List.of("{\"private\":", "[]", "{\"title\":\"legacy\",\"items\":[]}",
                "{\"version\":\"https://jsonfeed.org/version/1.1\",\"items\":[]}",
                "{\"version\":\"https://jsonfeed.org/version/1\",\"title\":\"X\",\"items\":{}}",
                "{\"version\":\"https://jsonfeed.org/version/1\",\"title\":\"X\",\"items\":[]} {}")) {
            var error = assertThrows(RouteException.class, () -> FeedParser.parse(invalid, BASE));
            assertEquals(RouteError.UPSTREAM_INVALID_CONTENT, error.error());
            assertFalse(error.getMessage().contains("private"));
        }
    }
}
