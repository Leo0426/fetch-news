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
import app.core.FeedItem;
import app.core.RouteConfigStore;
import app.store.FeedStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.time.ZoneId;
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

class LibraryReaderTest {
    @TempDir
    Path directory;
    private FeedStore store;
    private MockMvc mvc;
    private final UserAccount owner = UserAccount.owner();

    @BeforeEach
    void setUp() throws Exception {
        var mapper = new ObjectMapper();
        store = new FeedStore(directory.resolve("feed.db"), mapper);
        var runtime = TestPages.runtime(new RouteConfigStore(directory.resolve("routes.json"), mapper));
        var renderer = new ReaderTemplateRenderer(TestPages.engine(), runtime);
        mvc = MockMvcBuilders.standaloneSetup(new ReaderSearchResource(store, renderer)).build();
    }

    @AfterEach
    void close() throws Exception {
        store.close();
    }

    @Test
    void unreadAndSavedFiltersPrecedePaginationAndRespectAccounts() throws Exception {
        var member = store.accounts().createUser("reader", Role.MEMBER, null, "member-feed-key");
        store.saveItems("/alpha", articles(1, 501));
        store.saveItems("/beta", articles(502, 502));
        store.reading().markPageRead(member.id(), IntStream.rangeClosed(2, 501).mapToObj(i -> (long) i).toList());
        store.reading().saveBookmark(member.id(), link(1), "新闻 1", "/alpha");
        var unread = page(member, "/reader/search?state=unread&source=%2Falpha");
        assertEquals("2", unread.select(".library-count strong").text());
        assertEquals(List.of(link(1)), unread.select(".search-result").eachAttr("data-link"));
        assertTrue(unread.select("option[selected][value=/alpha]").text().contains("1 未读"));
        String saved = "/reader/search?state=unread&saved=1&q=news";
        assertEquals(List.of(link(1)), page(member, saved).select(".search-result").eachAttr("data-link"));
        assertTrue(page(owner, saved).select(".search-result").isEmpty());
        assertEquals("502", page(owner, saved).select(".library-count strong").text());
        var read = page(member, "/reader/search?state=read&sort=oldest");
        assertEquals(link(2), read.select(".search-result").first().attr("data-link"));
        assertTrue(read.select(".library-mark").isEmpty());
    }

    @Test
    void sourceReadLinkRequiresMultiplePagesOfOneUnfilteredUnreadSource() throws Exception {
        store.saveItems("/alpha", articles(1, 101));
        store.saveItems("/beta", articles(102, 102));
        String url = "/reader/search?state=unread&source=%2Falpha";
        var result = page(owner, url);
        assertEquals(1, result.select(".library-mark [type=submit]").size());
        assertEquals("/reader/search/read-source?state=unread&source=%2Falpha&through=102",
                result.select(".source-read-link").attr("href"));
        for (String extra : List.of("&q=news", "&saved=1", "&from=2000-01-01", "&to=2099-12-31")) {
            assertTrue(page(owner, url + extra).select(".source-read-link").isEmpty());
        }
        assertTrue(page(owner, "/reader/search?state=unread").select(".source-read-link").isEmpty());
        assertTrue(page(owner, "/reader/search?state=all&source=%2Falpha").select(".source-read-link").isEmpty());
        assertTrue(page(owner, "/reader/search?state=unread&source=%2Fbeta").select(".source-read-link").isEmpty());
    }

