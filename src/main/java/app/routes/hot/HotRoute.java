package app.routes.hot;

import app.core.Feed;
import app.core.FeedItem;
import app.core.RouteContext;
import app.core.RouteException;
import app.core.RouteHandler;

public record HotRoute(HotBoards boards, String id, String title, String home) implements RouteHandler {
    public boolean externalOnly() {
        return switch (id) {
            case "coolapk", "36kr-renqi", "xueqiu-hotstock", "producthunt", "tencent-hot" -> true;
            default -> false;
        };
    }

    public String detail() {
        return externalOnly() ? restrictedHint(id) : "热点榜单 · 按来源顺序展示，公开访问受限时可前往原站";
    }

    static String restrictedHint(String id) {
        return switch (id) {
            case "coolapk" -> "酷安网页暂未公开今日最热，请在客户端查看";
            case "36kr-renqi", "producthunt" -> "来源要求访问验证，暂无法读取公开排名";
            case "xueqiu-hotstock" -> "雪球行情接口限制公开访问";
            case "tencent-hot" -> "早报专题暂无可读取的公开列表";
            case "zhihu" -> "知乎暂不允许匿名读取热榜";
            default -> "来源限制公开访问，请前往原站查看";
        };
    }

    public HotBoards.Result board() {
        return boards.load(id);
    }

    public FeedItem cachedItem(String link) {
        return boards.find(id, link);
    }

    @Override
    public Feed handle(RouteContext context) {
        var result = board();
        // Only the interactive reader can label stale results. Never record them as a successful fetch.
        if (result.failure() != null) throw new RouteException(result.failure(), result.error());
        return new Feed(title, home, title, result.items());
    }
}
