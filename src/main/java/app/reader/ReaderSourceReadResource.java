package app.reader;

import app.auth.CurrentUser;
import app.store.FeedStore;
import app.store.SourceReadScope;
import app.support.SourceLabels;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.net.URI;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(value = "/reader/search/read-source", produces = "text/html;charset=UTF-8")
public class ReaderSourceReadResource {
    private final FeedStore store;
    private final ReaderTemplateRenderer templates;
    private final Cache<Key, Draft> previews = Caffeine.newBuilder()
            .maximumSize(256).expireAfterWrite(Duration.ofMinutes(5)).build();

    private record Key(long userId, String id) {}
    private record Draft(LibraryRequest request, SourceReadScope scope) {}

    public record Page(LibraryRequest request, String id, long count, String error) {
        public String back() {
            return request == null ? "/reader/search?state=unread"
                    : request.url("", request.number(), request.filter().throughId());
        }

        public String label(Map<String, String> labels) {
            String path = request.filter().source();
            String name = labels.get(path);
            return name == null ? SourceLabels.shortName(path) : name;
        }
    }

    public ReaderSourceReadResource(FeedStore store, ReaderTemplateRenderer templates) {
        this.store = store;
        this.templates = templates;
    }

    @GetMapping
    public ResponseEntity<String> preview(@RequestParam Map<String, String> params) {
        if (store == null) return error(503, null, "文章库暂时不可用。");
        try {
            var request = LibraryRequest.parse(params);
            if (!request.sourceUnread() || !params.getOrDefault("q", "").isBlank()) {
                return error(400, null, "请在未读列表中选择单个来源，清除其他筛选后再预览。");
            }
            long userId = CurrentUser.id();
            var filter = request.filter();
            var scope = store.reading().previewSourceRead(userId, filter.source(), filter.throughId());
            if (scope.count() == 0) return render(200, new Page(request, null, 0, null));
            String id = UUID.randomUUID().toString();
            previews.put(new Key(userId, id), new Draft(request, scope));
            return render(200, new Page(request, id, scope.count(), null));
        } catch (IllegalArgumentException invalid) {
            return error(400, null, invalid.getMessage());
        } catch (SQLException unavailable) {
            return error(503, null, "暂时无法核对阅读状态和隐藏规则，请稍后重试。");
        }
    }

    @PostMapping
    public ResponseEntity<String> confirm(@RequestParam String preview,
                                          @RequestParam(defaultValue = "") String confirm) {
        if (store == null) return error(503, null, "文章库暂时不可用。");
        long userId = CurrentUser.id();
        var key = new Key(userId, preview);
        boolean accepted = "yes".equals(confirm);
        var draft = accepted ? previews.asMap().remove(key) : previews.getIfPresent(key);
        if (draft == null) return error(410, null, "预览已失效，请返回未读列表重新选择来源。");
        if (!accepted) {
            return render(400, new Page(draft.request(), preview, draft.scope().count(), "请先确认操作范围。"));
        }
        try {
            if (!store.reading().markSourceRead(userId, draft.scope())) {
                return error(409, draft.request(), "文章范围已变化，本次未修改阅读状态。请重新预览。");
            }
            String url = draft.request().url("", 1, 0);
            return ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create(url)).build();
        } catch (SQLException unavailable) {
            return error(503, draft.request(), "暂时无法保存阅读状态，请重新预览后重试。");
        }
    }

    private ResponseEntity<String> error(int status, LibraryRequest request, String message) {
        return render(status, new Page(request, null, 0, message));
    }

    private ResponseEntity<String> render(int status, Page page) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(templates.sourceReadPage(page));
    }
}
