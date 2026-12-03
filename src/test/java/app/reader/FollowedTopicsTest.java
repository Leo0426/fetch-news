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
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class FollowedTopicsTest {
    @TempDir
    Path directory;
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void membersCanFollowAcrossSessionsAndRemovalIsScopedAndIdempotent() throws Exception {
        Path db = directory.resolve("feed.db");
        String query = "C++ 模型";
        String url = "/reader/search?q=C%2B%2B+%E6%A8%A1%E5%9E%8B&sort=recent";
        UserAccount member;
        try (var store = new FeedStore(db, mapper)) {
            member = store.accounts().createUser("reader", Role.MEMBER, null, "member-feed-key");
            var mvc = mvc(store);
            assertEquals("关注此搜索", page(mvc, member, query, "").select(".search-follow button").text());
            assertEquals(url, change(mvc, member, " C++　模型 ", true));
            change(mvc, member, "c++ 模型", true);
            assertEquals(List.of(url), page(mvc, member, "", "").select(".search-topic-list a").eachAttr("href"));
            assertTrue(page(mvc, UserAccount.owner(), "", "").select(".search-topic-list a").isEmpty());
            change(mvc, UserAccount.owner(), query, true);
        }
        try (var store = new FeedStore(db, mapper)) {
            var mvc = mvc(store);
            var topic = page(mvc, member, query, "recent");
            assertEquals(query, topic.select(".search-topic-list [aria-current=page]").text());
            assertEquals("取消关注", topic.select(".search-follow button").text());
            change(mvc, member, query, false);
            change(mvc, member, query, false);
            assertTrue(page(mvc, member, "", "").select(".search-topic-list a").isEmpty());
            assertEquals(query, page(mvc, UserAccount.owner(), "", "").select(".search-topic-list a").text());
            change(mvc, member, query, true);
            store.accounts().deleteUser(member.id());
            assertTrue(store.reading().followedTopics(member.id(), query).isEmpty());
        }
    }

    @Test
    void followedSearchFindsNewMatchesAcrossSourcesInDiscoveryOrder() throws Exception {
        try (var store = new FeedStore(directory.resolve("feed.db"), mapper)) {
            var mvc = mvc(store);
            var owner = UserAccount.owner();
            change(mvc, owner, "模型", true);
            store.saveItems("/first", List.of(new FeedItem("模型原理", "https://a.test/older", "资料",
                    null, null, List.of())));
            store.saveItems("/second", List.of(new FeedItem("一篇新报道", "https://b.test/newer", "模型的后续",
                    null, null, List.of())));
            var normal = page(mvc, owner, "模型", "");
            var latest = page(mvc, owner, "模型", "recent");
            assertEquals(List.of("模型原理", "一篇新报道"), normal.select(".rd-card-title").eachText());
            assertEquals(List.of("一篇新报道", "模型原理"), latest.select(".rd-card-title").eachText());
            assertTrue(latest.select(".search-result-meta").text().contains("按获取时间从新到旧"));
        }
    }

    @Test
    void invalidAndFailedWritesDoNotClaimSuccessAndTopicFailureKeepsSearchAvailable() throws Exception {
        Path db = directory.resolve("feed.db");
        try (var store = new FeedStore(db, mapper)) {
            var mvc = mvc(store);
            var owner = UserAccount.owner();
            mvc.perform(post("/reader/search/follow").param("q", "字").param("followed", "true")
                            .requestAttr(CurrentUser.ATTRIBUTE, owner))
                    .andExpect(status().isBadRequest());
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                 var statement = connection.createStatement()) {
                statement.execute("ALTER TABLE followed_topics RENAME TO unavailable_topics");
            }
            mvc.perform(post("/reader/search/follow").param("q", "模型").param("followed", "true")
                            .requestAttr(CurrentUser.ATTRIBUTE, owner))
                    .andExpect(status().isServiceUnavailable());
            var results = page(mvc, owner, "模型", "");
            assertTrue(results.text().contains("关注列表暂时无法加载"));
            assertFalse(results.select(".search-result-meta").isEmpty());
            assertTrue(results.select(".search-follow").isEmpty());
        }
    }

    private MockMvc mvc(FeedStore store) {
        var runtime = TestPages.runtime(new RouteConfigStore(directory.resolve("routes.json"), mapper));
        var renderer = new ReaderTemplateRenderer(TestPages.engine(), runtime);
        return MockMvcBuilders.standaloneSetup(new ReaderSearchResource(store, renderer)).build();
    }

    private Document page(MockMvc mvc, UserAccount user, String query, String sort) throws Exception {
        var result = mvc.perform(get("/reader/search").param("q", query).param("sort", sort)
                        .requestAttr(CurrentUser.ATTRIBUTE, user))
                .andExpect(status().isOk()).andReturn().getResponse();
        return Jsoup.parse(result.getContentAsString(StandardCharsets.UTF_8));
    }

    private String change(MockMvc mvc, UserAccount user, String query, boolean followed) throws Exception {
        return mvc.perform(post("/reader/search/follow").param("q", query).param("followed", String.valueOf(followed))
                        .requestAttr(CurrentUser.ATTRIBUTE, user))
                .andExpect(status().isSeeOther()).andReturn().getResponse().getHeader("Location");
    }
}
