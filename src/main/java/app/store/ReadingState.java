package app.store;

import app.auth.UserAccount;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Each reader's bookmarks, read marks and followed search topics.
 */
public final class ReadingState {
    private final FeedStore store;

    ReadingState(FeedStore store) {
        this.store = store;
    }

    static void createSchema(Statement s) throws SQLException {
        // Single-user installs kept bookmarks and read state without an owner; they belong to the admin.
        migrateToPerUserTable(s, "bookmarks", """
                CREATE TABLE bookmarks (
                    user_id       INTEGER NOT NULL,
                    item_link     TEXT NOT NULL,
                    title         TEXT,
                    route_path    TEXT,
                    bookmarked_at TEXT NOT NULL,
                    PRIMARY KEY (user_id, item_link)
                )""", "item_link, title, route_path, bookmarked_at");
        FeedSchema.addColumnIfMissing(s, "bookmarks", "tags", "TEXT");
        migrateToPerUserTable(s, "read_items", """
                CREATE TABLE read_items (
                    user_id   INTEGER NOT NULL,
                    item_link TEXT NOT NULL,
                    read_at   TEXT NOT NULL,
                    PRIMARY KEY (user_id, item_link)
                )""", "item_link, read_at");
        ReaderMutes.createSchema(s);
        s.execute("""
                CREATE TABLE IF NOT EXISTS followed_topics (
                    user_id INTEGER NOT NULL,
                    query TEXT NOT NULL COLLATE NOCASE,
                    PRIMARY KEY (user_id, query)
                )""");
        s.execute("""
                CREATE TABLE IF NOT EXISTS saved_filters (
                    user_id INTEGER NOT NULL,
                    name TEXT NOT NULL COLLATE NOCASE,
                    criteria TEXT NOT NULL,
                    PRIMARY KEY (user_id, name)
                ) WITHOUT ROWID
                """);
    }

    public record SavedFilter(String name, String criteria) {}

