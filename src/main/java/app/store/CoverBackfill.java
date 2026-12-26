package app.store;

import app.support.CoverImages;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

/** Runs under the store lock. Each checkpoint commits with the covers it describes. */
final class CoverBackfill {
    // Bump when new extraction rules should apply to previously scanned descriptions.
    private static final int VERSION = 1;
    private static final int BATCH_SIZE = 256;
    private final FeedStore store;

    CoverBackfill(FeedStore store) {
        this.store = store;
    }

    int run(boolean rescan) throws SQLException {
        long end;
        try (var s = store.conn.createStatement();
             ResultSet rs = s.executeQuery("SELECT MAX(id) FROM feed_items")) {
            end = rs.next() ? rs.getLong(1) : 0;
        }
        long cursor = rescan ? 0 : checkpoint();
        if (cursor > end) cursor = 0;
        int updated = 0;
        while (cursor < end) {
            long after = cursor;
            Batch batch = store.inTransaction(() -> process(after, end));
            cursor = batch.lastId();
            updated += batch.updated();
        }
        return updated;
    }

    private long checkpoint() throws SQLException {
        try (PreparedStatement ps = store.conn.prepareStatement(
                "SELECT last_id FROM cover_backfill_state WHERE id = 1 AND version = ?")) {
            ps.setInt(1, VERSION);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    private record Batch(long lastId, int updated) {}

    private Batch process(long after, long end) throws SQLException {
        Map<Long, String> covers = new LinkedHashMap<>();
        int candidates = 0;
        long lastId = after;
        try (PreparedStatement ps = store.conn.prepareStatement("""
                SELECT id, item_link, description FROM feed_items
                WHERE id > ? AND id <= ? AND (image IS NULL OR trim(image) = '')
                  AND (description LIKE '%<img%' OR description LIKE '%<picture%' OR description LIKE '%poster%')
                ORDER BY id LIMIT ?
                """)) {
            ps.setLong(1, after);
            ps.setLong(2, end);
            ps.setInt(3, BATCH_SIZE);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    candidates++;
                    lastId = rs.getLong("id");
                    String cover = CoverImages.firstInHtml(rs.getString("description"), rs.getString("item_link"));
                    if (cover != null) covers.put(lastId, cover);
                }
            }
        }
        // A short page exhausted the range, including any trailing articles without candidate images.
        if (candidates < BATCH_SIZE) lastId = end;
        if (!covers.isEmpty()) saveCovers(covers);
        try (PreparedStatement ps = store.conn.prepareStatement("""
                INSERT INTO cover_backfill_state (id, version, last_id) VALUES (1, ?, ?)
                ON CONFLICT(id) DO UPDATE SET version = excluded.version, last_id = excluded.last_id
                """)) {
            ps.setInt(1, VERSION);
            ps.setLong(2, lastId);
            ps.executeUpdate();
        }
        return new Batch(lastId, covers.size());
    }

    private void saveCovers(Map<Long, String> covers) throws SQLException {
        try (PreparedStatement ps = store.conn.prepareStatement(
                "UPDATE feed_items SET image = ? WHERE id = ? AND (image IS NULL OR trim(image) = '')")) {
            for (var cover : covers.entrySet()) {
                ps.setString(1, cover.getValue());
                ps.setLong(2, cover.getKey());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }
}
