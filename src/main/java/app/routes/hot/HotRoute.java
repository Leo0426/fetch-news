package app.routes.hot;

import app.core.Feed;
import app.core.FeedItem;
import app.core.RouteContext;
import app.core.RouteException;
import app.core.RouteHandler;

public record HotRoute(HotBoards boards, String id, String title, String home) implements RouteHandler {
    public String detail() {
        return "热点榜单 · 按来源顺序展示";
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
