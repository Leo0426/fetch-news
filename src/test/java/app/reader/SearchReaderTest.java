package app.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.AppRuntime;
import app.TestPages;
import app.core.FeedItem;
import app.core.Route;
import app.core.RouteConfig;
import app.core.RouteConfigStore;
import app.core.Topic;
import app.store.FeedStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;

class SearchReaderTest {
    @TempDir
    Path directory;
    private FeedStore store;
    private AppRuntime runtime;
    private ReaderTemplateRenderer renderer;

    @BeforeEach
    void setUp() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        store = new FeedStore(directory.resolve("feed.db"), mapper);
        runtime = TestPages.runtime(new RouteConfigStore(directory.resolve("routes.json"), mapper), new Route("/rss", context -> { throw new AssertionError("Search must not fetch"); }, "RSS", Topic.GENERAL));
        var engine = TestPages.engine();
        renderer = new ReaderTemplateRenderer(engine, runtime);
    }

    @AfterEach
    void close() throws Exception {
        store.close();
    }

    @Test
    void chineseResultHighlightsTitleAndEscapesAllSourceText() throws Exception {
        store.saveItems("/articles", List.of(new FeedItem("模型 <img src=x onerror=alert(1)>",
                "https://example.com/model", "<p>阅读模型资料 &lt;img onerror=alert(2)&gt;</p>", null, null, List.of())));
        var response = search(store, "模型");
        var page = Jsoup.parse(response.getBody());

        assertEquals(200, response.getStatusCode().value());
        assertEquals(1, page.select(".search-result").size());
        assertEquals("模型", page.select(".search-result-heading mark").text());
        assertTrue(page.select(".search-excerpt").text().contains("正文摘录"));
        assertTrue(page.select(".search-result-heading").text().contains("<img"));
        assertTrue(page.select(".search-result img, .search-result script").isEmpty());
        assertEquals("模型", page.select("#history-query").val());
    }

    @Test
    void hundredResultsAreOnlyCalledTruncatedWhenAnotherMatchExists() throws Exception {
        store.saveItems("/articles", IntStream.range(0, 100).mapToObj(i ->
                new FeedItem("知识模型 " + i, "https://example.com/" + i, "记录", null, null, List.of())).toList());
        var exact = Jsoup.parse(search(store, "模型").getBody());
        assertEquals(100, exact.select(".search-result").size());
        assertTrue(exact.select(".search-limit-note").isEmpty());

        store.saveItems("/articles", List.of(new FeedItem("知识模型最后一篇", "https://example.com/last",
                "记录", null, null, List.of())));
        var truncated = Jsoup.parse(search(store, "模型").getBody());
        assertEquals(100, truncated.select(".search-result").size());
        assertTrue(truncated.select(".search-result-meta").text().contains("展示前 100"));
        assertFalse(truncated.select(".search-limit-note").isEmpty());
    }

    @Test
    void invalidInputAndStorageFailureNeverImpersonateNoResults() throws Exception {
        for (String query : List.of("字", "𠀀", "字".repeat(201))) {
            var response = search(store, query);
            assertEquals(400, response.getStatusCode().value());
            assertFalse(Jsoup.parse(response.getBody()).select("[role=alert]").isEmpty());
        }
        assertEquals(503, search(null, "模型").getStatusCode().value());
        store.close();
        var failed = search(store, "模型");
        assertEquals(500, failed.getStatusCode().value());
        assertTrue(Jsoup.parse(failed.getBody()).select(".search-result-meta").isEmpty());
    }

    @Test
    void blankQueryShowsGuidanceAndMissingQueryShowsEmptyResults() {
        var initial = Jsoup.parse(search(store, "\u00a0\u2003").getBody());
        assertFalse(initial.select(".search-welcome").isEmpty());
        assertTrue(initial.select(".search-result-meta").isEmpty());
        var noResults = search(store, "不存在");
        assertEquals(200, noResults.getStatusCode().value());
        assertTrue(Jsoup.parse(noResults.getBody()).select(".search-result-meta").text().contains("暂无匹配"));
    }

    @Test
    void findingAnArticleBySummaryShowsItsConfiguredSourceNameWithoutChangingItsLink() throws Exception {
        runtime.routeConfigStore().save(new RouteConfig("/my-reading", "/rss", true, 300, 1800,
                60, null, "https://example.test/feed.xml", "阅读 <script>我的来源</script>"));
        String link = "https://example.test/article";
        store.saveItems("/my-reading", List.of(new FeedItem("Saved article", link,
                "Original body", null, null, List.of())));
        store.aiCache().saveSummary(link, "这是卫星模型资料", "fixture");

        var page = Jsoup.parse(search(store, "模型").getBody());

        assertEquals(1, page.select(".search-result").size());
        assertEquals("阅读 <script>我的来源</script>", page.selectFirst(".rd-src").text());
        assertEquals(link, page.selectFirst(".rd-card-title").attr("href"));
        assertEquals(List.of(link), page.select(".search-result a[target=_blank]").eachAttr("href"));
        assertEquals(1, page.select(".rd-card-title svg[aria-hidden=true] path").size());
        assertEquals("站内阅读", page.select(".search-result a[data-article-link]").text());
        assertTrue(page.select(".search-result script").isEmpty());
        assertEquals("模型", page.selectFirst("#history-query").val());
    }

    @Test
    void searchKeepsPersonalActionsAndExactlyOneOriginalLink() throws Exception {
        String url = "https://example.test/reading?x=one&y=two";
        store.saveItems("/demo", List.of(new FeedItem("交付核对", url, "示例", null, null, List.of())));
        var result = Jsoup.parse(search(store, "交付").getBody()).expectFirst(".search-result");
        assertEquals(url, result.attr("data-link"));
        assertEquals(List.of(url), result.select("a[target=_blank]").eachAttr("href"));
        assertEquals(1, result.select("a[data-article-link]").size());
        assertEquals("toggleRead(link)", result.expectFirst("button.rd-read-dot").attr("@click"));
        assertEquals("toggleBookmark(link)", result.expectFirst("button.rd-bookmark-btn").attr("@click"));
        assertFalse(result.html().contains("/index/users/"));
    }

    private ResponseEntity<String> search(FeedStore feedStore, String query) {
        return new ReaderSearchResource(feedStore, renderer).search(Map.of("q", query));
    }
}
