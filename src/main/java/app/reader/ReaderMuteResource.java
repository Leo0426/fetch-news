package app.reader;

import app.auth.CurrentUser;
import app.store.FeedStore;
import app.store.ReaderMutes;
import app.store.ReaderMutes.Rule;
import app.support.SourceLabels;
import java.net.URI;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(value = "/reader/mutes", produces = "text/html;charset=UTF-8")
public class ReaderMuteResource {
    private final FeedStore store;
    private final ReaderTemplateRenderer templates;

    public ReaderMuteResource(FeedStore store, ReaderTemplateRenderer templates) {
        this.store = store;
        this.templates = templates;
    }

    public record Page(List<Rule> rules, List<String> sources, String error, boolean available) {
        public String label(String source, Map<String, String> labels) {
            if (source.isEmpty()) return "全部来源";
            String name = labels.get(source);
            return (name == null ? SourceLabels.shortName(source) : name) + " · " + source;
        }

        public int limit() {
            return ReaderMutes.LIMIT;
        }
    }

    @GetMapping
    public ResponseEntity<String> manage() {
        return render(200, null);
    }

    @PostMapping
    public ResponseEntity<String> save(@RequestParam(defaultValue = "") String source,
                                       @RequestParam(defaultValue = "") String term,
                                       @RequestParam String action) {
        if (store == null) return unavailable();
        try {
            Rule rule = new Rule(source, term);
            switch (action) {
                case "add" -> store.mutes().add(CurrentUser.id(), rule);
                case "remove" -> store.mutes().remove(CurrentUser.id(), rule);
                default -> throw new IllegalArgumentException("请选择添加或移除规则。");
            }
            return ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create("/reader/mutes")).build();
        } catch (IllegalArgumentException e) {
            return render(400, e.getMessage());
        } catch (SQLException e) {
            return render(503, "规则未能保存，请稍后重试。");
        }
    }

    private ResponseEntity<String> render(int status, String error) {
        if (store == null) return unavailable();
        try {
            var page = new Page(store.mutes().rules(CurrentUser.id()), store.mutes().sources(), error, true);
            return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(templates.mutesPage(page));
        } catch (SQLException e) {
            return unavailable();
        }
    }

    private ResponseEntity<String> unavailable() {
        var page = new Page(List.of(), List.of(), "个人隐藏规则暂时无法加载，请稍后重试。", false);
        return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).body(templates.mutesPage(page));
    }
}
