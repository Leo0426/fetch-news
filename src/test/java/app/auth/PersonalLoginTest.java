package app.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.TestPages;
import app.store.FeedStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;

class PersonalLoginTest {
    @Test
    void configuredLoginRendersBothMethodsAndStartsOnTheConfiguredOrigin(@TempDir Path folder) throws Exception {
        var json = new ObjectMapper();
        Path config = folder.resolve("config.json");
        Files.writeString(config, """
                {"issuer":"https://id.example/realms/personal","clientId":"fetch-news-web",
                "clientSecret":"fixture-client-secret-123456789012",
                "redirectUri":"https://news.example/login/sso/callback"}
                """);
        Files.writeString(folder.resolve("bindings.json"), "{}");
        try (var store = new FeedStore(folder.resolve("news.db"), json)) {
            var auth = new AuthService(store, true);
            var login = new PersonalLogin(auth, json, config.toString());
            var page = new AuthResource(auth, null, TestPages.engine(), login);
            String next = "/reader/search?q=model&view=list";
            for (String method : List.of("password", "token")) {
                var document = Jsoup.parse(page.loginPage(next, method, false).getBody());
                var ssoLinks = document.select("a[href^=/login/sso?]");
                assertEquals(1, ssoLinks.size());
                assertEquals("使用统一账号登录", ssoLinks.getFirst().text());
                URI href = URI.create(ssoLinks.getFirst().attr("href"));
                assertEquals("/login/sso", href.getPath());
                assertFalse(href.getRawQuery().contains("&"));
                assertEquals("next=" + next, href.getQuery());
                var form = document.expectFirst("form[method=post][action=/login]");
                assertEquals(next, form.expectFirst("input[type=hidden][name=next]").val());
                assertEquals("password", form.expectFirst("input[name=" + method + "]").attr("type"));
            }

            var request = new MockHttpServletRequest("GET", "/login/sso");
            request.addHeader("Host", "news.example");
            request.addHeader("X-Forwarded-Proto", "https");
            var start = login.start("/reader", request);
            assertEquals(303, start.getStatusCode().value());
            assertTrue(start.getHeaders().getLocation().toString().contains("code_challenge_method=S256"));
            assertTrue(start.getHeaders().getFirst("Set-Cookie").contains("HttpOnly; Secure; SameSite=Lax"));
        }
    }
}
