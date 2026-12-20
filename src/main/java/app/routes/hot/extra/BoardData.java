package app.routes.hot.extra;

import app.support.DateParser;
import com.fasterxml.jackson.databind.JsonNode;
import org.jsoup.parser.Parser;

final class BoardData {
    private BoardData() {}

    static void kuaishou(BoardItems items, JsonNode root) {
        JsonNode client = root.path("defaultClient");
        JsonNode ranking = client.path("$ROOT_QUERY.visionHotRank({\"page\":\"brilliant\"})");
        for (JsonNode ref : ranking.path("items")) {
            String key = ref.path("id").asText("");
            if (!key.startsWith("VisionHotRankItem:")) continue;
            String name = client.path(key).path("name").asText("");
            items.add(name, "https://www.kuaishou.com/search/video?searchKey=" + BoardItems.query(name),
                    "kuaishou.com");
        }
    }

    static void ifeng(BoardItems items, JsonNode root) {
        for (int i = 1; i <= 3; i++) {
            for (JsonNode row : root.path("hotNews" + i)) {
                items.add(row.path("title").asText(""), row.path("url").asText(""), "ifeng.com",
                        BoardItems.chinaTime(row.path("newsTime")));
            }
        }
    }

    static void cls(BoardItems items, JsonNode props, String id) {
        JsonNode list = id.equals("cls-hot") ? props.path("hotArticleData") : props.at("/assembleData/depth_list");
        for (JsonNode row : list) {
            items.article(row, "www.cls.cn", "/detail/", BoardItems.seconds(row.path("ctime")));
        }
    }

    static void telegraph(BoardItems items, JsonNode list) {
        for (JsonNode row : list) {
            String id = row.path("id").asText("");
            if (row.path("is_ad").asInt() == 0 && id.matches("[1-9][0-9]*")) {
                items.add(BoardItems.flashTitle(row), "https://www.cls.cn/detail/" + id, "cls.cn",
                        BoardItems.seconds(row.path("ctime")));
            }
        }
    }

    static void flash(BoardItems items, JsonNode list, boolean jin10) {
        for (JsonNode row : list) {
            String id = row.path("id").asText("");
            if (!id.matches("[a-zA-Z0-9_-]+")) continue;
            String title = BoardItems.flashTitle(row.path("data"));
            if (jin10) {
                items.add(title, "https://flash.jin10.com/detail/" + id, "jin10.com",
                        BoardItems.chinaTime(row.path("time")));
            } else {
                items.add(title, "https://mktnews.net/flashDetail.html?id=" + id, "mktnews.net",
                        DateParser.parseDateOrNull(row.path("time").asText("")));
            }
        }
    }

    static void dongqiudi(BoardItems items, JsonNode root) {
        for (JsonNode row : root.path("articles")) {
            items.add(row.path("title").asText(""), row.path("url").asText(""), "dongqiudi.com",
                    BoardItems.seconds(row.path("show_time")));
        }
    }

    static void tieba(BoardItems items, JsonNode root) {
        for (JsonNode row : root.at("/data/bang_topic/topic_list")) {
            String url = Parser.unescapeEntities(row.path("topic_url").asText(""), true);
            items.add(row.path("topic_name").asText(""), url, "tieba.baidu.com");
        }
    }

    static void paper(BoardItems items, JsonNode root) {
        for (JsonNode row : root.at("/data/hotNews")) {
            String id = row.path("contId").asText("");
            if (id.matches("[1-9][0-9]*")) {
                items.add(row.path("name").asText(""), "https://www.thepaper.cn/newsDetail_forward_" + id,
                        "thepaper.cn", BoardItems.chinaTime(row.path("publishTime")));
            }
        }
    }

    static void reference(BoardItems items, JsonNode root) {
        for (JsonNode entry : root.path("list")) {
            JsonNode row = entry.path("data");
            items.add(row.path("title").asText(""), row.path("url").asText(""), "ckxxapp.ckxx.net",
                    BoardItems.chinaTime(row.path("publishTime")));
        }
    }

    static void nowcoder(BoardItems items, JsonNode root) {
        for (JsonNode row : root.path("data")) {
            int type = row.path("type").asInt();
            if (type == 8) {
                items.article(row, "www.nowcoder.com", "/discuss/", null);
            } else if (type == 74) {
                String uuid = row.path("uuid").asText("");
                if (uuid.matches("[0-9a-f]{32}")) {
                    items.add(row.path("title").asText(""), "https://www.nowcoder.com/feed/main/detail/" + uuid,
                            "nowcoder.com");
                }
            }
        }
    }

    static void sspai(BoardItems items, JsonNode root) {
        for (JsonNode row : root.path("data")) {
            items.article(row, "sspai.com", "/post/", BoardItems.seconds(row.path("released_time")));
        }
    }

    static void freebuf(BoardItems items, JsonNode root) {
        for (JsonNode row : root.at("/data/list")) {
            String path = row.path("url").asText("");
            if (path.startsWith("/") && !path.startsWith("//")) {
                items.add(row.path("post_title").asText(""), "https://www.freebuf.com" + path, "freebuf.com",
                        BoardItems.chinaTime(row.path("post_date")));
            }
        }
    }

    static void qqVideo(BoardItems items, JsonNode root) {
        for (JsonNode board : root.at("/data/Results")) {
            if (!"2".equals(board.path("ChannelID").asText())) continue;
            for (JsonNode row : board.at("/Result/ListInfo")) {
                String query = row.path("Query").asText("");
                items.add(query, "https://v.qq.com/x/search/?q=" + BoardItems.query(query), "v.qq.com");
            }
        }
    }

    static void iqiyi(BoardItems items, JsonNode root) {
        for (JsonNode row : root.at("/data/items/0/contents")) {
            String link = row.path("pageUrl").asText("");
            items.add(row.path("title").asText(""), link, "iqiyi.com");
        }
    }
}
