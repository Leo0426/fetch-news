package app.store;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HexFormat;

/** Compact preview of the articles eligible for a confirmed source-wide read operation. */
public record SourceReadScope(long userId, String source, long through, long count, String fingerprint) {
    private static final String TARGETS = """
            FROM feed_items
            WHERE route_path = ? AND id <= ? AND %s
              AND EXISTS (SELECT 1 FROM users WHERE id = ?)
              AND NOT EXISTS (
                  SELECT 1 FROM read_items r WHERE r.user_id = ? AND r.item_link = feed_items.item_link
              )
              %s
            """.formatted(SearchIndex.READABLE.formatted("feed_items."), ReaderMutes.VISIBLE);

    private static void bind(PreparedStatement ps, int index, long userId, String source, long through)
            throws SQLException {
        ps.setString(index++, source);
        ps.setLong(index++, through);
        ps.setLong(index++, userId);
        ps.setLong(index++, userId);
        ps.setLong(index, userId);
    }

    static SourceReadScope preview(Connection conn, long userId, String source, long through) throws SQLException {
        if (source.isEmpty() || through < 1) throw new IllegalArgumentException("请先选择来源。");
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        long count = 0;
        // Reading in id order detects substitutions even if the total count stays the same.
        var id = ByteBuffer.allocate(Long.BYTES);
        try (PreparedStatement ps = conn.prepareStatement("SELECT id " + TARGETS + " ORDER BY id")) {
            bind(ps, 1, userId, source, through);
            try (ResultSet rows = ps.executeQuery()) {
                while (rows.next()) {
                    digest.update(id.putLong(0, rows.getLong(1)).array());
                    count++;
                }
            }
        }
        return new SourceReadScope(userId, source, through, count, HexFormat.of().formatHex(digest.digest()));
    }

    boolean apply(Connection conn) throws SQLException {
        if (count == 0 || !equals(preview(conn, userId, source, through))) return false;
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO read_items(user_id, item_link, read_at)
                SELECT ?, item_link, ?
                """ + TARGETS)) {
            ps.setLong(1, userId);
            ps.setString(2, Instant.now().toString());
            bind(ps, 3, userId, source, through);
            if (ps.executeUpdate() != count) throw new SQLException("Unexpected source read count");
            return true;
        }
    }
}
