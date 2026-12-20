package app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static org.mockito.Mockito.mock;

import app.core.RouteConfig;
import app.core.RouteConfigStore;
import app.fetch.FetchScheduler;
import app.routes.hot.HotRoute;
import app.subscriptions.SubscriptionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.thymeleaf.context.Context;

class HotCatalogTest {
    @Test
    void preservesSettingsAndMountsAcrossRenameAndReload(@TempDir Path dir) {
        var path = dir.resolve("routes.json");
        var mapper = new ObjectMapper();
        var configs = new RouteConfigStore(path, mapper);
        String old = "/newsnow/baidu";
        String current = "/trending/baidu";
        var original = new RouteConfig(old, old, true, 600, 3600, 30, null, null, "热搜", true, "科技资讯");
        configs.save(original);
        configs.save(original.withPaths("/my-list", old));
        configs.renameSource(old, current);
        assertEquals(current, configs.canonicalPath(old));
        assertEquals(List.of(original.withPaths(current, current), original.withPaths("/my-list", current)),
                configs.list(List.of(current)));
        configs.save(configs.get(current).withEnabled(false));
        var reloaded = new RouteConfigStore(path, mapper);
        assertFalse(reloaded.get(old).enabled());
        assertEquals(current, reloaded.get("/my-list").sourcePath());
        assertEquals(original.withPaths(current, current).withEnabled(false), reloaded.get(current));
    }

    @Test
    void registersOneEntryPerPlatformAndDoesNotOfferExternalOnlySubscriptions() {
        var runtime = new AppRuntime(new ObjectMapper());
        var routes = runtime.routeRegistry().routes().stream()
                .filter(route -> route.handler() instanceof HotRoute).toList();
        assertEquals(42, routes.size());
        assertEquals(42, routes.stream().map(route -> route.path()).distinct().count());
        assertTrue(routes.stream().allMatch(route -> route.path().startsWith("/trending/")));
        assertEquals(5, routes.stream().filter(route -> ((HotRoute) route.handler()).externalOnly()).count());
        var subscriptions = new SubscriptionService(runtime, null, mock(FetchScheduler.class));
        String path = "/trending/coolapk";
        var source = subscriptions.source(path);
        assertEquals("external", source.status().kind());
        var context = new Context();
        context.setVariable("source", source);
        var page = Jsoup.parse(TestPages.engine().process("index/subscription-card", context));
        assertTrue(page.select(".subscription-start").isEmpty());
        assertEquals("/hot?source=coolapk", page.selectFirst(".subscription-read").attr("href"));
        assertThrows(IllegalArgumentException.class, () -> subscriptions.start(path, 60));
    }
}
