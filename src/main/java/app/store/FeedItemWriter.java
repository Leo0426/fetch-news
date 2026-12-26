package app.store;

import app.core.FeedItem;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Writes an entire fetch under the owning FeedStore's lock. */
final class FeedItemWriter {
    private final FeedStore store;

    FeedItemWriter(FeedStore store) {
        this.store = store;
    }

    int saveItems(String routePath, List<FeedItem> items) throws SQLException {
        Map<String, FeedItem> unique = new LinkedHashMap<>();
        for (FeedItem item : items) {
            if (item.link() == null || item.link().isBlank()) continue;
            // Match sequential upserts: the last entry wins, but a missing image keeps the previous cover.
            unique.merge(item.link(), item, (previous, next) ->
                    next.image() == null ? next.withImage(previous.image()) : next);
        }
        if (unique.isEmpty()) return 0;
        return store.inTransaction(() -> upsertItems(routePath, unique));
    }

    private record BatchChanges(int inserted, Set<String> indexLinks) {}

    private BatchChanges compareItems(Map<String, FeedItem> batch) throws SQLException {
        Set<String> changed = new LinkedHashSet<>(batch.keySet());
        int existing = 0;
        String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
        try (PreparedStatement ps = store.conn.prepareStatement("""
                SELECT item_link, title, description FROM feed_items WHERE item_link IN (%s)
                """.formatted(placeholders))) {
            int index = 1;
            for (String link : batch.keySet()) ps.setString(index++, link);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    existing++;
                    FeedItem item = batch.get(rs.getString(1));
                    if (Objects.equals(item.title(), rs.getString(2))
                            && Objects.equals(item.description(), rs.getString(3))) {
                        changed.remove(item.link());
                    }
                }
            }
        }

        return new BatchChanges(batch.size() - existing, changed);
    }

    private int upsertItems(String routePath, Map<String, FeedItem> batch) throws SQLException {
        BatchChanges changes = compareItems(batch);
        String now = Instant.now().toString();
        saveArticles(routePath, batch.values(), now);
        saveSources(routePath, batch.keySet(), now);
        store.searchIndex().refreshSearchIndex(changes.indexLinks());
        return changes.inserted();
    }

    private void saveArticles(String routePath, Collection<FeedItem> items, String now) throws SQLException {
        try (PreparedStatement ps = store.conn.prepareStatement("""
                INSERT INTO feed_items
                    (route_path,item_link,title,description,author,pub_date,categories,first_seen_at,last_seen_at,image)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(item_link) DO UPDATE SET
                    title        = excluded.title,
                    description  = excluded.description,
                    author       = excluded.author,
                    pub_date     = excluded.pub_date,
                    categories   = excluded.categories,
                    last_seen_at = excluded.last_seen_at,
                    image        = coalesce(excluded.image, feed_items.image)
                """)) {
            for (FeedItem item : items) {
                ps.setString(1, routePath);
                ps.setString(2, item.link());
                ps.setString(3, item.title());
                ps.setString(4, item.description());
                ps.setString(5, item.author());
                ps.setString(6, item.pubDate() != null ? item.pubDate().toString() : null);
                ps.setString(7, toJson(item.categories()));
                ps.setString(8, now);
                ps.setString(9, now);
                ps.setString(10, item.image());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private void saveSources(String routePath, Set<String> links, String now) throws SQLException {
        try (PreparedStatement ps = store.conn.prepareStatement("""
                INSERT INTO feed_item_sources(item_link, route_path, first_seen_at, last_seen_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(item_link, route_path) DO UPDATE SET last_seen_at = excluded.last_seen_at
                """)) {
            for (String link : links) {
                ps.setString(1, link);
                ps.setString(2, routePath);
                ps.setString(3, now);
                ps.setString(4, now);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private String toJson(List<String> list) {
        if (list == null || list.isEmpty()) return "[]";
        try {
            return store.mapper.writeValueAsString(list);
        } catch (Exception e) {
            return "[]";
        }
    }
}
