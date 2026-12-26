package app.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class SavedFilterTest {
    private static final UserAccount OWNER = UserAccount.owner();
    private static final String ENDPOINT = "/reader/search/filters";
    private final ObjectMapper mapper = new ObjectMapper();
    @TempDir
    Path directory;

    @Test
    void savesOnlyValidatedCriteriaAndRerunsAgainstNewArticlesForTheRightAccount() throws Exception {
        var db = directory.resolve("feed.db");
        String name = "中文 & C++";
        UserAccount member;
        try (var store = new FeedStore(db, mapper)) {
            var mvc = mvc(store);
            member = store.accounts().createUser("reader", Role.MEMBER, null, "member-feed-key");
            var response = mvc.perform(edit(member, name).param("state", "unread").param("q", "C++ 资料")
                            .param("saved", "1").param("sort", "oldest").param("source", "/news/科技")
                            .param("from", "2020-04-03").param("to", "2099-09-10").param("page", "10")
                            .param("through", "1").param("returnTo", "https://external.test"))
                    .andExpect(status().isSeeOther()).andReturn().getResponse();
            String location = response.getHeader("Location");
            assertTrue(location.startsWith("/reader/search?state=unread&q=C%2B%2B+"));
            assertTrue(location.contains("saved=1&from=2020-04-03&to=2099-09-10&sort=oldest"));
            assertFalse(location.contains("through=") || location.contains("page=") || location.contains("external"));
            mvc.perform(edit(OWNER, name).param("action", "remove")).andExpect(status().isSeeOther());
            assertTrue(page(mvc, OWNER, "/reader/search").select(".saved-filter-list").isEmpty());
            assertTrue(store.reading().followedTopics(member.id(), "").isEmpty());
        }

        try (var store = new FeedStore(db, mapper)) {
            var mvc = mvc(store);
            var list = page(mvc, member, "/reader/search");
            String url = list.select(".saved-filter-list a").attr("href");
            assertEquals(name, list.select(".saved-filter-list a").text());
            assertTrue(page(mvc, member, url).select(".search-result").isEmpty());
            store.saveItems("/news/科技", List.of(item(1), item(2), item(3)));
            store.reading().saveBookmark(member.id(), item(1).link(), "Read", "/news/科技");
            store.reading().markRead(member.id(), item(1).link());
            store.reading().saveBookmark(member.id(), item(2).link(), "Unread", "/news/科技");
            var newPage = page(mvc, member, url);
            assertEquals(List.of(item(2).link()), newPage.select(".search-result").eachAttr("data-link"));
            assertEquals("page", newPage.select(".saved-filter-list a").attr("aria-current"));
            mvc.perform(edit(member, name).param("action", "remove")).andExpect(status().isSeeOther());
            assertTrue(store.reading().savedFilters(member.id()).isEmpty());
            mvc.perform(edit(member, "稍后读").param("state", "unread")).andExpect(status().isSeeOther());
            store.accounts().deleteUser(member.id());
            assertTrue(store.reading().savedFilters(member.id()).isEmpty());
        }
    }

    @Test
    void validatesNamesAndQuotaAndKeepsSearchAvailableOnStorageFailure() throws Exception {
        var db = directory.resolve("feed.db");
        try (var store = new FeedStore(db, mapper)) {
            var mvc = mvc(store);
            for (String invalid : List.of(" ", "字".repeat(41), "a\nb")) {
                mvc.perform(edit(OWNER, invalid)).andExpect(status().isBadRequest());
            }
            mvc.perform(edit(OWNER, "x").param("state", "invalid")).andExpect(status().isBadRequest());
            mvc.perform(edit(OWNER, "x").param("action", "unknown")).andExpect(status().isBadRequest());
            mvc.perform(edit(OWNER, "x").param("from", "invalid")).andExpect(status().isBadRequest());
            mvc.perform(edit(OWNER, "x").param("q", "短")).andExpect(status().isBadRequest());
            mvc.perform(edit(OWNER, "Alpha").param("state", "read")).andExpect(status().isSeeOther());
            mvc.perform(edit(OWNER, "alpha").param("state", "unread")).andExpect(status().isBadRequest());
            assertEquals("state=read", store.reading().savedFilters(OWNER.id()).getFirst().criteria());
            for (int i = 1; i < 30; i++) store.reading().saveFilter(OWNER.id(), "item" + i, "state=all");
            mvc.perform(edit(OWNER, "extra")).andExpect(status().isBadRequest());
            assertEquals(30, store.reading().savedFilters(OWNER.id()).size());
            try (var conn = DriverManager.getConnection("jdbc:sqlite:" + db);
                 var statement = conn.createStatement()) {
                statement.execute("ALTER TABLE saved_filters RENAME TO unavailable_filters");
            }
            mvc.perform(edit(OWNER, "x")).andExpect(status().isServiceUnavailable());
            var page = page(mvc, OWNER, "/reader/search?state=unread");
            assertTrue(page.text().contains("个人筛选暂时无法加载"));
            assertFalse(page.select(".search-result-meta").isEmpty());
        }
    }

    private MockMvc mvc(FeedStore store) {
        var runtime = TestPages.runtime(new RouteConfigStore(directory.resolve("routes.json"), mapper));
        var renderer = new ReaderTemplateRenderer(TestPages.engine(), runtime);
        return MockMvcBuilders.standaloneSetup(new ReaderSearchResource(store, renderer)).build();
    }

    private static MockHttpServletRequestBuilder edit(UserAccount user, String name) {
        return post(ENDPOINT).characterEncoding(StandardCharsets.UTF_8)
                .requestAttr(CurrentUser.ATTRIBUTE, user).param("name", name);
    }

    private static Document page(MockMvc mvc, UserAccount user, String url) throws Exception {
        var request = get(URI.create(url.replace("+", "%20"))).requestAttr(CurrentUser.ATTRIBUTE, user);
        var response = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse();
        return Jsoup.parse(response.getContentAsString(StandardCharsets.UTF_8));
    }

    private static FeedItem item(int i) {
        return new FeedItem("C++ 资料 " + i, "https://news.test/" + i, "内容", null, null, List.of());
    }
}
