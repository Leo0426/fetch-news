package app.reader;

import app.store.ReadingState.FollowedTopic;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

public record SearchPageView(String query, List<SearchResultView> items, boolean hasMore, String error,
                             List<FollowedTopic> topics, boolean topicsAvailable, boolean newestFirst) {
    public SearchPageView {
        items = List.copyOf(items);
        topics = List.copyOf(topics);
    }

    public boolean followed() {
        return topics.stream().anyMatch(FollowedTopic::matchesQuery);
    }

    public String topicUrl(String topic) {
        return searchUrl(topic, true);
    }

    static String searchUrl(String query, boolean newestFirst) {
        return "/reader/search?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
                + (newestFirst ? "&sort=recent" : "");
    }
}
