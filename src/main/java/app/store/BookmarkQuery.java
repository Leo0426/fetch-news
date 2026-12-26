package app.store;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

public record BookmarkQuery(String state, String tag, int page, long through) {
    private static final int SIZE = 100;
    private static final String READ = """
            EXISTS (SELECT 1 FROM read_items r WHERE r.user_id = b.user_id AND r.item_link = b.item_link)
            """;

    public BookmarkQuery {
        if (!"read".equals(state) && !"unread".equals(state)) state = "all";
        if (tag.codePointCount(0, tag.length()) > 24 || tag.codePoints().anyMatch(Character::isISOControl)) tag = "";
        page = Math.max(page, 1);
        through = Math.max(through, 0);
    }

    public boolean active() {
        return !state.equals("all") || !tag.isEmpty();
    }

    public record Result(BookmarkQuery filter, List<BookmarkedItem> items, List<String> tags, long total) {
        public long pages() {
            return Math.max(1, Math.ceilDiv(total, SIZE));
        }
    }

    public Result empty() {
        return new Result(new BookmarkQuery(state, tag, 1, through), List.of(),
                tag.isEmpty() ? List.of() : List.of(tag), 0);
    }

    Result run(Connection conn, long userId) throws SQLException {
        Catalog catalog = catalog(conn, userId);
        String where = "b.user_id = ? AND b.rowid <= ?";
        if (!tag.isEmpty()) where += " AND b.tags IN (SELECT value FROM json_each(?))";
        if (state.equals("unread")) where += " AND NOT " + READ;
        if (state.equals("read")) where += " AND " + READ;
        long total;
        try (PreparedStatement ps = conn.prepareStatement("SELECT count(*) FROM bookmarks b WHERE " + where)) {
            catalog.bind(ps, userId);
            try (ResultSet rs = ps.executeQuery()) {
                total = rs.next() ? rs.getLong(1) : 0;
            }
        }
        int number = (int) Math.min(page, Math.max(1, Math.ceilDiv(total, SIZE)));
        var filter = new BookmarkQuery(state, tag, number, catalog.through());
        if (total == 0) return new Result(filter, List.of(), catalog.tags(), 0);
        // Sort only the candidate ids. Resolve article availability for the current page.
        String sql = """
                SELECT item_link, title, route_path, bookmarked_at, tags,
                       EXISTS (SELECT 1 FROM feed_items f WHERE f.item_link = bookmarks.item_link) AS local_article
                FROM bookmarks WHERE rowid IN (
                    SELECT b.rowid FROM bookmarks b WHERE %s
                    ORDER BY rtrim(b.bookmarked_at, 'Z') DESC, b.rowid DESC LIMIT ? OFFSET ?
                )
                ORDER BY rtrim(bookmarked_at, 'Z') DESC, rowid DESC
                """.formatted(where);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int index = catalog.bind(ps, userId);
            ps.setInt(index++, SIZE);
            ps.setLong(index, (number - 1L) * SIZE);
            return new Result(filter, items(ps), catalog.tags(), total);
        }
    }

    private record Catalog(List<String> tags, String matches, long through) {
        int bind(PreparedStatement ps, long userId) throws SQLException {
            ps.setLong(1, userId);
            ps.setLong(2, through);
            if (matches == null) return 3;
            ps.setString(3, matches);
            return 4;
        }
    }

    private Catalog catalog(Connection conn, long userId) throws SQLException {
        var labels = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        var matches = JsonNodeFactory.instance.arrayNode();
        long last = 0;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT tags, max(rowid) FROM bookmarks WHERE user_id = ? AND rowid <= ? GROUP BY tags
                """)) {
            ps.setLong(1, userId);
            ps.setLong(2, through > 0 ? through : Long.MAX_VALUE);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    last = Math.max(last, rs.getLong(2));
                    String raw = rs.getString(1);
                    if (raw == null) continue;
                    BookmarkTags tags = BookmarkTags.parse(raw);
                    labels.addAll(tags.values());
                    // SQLite NOCASE folds ASCII only. Match distinct tag sets once using Java's Unicode rules.
                    if (!tag.isEmpty() && tags.contains(tag)) matches.add(raw);
                }
            }
        }
        if (!tag.isEmpty()) labels.add(tag);
        return new Catalog(List.copyOf(labels), tag.isEmpty() ? null : matches.toString(), last);
    }

    static List<BookmarkedItem> items(PreparedStatement ps) throws SQLException {
        var result = new ArrayList<BookmarkedItem>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String ts = rs.getString("bookmarked_at");
                result.add(new BookmarkedItem(rs.getString("item_link"), rs.getString("title"),
                        rs.getString("route_path"), ts == null ? null : Instant.parse(ts),
                        rs.getBoolean("local_article"), BookmarkTags.parse(rs.getString("tags"))));
            }
        }
        return List.copyOf(result);
    }
}
