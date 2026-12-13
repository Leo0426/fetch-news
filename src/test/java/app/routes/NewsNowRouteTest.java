package app.routes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import app.core.Feed;
import app.core.FeedItem;
import app.core.FetchClient;
import app.core.RouteContext;
import app.core.RouteError;
import app.core.RouteException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class NewsNowRouteTest {
    private static final RouteContext CONTEXT = new RouteContext("/newsnow/weibo", Map.of(), Map.of("limit", "1"));

    @Test
    void preservesOriginalLinksAndSourceDatesWithoutUsingTheFeedUpdateTime() throws Exception {
        List<String> requests = new ArrayList<>();
        Feed feed = route(url -> {
            requests.add(url);
            return """
                    {"id":"weibo","status":"cache","updatedTime":1796817600000,"items":[
                      {"title":"第一条","url":"https://weibo.com/item/1","mobileUrl":"https://m.weibo.cn/1",
                       "pubDate":1796814000000},
                      {"title":"重复","url":"https://weibo.com/item/1"},
                      {"title":"第二条","url":"https://weibo.com/item/2"},
                      {"title":"第三条","url":"https://weibo.com/item/3","pubDate":"2026-12-09T06:00:00Z"},
                      {"title":"不可用链接","url":"javascript:alert(1)"},
                      {"title":"缺少链接"},
                      {"title":" ","url":"https://weibo.com/item/4"}
                    ]}
                    """;
        }, "http://newsnow:4444/").handle(CONTEXT);

        assertEquals(List.of("http://newsnow:4444/api/s?id=weibo&latest=true"), requests);
        assertEquals("微博实时热搜", feed.title());
        assertEquals("https://weibo.com", feed.link());
        assertEquals(List.of("第一条", "第二条", "第三条"), feed.items().stream().map(FeedItem::title).toList());
        assertEquals("https://weibo.com/item/1", feed.items().getFirst().link());
        assertEquals(Instant.ofEpochMilli(1796814000000L), feed.items().getFirst().pubDate());
        assertNull(feed.items().get(1).pubDate());
        assertEquals(Instant.parse("2026-12-09T06:00:00Z"), feed.items().getLast().pubDate());
    }

    @Test
    void usesThePublicEndpointWithoutForcingRefreshByDefault() throws Exception {
        Feed feed = route(url -> {
            assertEquals("https://newsnow.busiyi.world/api/s?id=weibo", url);
            return """
                    {"id":"weibo","items":[{"title":"headline","url":"https://weibo.com/item/1"}]}
                    """;
        }, null).handle(CONTEXT);
        assertEquals(1, feed.items().size());
    }

    @Test
    void rejectsMalformedResponsesAndReportsAnEmptyListSeparately() {
        for (String body : List.of("<html>", "{\"id\":\"other\",\"items\":[]}", "{\"id\":\"weibo\"}")) {
            RouteException error = assertThrows(RouteException.class, () -> route(url -> body, null).handle(CONTEXT));
            assertEquals(RouteError.UPSTREAM_INVALID_CONTENT, error.error());
        }
        RouteException empty = assertThrows(RouteException.class,
                () -> route(url -> "{\"id\":\"weibo\",\"items\":[]}", null).handle(CONTEXT));
        assertEquals(RouteError.EMPTY_FEED, empty.error());
    }

    private static NewsNowRoute route(FetchClient client, String origin) {
        return new NewsNowRoute(client, new ObjectMapper(), origin, "weibo", "微博实时热搜", "https://weibo.com");
    }
}
