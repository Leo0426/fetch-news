package app.routes.hot;

import app.core.FeedItem;
import app.core.FetchClient;
import app.core.RouteContext;
import app.core.RouteError;
import app.core.RouteException;
import app.routes.HackerNewsRoute;
import app.routes.hot.extra.ExtraHotSources;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jsoup.Jsoup;

record HotSources(FetchClient client, ObjectMapper mapper) {
    List<FeedItem> fetch(String id) throws Exception {
        return switch (id) {
            case "hackernews" -> new HackerNewsRoute(client).handle(
                    new RouteContext("/hn/top", Map.of("feed", "top"), Map.of())).items();
            case "v2ex-share" -> v2ex();
            case "github-trending-today" -> github();
            case "baidu" -> baidu();
            case "zhihu" -> json(id, "https://www.zhihu.com/api/v3/feed/topstory/hot-lists/total?limit=50", "/data");
            case "weibo" -> json(id, "https://weibo.com/ajax/side/hotSearch", "/data/realtime");
            case "douyin" -> json(id, "https://www.douyin.com/web/api/v2/hotsearch/billboard/word/", "/word_list");
            case "toutiao" -> json(id, "https://www.toutiao.com/hot-event/hot-board/?origin=toutiao_pc", "/data");
            case "bilibili-hot-search" -> json(id, "https://s.search.bilibili.com/main/hotword", "/list");
            case "bilibili-hot-video" -> json(id,
                    "https://api.bilibili.com/x/web-interface/popular?ps=30&pn=1", "/data/list");
            case "bilibili-ranking" -> json(id,
                    "https://api.bilibili.com/x/web-interface/ranking/v2?rid=0&type=all", "/data/list");
            case "juejin" -> json(id,
                    "https://api.juejin.cn/content_api/v1/content/article_rank?category_id=1&type=hot", "/data");
            case "douban" -> json(id, "https://movie.douban.com/j/search_subjects?type=movie"
                    + "&tag=%E7%83%AD%E9%97%A8&sort=recommend&page_limit=20&page_start=0", "/subjects");
            default -> ExtraHotSources.fetch(id, client, mapper);
        };
    }

    private List<FeedItem> v2ex() throws Exception {
        var doc = Jsoup.parse(client.get("https://www.v2ex.com/?tab=share"), "https://www.v2ex.com/");
        List<FeedItem> items = new ArrayList<>();
        for (var a : doc.select("#Main .item_title a[href^=/t/]")) {
            items.add(item(a.text(), a.absUrl("href").split("#", 2)[0]));
        }
        return items;
    }

    private List<FeedItem> github() throws Exception {
        var doc = Jsoup.parse(client.get("https://github.com/trending?since=daily"), "https://github.com/");
        List<FeedItem> items = new ArrayList<>();
        for (var a : doc.select("article.Box-row h2 a[href]")) {
            String path = a.attr("href");
            if (path.matches("/[\\w.-]+/[\\w.-]+")) items.add(item(path.substring(1), a.absUrl("href")));
        }
        return items;
    }

    private List<FeedItem> baidu() throws Exception {
        String html = client.get("https://top.baidu.com/board?tab=realtime");
        String marker = "<!--s-data:";
        int start = html.indexOf(marker);
        int end = html.indexOf("-->", start);
        if (start < 0 || end < 0) throw new RouteException(RouteError.UPSTREAM_INVALID_CONTENT);
        var rows = mapper.readTree(html.substring(start + marker.length(), end)).at("/data/cards/0/content");
        List<FeedItem> items = new ArrayList<>();
        for (var row : rows) {
            if (!row.path("isTop").asBoolean()) {
                items.add(item(row.path("word").textValue(), row.path("url").textValue()));
            }
        }
        return items;
    }

    private List<FeedItem> json(String id, String url, String pointer) throws Exception {
        var root = mapper.readTree(client.get(url));
        if (root.path("code").asInt() == -352 || root.at("/error/code").asInt() == 101) {
            throw new RouteException(RouteError.UPSTREAM_REQUEST_FAILED, "restricted");
        }
        var rows = root.at(pointer);
        if (!rows.isArray() || root.path("err_no").asInt() != 0 || root.path("status_code").asInt() != 0
                || root.path("code").asInt() != 0 || root.hasNonNull("error")) {
            throw new RouteException(RouteError.UPSTREAM_INVALID_CONTENT);
        }
        List<FeedItem> items = new ArrayList<>();
        for (var row : rows) {
            FeedItem entry = parse(id, row);
            if (entry != null) items.add(entry);
        }
        return items;
    }

    private static FeedItem parse(String id, JsonNode row) {
        return switch (id) {
            case "toutiao" -> item(row.path("Title").textValue(), row.path("Url").textValue());
            case "douban" -> item(row.path("title").textValue(), row.path("url").textValue());
            case "juejin" -> numbered(row.at("/content/title"), row.at("/content/content_id"),
                    "https://juejin.cn/post/");
            case "zhihu" -> numbered(row.at("/target/title"), row.at("/target/id"), "https://www.zhihu.com/question/");
            case "weibo" -> search(row.path("word"), "https://s.weibo.com/weibo?q=");
            case "douyin" -> search(row.path("word"), "https://www.douyin.com/search/");
            case "bilibili-hot-search" -> search(row.path("keyword"), "https://search.bilibili.com/all?keyword=");
            case "bilibili-ranking", "bilibili-hot-video" -> {
                String bvid = row.path("bvid").asText("");
                yield bvid.matches("BV[a-zA-Z0-9]+")
                        ? item(row.path("title").textValue(), "https://www.bilibili.com/video/" + bvid) : null;
            }
            default -> throw new IllegalArgumentException(id);
        };
    }

    private static FeedItem numbered(JsonNode title, JsonNode key, String base) {
        return key.asText("").matches("[0-9]+") ? item(title.textValue(), base + key.asText()) : null;
    }

    private static FeedItem search(JsonNode word, String base) {
        if (!word.isTextual()) return null;
        return item(word.textValue(), base + URLEncoder.encode(word.textValue(), StandardCharsets.UTF_8)
                .replace("+", "%20"));
    }

    private static FeedItem item(String title, String link) {
        return new FeedItem(title, link, null, null, null, List.of());
    }
}
