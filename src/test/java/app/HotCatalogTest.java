package app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.core.RouteConfig;
import app.core.RouteConfigStore;
import app.core.Topic;
import app.routes.hot.HotRoute;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HotCatalogTest {
    @Test
    void preservesSettingsAndMountsAcrossRenameAndReload(@TempDir Path dir) {
        var path = dir.resolve("routes.json");
        var mapper = new ObjectMapper();
        var configs = new RouteConfigStore(path, mapper);
        String old = "/newsnow/baidu";
        String current = "/trending/baidu";
        var original = new RouteConfig(old, old, true, 600, 3600, 30, null, null, "热搜", "科技资讯");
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
    void onlyPublicBoardsAndTopicsAreRegistered() {
        var runtime = new AppRuntime(new ObjectMapper());
        var registry = runtime.routeRegistry();
        var boards = registry.routes().stream().filter(route -> route.handler() instanceof HotRoute).toList();
        assertEquals(31, boards.size());
        assertEquals(31, boards.stream().map(route -> route.path()).distinct().count());
        for (String id : List.of("hupu", "dongqiudi", "coolapk", "36kr-renqi", "producthunt",
                "xueqiu-hotstock", "tencent-hot", "zhihu", "weibo", "bilibili-hot-video", "bilibili-ranking")) {
            assertFalse(registry.paths().contains("/trending/" + id), id);
            assertEquals("/newsnow/" + id, runtime.routeConfigStore().canonicalPath("/newsnow/" + id));
        }
        assertTrue(registry.paths().containsAll(List.of("/producthunt/daily", "/trending/bilibili-hot-search",
                "/bilibili/user/video/:uid", "/36kr/newsflashes")));
        for (String path : registry.paths()) {
            assertFalse(path.startsWith("/x/") || path.startsWith("/twitter/")
                    || path.startsWith("/bilibili/followings/"), path);
        }
        for (String path : List.of("/smashing/articles", "/kff/health-news", "/stat/news", "/colossal/latest",
                "/aperture/articles", "/dezeen/latest", "/archdaily/latest", "/geekpark/news")) {
            assertFalse(registry.paths().contains(path), path);
        }
        assertFalse(Topic.labels().contains("健康医学"));
        assertFalse(Topic.labels().contains("设计艺术"));
    }
}
