package app;

import static io.restassured.RestAssured.given;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.equalTo;
import static org.hamcrest.CoreMatchers.not;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.auth.AuthFilter;
import app.auth.AuthTokens;
import app.auth.UserAccount;
import app.core.FeedItem;
import app.core.RouteConfig;
import app.store.FeedStore;
import com.sun.net.httpserver.HttpServer;
import io.restassured.RestAssured;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"fetch-news.auth.enabled=true", "fetch-news.admin-token=" + AuthIntegrationTest.ADMIN_TOKEN})
class AuthIntegrationTest {
    static final String ADMIN_TOKEN = "test-admin-token-0123456789";
    private static final Pattern ISSUED_TOKEN = Pattern.compile(">(fn_[A-Za-z0-9_-]+)<");

    @LocalServerPort
    int port;

    @Autowired
    FeedStore store;

    @Autowired
    AppRuntime runtime;

    @BeforeEach
    void configureRestAssured() {
        RestAssured.port = port;
    }

    @Test
    void anonymousVisitorsAreSentToLoginAndFeedsAskForCredentials() {
        given().redirects().follow(false).when().get("/reader")
                .then().statusCode(302).header("Location", containsString("/login?next=%2Freader"));
        given().redirects().follow(false).when().get("/index/users")
                .then().statusCode(302).header("Location", containsString("/login"));
        given().header("HX-Request", "true").when().get("/index/users")
                .then().statusCode(401).header("HX-Redirect", containsString("/login"));
        given().when().get("/no-such-feed")
                .then().statusCode(401).header("WWW-Authenticate", containsString("Basic"));
        given().when().get("/admin.css").then().statusCode(200);
        given().when().get("/login").then().statusCode(200).body(containsString("访问令牌"));
    }

    @Test
    void oversizedOpmlKeepsTheImportFormUsable() {
        given().header("Authorization", "Bearer " + ADMIN_TOKEN).header("HX-Request", "true")
                .multiPart("file", "large.opml", new byte[1_048_577], "application/xml")
                .post("/index/subscriptions/opml/preview").then().statusCode(422)
                .body(containsString("文件过大")).body(containsString("预览来源"));
    }

    @Test
    void themeAssetsLoadBeforeLoginAndEveryFullPageOffersTheSameChoices() {
        given().redirects().follow(false).get("/theme.js").then().statusCode(200).contentType("text/javascript");
        given().redirects().follow(false).get("/theme-control.css").then().statusCode(200).contentType("text/css");
        assertThemePage("/login", given().redirects().follow(false).get("/login"));
        for (String path : List.of("/reader", "/reader/bookmarks", "/reader/search", "/reader/briefing",
                "/hot", "/account", "/index")) {
            assertThemePage(path, given().header("Authorization", "Bearer " + ADMIN_TOKEN).redirects().follow(false)
                    .get(path));
        }
        String article = "https://example.com/themes/" + UUID.randomUUID();
        saveItem(article);
        assertThemePage("/reader/article", given().header("Authorization", "Bearer " + ADMIN_TOKEN)
                .queryParam("link", article).redirects().follow(false).get("/reader/article"));
    }

    private static void assertThemePage(String path, Response response) {
        assertEquals(200, response.statusCode(), path);
        var page = Jsoup.parse(response.asString());
        var boot = page.head().expectFirst("script[src=/theme.js]");
        var styles = page.head().select("link[rel=stylesheet]");
        assertFalse(boot.hasAttr("async") || boot.hasAttr("defer") || "module".equals(boot.attr("type")), path);
        assertTrue(boot.elementSiblingIndex() < styles.getFirst().elementSiblingIndex(), path);
        var requiredStyles = "/login".equals(path)
                ? List.of("/login.css") : List.of("/admin.css", "/theme-control.css");
        assertTrue(styles.eachAttr("href").containsAll(requiredStyles), path);
        var selectors = page.select("select[data-theme-select]");
        assertEquals(1, selectors.size(), path);
        var options = selectors.getFirst().select("option");
        assertEquals(Set.of("system", "light", "eye-care", "dark"), Set.copyOf(options.eachAttr("value")), path);
        assertEquals("护眼", selectors.getFirst().expectFirst("option[value=eye-care]").text(), path);
        assertEquals("夜间", selectors.getFirst().expectFirst("option[value=dark]").text(), path);
    }

