package app.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.TestPages;
import app.store.FeedStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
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
            String html = page.loginPage("/reader/search?q=model", "password", false).getBody();
            var alternative = Jsoup.parse(html).select("form.auth-fields + .auth-sso > .auth-sso-divider + a");
            assertEquals(1, alternative.size());
            assertTrue(alternative.attr("href").startsWith("/login/sso?next="));
            assertTrue(html.contains("name=\"password\""));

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
