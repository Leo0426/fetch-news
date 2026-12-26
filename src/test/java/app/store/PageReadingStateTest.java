package app.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.auth.Role;
import app.auth.UserAccount;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PageReadingStateTest {
    @TempDir
    Path directory;

    @Test
    void limitsBothKindsOfStateToCurrentAccountAndHandlesMultipleBatches() throws Exception {
        try (var store = new FeedStore(directory.resolve("feed.db"), new ObjectMapper())) {
            var state = store.reading();
            long owner = UserAccount.OWNER_ID;
            long other = store.accounts().createUser("other", Role.MEMBER, null, "member-feed-key").id();
            List<String> history = IntStream.range(0, 1050).mapToObj(i -> "https://news.test/" + i).toList();
            state.markAllRead(owner, history);
            state.markRead(other, "another link");
            state.saveBookmark(other, history.get(3), "Other", "/source");
            state.saveBookmark(owner, history.get(1049), "Outside", "/source");
            state.saveBookmark(owner, history.get(1), "Inside", "/source");
            var page = new HashSet<>(history.subList(0, 1010));
            page.add(history.get(1));
            page.add("another link");
            page.add("a 'quoted' link");
            List<String> read = state.readLinksOnPage(owner, page);
            assertEquals(1010, read.size());
            assertEquals(Set.copyOf(history.subList(0, 1010)), Set.copyOf(read));
            assertEquals(List.of("another link"), state.readLinksOnPage(other, page));
            assertEquals(List.of(history.get(1)), state.bookmarkLinksOnPage(owner, page));
            assertEquals(List.of(history.get(3)), state.bookmarkLinksOnPage(other, page));
        }
    }

    @Test
    void emptyPagesDoNotQueryMissingTablesAndOneFailureDoesNotDisableTheOtherKindOfState() throws Exception {
        try (var store = new FeedStore(directory.resolve("feed.db"), new ObjectMapper())) {
            long user = UserAccount.OWNER_ID;
            var state = store.reading();
            state.saveBookmark(user, "link", "Title", "/source");
            synchronized (store) {
                try (var statement = store.conn.createStatement()) {
                    statement.execute("ALTER TABLE read_items RENAME TO unavailable_reads");
                }
            }
            assertTrue(state.readLinksOnPage(user, Set.of()).isEmpty());
            assertThrows(SQLException.class, () -> state.readLinksOnPage(user, Set.of("link")));
            assertEquals(List.of("link"), state.bookmarkLinksOnPage(user, Set.of("link")));
            assertTrue(state.bookmarkLinksOnPage(user, Set.of("unknown")).isEmpty());
        }
    }
}