    @Test
    void loginAssetsAreAvailableBeforeAuthenticationWithoutCorruptingTheCover() throws IOException {
        var page = Jsoup.parse(given().redirects().follow(false).get("/login")
                .then().statusCode(200).extract().asString());
        String css = page.head().expectFirst("link[href=/login.css]").attr("href");
        String js = page.expectFirst("script[src=/login.js]").attr("src");
        String wind = page.expectFirst("script[src=/login-wind.js]").attr("src");
        String cover = page.expectFirst("img[src=/login-cover.webp]").attr("src");
        assertTrue(page.expectFirst(".cover-art canvas").hasAttr("hidden"));
        given().redirects().follow(false).get(css).then().statusCode(200).contentType("text/css");
        given().redirects().follow(false).get(js).then().statusCode(200).contentType("text/javascript");
        given().redirects().follow(false).get(wind).then().statusCode(200).contentType("text/javascript");
        Response image = given().redirects().follow(false).get(cover);
        image.then().statusCode(200).contentType("image/webp");
        try (var expected = getClass().getResourceAsStream("/static" + cover)) {
            assertNotNull(expected);
            assertArrayEquals(expected.readAllBytes(), image.asByteArray());
        }
        assertNotNull(image.header("ETag"));
        given().header("If-None-Match", image.header("ETag")).get(cover).then().statusCode(304);
    }

    @Test
    void switchingLoginMethodsKeepsTheDestinationAndSubmitsOnlyTheActiveCredentials() {
        String next = "/reader/search?q=model&view=list";
        var document = Jsoup.parse(given().queryParam("next", next).get("/login")
                .then().statusCode(200).extract().asString());
        var form = document.expectFirst("form[method=post][action=/login]");
        assertEquals(Set.of("next", "username", "password"),
                Set.copyOf(form.select("input[name]").eachAttr("name")));
        assertEquals(next, form.expectFirst("input[type=hidden][name=next]").val());
        assertTrue(document.select("a[href^=/login/sso]").isEmpty());
        var tokenUrl = document.expectFirst("a[href*=method=token]").attr("href");
        var tokenPage = Jsoup.parse(given().urlEncodingEnabled(false).get(tokenUrl)
                .then().statusCode(200).extract().asString());
        var tokenForm = tokenPage.expectFirst("form[method=post][action=/login]");
        assertEquals(Set.of("next", "token"), Set.copyOf(tokenForm.select("input[name]").eachAttr("name")));
        assertEquals(next, tokenForm.expectFirst("input[type=hidden][name=next]").val());
        assertEquals("password", tokenForm.expectFirst("input[name=token]").attr("type"));
    }

    @Test
    void loginSetsAnHttpOnlyCookieAndRejectsWrongTokens() {
        given().formParam("token", "fn_wrong").when().post("/login")
                .then().statusCode(401).body(containsString("令牌无效"));
        Response response = given().redirects().follow(false)
                .formParam("token", ADMIN_TOKEN).formParam("next", "https://evil.example/")
                .when().post("/login");
        assertEquals(303, response.statusCode());
        assertEquals("/reader", response.header("Location"));
        assertTrue(response.header("Set-Cookie").contains("HttpOnly"));
        assertTrue(response.header("Set-Cookie").contains("SameSite=Lax"));
        String session = response.cookie(AuthFilter.COOKIE);
        given().cookie(AuthFilter.COOKIE, session).when().get("/index").then().statusCode(200);
        given().cookie(AuthFilter.COOKIE, session).redirects().follow(false).when().get("/")
                .then().statusCode(302).header("Location", "/reader");
        given().cookie(AuthFilter.COOKIE, session).redirects().follow(false).when().get("/admin")
                .then().statusCode(302).header("Location", "/index");
    }

