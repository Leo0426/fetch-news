package app.routes.hot.extra;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import app.core.FeedItem;
import app.core.RouteError;
import app.core.RouteException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class ExtraHotSourcesTest {
    private final ObjectMapper mapper = new ObjectMapper();

    private List<FeedItem> fetch(String id, String fixture) throws Exception {
        return ExtraHotSources.fetch(id, url -> fixture, mapper);
    }

    @Test
    void topicOrderIsStableAndLinksAreDecodedAndChecked() throws Exception {
        var items = fetch("tieba", """
                {"data":{"bang_topic":{"topic_list":[
                  {"topic_name":"B","topic_url":"https://tieba.baidu.com/t?id=2&amp;q=b"},
                  {"topic_name":"fake","topic_url":"https://user@tieba.baidu.com/t"},
                  {"topic_name":"fake","topic_url":"https://eviltieba.baidu.com/t"},
                  {"topic_name":"fake","topic_url":"javascript:alert(1)"},
                  {"topic_name":"fake","topic_url":"https://tieba.baidu.com/bad url"},
                  {"topic_name":"duplicate","topic_url":"https://tieba.baidu.com/t?id=2&q=b"},
                  {"topic_name":"A","topic_url":"https://tieba.baidu.com/t?id=1"}
                ]}}}
                """);
        assertEquals(List.of("B", "A"), items.stream().map(FeedItem::title).toList());
        assertEquals("https://tieba.baidu.com/t?id=2&q=b", items.getFirst().link());
    }

    @Test
    void followsKuaishouRankReferencesInsteadOfObjectOrder() throws Exception {
        var items = fetch("kuaishou", """
                <script>window.__APOLLO_STATE__={"defaultClient":{
                  "VisionHotRankItem:a":{"name":"second"},
                  "VisionHotRankItem:b":{"name":"a & b"},
                  "$ROOT_QUERY.visionHotRank({\\"page\\":\\"brilliant\\"})":{"items":[
                    {"id":"VisionHotRankItem:b"},{"id":"missing"},{"id":"VisionHotRankItem:a"}
                  ]}
                }};otherCode()</script>
                """);
        assertEquals(List.of("a & b", "second"), items.stream().map(FeedItem::title).toList());
        assertTrue(items.getFirst().link().endsWith("searchKey=a%20%26%20b"));
    }

    @Test
    void clsBoardsKeepDepthHotAndTelegraphSeparate() throws Exception {
        String home = """
                <script id="__NEXT_DATA__">{"props":{"pageProps":{
                  "assembleData":{"depth_list":[{"id":3,"title":"depth"}]},
                  "hotArticleData":[{"id":4,"title":"hot"}]
                }}}</script>
                """;
        assertEquals("depth", fetch("cls-depth", home).getFirst().title());
        assertEquals("hot", fetch("cls-hot", home).getFirst().title());
        var entries = fetch("cls-telegraph", """
                <script>__NEXT_DATA__ = {"props":{"initialState":{"roll_data":[
                  {"is_ad":1,"id":5,"title":"ad"},
                  {"id":6,"content":"<b>flash</b>","ctime":1704067200}
                ]}}}; </script>
                """);
        assertEquals(1, entries.size());
        assertEquals("flash", entries.getFirst().title());
        assertEquals("2024-01-01T00:00:00Z", entries.getFirst().pubDate().toString());
    }

    @Test
    void hotAndLatestUseDifferentGuideUrls() throws Exception {
        for (String view : List.of("newthread", "hot")) {
            String source = view.equals("hot") ? "chongbuluo-hot" : "chongbuluo-latest";
            var rows = ExtraHotSources.fetch(source, url -> {
                assertTrue(url.endsWith("view=" + view));
                return "<a class=xst href='thread-3-1-1.html'>headline</a>";
            }, mapper);
            assertEquals("https://www.chongbuluo.com/thread-3-1-1.html", rows.getFirst().link());
        }
    }

    @Test
    void flashDateUsesChinaTimeAndNoCodeRuns() throws Exception {
        var rows = fetch("jin10", """
                var newest = [{"id":23,"data":{"title":"","content":"<b>甲</b> &amp; 乙"},
                "time":"2024-01-01 08:00:00"}];otherCode();
                """);
        assertEquals("甲 & 乙", rows.getFirst().title());
        assertEquals("2024-01-01T00:00:00Z", rows.getFirst().pubDate().toString());
        assertEquals("https://flash.jin10.com/detail/23", rows.getFirst().link());
    }

    @ParameterizedTest
    @MethodSource("fixtures")
    void parsesSourceSpecificList(String id, String fixture, String link) throws Exception {
        var items = fetch(id, fixture);
        assertEquals(1, items.size());
        assertEquals("A", items.getFirst().title());
        assertEquals(link, items.getFirst().link());
    }

    static Stream<Arguments> fixtures() {
        return Stream.of(
                Arguments.of("zaobao", "<a title='A' href='/news/story1'>time A</a>",
                        "https://www.zaobao.com/news/story1"),
                Arguments.of("hupu", "<div class=bbs-sl-web-post><a class=p-title href='/1.html'>A</a></div>",
                        "https://bbs.hupu.com/1.html"),
                Arguments.of("gelonghui", "<div class=detail-right><a href='/news/2'><h2>A</h2>text</a></div>",
                        "https://www.gelonghui.com/news/2"),
                Arguments.of("fastbull-express", "<div data-href='/cn/fastshort/2' data-title='A'></div>",
                        "https://www.fastbull.com/cn/fastshort/2"),
                Arguments.of("fastbull-news", """
                        <div class=news-top><a class=trending_type href='/cn/news-detail/2'>
                          <h4 class=title>A</h4>abstract</a></div>
                        <a class=trending_type href='/other'><h4 class=title>other</h4></a>
                        """, "https://www.fastbull.com/cn/news-detail/2"),
                Arguments.of("sputniknewscn", """
                        <rss><channel><item><title>A</title><link>https://sputniknews.cn/a</link></item></channel></rss>
                        """, "https://sputniknews.cn/a"),
                Arguments.of("thepaper", """
                        {"data":{"hotNews":[{"name":"A","contId":"21"}]}}
                        """, "https://www.thepaper.cn/newsDetail_forward_21"),
                Arguments.of("cankaoxiaoxi", """
                        {"list":[{"data":{"title":"A","url":"https://ckxxapp.ckxx.net/pages/1.html"}}]}
                        """, "https://ckxxapp.ckxx.net/pages/1.html"),
                Arguments.of("ifeng", """
                        <script>var allData = {"hotNews2":[{"title":"A","url":"https://news.ifeng.com/c/a"}],
                        "hotNewsAd":[{"title":"ad","url":"https://news.ifeng.com/c/b"}]};</script>
                        """, "https://news.ifeng.com/c/a"),
                Arguments.of("dongqiudi", """
                        {"articles":[{"title":"A","url":"https://n.dongqiudi.com/a"}],"recommend":[]}
                        """, "https://n.dongqiudi.com/a"),
                Arguments.of("mktnews-flash", """
                        {"data":[{"id":"a-b","data":{"content":"A"}}]}
                        """, "https://mktnews.net/flashDetail.html?id=a-b"),
                Arguments.of("nowcoder", """
                        {"data":[{"id":2,"type":8,"title":"A"},{"id":3,"type":74,"title":"missing uuid"}]}
                        """, "https://www.nowcoder.com/discuss/2"),
                Arguments.of("sspai", """
                        {"data":[{"id":2,"title":"A"}]}
                        """, "https://sspai.com/post/2"),
                Arguments.of("freebuf", """
                        {"data":{"list":[{"url":"/articles/1.html","post_title":"A"}]}}
                        """, "https://www.freebuf.com/articles/1.html"),
                Arguments.of("qqvideo-tv-hotsearch", """
                        {"data":{"Results":[{"ChannelID":"0","Result":{"ListInfo":[{"Query":"other"}]}},
                        {"ChannelID":"2","Result":{"ListInfo":[{"Query":"A"}]}}]}}
                        """, "https://v.qq.com/x/search/?q=A"),
                Arguments.of("iqiyi-hot-ranklist", """
                        {"data":{"items":[{"contents":[{"pageUrl":"https://www.iqiyi.com/a","title":"A"}]}]}}
                        """, "https://www.iqiyi.com/a"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"coolapk", "36kr-renqi", "xueqiu-hotstock", "producthunt", "tencent-hot"})
    void restrictedBoardsDoNotAttemptRequests(String id) {
        var error = assertThrows(RouteException.class,
                () -> ExtraHotSources.fetch(id, url -> fail("unexpected request"), mapper));
        assertEquals(RouteError.UPSTREAM_REQUEST_FAILED, error.error());
        assertEquals("restricted", error.getMessage());
    }

    @Test
    void unknownSourceAndMalformedContentFailWithoutExposingResponse() {
        assertThrows(IllegalArgumentException.class, () -> fetch("unknown", ""));
        var error = assertThrows(RouteException.class, () -> fetch("tieba", "<html>internal</html>"));
        assertEquals(RouteError.UPSTREAM_INVALID_CONTENT, error.error());
        assertEquals(RouteError.UPSTREAM_INVALID_CONTENT.message(), error.getMessage());
    }
}
