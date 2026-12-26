package app.reader;

import app.store.ReadingState.FollowedTopic;
import app.store.ReadingState.SavedFilter;
import app.store.SearchIndex.Order;
import app.store.SearchIndex.SourceCount;
import app.support.SourceLabels;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

public record SearchPageView(String query, List<SearchResultView> items, boolean hasMore, String error,
                             List<FollowedTopic> topics, boolean topicsAvailable, LibraryRequest request,
                             List<SourceCount> sources, List<SavedFilter> savedFilters) {
    public SearchPageView {
        items = List.copyOf(items);
        topics = List.copyOf(topics);
        sources = List.copyOf(sources);
        if (savedFilters != null) savedFilters = List.copyOf(savedFilters);
    }

    public boolean active() {
        return !query.isEmpty() || request.active();
    }

    public boolean newestFirst() {
        return request.order(query) == Order.NEWEST;
    }

    public boolean followed() {
        return topics.stream().anyMatch(FollowedTopic::matchesQuery);
    }

    public String topicUrl(String topic) {
        return searchUrl(topic, true);
    }

    public long unreadCount() {
        return sources.stream().mapToLong(SourceCount::unread).sum();
    }

    public String sourceLabel(SourceCount source, Map<String, String> labels) {
        String path = source.path();
        String name = labels.get(path);
        if (name == null) name = SourceLabels.shortName(path) + "  " + path;
        return name + " · " + source.unread() + " 未读";
    }

    public String saveAction() {
        return "/reader/search/filters?" + request.criteria(query);
    }

    public boolean matches(SavedFilter filter) {
        return active() && filter.criteria().equals(request.criteria(query));
    }

    public String pageUrl(int number) {
        return request.url(query, number, request.filter().throughId());
    }

    public List<String> readLinks() {
        return items.stream().filter(SearchResultView::read).map(item -> item.article().link()).toList();
    }

    public List<String> savedLinks() {
        return items.stream().filter(SearchResultView::saved).map(item -> item.article().link()).toList();
    }

    static String searchUrl(String query, boolean newestFirst) {
        return "/reader/search?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
                + (newestFirst ? "&sort=recent" : "");
    }
}
