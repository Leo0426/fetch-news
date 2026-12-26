package app.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.TestPages;
import app.auth.CurrentUser;
import app.auth.Role;
import app.auth.UserAccount;
import app.core.RouteConfigStore;
import app.store.BookmarkTags;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class BookmarkTagsTest {
    private static final String HOT = "https://news.test/hot";
    private static final String STORY = "https://news.test/story";
    private static final UserAccount OWNER = UserAccount.owner();
    private final ObjectMapper mapper = new ObjectMapper();
    @TempDir
    Path directory;

    @Test
    void tagsBelongToTheReaderAndSurviveRestartWithoutAnArticle() throws Exception {
        Path db = directory.resolve("feed.db");
        UserAccount member;
        try (var store = new FeedStore(db, mapper)) {
            member = store.accounts().createUser("reader", Role.MEMBER, null, "member-feed-key");
            for (var user : List.of(OWNER, member)) {
                store.reading().saveBookmark(user.id(), HOT, "排行榜", "/trending/news");
            }
            store.reading().saveBookmark(member.id(), STORY, "文章", "/news");
            store.reading().markRead(member.id(), STORY);
            store.reading().markRead(OWNER.id(), STORY);
            MockMvc mvc = mvc(store);
            mvc.perform(edit(member, HOT, " 新闻，前端 工程, NEWS , news,,新闻, C++ & Java "))
                    .andExpect(status().isSeeOther());
            mvc.perform(edit(member, STORY, "新闻")).andExpect(status().isSeeOther());
            mvc.perform(edit(OWNER, STORY, "主题")).andExpect(status().isNotFound());
            mvc.perform(edit(OWNER, HOT, "个人")).andExpect(status().isSeeOther());
        }
        try (var store = new FeedStore(db, mapper)) {
            MockMvc mvc = mvc(store);
            assertFalse(store.reading().isRead(OWNER.id(), STORY));
            var hot = page(mvc, member, "unread", "新闻");
            assertEquals(List.of(HOT), hot.select(".bm-card").eachAttr("data-link"));
            assertEquals(List.of("新闻", "前端 工程", "NEWS", "C++ & Java"), hot.select(".bm-tags a").eachText());
            assertTrue(hot.select("[data-article-link]").isEmpty());
            String url = "/reader/bookmarks?state=unread&tag=C%2B%2B+%26+Java";
            assertEquals(url, hot.select(".bm-tags a").last().attr("href"));
            assertEquals(url, ArticleNavigation.returnUrl(url));
            assertEquals(STORY, page(mvc, member, "read", "新闻").select(".bm-card").attr("data-link"));
            assertEquals(1, page(mvc, member, "all", "news").select(".bm-card").size());
            assertTrue(page(mvc, OWNER, "all", "新闻").select(".bm-card").isEmpty());
            var owner = page(mvc, OWNER, "all", "");
            assertEquals(List.of("个人"), owner.select(".bm-tags a").eachText());
            assertFalse(owner.text().contains("前端 工程"));
            mvc.perform(edit(member, HOT, "").param("tag", "C++ & Java").param("state", "unread"))
                    .andExpect(status().isSeeOther()).andExpect(redirectedUrl(url + "#bookmark-content"));
            assertEquals(0, page(mvc, member, "unread", "新闻").select(".bm-card").size());
            store.reading().removeBookmark(OWNER.id(), HOT);
            store.reading().saveBookmark(OWNER.id(), HOT, "重新收藏", "/trending/news");
            assertTrue(page(mvc, OWNER, "all", "").select(".bm-tags").isEmpty());
            store.accounts().deleteUser(member.id());
            assertTrue(store.reading().loadBookmarks(member.id()).isEmpty());
        }
    }

    @Test
    void invalidInputAndFailedWritesKeepOldTagsAndEscapeMarkup() throws Exception {
        Path db = directory.resolve("feed.db");
        try (var store = new FeedStore(db, mapper)) {
            MockMvc mvc = mvc(store);
            store.reading().saveBookmark(OWNER.id(), HOT, "排行榜", "/trending/news");
            String tag = "<img src=x onerror=bad>";
            mvc.perform(edit(OWNER, HOT, tag)).andExpect(status().isSeeOther());
            for (String bad : List.of("1,2,3,4,5,6,7,8,9,10,11", "🍎".repeat(25), "a\nb", "x".repeat(1025))) {
                mvc.perform(edit(OWNER, HOT, bad)).andExpect(status().isBadRequest());
            }
            assertEquals("🍎".repeat(24), BookmarkTags.parse("🍎".repeat(24)).text());
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                 var statement = connection.createStatement()) {
                statement.execute("""
                        CREATE TRIGGER fail_tags BEFORE UPDATE OF tags ON bookmarks
                        BEGIN SELECT RAISE(ABORT, 'storage full'); END
                        """);
            }
            mvc.perform(edit(OWNER, HOT, "new")).andExpect(status().isServiceUnavailable());
            var page = page(mvc, OWNER, "all", "");
            assertEquals(tag, page.select(".bm-tags a").text());
            assertTrue(page.select(".bm-tags img, .bm-filters img").isEmpty());
        }
    }

    private MockMvc mvc(FeedStore store) {
        var runtime = TestPages.runtime(new RouteConfigStore(directory.resolve("routes.json"), mapper));
        var renderer = new ReaderTemplateRenderer(TestPages.engine(), runtime);
        return MockMvcBuilders.standaloneSetup(new ReaderResource(store, runtime, renderer, null, null)).build();
    }

    private static MockHttpServletRequestBuilder edit(UserAccount user, String link, String tags) {
        return post("/reader/bookmarks/tags").characterEncoding(StandardCharsets.UTF_8)
                .param("link", link).param("tags", tags).requestAttr(CurrentUser.ATTRIBUTE, user);
    }

    private static Document page(MockMvc mvc, UserAccount user, String state, String tag) throws Exception {
        var response = mvc.perform(get("/reader/bookmarks").param("tag", tag).param("state", state)
                        .requestAttr(CurrentUser.ATTRIBUTE, user))
                .andExpect(status().isOk()).andReturn().getResponse();
        return Jsoup.parse(response.getContentAsString(StandardCharsets.UTF_8));
    }
}
