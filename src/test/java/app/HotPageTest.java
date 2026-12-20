package app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
}
