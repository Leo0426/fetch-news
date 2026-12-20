package app.routes.hot.extra;

import app.core.FeedItem;
import app.core.FetchClient;
import app.core.RouteError;
import app.core.RouteException;
import app.support.DateParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;

public final class ExtraHotSources {
    private final FetchClient client;
    private final ObjectMapper mapper;

    private ExtraHotSources(FetchClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    public static List<FeedItem> fetch(String id, FetchClient client, ObjectMapper mapper) throws Exception {
        return new ExtraHotSources(client, mapper).load(id);
    }

    private List<FeedItem> load(String id) throws Exception {
        var items = new BoardItems();
        switch (id) {
            case "zaobao" -> {
                for (Element a : page("www.zaobao.com/realtime").select("a[title][href*=/story]")) {
                    items.add(a.attr("title"), a.absUrl("href"), "zaobao.com");
                }
            }
            case "hupu" -> anchors(items, "bbs.hupu.com", "/topic-daily-hot", ".bbs-sl-web-post a.p-title");
            case "chongbuluo-latest", "chongbuluo-hot" -> {
                String view = id.equals("chongbuluo-hot") ? "hot" : "newthread";
                anchors(items, "www.chongbuluo.com", "/forum.php?mod=guide&view=" + view, "a.xst");
            }
            case "gelonghui" -> anchors(items, "www.gelonghui.com", "/news/", ".detail-right a[href^=/news/] h2");
            case "fastbull-express" -> {
                for (Element e : page("www.fastbull.com/cn/express-news").select("[data-href^=/cn/fastshort/]")) {
                    items.add(e.attr("data-title"), e.absUrl("data-href"), "fastbull.com");
                }
            }
            case "fastbull-news" -> anchors(items,
                    "www.fastbull.com", "/cn/news", ".news-top a.trending_type h4.title");
            case "sputniknewscn" -> sputnik(items);
            case "kuaishou" -> BoardData.kuaishou(items,
                    state("www.kuaishou.com/brilliant", "window.__APOLLO_STATE__"));
            case "ifeng" -> BoardData.ifeng(items, state("www.ifeng.com/", "var allData"));
            case "cls-depth", "cls-hot" -> {
                Element script = page("www.cls.cn/").selectFirst("script#__NEXT_DATA__");
                if (script != null) BoardData.cls(items, parse(script.data()).at("/props/pageProps"), id);
            }
            case "cls-telegraph" -> BoardData.telegraph(items,
                    state("m.cls.cn/telegraph", "__NEXT_DATA__").at("/props/initialState/roll_data"));
            case "jin10" -> BoardData.flash(items,
                    assignment(client.get("https://www.jin10.com/flash_newest.js"), "var newest"), true);
            case "mktnews-flash" -> BoardData.flash(items,
                    json("api.mktnews.net/api/flash?limit=50").path("data"), false);
            case "dongqiudi" -> BoardData.dongqiudi(items, json("api.dongqiudi.com/app/tabs/web/1.json"));
            case "tieba" -> BoardData.tieba(items, json("tieba.baidu.com/hottopic/browse/topicList"));
            case "thepaper" -> BoardData.paper(items, json("cache.thepaper.cn/contentapi/wwwIndex/rightSidebar"));
            case "cankaoxiaoxi" -> BoardData.reference(items,
                    json("www.cankaoxiaoxi.com/json/channel/yaowen/list.json"));
            case "nowcoder" -> BoardData.nowcoder(items, json("www.nowcoder.com/home/top-posts"));
            case "sspai" -> BoardData.sspai(items, json("sspai.com/api/v1/article/hot/page/get?limit=20&offset=0"));
            case "freebuf" -> BoardData.freebuf(items, json("fapi.freebuf.com/frontend/home/article"
                    + "?page=1&limit=20&type=2&day=7&category=" + BoardItems.query("精选")));
            case "qqvideo-tv-hotsearch" -> BoardData.qqVideo(items, json("pbaccess.video.qq.com/"
                    + "trpc.tencentvideohotlistdata.hotlistdata.DoSearchHotListHttp/getSearchHotListHttp"
                    + "?ChannelID=2&PageSize=50&PageNum=0&SceneID=2"));
            case "iqiyi-hot-ranklist" -> BoardData.iqiyi(items, json("mesh.if.iqiyi.com/portal/pcw/rankList/"
                    + "comSecRankList?v=1&page_st=0&tag=0&category_id=-1&channelId=0&pg_num=1&server=false"));
            // No verified public ranking. Never substitute an editorial or chronological feed.
            case "coolapk", "36kr-renqi", "xueqiu-hotstock", "producthunt", "tencent-hot" ->
                    throw new RouteException(RouteError.UPSTREAM_REQUEST_FAILED, "restricted");
            default -> throw new IllegalArgumentException(id);
        }
        return items.result();
    }

    private Document page(String path) throws Exception {
        String url = "https://" + path;
        return Jsoup.parse(client.get(url), url);
    }

    private void anchors(BoardItems items, String host, String path, String selector) throws Exception {
        for (Element e : page(host + path).select(selector)) {
            Element a = e.closest("a[href]");
            if (a != null) items.add(e.text(), a.absUrl("href"), host);
        }
    }

    private void sputnik(BoardItems items) throws Exception {
        String url = "https://sputniknews.cn/export/rss2/archive/index.xml";
        for (Element e : Jsoup.parse(client.get(url), url, Parser.xmlParser()).select("channel > item")) {
            items.add(e.select("title").text(), e.select("link").text(), "sputniknews.cn",
                    DateParser.parseDateOrNull(e.select("pubDate").text()));
        }
    }

    private JsonNode json(String path) throws Exception {
        return parse(client.get("https://" + path));
    }

    private JsonNode state(String path, String name) throws Exception {
        for (Element script : page(path).select("script:not([src])")) {
            String data = script.data().stripLeading();
            if (data.startsWith(name)) return assignment(data, name);
        }
        throw new RouteException(RouteError.UPSTREAM_INVALID_CONTENT);
    }

    private JsonNode assignment(String script, String name) {
        String data = script.stripLeading();
        if (data.startsWith(name)) {
            String suffix = data.substring(name.length()).stripLeading();
            if (suffix.startsWith("=")) return parse(suffix.substring(1));
        }
        throw new RouteException(RouteError.UPSTREAM_INVALID_CONTENT);
    }

    private JsonNode parse(String data) {
        try {
            return mapper.readTree(data);
        } catch (JsonProcessingException e) {
            throw new RouteException(RouteError.UPSTREAM_INVALID_CONTENT);
        }
    }
}