    public List<SavedFilter> savedFilters(long userId) throws SQLException {
        return store.read(conn -> {
            var filters = new ArrayList<SavedFilter>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT name, criteria FROM saved_filters WHERE user_id = ? ORDER BY name")) {
                ps.setLong(1, userId);
                try (ResultSet rows = ps.executeQuery()) {
                    while (rows.next()) filters.add(new SavedFilter(rows.getString(1), rows.getString(2)));
                }
            }
            return List.copyOf(filters);
        });
    }

    public void saveFilter(long userId, String name, String criteria) throws SQLException {
        synchronized (store) {
            try (PreparedStatement ps = store.conn.prepareStatement("""
                    INSERT INTO saved_filters (user_id, name, criteria)
                    SELECT id, ?, ? FROM users WHERE id = ?
                      AND (SELECT count(*) FROM saved_filters WHERE user_id = ?) < 30
                    ON CONFLICT DO NOTHING
                    """)) {
                ps.setString(1, name);
                ps.setString(2, criteria);
                ps.setLong(3, userId);
                ps.setLong(4, userId);
                if (ps.executeUpdate() == 0) {
                    throw new IllegalArgumentException("筛选名称已存在或已达 30 条上限，请换名或先移除旧筛选。");
                }
            }
        }
    }

    public void deleteFilter(long userId, String name) throws SQLException {
        synchronized (store) {
            try (PreparedStatement ps = store.conn.prepareStatement(
                    "DELETE FROM saved_filters WHERE user_id = ? AND name = ?")) {
                ps.setLong(1, userId);
                ps.setString(2, name);
                ps.executeUpdate();
            }
        }
    }

    public record FollowedTopic(String query, boolean matchesQuery) {}

    public List<FollowedTopic> followedTopics(long userId, String currentQuery) throws SQLException {
        return store.read(conn -> {
            List<FollowedTopic> topics = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT query, query = ? AS matches_query FROM followed_topics
                    WHERE user_id = ? ORDER BY query""")) {
                ps.setString(1, currentQuery);
                ps.setLong(2, userId);
                try (ResultSet rows = ps.executeQuery()) {
                    while (rows.next()) topics.add(new FollowedTopic(rows.getString(1), rows.getBoolean(2)));
                }
            }
            return topics;
        });
    }

    public void setTopicFollowed(long userId, String query, boolean followed) throws SQLException {
        String sql = followed ? """
                INSERT INTO followed_topics (query, user_id)
                SELECT ?, id FROM users WHERE id = ?
                ON CONFLICT(user_id, query) DO NOTHING
                """ : "DELETE FROM followed_topics WHERE query = ? AND user_id = ?";
        synchronized (store) {
            try (PreparedStatement ps = store.conn.prepareStatement(sql)) {
                ps.setString(1, query);
                ps.setLong(2, userId);
                ps.executeUpdate();
            }
        }
    }

    private static void migrateToPerUserTable(Statement s, String table, String createSql, String columns)
            throws SQLException {
        boolean exists = false;
        boolean hasUserId = false;
        try (ResultSet rs = s.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                exists = true;
                if ("user_id".equals(rs.getString("name"))) hasUserId = true;
            }
        }
        if (hasUserId) return;
        if (!exists) {
            s.execute(createSql);
            return;
        }
        s.execute("ALTER TABLE " + table + " RENAME TO " + table + "_single_user");
        s.execute(createSql);
        s.execute("INSERT INTO " + table + " (user_id, " + columns + ") SELECT " + UserAccount.OWNER_ID + ", "
                + columns + " FROM " + table + "_single_user");
        s.execute("DROP TABLE " + table + "_single_user");
    }

    public void saveBookmark(long userId, String link, String title, String routePath)
            throws SQLException {
        synchronized (store) {
            try (PreparedStatement ps = store.conn.prepareStatement("""
                    INSERT INTO bookmarks (user_id, item_link, title, route_path, bookmarked_at)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT(user_id, item_link) DO UPDATE
                        SET title = excluded.title, route_path = excluded.route_path
                    """)) {
                ps.setLong(1, userId);
                ps.setString(2, link);
                ps.setString(3, title);
                ps.setString(4, routePath);
                ps.setString(5, Instant.now().toString());
                ps.executeUpdate();
            }
        }
    }

    public boolean replaceBookmarkTags(long userId, String link, BookmarkTags tags) throws SQLException {
        synchronized (store) {
            try (PreparedStatement ps = store.conn.prepareStatement(
                    "UPDATE bookmarks SET tags = nullif(?, '') WHERE user_id = ? AND item_link = ?")) {
                ps.setString(1, tags.text());
                ps.setLong(2, userId);
                ps.setString(3, link);
                return ps.executeUpdate() == 1;
            }
        }
    }

    public void removeBookmark(long userId, String link) throws SQLException {
        synchronized (store) {
            try (PreparedStatement ps = store.conn.prepareStatement(
                    "DELETE FROM bookmarks WHERE user_id = ? AND item_link = ?")) {
                ps.setLong(1, userId);
                ps.setString(2, link);
                ps.executeUpdate();
            }
        }
    }

    public boolean isBookmarked(long userId, String link) throws SQLException {
        synchronized (store) {
            try (PreparedStatement ps = store.conn.prepareStatement(
                    "SELECT 1 FROM bookmarks WHERE user_id = ? AND item_link = ?")) {
                ps.setLong(1, userId);
                ps.setString(2, link);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        }
    }

    /** Returns all bookmarked item links for initialising client-side state. */
    public List<String> loadBookmarkLinks(long userId) throws SQLException {
        return store.read(conn -> {
            List<String> result = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT item_link FROM bookmarks WHERE user_id = ? ORDER BY bookmarked_at DESC")) {
                ps.setLong(1, userId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) result.add(rs.getString("item_link"));
                }
            }
            return result;
        });
    }

    public List<String> readBookmarkLinks(long userId) throws SQLException {
        return store.read(conn -> {
            var links = new ArrayList<String>();
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT b.item_link FROM bookmarks b
                    JOIN read_items r ON r.user_id = b.user_id AND r.item_link = b.item_link
                    WHERE b.user_id = ?
                    """)) {
                ps.setLong(1, userId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) links.add(rs.getString(1));
                }
            }
            return links;
        });
    }

    /** Returns full bookmark records newest first. */
    public List<BookmarkedItem> loadBookmarks(long userId) throws SQLException {
        return store.read(conn -> {
            List<BookmarkedItem> result = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT item_link, title, route_path, bookmarked_at, tags,
                           EXISTS (SELECT 1 FROM feed_items f WHERE f.item_link = bookmarks.item_link) AS local_article
                    FROM bookmarks WHERE user_id = ? ORDER BY bookmarked_at DESC
                    """)) {
                ps.setLong(1, userId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String ts = rs.getString("bookmarked_at");
                        result.add(new BookmarkedItem(
                                rs.getString("item_link"),
                                rs.getString("title"),
                                rs.getString("route_path"),
                                ts != null ? Instant.parse(ts) : null, rs.getBoolean("local_article"),
                                BookmarkTags.parse(rs.getString("tags"))));
                    }
                }
            }
            return result;
        });
    }


    /** Marks an item as read; does nothing if already marked. */
    public void markRead(long userId, String link) throws SQLException {
        synchronized (store) {
            try (PreparedStatement ps = store.conn.prepareStatement(
                    "INSERT OR IGNORE INTO read_items (user_id, item_link, read_at) VALUES (?, ?, ?)")) {
                ps.setLong(1, userId);
                ps.setString(2, link);
                ps.setString(3, Instant.now().toString());
                ps.executeUpdate();
            }
        }
    }

    /** Removes the read mark for an item. */
    public void unmarkRead(long userId, String link) throws SQLException {
        synchronized (store) {
            try (PreparedStatement ps = store.conn.prepareStatement(
                    "DELETE FROM read_items WHERE user_id = ? AND item_link = ?")) {
                ps.setLong(1, userId);
                ps.setString(2, link);
                ps.executeUpdate();
            }
        }
    }

    /** Returns true if the item has been marked as read. */
    public boolean isRead(long userId, String link) throws SQLException {
        synchronized (store) {
            try (PreparedStatement ps = store.conn.prepareStatement(
                    "SELECT 1 FROM read_items WHERE user_id = ? AND item_link = ?")) {
                ps.setLong(1, userId);
                ps.setString(2, link);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        }
    }

    /** Returns all read item links, newest first. */
    public List<String> loadReadLinks(long userId) throws SQLException {
        return store.read(conn -> {
            List<String> result = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT item_link FROM read_items WHERE user_id = ? ORDER BY read_at DESC")) {
                ps.setLong(1, userId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) result.add(rs.getString("item_link"));
                }
            }
            return result;
        });
    }

    public List<String> readLinksOnPage(long userId, Set<String> links) throws SQLException {
        return linksOnPage(userId, links, "read_items");
    }

    public List<String> bookmarkLinksOnPage(long userId, Set<String> links) throws SQLException {
        return linksOnPage(userId, links, "bookmarks");
    }

    private List<String> linksOnPage(long userId, Set<String> links, String table) throws SQLException {
        if (links.isEmpty()) return List.of();
        var page = List.copyOf(links);
        return store.read(conn -> {
            var result = new ArrayList<String>();
            for (int start = 0; start < page.size(); start += 500) {
                var batch = page.subList(start, Math.min(page.size(), start + 500));
                String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
                String sql = "SELECT item_link FROM " + table + " WHERE user_id = ? AND item_link IN ("
                        + placeholders + ")";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setLong(1, userId);
                    for (int i = 0; i < batch.size(); i++) ps.setString(i + 2, batch.get(i));
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) result.add(rs.getString(1));
                    }
                }
            }
            return List.copyOf(result);
        });
    }

    /** Marks all supplied links as read atomically. */
    public void markAllRead(long userId, List<String> links) throws SQLException {
        synchronized (store) {
            if (links.isEmpty()) return;
            String now = Instant.now().toString();
            String values = String.join(",", Collections.nCopies(links.size(), "(?, ?, ?)"));
            try (PreparedStatement ps = store.conn.prepareStatement(
                    "INSERT OR IGNORE INTO read_items (user_id, item_link, read_at) VALUES " + values)) {
                int index = 1;
                for (String link : links) {
                    ps.setLong(index++, userId);
                    ps.setString(index++, link);
                    ps.setString(index++, now);
                }
                ps.executeUpdate();
            }
        }
    }

    /** Mark only articles that were rendered, even if newer matches arrived after the page loaded. */
    public void markPageRead(long userId, List<Long> ids) throws SQLException {
        if (ids.isEmpty()) return;
        synchronized (store) {
            String values = String.join(",", Collections.nCopies(ids.size(), "?"));
            try (PreparedStatement ps = store.conn.prepareStatement("""
                    INSERT OR IGNORE INTO read_items (user_id, item_link, read_at)
                    SELECT ?, item_link, ? FROM feed_items WHERE id IN (%s)
                    """.formatted(values))) {
                ps.setLong(1, userId);
                ps.setString(2, Instant.now().toString());
                for (int i = 0; i < ids.size(); i++) ps.setLong(i + 3, ids.get(i));
                ps.executeUpdate();
            }
        }
    }

    /** Forgets personal reading data when the account is deleted. */
    void deleteAll(long userId) throws SQLException {
        synchronized (store) {
            for (String sql : List.of("DELETE FROM saved_filters WHERE user_id = ?",
                    "DELETE FROM bookmarks WHERE user_id = ?",
                    "DELETE FROM read_items WHERE user_id = ?",
                    "DELETE FROM reader_mutes WHERE user_id = ?",
                    "DELETE FROM followed_topics WHERE user_id = ?")) {
                try (PreparedStatement ps = store.conn.prepareStatement(sql)) {
                    ps.setLong(1, userId);
                    ps.executeUpdate();
                }
            }
        }
    }
}