    @Test
    void existingTokenOwnerCanSetAPasswordAndUseAnIndependentBrowserSession() {
        String name = "existing-" + shortId();
        String oldToken = createAccount(name, "MEMBER");
        String password = "a-test-password-for-the-same-account";
        given().header("Authorization", "Bearer " + oldToken).redirects().follow(false)
                .formParam("newPassword", password).when().post("/account/password")
                .then().statusCode(303);
        Response response = given().redirects().follow(false).formParam("username", name)
                .formParam("password", password).formParam("next", "/account").when().post("/login");
        assertEquals(303, response.statusCode());
        assertEquals("/account", response.header("Location"));
        String session = response.cookie(AuthFilter.COOKIE);
        assertNotNull(session);
        assertFalse(session.equals(oldToken));
        given().cookie(AuthFilter.COOKIE, session).when().get("/account").then().statusCode(200)
                .body(containsString(name));
        given().header("Authorization", "Bearer " + oldToken).when().get("/account").then().statusCode(200);
        given().cookie(AuthFilter.COOKIE, session).redirects().follow(false).when().post("/logout")
                .then().statusCode(303);
        given().cookie(AuthFilter.COOKIE, session).redirects().follow(false).when().get("/account")
                .then().statusCode(302);
    }

    @Test
    void eachTokenBelongsToOneAccountAndRevokingItEndsOnlyItsOwnAccess() {
        String member = createAccount("devices-" + shortId(), "MEMBER");
        String other = createAccount("other-" + shortId(), "MEMBER");
        Response first = given().header("Authorization", "Bearer " + member).formParam("name", "phone")
                .when().post("/account/tokens");
        first.then().statusCode(200).header("Cache-Control", "no-store");
        String phone = Jsoup.parse(first.asString()).selectFirst(".acct-banner.token code").text();
        String revoke = Jsoup.parse(first.asString()).selectFirst("li:has(strong:containsOwn(phone)) form").attr("action");
        Response second = given().header("Authorization", "Bearer " + member).formParam("name", "laptop")
                .when().post("/account/tokens");
        String laptop = Jsoup.parse(second.then().statusCode(200).extract().asString())
                .selectFirst(".acct-banner.token code").text();
        String session = given().redirects().follow(false).formParam("token", phone).when().post("/login")
                .then().statusCode(303).extract().cookie(AuthFilter.COOKIE);
        String article = "https://example.com/devices/" + UUID.randomUUID();
        saveItem(article);
        given().header("Authorization", "Bearer " + phone).formParam("link", article).formParam("bookmarked", true)
                .when().put("/reader/article/bookmark").then().statusCode(200);
        given().header("Authorization", "Bearer " + laptop).when().get("/reader/bookmarks")
                .then().statusCode(200).body(containsString(article));
        given().header("Authorization", "Bearer " + other).when().get("/reader/bookmarks")
                .then().statusCode(200).body(not(containsString(article)));
        given().header("Authorization", "Bearer " + other).redirects().follow(false).when().post(revoke)
                .then().statusCode(303);
        given().cookie(AuthFilter.COOKIE, session).when().get("/account").then().statusCode(200)
                .body(not(containsString(phone))).body(not(containsString(laptop)));
        given().header("Authorization", "Bearer " + laptop).redirects().follow(false).when().post(revoke)
                .then().statusCode(303);
        given().cookie(AuthFilter.COOKIE, session).redirects().follow(false).when().get("/account")
                .then().statusCode(302);
        given().header("Authorization", "Bearer " + phone).redirects().follow(false).when().get("/account")
                .then().statusCode(302);
        given().header("Authorization", "Bearer " + laptop).when().get("/account").then().statusCode(200);
    }

    @Test
    void onlyAnAdministratorMayRequestFeedDiscovery() {
        String path = "/index/subscriptions/discover";
        given().header("HX-Request", "true").post(path).then().statusCode(401);
        String member = createAccount("discover-" + shortId(), "MEMBER");
        given().header("Authorization", "Bearer " + member).formParam("website", "https://example.test")
                .post(path).then().statusCode(403);
        given().header("Authorization", "Bearer " + ADMIN_TOKEN).formParam("website", "http://localhost")
                .post(path).then().statusCode(422);
    }

