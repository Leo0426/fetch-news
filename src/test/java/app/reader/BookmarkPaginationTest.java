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
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class BookmarkPaginationTest {
    private static final String URL = "/reader/bookmarks";
    private static final UserAccount OWNER = UserAccount.owner();
    @TempDir Path directory;
    private FeedStore store;
    private MockMvc mvc;
    private UserAccount member;

    @BeforeEach
    void setUp() throws Exception {
        var mapper = new ObjectMapper();
        var db = directory.resolve("feed.db");
        store = new FeedStore(db, mapper);
        member = store.accounts().createUser("reader", Role.MEMBER, null, "member-feed-key");
        var runtime = TestPages.runtime(new RouteConfigStore(directory.resolve("routes.json"), mapper));
        var renderer = new ReaderTemplateRenderer(TestPages.engine(), runtime);
        mvc = MockMvcBuilders.standaloneSetup(new ReaderResource(store, runtime, renderer, null, null)).build();
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + db);
             var sql = conn.createStatement()) {
            sql.execute("""
                    WITH RECURSIVE items(id) AS (VALUES(1) UNION ALL SELECT id + 1 FROM items WHERE id < 405)
                    INSERT INTO bookmarks (user_id, item_link, title, route_path, bookmarked_at, tags)
                    SELECT 1, 'https://site.test/' || id, 'Story ' || id, '/trending/test', '2025-01-01T00:00:00Z',
                           CASE WHEN id % 4 = 1 THEN 'Été, Java' WHEN id % 4 = 3 THEN 'été' ELSE 'Été 2' END
                    FROM items
                    """);
            sql.execute("""
                    INSERT INTO read_items (user_id, item_link, read_at)
                    SELECT user_id, item_link, bookmarked_at FROM bookmarks WHERE rowid % 3 = 0
                    """);
        }
        store.reading().saveBookmark(member.id(), "https://site.test/1", "Member only", "/test");
    }

    @AfterEach
    void close() throws Exception {
        store.close();
    }

    @Test
    void filterBeforePaginationAndLimitWithAnAccountSpecificBoundary() throws Exception {
        String url = URL + "?state=unread&tag=%C3%89T%C3%89";
        Document first = page(OWNER, url);
        assertEquals("135 条收藏", first.select("#bookmark-count").text());
        assertEquals(100, first.select(".bm-card").size());
        assertTrue(first.select("[data-article-link]").isEmpty());
        assertTrue(first.select("[rel=prev]").isEmpty());
        assertTrue(first.select("select[name=tag] option").eachText().contains("Été 2"));
        String next = first.select("a[rel=next]").attr("href");
        assertTrue(next.contains("page=2") && next.contains("through=405"));
        assertEquals(next, ArticleNavigation.returnUrl(next));
        String extra = "https://site.test/extra";
        store.reading().saveBookmark(OWNER.id(), extra, "A new item", "/test");
        store.reading().replaceBookmarkTags(OWNER.id(), extra, BookmarkTags.parse("été"));
        Document second = page(OWNER, next);
        assertEquals(35, second.select(".bm-card").size());
        assertTrue(second.select("[rel=next]").isEmpty());
        assertEquals("2", second.select(".bm-edit input[name=page]").val());
        assertEquals("405", second.select(".bm-edit input[name=through]").val());
        var links = new ArrayList<>(first.select(".bm-card").eachAttr("data-link"));
        links.addAll(second.select(".bm-card").eachAttr("data-link"));
        var expected = IntStream.iterate(405, i -> i > 0, i -> i - 2).filter(i -> i % 3 != 0)
                .mapToObj(i -> "https://site.test/" + i).toList();
        assertEquals(expected, links);
        assertEquals(links.subList(0, 100), page(OWNER, second.select("[rel=prev]").attr("href"))
                .select(".bm-card").eachAttr("data-link"));
        assertEquals(extra, page(OWNER, second.select(".bm-latest").attr("href")).select(".bm-card").attr("data-link"));
        assertTrue(page(member, next).select(".bm-card").isEmpty());
        assertEquals(List.of("Member only"), page(member, URL).select(".bm-card-title").eachText());
        mvc.perform(post(URL + "/tags").requestAttr(CurrentUser.ATTRIBUTE, OWNER)
                        .characterEncoding(StandardCharsets.UTF_8).param("state", "unread").param("tag", "ÉTÉ")
                        .param("page", "2").param("through", "405").param("tags", "Été, Travel")
                        .param("link", links.getLast()))
                .andExpect(status().isSeeOther()).andExpect(redirectedUrl(next + "#bookmark-content"));
    }

    @Test
    void outOfRangePageAfterRemovalFallsBackToLastNonemptyPage() throws Exception {
        Document last = page(OWNER, URL + "?page=999");
        assertEquals(5, last.select(".bm-card").size());
        assertEquals("5", last.select(".bm-edit input[name=page]").val());
        for (String link : last.select(".bm-card").eachAttr("data-link")) {
            store.reading().removeBookmark(OWNER.id(), link);
        }
        Document remaining = page(OWNER, URL + "?page=5");
        assertEquals("4", remaining.select(".bm-edit input[name=page]").val());
        assertEquals(100, remaining.select(".bm-card").size());
        assertFalse(remaining.select("[rel=prev]").isEmpty());
        assertEquals("400 条收藏", remaining.select("#bookmark-count").text());
        assertEquals(100, page(OWNER, URL + "?page=-1&through=-1").select(".bm-card").size());
    }

    private Document page(UserAccount user, String url) throws Exception {
        var response = mvc.perform(get(URI.create(url)).requestAttr(CurrentUser.ATTRIBUTE, user))
                .andExpect(status().isOk()).andReturn().getResponse();
        return Jsoup.parse(response.getContentAsString(StandardCharsets.UTF_8));
    }
}