    @Test
    void identicalTimestampsAndNewArrivalsDoNotDisplaceTheNextPageOrChangeBulkTargets() throws Exception {
        store.saveItems("/alpha", articles(1, 103));
        var first = page(owner, "/reader/search?q=news&state=unread&sort=recent&source=%2Falpha");
        assertEquals(100, first.select(".search-result").size());
        assertEquals(1, first.select("#reader-shortcuts").size());
        assertTrue(first.select(".reader-shortcuts").text().contains("搜索历史"));
        assertEquals(link(103), first.selectFirst(".search-result").attr("data-link"));
        String next = first.select("a[rel=next]").attr("href");
        assertTrue(next.contains("through=103"));
        assertEquals(next, ArticleNavigation.returnUrl(next));
        store.saveItems("/alpha", articles(104, 104));
        var second = page(owner, next);
        assertEquals(List.of(link(3), link(2), link(1)), second.select(".search-result").eachAttr("data-link"));
        assertEquals(first.select("[name=returnTo]").val(), second.select("a[rel=prev]").attr("href"));
        String[] ids = first.select("[name=ids]").eachAttr("value").toArray(String[]::new);
        String target = first.select("[name=returnTo]").val();
        mvc.perform(post("/reader/search/read").param("ids", ids).param("returnTo", target)
                        .requestAttr(CurrentUser.ATTRIBUTE, owner))
                .andExpect(status().isSeeOther()).andExpect(redirectedUrl(target));
        var remaining = page(owner, "/reader/search?state=unread");
        assertEquals(List.of(link(104), link(3), link(2), link(1)),
                remaining.select(".search-result").eachAttr("data-link"));
    }

    @Test
    void calendarDatesAreInclusiveAndUseLocalDiscoveryTime() throws Exception {
        store.saveItems("/alpha", articles(1, 4));
        var day = LocalDate.of(2024, 2, 29);
        var start = day.atStartOfDay(ZoneId.systemDefault()).toInstant();
        var end = day.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant();
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("feed.db"));
             var setDate = db.prepareStatement("UPDATE feed_items SET first_seen_at = ? WHERE id = ?")) {
            int i = 0;
            for (var instant : List.of(start.minusNanos(1), start, end.minusNanos(1), end)) {
                setDate.setString(1, instant.toString());
                setDate.setInt(2, ++i);
                setDate.executeUpdate();
            }
        }
        var page = page(owner, "/reader/search?from=2024-02-29&to=2024-02-29&sort=oldest");
        assertEquals(List.of(link(2), link(3)), page.select(".search-result").eachAttr("data-link"));
    }

    @Test
    void invalidFiltersWritesAndExternalReturnsFailSafely() throws Exception {
        for (String invalid : List.of("page=-1", "from=2024-02-30", "from=2024-01-02&to=2024-01-01",
                "through=-2", "state=other", "source=unknown")) {
            mvc.perform(get("/reader/search?" + invalid).requestAttr(CurrentUser.ATTRIBUTE, owner))
                    .andExpect(status().isBadRequest());
        }
        store.saveItems("/alpha", articles(1, 2));
        mvc.perform(post("/reader/search/read").param("ids", "0", "1").param("returnTo", "/reader")
                        .requestAttr(CurrentUser.ATTRIBUTE, owner))
                .andExpect(status().isBadRequest());
        assertTrue(store.reading().loadReadLinks(owner.id()).isEmpty());
        mvc.perform(post("/reader/search/read").param("ids", "1").param("returnTo", "https://other.test")
                        .requestAttr(CurrentUser.ATTRIBUTE, owner))
                .andExpect(status().isSeeOther()).andExpect(redirectedUrl("/reader/search"));
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("feed.db"));
             var statement = db.createStatement()) {
            statement.execute("ALTER TABLE read_items RENAME TO missing_reads");
        }
        mvc.perform(post("/reader/search/read").param("ids", "2").param("returnTo", "/reader/search")
                        .requestAttr(CurrentUser.ATTRIBUTE, owner))
                .andExpect(status().isServiceUnavailable());
    }

    private Document page(UserAccount account, String url) throws Exception {
        var response = mvc.perform(get(URI.create(url)).requestAttr(CurrentUser.ATTRIBUTE, account))
                .andExpect(status().isOk()).andReturn().getResponse();
        var document = Jsoup.parse(response.getContentAsString(StandardCharsets.UTF_8));
        assertFalse(document.select(".library-count").isEmpty());
        return document;
    }

    private static String link(int i) {
        return "https://news.test/" + i;
    }

    private static List<FeedItem> articles(int first, int last) {
        return IntStream.rangeClosed(first, last)
                .mapToObj(i -> new FeedItem("新闻 " + i, link(i), "News", null, null, List.of())).toList();
    }
}