    @Test
    void membersReadWithTheirOwnStateButCannotAdminister() {
        String member = createAccount("member-" + shortId(), "MEMBER");
        String session = loginWithToken(member);
        String link = "https://example.com/auth/" + UUID.randomUUID();
        saveItem(link);

        given().cookie(AuthFilter.COOKIE, session).when().get("/reader").then().statusCode(200)
                .body(not(containsString("href=\"/index\"")));
        given().cookie(AuthFilter.COOKIE, session).redirects().follow(false).when().get("/index")
                .then().statusCode(302).header("Location", "/reader");
        given().cookie(AuthFilter.COOKIE, session).header("HX-Request", "true").when().get("/index/users")
                .then().statusCode(403);
        given().cookie(AuthFilter.COOKIE, session).header("Origin", "http://localhost:" + port)
                .post("/index/ai/enabled").then().statusCode(403);
        given().cookie(AuthFilter.COOKIE, session).header("Origin", "http://localhost:" + port)
                .post("/index/subscriptions/opml/preview").then().statusCode(403);
        given().cookie(AuthFilter.COOKIE, session).header("Origin", "http://localhost:" + port)
                .post("/index/subscriptions/opml/confirm").then().statusCode(403);
        given().cookie(AuthFilter.COOKIE, session).header("Origin", "http://localhost:" + port)
                .post("/reader/radar/runs").then().statusCode(410);

        given().cookie(AuthFilter.COOKIE, session).header("Origin", "http://localhost:" + port)
                .formParam("link", link).formParam("read", true).when().put("/reader/read")
                .then().statusCode(200).body(equalTo("read"));
        given().cookie(AuthFilter.COOKIE, session).header("Origin", "http://localhost:" + port)
                .formParam("link", link).formParam("bookmarked", true).when().put("/reader/article/bookmark")
                .then().statusCode(200);

        UserAccount account = accountFor(member);
        assertTrue(isRead(account.id(), link));
        assertFalse(isRead(UserAccount.OWNER_ID, link), "another account's read state is untouched");
        given().header("Authorization", "Bearer " + ADMIN_TOKEN).when().get("/reader/bookmarks")
                .then().statusCode(200).body(not(containsString(link)));
        given().header("Authorization", "Bearer " + member).when().get("/reader/bookmarks")
                .then().statusCode(200).body(containsString(link));
    }

    @Test
    void feedKeysOnlyUnlockFeeds() {
        String member = createAccount("feeds-" + shortId(), "MEMBER");
        String session = loginWithToken(member);
        String key = accountFor(member).feedKey();
        runtime.routeConfigStore().save(new RouteConfig("/solidot/news", true, 300, 1800));

        given().queryParam("key", key).when().get("/no-such-feed")
                .then().statusCode(404);
        given().auth().preemptive().basic("anyone", member).when().get("/no-such-feed").then().statusCode(404);
        given().queryParam("key", "fk_wrong").when().get("/no-such-feed").then().statusCode(401);
        given().redirects().follow(false).queryParam("key", key).when().get("/reader")
                .then().statusCode(302).header("Location", containsString("/login"));
        given().cookie(AuthFilter.COOKIE, session).when().get("/account").then().statusCode(200)
                .body(containsString(key));
        given().cookie(AuthFilter.COOKIE, session).when().get("/account/opml").then().statusCode(200)
                .body(containsString("/solidot/news?key=" + key));
        given().redirects().follow(false).get("/telegram/solidot").then().statusCode(401);
        given().redirects().follow(false).queryParam("key", key).queryParam("format", "jsonfeed")
                .queryParam("limit", "12").get("/telegram/solidot").then().statusCode(301)
                .header("Cache-Control", containsString("no-store"))
                .header("Location", equalTo("/solidot/news?format=jsonfeed&limit=12&key=" + key));
        runtime.routeConfigStore().remove("/solidot/news");
    }

