package app.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.core.FeedItem;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RetiredReportStorageTest {
    private static final List<String> TABLES = List.of("radar_runs", "radar_candidates", "radar_analyses",
            "radar_decisions", "radar_reports", "radar_jobs", "community_context");
    private final ObjectMapper mapper = new ObjectMapper();
    @TempDir Path directory;

    @Test
    void freshDatabaseHasNoReportObjects() throws Exception {
        try (var store = new FeedStore(directory.resolve("new.db"), mapper);
                var query = store.conn.createStatement();
                var rows = query.executeQuery("""
                        SELECT name FROM sqlite_schema
                        WHERE name GLOB 'radar_*' OR name IN ('community_context', 'idx_radar_queue')
                        """)) {
            assertFalse(rows.next());
        }
    }

    @Test
    void reopeningLeavesRetiredTablesAndSharedArticleDataIntact() throws Exception {
        Path db = directory.resolve("existing.db");
        String link = "https://example.test/saved";
        try (var store = new FeedStore(db, mapper); var sql = store.conn.createStatement()) {
            // Deliberately opaque columns catch accidental queue recovery or schema assumptions.
            for (String table : TABLES) {
                sql.execute("CREATE TABLE " + table + " (state TEXT)");
                sql.execute("INSERT INTO " + table + " VALUES ('queued')");
            }
            sql.execute("CREATE INDEX idx_radar_queue ON radar_runs(state)");
            store.saveItems("/news", List.of(new FeedItem("Saved", link, "Excerpt", null, null, List.of())));
            store.aiCache().saveExtract(link, "Body", "html");
            store.aiCache().saveSummary(link, "Summary", "model");
            store.reading().saveBookmark(1, link, "Saved", "/news");
            store.reading().markRead(1, link);
        }
        try (var store = new FeedStore(db, mapper); var sql = store.conn.createStatement()) {
            for (String table : TABLES) {
                try (var rows = sql.executeQuery("SELECT state FROM " + table)) {
                    assertTrue(rows.next(), table);
                    assertEquals("queued", rows.getString(1), table);
                    assertFalse(rows.next(), table);
                }
            }
            try (var rows = sql.executeQuery("SELECT 1 FROM sqlite_schema WHERE name = 'idx_radar_queue'")) {
                assertTrue(rows.next());
            }
            assertEquals("Body", store.aiCache().loadExtract(link));
            assertEquals("Summary", store.aiCache().loadSummary(link));
            assertTrue(store.reading().isRead(1, link));
            assertEquals(List.of(link), store.reading().loadBookmarkLinks(1));
        }
    }
}
