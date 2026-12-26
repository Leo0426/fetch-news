package app.store;

import app.support.FeedBody;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jsoup.Jsoup;

/**
 * Read-only article queries behind the reader, briefing, digests and admin item browsing.
 */
public final class ItemQueries {
    private final FeedStore store;
    private Map<String, String> previousPaths = Map.of();

    // A link keeps its first route forever. Read both keys without rewriting articles or touching mount aliases.
    public void setPreviousPaths(Map<String, String> paths) {
        synchronized (store) {
            previousPaths = Map.copyOf(paths);
        }
    }

    record PathFilter(String value, String previous, boolean pattern) {
        String predicate() {
            if (pattern) return "LIKE ?";
            return previous == null ? "= ?" : "IN (?, ?)";
        }

        int bind(PreparedStatement statement) throws SQLException {
            statement.setString(1, value);
            if (previous == null) return 2;
            statement.setString(2, previous);
            return 3;
        }
    }

    PathFilter filter(String path, boolean allowPattern) {
        String value = allowPattern ? path.replaceAll("/:[^/]+", "/%") : path;
        boolean pattern = !value.equals(path);
        return new PathFilter(value, pattern ? null : previousPaths.get(path), pattern);
    }

    ItemQueries(FeedStore store) {
        this.store = store;
    }

    /**
     * Returns items for {@code routePath} whose {@code first_seen_at} is at or after {@code since},
     * newest first. Used to identify items discovered in a single scheduled fetch.
     */
    public List<StoredItem> loadNewItemsSince(String routePath, Instant since) throws SQLException {
        synchronized (store) {
            try (PreparedStatement ps = store.conn.prepareStatement(FeedStore.selectItems("""
                    FROM feed_items
                    WHERE route_path = ? AND first_seen_at >= ?
                    """))) {
                ps.setString(1, routePath);
                ps.setString(2, firstSeenLowerBound(since));
                try (ResultSet rs = ps.executeQuery()) {
                    return readNewItemsSince(rs, since);
                }
            }
        }
    }

    /**
     * Returns items across multiple routes whose {@code first_seen_at} is at or after
     * {@code since}, newest first. Used for category-level digest messages.
     */
    public List<StoredItem> loadNewItemsSinceForRoutes(List<String> routePaths, Instant since)
            throws SQLException {
        synchronized (store) {
            if (routePaths.isEmpty()) return List.of();
            String placeholders = String.join(",", Collections.nCopies(routePaths.size(), "?"));
            try (PreparedStatement ps = store.conn.prepareStatement(FeedStore.selectItems("""
                    FROM feed_items
                    WHERE route_path IN (%s) AND first_seen_at >= ?
                    """.formatted(placeholders)))) {
                for (int i = 0; i < routePaths.size(); i++) ps.setString(i + 1, routePaths.get(i));
                ps.setString(routePaths.size() + 1, firstSeenLowerBound(since));
                try (ResultSet rs = ps.executeQuery()) {
                    return readNewItemsSince(rs, since);
                }
            }
        }
    }

    private static String firstSeenLowerBound(Instant since) {
        // Instant text has variable fractional precision, so SQL includes the entire boundary second.
        String second = since.truncatedTo(ChronoUnit.SECONDS).toString();
        return second.substring(0, second.length() - 1);
    }

    private static List<StoredItem> readNewItemsSince(ResultSet rs, Instant since) throws SQLException {
        List<StoredItem> result = new ArrayList<>();
        while (rs.next()) {
            StoredItem item = FeedStore.readStoredItem(rs);
            if (!item.firstSeenAt().isBefore(since)) result.add(item);
        }
        result.sort(Comparator.comparing(StoredItem::firstSeenAt).reversed());
        return result;
    }

    public record ReaderWindow(List<StoredItem> items, int ruleCount) {}

    public List<StoredItem> loadRecentItems(Duration window) throws SQLException {
        return recent(0, window).items();
    }

    public ReaderWindow recent(long userId, Duration window) throws SQLException {
        return readerWindow(userId, Instant.now().minus(window), null, 500);
    }

    public List<StoredItem> loadItemsForDate(LocalDate date) throws SQLException {
        return forDate(0, date).items();
    }

    public ReaderWindow forDate(long userId, LocalDate date) throws SQLException {
        ZoneId tz = ZoneId.systemDefault();
        return readerWindow(userId, date.atStartOfDay(tz).toInstant(),
                date.plusDays(1).atStartOfDay(tz).toInstant(), 1000);
    }