    @Test
    void jsonFeedUsesExistingAuthCacheLimitAndOfflineFallback() throws Exception {
        String member = createAccount("json-" + shortId(), "MEMBER");
        String key = accountFor(member).feedKey();
        String path = "/json-feed-" + shortId();
        String article = "测试正文".repeat(400);
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                if (exchange.getRequestURI().getPath().equals("/offline")) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                byte[] xml = """
                        <rss version="2.0"><channel><title>新闻</title><link>https://news.test</link>
                        <item><title>一</title><link>https://news.test%s/a</link><description>%s</description></item>
                        <item><title>二</title><link>https://news.test%s/b</link></item>
                        </channel></rss>
                        """.formatted(path, article, path).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, xml.length);
                exchange.getResponseBody().write(xml);
            }
        });
        server.start();
        try {
            String host = "http://127.0.0.1:" + server.getAddress().getPort();
            runtime.routeConfigStore().save(new RouteConfig(path, "/rss", true, 300, 1800, 0, null, host, null));
            given().queryParam("format", "jsonfeed").get(path).then().statusCode(401);
            assertEquals(0, requests.get());
            var response = given().queryParam("key", key).queryParam("format", "jsonfeed").queryParam("limit", 1)
                    .header("Accept-Encoding", "gzip")
                    .get(path).then().statusCode(200).contentType(containsString("application/feed+json"))
                    .header("Content-Encoding", "gzip")
                    .header("Cache-Control", containsString("private")).extract().asString();
            assertFalse(response.contains(key));
            var result = JsonPath.from(response);
            assertEquals("新闻", result.getString("title"));
            assertEquals(1, result.getList("items").size());
            assertEquals("https://news.test" + path + "/a", result.getString("items[0].id"));
            assertEquals(article, result.getString("items[0].content_html"));
            given().queryParam("key", key).queryParam("format", "json").get(path).then()
                    .statusCode(200).body("items.size()", equalTo(2)).body(not(containsString("home_page_url")));
            given().queryParam("key", key).get(path).then().statusCode(200).contentType(containsString("rss+xml"));
            assertEquals(1, requests.get());
            runtime.routeConfigStore().save(new RouteConfig(path, "/rss", true, 300, 1800, 0,
                    null, host + "/offline", null));
            String offline = given().queryParam("key", key).queryParam("format", "jsonfeed").queryParam("limit", 1)
                    .get(path).then().statusCode(200).contentType(containsString("application/feed+json"))
                    .extract().asString();
            assertTrue(JsonPath.from(offline).getString("title").contains("离线缓存"));
            assertEquals(1, JsonPath.from(offline).getList("items").size());
        } finally {
            server.stop(0);
            runtime.routeConfigStore().remove(path);
        }
    }

    @Test
    void revokedTokensAndCrossSiteWritesAreRejected() {
        String name = "revoked-" + shortId();
        String member = createAccount(name, "MEMBER");
        String session = loginWithToken(member);
        long id = accountFor(member).id();

        given().cookie(AuthFilter.COOKIE, session).header("Origin", "https://evil.example")
                .formParam("links", "https://example.com/x").when().post("/reader/read-all")
                .then().statusCode(403);
        given().cookie(AuthFilter.COOKIE, session).redirects().follow(false).when().get("/index;x=1/users")
                .then().statusCode(400);

        adminPost("/index/users/" + id + "/disabled?disabled=true").then().statusCode(200);
        given().redirects().follow(false).cookie(AuthFilter.COOKIE, session).when().get("/reader")
                .then().statusCode(302).header("Set-Cookie", containsString("Max-Age=0"));
        adminPost("/index/users/" + UserAccount.OWNER_ID + "/disabled?disabled=true")
                .then().statusCode(200).body(containsString("不能停用当前登录的账户"));
    }

    private String loginWithToken(String token) {
        return given().redirects().follow(false).formParam("token", token).when().post("/login")
                .then().statusCode(303).extract().cookie(AuthFilter.COOKIE);
    }

    private String createAccount(String name, String role) {
        String html = given().header("Authorization", "Bearer " + ADMIN_TOKEN)
                .formParam("name", name).formParam("role", role)
                .when().post("/index/users")
                .then().statusCode(200).extract().asString();
        Matcher matcher = ISSUED_TOKEN.matcher(html);
        assertTrue(matcher.find(), "a newly issued access token must be displayed");
        return matcher.group(1);
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private Response adminPost(String path) {
        return given().header("Authorization", "Bearer " + ADMIN_TOKEN).when().post(path);
    }

    private UserAccount accountFor(String token) {
        try {
            UserAccount user = store.accounts().findUserByTokenHash(AuthTokens.hash(token));
            assertNotNull(user);
            return user;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void sourceReadRequiresThePreviewOwnerAndTheBrowserOrigin() throws Exception {
        String endpoint = "/reader/search/read-source";
        String member = createAccount("source-" + shortId(), "MEMBER");
        String session = loginWithToken(member);
        long userId = accountFor(member).id();
        String source = "/reading-" + shortId();
        String link = "https://example.test" + source;
        store.saveItems(source, List.of(new FeedItem("Scope", link, "Story", null, null, List.of())));
        long last = store.searchIndex().sources(userId).stream().filter(row -> source.equals(row.path()))
                .findFirst().orElseThrow().lastId();
        String html = given().cookie(AuthFilter.COOKIE, session).queryParam("state", "unread")
                .queryParam("source", source).queryParam("through", last).get(endpoint)
                .then().statusCode(200).header("Cache-Control", containsString("no-store")).extract().asString();
        String preview = Jsoup.parse(html).expectFirst("[name=preview]").val();
        given().header("Authorization", "Bearer " + ADMIN_TOKEN).formParam("preview", preview)
                .formParam("confirm", "yes").post(endpoint).then().statusCode(410);
        given().cookie(AuthFilter.COOKIE, session).header("Origin", "https://other.example")
                .formParam("preview", preview).formParam("confirm", "yes").post(endpoint).then().statusCode(403);
        assertFalse(isRead(userId, link));
        given().cookie(AuthFilter.COOKIE, session).header("Origin", "http://localhost:" + port)
                .redirects().follow(false).formParam("preview", preview).formParam("confirm", "yes")
                .post(endpoint).then().statusCode(303);
        assertTrue(isRead(userId, link));
        assertFalse(isRead(UserAccount.OWNER_ID, link));
    }

    @Test
    void subscriptionHubKeepsImportAndDiscoveryButNotRetiredAdminTools() {
        for (String path : List.of("/index", "/index/subscriptions", "/index/subscriptions/new",
                "/index/ai", "/index/users", "/reader", "/reader/briefing", "/reader/search")) {
            String html = given().header("Authorization", "Bearer " + ADMIN_TOKEN)
                    .redirects().follow(false).get(path).then().statusCode(200).extract().asString();
            var page = Jsoup.parse(html);
            for (String retired : List.of("/index/feishu", "summarize-batch", "/reader/radar", "autoSummary",
                    "飞书推送", "自动摘要", "批量摘要", "精选日报")) {
                assertFalse(html.contains(retired), path + " still exposes " + retired);
            }
            if (path.equals("/index/subscriptions")) {
                assertEquals(1, page.select("#subscriptions-view button[hx-get=/index/subscriptions/opml]").size());
                assertEquals(1, page.select("button[hx-get=/index/subscriptions][hx-target=#subscriptions-view]").size());
                assertEquals(1, page.select("#subscription-filters").size());
            } else if (path.equals("/index/subscriptions/new")) {
                assertEquals(1, page.select("form[hx-post=/index/subscriptions/discover]").size());
            } else if (path.equals("/index/users")) {
                assertFalse(html.matches("(?s).*/index/users/[0-9]+/content.*"));
            }
        }
    }

    @Test
    void memberCannotOpenImportOrManagementFragmentsThroughOldLinks() {
        String session = loginWithToken(createAccount("scope-" + shortId(), "MEMBER"));
        for (String path : List.of("/index/subscriptions", "/index/subscriptions/opml", "/index/logs", "/index/health")) {
            given().cookie(AuthFilter.COOKIE, session).header("HX-Request", "true")
                    .redirects().follow(false).get(path).then().statusCode(403);
        }
    }

    private boolean isRead(long userId, String link) {
        try {
            return store.reading().isRead(userId, link);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private void saveItem(String link) {
        try {
            store.saveItems("/auth-test", List.of(new FeedItem("Auth item", link, "Body",
                    Instant.parse("2026-01-01T00:00:00Z"), null, List.of())));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
