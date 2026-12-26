package app.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.TestPages;
import app.auth.CurrentUser;
import app.auth.Role;
import app.auth.UserAccount;
import app.core.FeedItem;
import app.core.RouteConfigStore;
import app.store.FeedStore;
import app.store.ReaderMutes.Rule;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class SourceReadTest {
    private static final String PATH = "/reader/search/read-source";
    private static final UserAccount OWNER = UserAccount.owner();
    @TempDir Path directory;
    private FeedStore store;
    private MockMvc mvc;
    private UserAccount member;
    private Path file;

    @BeforeEach
    void setUp() throws Exception {
        file = directory.resolve("feed.db");
        var mapper = new ObjectMapper();
        store = new FeedStore(file, mapper);
        member = store.accounts().createUser("reader", Role.MEMBER, null, "member-feed-key");
        store.saveItems("/news", List.of(item(1), item(2), item(3), item(4), item(5)));
        store.saveItems("/other", List.of(item(6)));
        store.reading().saveBookmark(member.id(), link(2), "Saved", "/news");
        store.reading().markRead(member.id(), link(3));
        store.mutes().add(member.id(), new Rule("/news", "story 4"));
        store.mutes().add(member.id(), new Rule("", "Story 5"));
        var runtime = TestPages.runtime(new RouteConfigStore(directory.resolve("routes.json"), mapper));
        var renderer = new ReaderTemplateRenderer(TestPages.engine(), runtime);
        mvc = MockMvcBuilders.standaloneSetup(new ReaderSourceReadResource(store, renderer)).build();
    }

    @AfterEach
    void close() throws Exception {
        store.close();
    }

    @Test
    void confirmsOnlyTheCurrentReadersPreviewAndKeepsLaterAndHiddenItemsUnread() throws Exception {
        String originalTime = readAt(3);
        Document preview = preview();
        String id = preview.select("input[name=preview]").val();
        assertFalse(id.isBlank());
        assertEquals("2", preview.select(".source-read-count").text());
        assertEquals(1, preview.select("input[name=confirm][required]").size());
        assertEquals("/reader/search?state=unread&source=%2Fnews&sort=oldest&through=6&page=2",
                preview.select(".reader-empty-action").attr("href"));
        assertFalse(preview.text().contains(link(1)));
        assertEquals(List.of(link(3)), store.reading().loadReadLinks(member.id()));
        mvc.perform(confirm(OWNER, id)).andExpect(status().isGone());
        mvc.perform(post(PATH).param("preview", id).requestAttr(CurrentUser.ATTRIBUTE, member))
                .andExpect(status().isBadRequest());
        assertEquals(List.of(link(3)), store.reading().loadReadLinks(member.id()));
        store.saveItems("/news", List.of(item(7)));
        mvc.perform(confirm(member, id).param("source", "/other").param("through", "7"))
                .andExpect(status().isSeeOther())
                .andExpect(redirectedUrl("/reader/search?state=unread&source=%2Fnews&sort=oldest"));
        mvc.perform(confirm(member, id)).andExpect(status().isGone());
        for (int i = 1; i <= 7; i++) {
            assertEquals(i < 4, store.reading().isRead(member.id(), link(i)));
            assertFalse(store.reading().isRead(OWNER.id(), link(i)));
        }
        assertEquals(originalTime, readAt(3));
        assertTrue(store.reading().isBookmarked(member.id(), link(2)));
        assertTrue(preview().select("form").isEmpty());
    }

    @Test
    void equalCountsWithDifferentTargetsRequireFreshConfirmation() throws Exception {
        String id = preview().select("[name=preview]").val();
        store.reading().markRead(member.id(), link(1));
        store.reading().unmarkRead(member.id(), link(3));
        var conflict = mvc.perform(confirm(member, id)).andExpect(status().isConflict())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(conflict.contains("重新预览"));
        assertEquals(List.of(link(1)), store.reading().loadReadLinks(member.id()));
        assertEquals("2", preview().select(".source-read-count").text());
        for (String key : List.of("q", "saved", "from", "to")) {
            mvc.perform(request().param(key, switch (key) {
                case "q" -> "News";
                case "saved" -> "1";
                default -> "2025-02-10";
            })).andExpect(status().isBadRequest());
        }
        mvc.perform(get(PATH).requestAttr(CurrentUser.ATTRIBUTE, member)).andExpect(status().isBadRequest());
        mvc.perform(confirm(member, "expired")).andExpect(status().isGone());
    }

    @Test
    void aFailedWriteRollsBackAndMissingHidingRulesBlockTheAction() throws Exception {
        String id = preview().select("[name=preview]").val();
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + file);
             var sql = conn.createStatement()) {
            sql.execute("""
                    CREATE TRIGGER abort_source_read AFTER INSERT ON read_items
                    WHEN (SELECT COUNT(*) FROM read_items) >= 3
                    BEGIN SELECT RAISE(FAIL, 'write failed'); END
                    """);
            mvc.perform(confirm(member, id)).andExpect(status().isServiceUnavailable());
            assertEquals(List.of(link(3)), store.reading().loadReadLinks(member.id()));
            sql.execute("DROP TRIGGER abort_source_read");
            sql.execute("ALTER TABLE reader_mutes RENAME TO unavailable_mutes");
            mvc.perform(request()).andExpect(status().isServiceUnavailable());
            assertEquals(List.of(link(3)), store.reading().loadReadLinks(member.id()));
        }
    }

    private String readAt(int i) throws Exception {
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + file);
             var ps = conn.prepareStatement("SELECT read_at FROM read_items WHERE user_id = ? AND item_link = ?")) {
            ps.setLong(1, member.id());
            ps.setString(2, link(i));
            try (var rows = ps.executeQuery()) {
                assertTrue(rows.next());
                return rows.getString(1);
            }
        }
    }

    private MockHttpServletRequestBuilder request() {
        return get(PATH).param("state", "unread").param("source", "/news").param("through", "6")
                .param("sort", "oldest").param("page", "2").requestAttr(CurrentUser.ATTRIBUTE, member);
    }

    private Document preview() throws Exception {
        var response = mvc.perform(request()).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse();
        return Jsoup.parse(response.getContentAsString(StandardCharsets.UTF_8));
    }

    private static MockHttpServletRequestBuilder confirm(UserAccount account, String id) {
        return post(PATH).param("preview", id).param("confirm", "yes").requestAttr(CurrentUser.ATTRIBUTE, account);
    }

    private static FeedItem item(int i) {
        return new FeedItem("Story " + i, link(i), "Article", null, null, List.of());
    }

    private static String link(int i) {
        return "https://example.test/" + i;
    }
}
