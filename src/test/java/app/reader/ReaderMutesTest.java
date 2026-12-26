package app.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.TestPages;
import app.auth.CurrentUser;
import app.auth.Role;
import app.auth.UserAccount;
import app.core.FeedItem;
import app.core.RouteConfigStore;
import app.store.FeedStore;
import app.store.ReaderMutes;
import app.store.ReaderMutes.Rule;
import app.store.StoredItem;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.stream.IntStream;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class ReaderMutesTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private static final UserAccount OWNER = UserAccount.owner();
    @TempDir
    Path directory;

    @Test
    void sourceScopedTitleRulesArePersonalAndReversibleAfterRestart() throws Exception {
        Path db = directory.resolve("mutes.db");
        UserAccount member;
        try (var store = new FeedStore(db, mapper)) {
            var mvc = mvc(store);
            member = store.accounts().createUser("reader", Role.MEMBER, null, "member-feed-key");
            store.saveItems("/a", List.of(item("今日优惠", 1), item("普通文章", 2)));
            store.saveItems("/b", List.of(item("优惠快讯", 3)));
            store.reading().saveBookmark(member.id(), link(1), "今日优惠", "/a");
            mvc.perform(change(member, "add", "/a", " 优惠 ")).andExpect(status().isSeeOther());
            mvc.perform(change(OWNER, "remove", "/a", "优惠")).andExpect(status().isSeeOther());
        }
        try (var store = new FeedStore(db, mapper)) {
            var mvc = mvc(store);
            assertEquals(List.of(new Rule("/a", "优惠")), store.mutes().rules(member.id()));
            assertTrue(page(mvc, member, "/reader/mutes").select(".mute-rules").text().contains("优惠"));
            for (String url : List.of("/reader", "/reader/briefing")) {
                var filtered = page(mvc, member, url);
                assertFalse(filtered.text().contains("今日优惠"));
                assertTrue(filtered.text().contains("优惠快讯"));
                assertTrue(filtered.select(".mute-link").text().contains("1 条生效中"));
                assertTrue(page(mvc, OWNER, url).text().contains("今日优惠"));
            }
            assertEquals(2, store.searchIndex().search("优惠", 10).size());
            assertFalse(store.reading().isRead(member.id(), link(1)));
            assertTrue(store.reading().isBookmarked(member.id(), link(1)));
            assertEquals("今日优惠", store.loadArticle(member.id(), link(1)).item().title());
            mvc.perform(change(member, "remove", "/a", "优惠")).andExpect(status().isSeeOther());
            assertTrue(page(mvc, member, "/reader").text().contains("今日优惠"));
            mvc.perform(change(member, "add", "/b", "")).andExpect(status().isSeeOther());
            assertFalse(page(mvc, member, "/reader").text().contains("优惠快讯"));
            store.accounts().deleteUser(member.id());
            assertTrue(store.mutes().rules(member.id()).isEmpty());
        }
    }

    @Test
    void filtersBeforeBothLimitsAndTreatsSqlWildcardsAsLiteralText() throws Exception {
        try (var store = new FeedStore(directory.resolve("mutes.db"), mapper)) {
            store.saveItems("/articles", List.of(item("Sale 50 percent", 1), item("Sale 50%", 2)));
            store.saveItems("/ads", IntStream.range(3, 1005).mapToObj(i -> item("Sale 50%_off", i)).toList());
            store.mutes().add(OWNER.id(), new Rule("", "SALE 50%_"));
            Duration day = Duration.ofDays(1);
            var today = store.items().loadRecentItems(day).getFirst().firstSeenAt();
            var date = LocalDate.ofInstant(today, ZoneId.systemDefault());
            assertEquals(500, store.items().loadRecentItems(day).size());
            assertEquals(1000, store.items().loadItemsForDate(date).size());
            assertEquals(List.of(link(2), link(1)),
                    store.items().recent(OWNER.id(), day).items().stream().map(StoredItem::link).toList());
            assertEquals(2, store.items().forDate(OWNER.id(), date).items().size());
        }
    }

    @Test
    void rejectsEmptyDuplicateUnknownAndOverQuotaRulesAndRecoversFromMissingTable() throws Exception {
        Path db = directory.resolve("mutes.db");
        try (var store = new FeedStore(db, mapper)) {
            var mvc = mvc(store);
            store.saveItems("/test", List.of(item("Sale", 1)));
            for (String invalid : List.of(" ", "x".repeat(81), "x\ny")) {
                mvc.perform(change(OWNER, "add", "", invalid)).andExpect(status().isBadRequest());
            }
            mvc.perform(change(OWNER, "add", "/unknown", "")).andExpect(status().isBadRequest());
            mvc.perform(change(OWNER, "add", "", "sale")).andExpect(status().isSeeOther());
            mvc.perform(change(OWNER, "add", "", "SALE")).andExpect(status().isBadRequest());
            for (int i = 1; i < ReaderMutes.LIMIT; i++) store.mutes().add(OWNER.id(), new Rule("", "word" + i));
            assertThrows(IllegalArgumentException.class, () -> store.mutes().add(OWNER.id(), new Rule("", "more")));
            assertEquals(ReaderMutes.LIMIT, store.mutes().rules(OWNER.id()).size());
            try (var conn = DriverManager.getConnection("jdbc:sqlite:" + db);
                 var stmt = conn.createStatement()) {
                stmt.execute("ALTER TABLE reader_mutes RENAME TO unavailable_mutes");
            }
            mvc.perform(change(OWNER, "add", "", "test")).andExpect(status().isServiceUnavailable());
            var reader = page(mvc, OWNER, "/reader");
            assertTrue(reader.select(".mute-link").text().contains("暂时不可用"));
            assertTrue(reader.text().contains("Sale"));
        }
    }

    private MockMvc mvc(FeedStore store) {
        var runtime = TestPages.runtime(new RouteConfigStore(directory.resolve("routes.json"), mapper));
        var renderer = new ReaderTemplateRenderer(TestPages.engine(), runtime);
        return MockMvcBuilders.standaloneSetup(new ReaderMuteResource(store, renderer),
                new ReaderResource(store, runtime, renderer, null, null)).build();
    }

    private static Document page(MockMvc mvc, UserAccount user, String url) throws Exception {
        var response = mvc.perform(get(url).requestAttr(CurrentUser.ATTRIBUTE, user)
                        .accept("text/html;charset=UTF-8"))
                .andExpect(status().isOk()).andReturn().getResponse();
        return Jsoup.parse(response.getContentAsString(StandardCharsets.UTF_8));
    }

    private static MockHttpServletRequestBuilder change(UserAccount user, String action, String source, String term) {
        return post("/reader/mutes").characterEncoding(StandardCharsets.UTF_8)
                .param("action", action).param("source", source).param("term", term)
                .requestAttr(CurrentUser.ATTRIBUTE, user);
    }

    private static String link(int i) {
        return "https://news.test/" + i;
    }

    private static FeedItem item(String title, int i) {
        return new FeedItem(title, link(i), "Body", null, null, List.of());
    }
}
