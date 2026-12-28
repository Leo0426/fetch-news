package app.subscriptions;

import app.store.FeedRefreshState;
import app.store.FeedStore;
import app.store.FetchStateStore.History;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

record SubscriptionHistory(Map<String, Integer> counts, Map<String, History> histories,
                           Map<FeedKey, FeedRefreshState> states, boolean unavailable) {
    record FeedKey(String path, String url) {}

    static SubscriptionHistory load(FeedStore store) {
        if (store == null) return new SubscriptionHistory(Map.of(), Map.of(), Map.of(), false);
        try {
            var states = new HashMap<FeedKey, FeedRefreshState>();
            for (var state : store.fetchState().loadFeedRefreshStates()) {
                states.put(new FeedKey(state.routePath(), state.feedUrl()), state);
            }
            return new SubscriptionHistory(store.items().articleCounts(), store.fetchState().histories(), states, false);
        } catch (SQLException error) {
            return new SubscriptionHistory(Map.of(), Map.of(), Map.of(), true);
        }
    }
}
