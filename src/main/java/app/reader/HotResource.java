package app.reader;

import app.AppRuntime;
import app.auth.CurrentUser;
import app.routes.hot.HotRoute;
import app.store.FeedStore;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HotResource {
    private final AppRuntime runtime;
    private final ReaderTemplateRenderer templates;
    private final FeedStore store;
    private final Map<String, HotRoute> routes = new LinkedHashMap<>();

    public HotResource(AppRuntime runtime, ReaderTemplateRenderer templates, FeedStore store) {
        this.runtime = runtime;
        this.templates = templates;
        this.store = store;
        for (var route : runtime.routeRegistry().routes()) {
            if (route.handler() instanceof HotRoute hot) routes.put(hot.id(), hot);
        }
    }

    record Source(String id, String title, String home, String category, boolean externalOnly) {}
    record Row(int rank, String title, String link, boolean bookmarked, String publishedAt) {}
    record Board(String id, String updatedAt, boolean stale, String error, List<Row> items) {}

    @GetMapping(value = "/hot", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> page() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(templates.hotPage());
    }

    @GetMapping("/hot/sources")
    public List<Source> sources() {
        return routes.values().stream().map(hot -> new Source(hot.id(), hot.title(), hot.home(),
                runtime.categoryOf("/trending/" + hot.id()), hot.externalOnly())).toList();
    }

    @GetMapping("/hot/boards/{id}")
    public ResponseEntity<Board> board(@PathVariable String id) {
        var hot = routes.get(id);
        if (hot == null) return ResponseEntity.notFound().build();
        var result = hot.board();
        if (store == null) return ResponseEntity.status(503).build();
        try {
            var page = result.items().stream().map(item -> item.link()).collect(Collectors.toSet());
            var links = Set.copyOf(store.reading().bookmarkLinksOnPage(CurrentUser.id(), page));
            List<Row> rows = new ArrayList<>();
            for (var item : result.items()) {
                rows.add(new Row(rows.size() + 1, item.title(), item.link(), links.contains(item.link()),
                        item.pubDate() == null ? "" : item.pubDate().toString()));
            }
            String updated = result.updatedAt() == null ? "" : result.updatedAt().toString();
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(new Board(id, updated, result.failure() != null && !rows.isEmpty(), result.error(), rows));
        } catch (SQLException e) {
            return ResponseEntity.status(503).build();
        }
    }

    @PutMapping(value = "/hot/bookmark", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<Map<String, Boolean>> bookmark(@RequestParam String source, @RequestParam String link,
                                                        @RequestParam boolean bookmarked) {
        var hot = routes.get(source);
        if (hot == null) return ResponseEntity.notFound().build();
        var item = hot.cachedItem(link);
        if (item == null) return ResponseEntity.status(409).build();
        if (store == null) return ResponseEntity.status(503).build();
        try {
            if (bookmarked) {
                store.reading().saveBookmark(CurrentUser.id(), item.link(), item.title(), "/trending/" + source);
            } else {
                store.reading().removeBookmark(CurrentUser.id(), item.link());
            }
            return ResponseEntity.ok(Map.of("bookmarked", bookmarked));
        } catch (SQLException e) {
            return ResponseEntity.status(503).build();
        }
    }
}
