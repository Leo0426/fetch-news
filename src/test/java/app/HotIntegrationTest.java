package app;

import static io.restassured.RestAssured.given;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.equalTo;
import static org.hamcrest.CoreMatchers.not;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import app.auth.AuthTokens;
import app.auth.Role;
import app.core.Route;
import app.core.RouteConfigStore;
import app.core.Topic;
import app.routes.hot.HotBoards;
import app.routes.hot.HotRoute;
import app.store.FeedStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"fetch-news.auth.enabled=true", "fetch-news.admin-token=" + AuthIntegrationTest.ADMIN_TOKEN})
class HotIntegrationTest {
    private static final String LINK = "https://example.org/top?x=1&y=2";
    private static final String BOARD = "/hot/boards/toutiao";
    private static final String PATH = "/trending/toutiao";

    @LocalServerPort
    int port;

    @Autowired
    FeedStore store;

    @Autowired
    AppRuntime runtime;

    @TestConfiguration
    static class Fixture {
        @Bean
        @Primary
        AppRuntime hotRuntime(ObjectMapper mapper) {
            var boards = new HotBoards(url -> """
                    {"data":[{"Title":"今日 <b>榜首</b>", "Url":"https://example.org/top?x=1&y=2"}]}
                    """, mapper);
            var hot = new HotRoute(boards, "toutiao", "今日头条热榜", "https://www.toutiao.com/");
            var configs = new RouteConfigStore(Path.of("hot-routes.json"), mapper);
            configs.renameSource("/newsnow/toutiao", PATH);
            return TestPages.runtime(configs, new Route(PATH, hot, hot.title(), Topic.NEWS));
        }
    }

    @Test
    void membersBookmarkOnlyVerifiedLinksWithoutSubscribing() throws Exception {
        String token = AuthTokens.newToken();
        String key = AuthTokens.newFeedKey();
        var member = store.accounts().createUser("hot-reader", Role.MEMBER, AuthTokens.hash(token), key);
        given().port(port).redirects().follow(false).get("/hot?source=toutiao").then().statusCode(302)
                .header("Location", containsString("/login?next=%2Fhot%3Fsource%3Dtoutiao"));
        given().port(port).redirects().follow(false).get("/hot/sources").then().statusCode(401);
        given().port(port).redirects().follow(false).queryParam("key", key).get(BOARD).then().statusCode(401);
        reader(token).get("/hot").then().statusCode(200).body(containsString("热点榜单"));
        reader(token).get("/hot/sources").then().statusCode(200).body("[0].id", equalTo("toutiao"));
        reader(token).get("/hot/boards/unknown").then().statusCode(404);
        reader(token).get(BOARD).then().statusCode(200).header("Cache-Control", containsString("no-store"))
                .body("items[0].rank", equalTo(1), "items[0].bookmarked", equalTo(false));
        bookmark(token, "https://example.org/injected", true).then().statusCode(409);
        bookmark(token, LINK, true).then().statusCode(200).body("bookmarked", equalTo(true));
        bookmark(token, LINK, true).then().statusCode(200);
        reader(token).get(BOARD).then().body("items[0].bookmarked", equalTo(true));
        reader(AuthIntegrationTest.ADMIN_TOKEN).get(BOARD).then().body("items[0].bookmarked", equalTo(false));
        reader(token).get("/reader/bookmarks").then().statusCode(200)
                .body(containsString("今日 &lt;b&gt;榜首&lt;/b&gt;"), not(containsString("今日 <b>榜首</b>")));
        assertFalse(store.reading().loadBookmarks(member.id()).getFirst().showReaderLink());
        assertNull(store.loadArticle(member.id(), LINK));
        assertFalse(runtime.routeConfigStore().get(PATH).enabled());
        bookmark(token, LINK, false).then().statusCode(200).body("bookmarked", equalTo(false));
        reader(token).get("/reader/bookmarks").then().body(not(containsString("榜首")));
        reader(token).get(PATH).then().statusCode(404);
        var configs = runtime.routeConfigStore();
        configs.save(configs.get(PATH).withEnabled(true));
        try {
            given().port(port).queryParam("key", key).get("/newsnow/toutiao").then().statusCode(200)
                    .body(containsString("今日头条热榜"), containsString("example.org/top"));
            reader(token).get(PATH + "?format=json").then().statusCode(200).body(containsString("example.org/top"));
        } finally {
            configs.remove(PATH);
        }
    }

    private RequestSpecification reader(String token) {
        return given().port(port).header("Authorization", "Bearer " + token);
    }

    private Response bookmark(String token, String link, boolean saved) {
        return reader(token).contentType("application/x-www-form-urlencoded;charset=UTF-8")
                .formParam("source", "toutiao").formParam("link", link).formParam("bookmarked", saved)
                .put("/hot/bookmark");
    }
}
