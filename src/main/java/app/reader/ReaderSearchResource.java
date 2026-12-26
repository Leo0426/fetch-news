package app.reader;

import app.auth.CurrentUser;
import app.store.FeedStore;
import app.store.ReadingState.FollowedTopic;
import app.store.ReadingState.SavedFilter;
import app.store.SearchHit;
import app.store.SearchIndex.SourceCount;
import java.net.URI;
import java.sql.SQLException;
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
    private final ReaderTemplateRenderer templates;

    public ReaderSearchResource(FeedStore store, ReaderTemplateRenderer templates) {
        this.store = store;
        this.templates = templates;
    }

    @GetMapping
    public ResponseEntity<String> search(@RequestParam Map<String, String> params) {
        String query = trimQuery(params.getOrDefault("q", ""));
        if (!query.isEmpty() && !validQuery(query)) return error(400, query, QUERY_HINT);
        LibraryRequest request;
        try {
            request = LibraryRequest.parse(params);
        } catch (IllegalArgumentException e) {
            return error(400, query, e.getMessage());
        }
        if (store == null) return error(503, query, "文章库暂时不可用，请稍后重试。");
        List<FollowedTopic> topics = List.of();
        boolean topicsAvailable = false;
        long userId = CurrentUser.id();
        try {
            topics = store.reading().followedTopics(userId, topicQuery(query));
            topicsAvailable = true;
        } catch (SQLException e) {
            log.warn("followed topics unavailable: {}", e.getMessage());
        }
        List<SavedFilter> filters = null;
        try {
            filters = store.reading().savedFilters(userId);
        } catch (SQLException e) {
            log.warn("saved filters unavailable: {}", e.getMessage());
        }
        try {
            List<SourceCount> sources = store.searchIndex().sources(userId);
            request = request.through(sources.stream().mapToLong(SourceCount::lastId).max().orElse(0));
            long offset = (long) (request.number() - 1) * LIMIT;
            List<SearchHit> hits = query.isEmpty() && !request.active() ? List.of()
                    : store.searchIndex().library(userId, query, LIMIT + 1, offset, request.order(query),
                            request.filter());
            List<SearchResultView> items = SearchResultView.page(hits.stream().limit(LIMIT).toList(), query);
            var page = new SearchPageView(query, items, hits.size() > LIMIT, null, topics,
                    topicsAvailable, request, sources, filters);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(templates.searchPage(page));
        } catch (SQLException e) {
            log.warn("history search failed: {}", e.getMessage());
            return error(500, query, "搜索暂时失败，请稍后重试；已保存的文章仍保留在文章库中。");
        }
    }

    @PostMapping("/filters")
    public ResponseEntity<String> saveFilter(@RequestParam Map<String, String> params) {
        String query = trimQuery(params.getOrDefault("q", ""));
        if (!query.isEmpty() && !validQuery(query)) return error(400, query, QUERY_HINT);
        if (store == null) return error(503, query, "个人筛选暂时不可用。");
        String name = params.getOrDefault("name", "").strip();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 40
                || name.codePoints().anyMatch(Character::isISOControl)) {
            return error(400, query, "请填写 1–40 个字符的筛选名称。");
        }
        try {
            String action = params.getOrDefault("action", "save");
            if ("remove".equals(action)) {
                store.reading().deleteFilter(CurrentUser.id(), name);
                return ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create("/reader/search")).build();
            }
            if (!"save".equals(action)) return error(400, query, "请选择保存或移除筛选。");
            LibraryRequest request = LibraryRequest.parse(params);
            String criteria = request.criteria(query);
            if (criteria.length() > 8000) return error(400, query, "筛选条件过长，请简化后重试。");
            store.reading().saveFilter(CurrentUser.id(), name, criteria);
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .location(URI.create("/reader/search?" + criteria + "#saved-filters")).build();
        } catch (IllegalArgumentException invalid) {
            return error(400, query, invalid.getMessage());
        } catch (SQLException error) {
            return error(503, query, "个人筛选暂时无法保存，请稍后重试。");
        }
    }

    @PostMapping("/read")
    public ResponseEntity<String> markPageRead(@RequestParam List<Long> ids, @RequestParam String returnTo) {
        if (ids.isEmpty() || ids.size() > LIMIT || ids.stream().anyMatch(id -> id == null || id < 1)) {
            return error(400, "", "文章范围无效，请重新打开列表。");
        }
        if (store == null) return error(503, "", "文章库暂时不可用。");
        try {
            store.reading().markPageRead(CurrentUser.id(), ids);
            String target = ArticleNavigation.returnUrl(returnTo);
            if (!target.startsWith("/reader/search?")) target = "/reader/search";
            return ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create(target)).build();
        } catch (SQLException error) {
            return error(503, "", "本页已读状态暂时无法保存，请稍后重试。");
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
        var page = new SearchPageView(query, List.of(), false, message, List.of(), false,
                LibraryRequest.parse(Map.of()), List.of(), null);
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(templates.searchPage(page));
    }
}
