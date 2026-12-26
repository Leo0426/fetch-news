package app.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.core.FeedItem;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FeedSourceMigrationTest {
    private static final FeedItem ITEM = new FeedItem("Story", "https://example.test/one", null, null, null, List.of());

    @TempDir
    Path tempDir;

    @Test
    void newStoreUsesOneTreeAndReopensWithoutAttemptingSourceInserts() throws Exception {
        Path db = tempDir.resolve("new.db");
        try (FeedStore store = open(db)) {
            store.saveItems("/first", List.of(ITEM));
            execute(db, """
                    CREATE TRIGGER reject_backfill BEFORE INSERT ON feed_item_sources
                    BEGIN SELECT RAISE(ABORT, 'unexpected source write'); END
                    """);
        }
        try (FeedStore store = open(db)) {
            assertEquals(1, compact(db));
            assertEquals(1, count(db, "SELECT COUNT(*) FROM feed_item_sources"));
            assertEquals(ITEM, store.loadItem(ITEM.link()));
        }
    }

    @Test
    void upgradePreservesSourceTimesAndBackfillsMissingOwnerOnlyOnce() throws Exception {
        Path db = tempDir.resolve("existing.db");
        seedRowidTable(db);
        try (FeedStore store = open(db)) {
            assertEquals(1, compact(db));
            assertEquals(3, count(db, "SELECT COUNT(*) FROM feed_item_sources"));
            assertEquals(1, count(db, """
                    SELECT COUNT(*) FROM feed_item_sources src JOIN feed_items fi USING (item_link, route_path)
                    WHERE src.first_seen_at = fi.first_seen_at AND src.last_seen_at = fi.last_seen_at
                    """));
            assertEquals(1, count(db, """
                    SELECT COUNT(*) FROM feed_item_sources WHERE route_path = '/other'
                      AND first_seen_at = '2025-01-01T00:00:00Z' AND last_seen_at = '2025-02-01T00:00:00Z'
                    """));
            assertEquals(0, store.saveItems("/other", List.of(ITEM)));
        }
        try (FeedStore ignored = open(db)) {
            assertEquals(3, count(db, "SELECT COUNT(*) FROM feed_item_sources"));
            assertEquals(1, count(db, """
                    SELECT COUNT(*) FROM feed_item_sources WHERE route_path = '/other'
                      AND first_seen_at = '2025-01-01T00:00:00Z' AND last_seen_at > '2025-02-01T00:00:00Z'
                    """));
        }
    }

    @Test
    void laterInitializationFailureRollsBackSourceUpgradeAndAllowsRetry() throws Exception {
        Path db = tempDir.resolve("rollback.db");
        seedRowidTable(db);
        execute(db, "UPDATE search_index_state SET version = 0", """
                CREATE TRIGGER fail_version BEFORE INSERT ON search_index_state
                BEGIN SELECT RAISE(ABORT, 'fail after migration'); END
                """);
        assertThrows(SQLException.class, () -> {
            try (FeedStore ignored = open(db)) {
            }
        });
        assertEquals(0, compact(db));
        assertEquals(2, count(db, "SELECT COUNT(*) FROM feed_item_sources"));
        execute(db, "DROP TRIGGER fail_version");
        try (FeedStore ignored = open(db)) {
            assertEquals(1, compact(db));
            assertEquals(3, count(db, "SELECT COUNT(*) FROM feed_item_sources"));
        }
    }

    private static void seedRowidTable(Path db) throws Exception {
        try (FeedStore store = open(db)) {
            store.saveItems("/first", List.of(ITEM));
        }
        execute(db, "DROP TABLE feed_item_sources", """
                CREATE TABLE feed_item_sources (
                    item_link TEXT NOT NULL, route_path TEXT NOT NULL,
                    first_seen_at TEXT NOT NULL, last_seen_at TEXT NOT NULL,
                    PRIMARY KEY(item_link, route_path)
                )
                """, """
                INSERT INTO feed_item_sources VALUES
                    ('https://example.test/one', '/other', '2025-01-01T00:00:00Z', '2025-02-01T00:00:00Z'),
                    ('https://example.test/absent', '/old', '2025-01-01T00:00:00Z', '2025-02-01T00:00:00Z')
                """);
    }

    private static FeedStore open(Path db) throws SQLException {
        return new FeedStore(db, new ObjectMapper());
    }

    private static void execute(Path db, String... sql) throws SQLException {
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + db);
             var statement = conn.createStatement()) {
            for (String query : sql) statement.execute(query);
        }
    }

    private static int compact(Path db) throws SQLException {
        return count(db, "SELECT wr FROM pragma_table_list WHERE name = 'feed_item_sources'");
    }

    private static int count(Path db, String sql) throws SQLException {
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + db);
             var statement = conn.createStatement();
             var rs = statement.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }
}
