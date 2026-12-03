package app.reader;

import app.auth.CurrentUser;
import app.store.FeedStore;
import app.store.ReadingState.FollowedTopic;
import app.store.SearchHit;
import app.store.SearchIndex.Order;
import java.net.URI;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(value = "/reader/search", produces = "text/html;charset=UTF-8")
public class ReaderSearchResource {
    private static final Logger log = LoggerFactory.getLogger(ReaderSearchResource.class);
    private static final String QUERY_HINT = "请输入 2–200 个字符，多个关键词用空格分隔。";
    private static final int LIMIT = 100;
    private final FeedStore store;
    private final ReaderItems readerItems;
    private final ReaderTemplateRenderer templates;

    public ReaderSearchResource(FeedStore store, ReaderTemplateRenderer templates) {
        this.store = store;
        this.readerItems = store == null ? null : new ReaderItems(store);
        this.templates = templates;
    }

    @GetMapping
    public ResponseEntity<String> search(@RequestParam(defaultValue = "") String q,
                                         @RequestParam(defaultValue = "") String sort) {
        String query = trimQuery(q);
        boolean newestFirst = "recent".equals(sort);
        if (!query.isEmpty() && !validQuery(query)) return error(400, query, QUERY_HINT);
        if (store == null && !query.isEmpty()) return error(503, query, "文章库暂时不可用，请稍后重试。");
        List<FollowedTopic> topics = List.of();
        boolean topicsAvailable = false;
        long userId = CurrentUser.id();
        if (store != null) {
            try {
                topics = store.reading().followedTopics(userId, topicQuery(query));
                topicsAvailable = true;
            } catch (SQLException e) {
                log.warn("followed topics unavailable: {}", e.getMessage());
            }
        }
        try {
            List<SearchHit> hits = query.isEmpty() ? List.of()
                    : store.searchIndex().searchHits(query, LIMIT + 1, newestFirst ? Order.NEWEST : Order.RELEVANCE);
            List<SearchResultView> items = hits.isEmpty() ? List.of() : resultCards(hits, query, userId);
            var page = new SearchPageView(query, items, hits.size() > LIMIT, null, topics,
                    topicsAvailable, newestFirst);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(templates.searchPage(page));
        } catch (SQLException e) {
            log.warn("history search failed: {}", e.getMessage());
            return error(500, query, "搜索暂时失败，请稍后重试；已保存的文章仍保留在文章库中。");
        }
    }

    @PostMapping("/follow")
    public ResponseEntity<String> follow(@RequestParam String q, @RequestParam boolean followed) {
        String query = trimQuery(q);
        if (!validQuery(query)) return error(400, query, QUERY_HINT);
        if (store == null) return error(503, query, "关注话题暂时不可用，请稍后重试。");
        String topic = topicQuery(query);
        try {
            store.reading().setTopicFollowed(CurrentUser.id(), topic, followed);
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .location(URI.create(SearchPageView.searchUrl(topic, followed))).build();
        } catch (SQLException e) {
            log.warn("failed to update followed topic: {}", e.getMessage());
            return error(503, query, "话题关注状态暂时无法保存，请重新搜索后再试。");
        }
    }

    private List<SearchResultView> resultCards(List<SearchHit> hits, String query, long userId) throws SQLException {
        List<SearchHit> shown = hits.stream().limit(LIMIT).toList();
        Map<String, ReaderItem> cards = new HashMap<>();
        for (ReaderItem card : readerItems.load(shown.stream().map(SearchHit::item).toList(), userId).items()) {
            cards.put(card.link(), card);
        }
        return shown.stream().filter(hit -> cards.containsKey(hit.item().link()))
                .map(hit -> SearchResultView.from(cards.get(hit.item().link()), hit.description(), query)).toList();
    }

    private static String trimQuery(String q) {
        return q.replaceAll("(?U)^\\s+|\\s+$", "");
    }

    private static String topicQuery(String query) {
        return query.replaceAll("(?U)\\s+", " ");
    }

    private static boolean validQuery(String query) {
        int length = query.codePointCount(0, query.length());
        return length >= 2 && length <= 200;
    }

    private ResponseEntity<String> error(int status, String query, String message) {
        var page = new SearchPageView(query, List.of(), false, message, List.of(), false, false);
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(templates.searchPage(page));
    }
}
