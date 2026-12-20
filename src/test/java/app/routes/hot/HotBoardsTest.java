package app.routes.hot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import app.core.RouteError;
import app.core.RouteException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class HotBoardsTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DATA = """
            {"data":[
              {"Title":"A","Url":"https://example.org/a"},
              {"Title":"重复","Url":"https://example.org/a"},
              {"Title":"危险","Url":"javascript:alert(1)"},
              {"Title":"危险","Url":"https://name@example.org/"},
              {"Title":"","Url":"https://example.org/b"},
              {"Title":"B","Url":"https://example.org/c"}
            ]}
            """;

    @Test
    void cachesOnlyCleanRowsAndDoesNotPublishStaleResultsAsFreshRss() {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(Instant.EPOCH);
        var calls = new AtomicInteger();
        var boards = new HotBoards(url -> {
            if (calls.incrementAndGet() > 1) throw new RouteException(RouteError.UPSTREAM_REQUEST_FAILED, "private");
            return DATA;
        }, MAPPER, clock, Duration.ofSeconds(5));
        var route = new HotRoute(boards, "toutiao", "头条", "https://www.toutiao.com/");
        var items = route.handle(null).items();
        assertEquals(List.of("A", "B"), items.stream().map(item -> item.title()).toList());
        assertEquals(items, route.board().items());
        assertEquals(1, calls.get());
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(301));
        var stale = route.board();
        assertEquals(Instant.EPOCH, stale.updatedAt());
        assertFalse(stale.error().contains("private"));
        assertEquals(items, stale.items());
        assertThrows(RouteException.class, () -> route.handle(null));
        assertEquals(2, calls.get());
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(21590));
        assertEquals(items, route.board().items());
        assertEquals(3, calls.get());
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(21600));
        assertNull(route.cachedItem("https://example.org/a"));
        assertTrue(route.board().items().isEmpty());
        assertEquals(3, calls.get());
    }

    @Test
    void concurrentReadersShareOneFetchAndOneFailureDoesNotPreventOtherBoards() throws Exception {
        var calls = new AtomicInteger();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var boards = new HotBoards(url -> {
            if (!url.contains("toutiao.com")) return "<title>Sign in</title>";
            calls.incrementAndGet();
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
            return DATA;
        }, MAPPER);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> boards.load("toutiao"));
            assertTrue(started.await(3, TimeUnit.SECONDS));
            var second = pool.submit(() -> boards.load("toutiao"));
            assertTrue(boards.load("zhihu").items().isEmpty());
            release.countDown();
            assertEquals(first.get(), second.get());
            assertEquals(1, calls.get());
        }
    }

    @Test
    void deadlineCancelsBlockedFetchAndBacksOff() {
        var boards = new HotBoards(url -> {
            Thread.sleep(5000);
            return DATA;
        }, MAPPER, Clock.systemUTC(), Duration.ofMillis(50));
        assertEquals("来源响应超时", boards.load("toutiao").error());
        assertTrue(boards.load("toutiao").items().isEmpty());
    }

    @Test
    void noSyntheticResultsFromChallengesAndErrorEnvelopes() {
        for (String payload : List.of("<html>visitor check</html>", "",
                "{\"code\":-352,\"data\":[{\"Title\":\"error\",\"Url\":\"https://example.org/\"}]}")) {
            var boards = new HotBoards(url -> payload, MAPPER);
            for (String id : List.of("v2ex-share", "zhihu", "weibo", "douyin", "toutiao", "hackernews",
                    "github-trending-today", "bilibili-hot-search", "bilibili-hot-video", "bilibili-ranking",
                    "baidu", "juejin", "douban")) {
                var result = boards.load(id);
                assertTrue(result.items().isEmpty(), id);
                assertFalse(result.error().isBlank(), id);
            }
        }
    }

    @Test
    void douyinUsesThePublicShareBoardInSourceOrder() {
        var boards = new HotBoards(url -> {
            assertEquals("https://www.douyin.com/web/api/v2/hotsearch/billboard/word/", url);
            return """
                    {"status_code":0,"word_list":[{"word":"首 条"},{"word":"二"},{"word":"二"}]}
                    """;
        }, MAPPER);
        var rows = boards.load("douyin").items();
        assertEquals(2, rows.size());
        assertEquals("https://www.douyin.com/search/%E9%A6%96%20%E6%9D%A1", rows.getFirst().link());
        assertEquals("二", rows.getLast().title());
    }

    @Test
    void parsesOnlyRankedRowsAndEncodesSearchTerms() {
        var boards = new HotBoards(url -> {
            if (url.contains("baidu")) return """
                    <!--s-data:{"data":{"cards":[{"content":[
                    {"isTop":true,"word":"置顶","url":"https://example.org/ad"},
                    {"word":"热搜","url":"https://example.org/topic"}]}]}}-->
                    """;
            return """
                    {"code":0,"list":[{"keyword":"A & B"}]}
                    """;
        }, MAPPER);
        assertEquals("热搜", boards.load("baidu").items().getFirst().title());
        assertEquals("https://search.bilibili.com/all?keyword=A%20%26%20B",
                boards.load("bilibili-hot-search").items().getFirst().link());
    }
}
