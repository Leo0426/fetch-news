package app.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.core.FeedItem;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CoverBackfillTest {
    @TempDir
    Path directory;

    @Test
    void skipsScannedRowsOnReopenAndRescansWhenRulesChange() throws Exception {
        try (FeedStore store = open()) {
            store.saveItems("/feed", List.of(article(1), article(2).withImage("https://example.test/kept.jpg")));
            assertEquals(1, store.backfillNewCoverImages());
            clearImage(store, 1);
        }
        try (FeedStore store = open()) {
            store.saveItems("/feed", List.of(article(3)));
            assertEquals(1, store.backfillNewCoverImages());
            assertNull(store.loadItem(article(1).link()).image());
            assertEquals("https://example.test/kept.jpg", store.loadItem(article(2).link()).image());
            assertEquals("https://example.test/3.jpg", store.loadItem(article(3).link()).image());
            try (var s = store.conn.createStatement()) {
                s.executeUpdate("UPDATE cover_backfill_state SET version = 0");
            }
            assertEquals(1, store.backfillNewCoverImages());
            assertEquals("https://example.test/1.jpg", store.loadItem(article(1).link()).image());
            clearImage(store, 1);
            assertEquals(1, store.backfillCoverImages());
        }
    }

    @Test
    void advancesThroughUnusableImagesAndTrailingPlainTextWithoutRewritingProgress() throws Exception {
        try (FeedStore store = open()) {
            store.saveItems("/feed", IntStream.rangeClosed(1, 300)
                    .mapToObj(i -> new FeedItem("Pixel", article(i).link(),
                            "<img src='data:,'>", null, null, List.of()))
                    .toList());
            store.saveItems("/feed", List.of(article(301),
                    new FeedItem("Text", article(302).link(), "No cover", null, null, List.of())));
            assertEquals(1, store.backfillNewCoverImages());
            assertEquals(302, progress(store));
            try (var s = store.conn.createStatement()) {
                s.execute("""
                        CREATE TRIGGER reject_progress BEFORE INSERT ON cover_backfill_state
                        BEGIN SELECT RAISE(ABORT, 'unexpected checkpoint'); END
                        """);
            }
            assertEquals(0, store.backfillNewCoverImages());
        }
    }

    @Test
    void failedCheckpointRollsBackOnlyItsBatchAndCanResumeAfterReopening() throws Exception {
        try (FeedStore store = open()) {
            store.saveItems("/feed", IntStream.rangeClosed(1, 300).mapToObj(CoverBackfillTest::article).toList());
            try (var s = store.conn.createStatement()) {
                s.execute("""
                        CREATE TRIGGER fail_last_batch BEFORE INSERT ON cover_backfill_state
                        WHEN NEW.last_id = 300 BEGIN SELECT RAISE(ABORT, 'checkpoint unavailable'); END
                        """);
            }
            assertThrows(SQLException.class, store::backfillNewCoverImages);
            assertEquals(256, progress(store));
            assertEquals("https://example.test/256.jpg", store.loadItem(article(256).link()).image());
            assertNull(store.loadItem(article(257).link()).image());
            try (var s = store.conn.createStatement()) {
                s.execute("DROP TRIGGER fail_last_batch");
            }
        }
        try (FeedStore store = open()) {
            assertEquals(44, store.backfillNewCoverImages());
            assertEquals(300, progress(store));
            assertEquals("https://example.test/300.jpg", store.loadItem(article(300).link()).image());
        }
    }

    private FeedStore open() throws SQLException {
        return new FeedStore(directory.resolve("feed.db"), new ObjectMapper());
    }

    private static FeedItem article(int id) {
        return new FeedItem("Title", "https://example.test/" + id, "<img src='/" + id + ".jpg'>",
                null, null, List.of());
    }

    private static void clearImage(FeedStore store, int id) throws SQLException {
        try (var s = store.conn.prepareStatement("UPDATE feed_items SET image = NULL WHERE id = ?")) {
            s.setInt(1, id);
            s.executeUpdate();
        }
    }

    private static long progress(FeedStore store) throws SQLException {
        try (var s = store.conn.createStatement();
             var rs = s.executeQuery("SELECT last_id FROM cover_backfill_state")) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }
}