    private ReaderWindow readerWindow(long userId, Instant start, Instant end, int limit) throws SQLException {
        return store.read(conn -> {
            int count;
            try {
                count = userId == 0 ? 0 : ReaderMutes.count(conn, userId);
            } catch (SQLException unavailable) {
                // Keep the original reader available and signal that personal filtering was skipped.
                count = -1;
            }
            String mute = count <= 0 ? "" : """
                    AND NOT EXISTS (
                        SELECT 1 FROM reader_mutes m
                        WHERE m.user_id = ? AND (m.source = '' OR m.source = feed_items.route_path)
                          AND (m.term = '' OR instr(lower(feed_items.title), lower(m.term)) > 0)
                    )
                    """;
            String filter = end == null ? "" : "AND rtrim(first_seen_at, 'Z') < ?";
            List<StoredItem> items = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(FeedStore.selectItems("""
                    FROM feed_items
                    WHERE rtrim(first_seen_at, 'Z') >= ? %s
                    %s
                    ORDER BY rtrim(first_seen_at, 'Z') DESC, id DESC
                    LIMIT ?
                    """.formatted(filter, mute)))) {
                int index = 1;
                ps.setString(index++, boundary(start));
                if (end != null) ps.setString(index++, boundary(end));
                if (count > 0) ps.setLong(index++, userId);
                ps.setInt(index, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) items.add(FeedStore.readStoredItem(rs));
                }
            }
            return new ReaderWindow(items, count);
        });
    }

    // UTC text omits trailing fractions. Strip the suffix for exact midnight boundaries.
    private static String boundary(Instant instant) {
        String value = instant.toString();
        return value.substring(0, value.length() - 1);
    }

    /**
     * Returns the total number of stored items for a route.
     * Parameterized patterns like {@code /hn/:feed} are matched via SQL LIKE.
     */
    public int countItems(String routePath) throws SQLException {
        synchronized (store) {
            PathFilter paths = filter(routePath, true);
            String sql = "SELECT COUNT(*) FROM feed_items WHERE route_path " + paths.predicate();
            try (PreparedStatement ps = store.conn.prepareStatement(sql)) {
                paths.bind(ps);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
        }
    }

    /**
     * Returns a page of stored items for a route, newest first.
     * Parameterized patterns like {@code /hn/:feed} are matched via SQL LIKE.
     */
    public List<StoredItem> browseItems(String routePath, int offset, int limit) throws SQLException {
        synchronized (store) {
            PathFilter paths = filter(routePath, true);
            String sql = FeedStore.selectItems("FROM feed_items WHERE route_path " + paths.predicate()
                    + " ORDER BY first_seen_at DESC LIMIT ? OFFSET ?");
            List<StoredItem> result = new ArrayList<>();
            try (PreparedStatement ps = store.conn.prepareStatement(sql)) {
                int next = paths.bind(ps);
                ps.setInt(next, limit);
                ps.setInt(next + 1, offset);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) result.add(FeedStore.readStoredItem(rs));
                }
            }
            return result;
        }
    }

    /**
     * Returns plain-text description excerpts for links whose source description is at least
     * {@link #EXCERPT_MIN_LENGTH} characters — long enough to read without an AI summary.
     */
    public Map<String, String> loadExcerpts(List<String> links) throws SQLException {
        return loadDescriptionTexts(links, FeedStore.EXCERPT_MIN_LENGTH, FeedStore.EXCERPT_MAX_LENGTH);
    }

    /** Returns plain-text descriptions of at least {@code minLength} code points, cut to {@code maxLength}. */
    public Map<String, String> loadDescriptionTexts(List<String> links, int minLength,
                                                                          int maxLength) throws SQLException {
        return store.read(conn -> {
            Map<String, String> result = new HashMap<>();
            if (links.isEmpty()) return result;
            String placeholders = String.join(",", Collections.nCopies(links.size(), "?"));
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT item_link, description FROM feed_items WHERE item_link IN (" + placeholders + ")"
                            + " AND length(description) >= " + minLength)) {
                for (int i = 0; i < links.size(); i++) ps.setString(i + 1, links.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String link = rs.getString("item_link");
                        String text = Jsoup.parse(FeedBody.forReading(rs.getString("description"), link)).text();
                        int length = text.codePointCount(0, text.length());
                        if (length < Math.max(minLength, 1)) continue;
                        result.put(link,
                                text.substring(0, text.offsetByCodePoints(0, Math.min(maxLength, length))));
                    }
                }
            }
            return result;
        });
    }
}
