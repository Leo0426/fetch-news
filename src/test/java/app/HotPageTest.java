package app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.core.RouteConfig;
import app.subscriptions.SubscriptionPage;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.thymeleaf.context.Context;

class HotPageTest {
    @Test
    void pageUsesReaderNavigationAndRegisteredAssets() {
        String html = TestPages.engine().process("reader/hot", new Context());
        var page = Jsoup.parse(html);
        assertEquals("/hot", page.select(".reader-destinations [aria-current=page]").attr("href"));
        assertEquals(1, page.select("a[href=/reader/bookmarks]").size());
        assertEquals(1, page.select("[data-theme-select]").size());
        assertEquals(1, page.select("#hot-row button svg").size());
        assertTrue(page.select("#hot-items li").isEmpty());
        for (var asset : page.select("script[src], link[rel=stylesheet]")) {
            String path = asset.attr(asset.hasAttr("src") ? "src" : "href");
            assertTrue(FrontendAssetResource.ASSETS.contains(path.substring(1)), path);
        }
    }

    @Test
    void subscriptionLinksUseTheCanonicalPlatformEvenForMountAliases() {
        var context = new Context();
        var config = new RouteConfig("/my-list", "/trending/baidu", false, 300, 1800);
        var status = new SubscriptionPage.Status("idle", "尚未订阅", "", "", false);
        context.setVariable("source", new SubscriptionPage.Source(config.path(), "百度热搜", "", "时事要闻",
                config, 60, status, 0, null));
        var page = Jsoup.parse(TestPages.engine().process("index/subscription-card", context));
        assertEquals("/hot?source=baidu", page.select("a.subscription-read").attr("href"));
        assertEquals(config.path(), page.select("form input[name=path]").val());
    }
}
