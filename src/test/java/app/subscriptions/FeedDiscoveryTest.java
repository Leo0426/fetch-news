package app.subscriptions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.TestPages;
import app.admin.FeedDiscoveryResource;
import app.core.FetchClient;
import app.core.FetchResponse;
import app.core.RouteException;
import app.subscriptions.FeedDiscovery.Candidate;
import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class FeedDiscoveryTest {
    private static final String SITE = "https://example.test/";
    private static final InetAddress PUBLIC = InetAddress.ofLiteral("93.184.216.34");
    private final List<String> requests = new ArrayList<>();

    @Test
    void followsOnlyCheckedSiteRedirectsAndResolvesFeedDeclarationsAgainstTheDocumentBase() {
        var finder = finder(Map.of(SITE, redirect("/news/"), SITE + "news/", html("""
                <title>新闻</title><base href="../public/feeds/">
                <link rel="Alternate other" type="Application/Rss+XML; charset=UTF-8" href="daily.xml#top" title="每日">
                <link rel="alternate" type="application/rss+xml" href="/public/feeds/daily.xml">
                <link rel="alternate" type="application/atom+xml" href="//writer.test/atom">
                <link rel="alternate" type="application/json" href="fallback.json">
                <link rel="alternate" type="application/feed+json" href="feed.json">
                <link rel="stylesheet alternate" type="application/atom+xml" href="style">
                <link rel="not-alternate" type="application/atom+xml" href="other">
                <link rel="alternate" type="text/html" href="/lang">
                <a rel="alternate" type="application/rss+xml" href="/link">link</a>
                """)));
        assertEquals(List.of(new Candidate("每日", SITE + "public/feeds/daily.xml", "RSS"),
                new Candidate("新闻", "https://writer.test/atom", "Atom"),
                new Candidate("新闻", SITE + "public/feeds/feed.json", "JSON Feed")), finder.find(SITE));
        assertEquals(List.of(SITE, SITE + "news/"), requests);
    }

    @Test
    void keepsDeclarationOrderAndDeduplicatesDefaultPortsWithoutCollapsingPathsOrQueries() {
        var finder = finder(Map.of(SITE, html("""
                <title>站点</title>
                <link rel="alternate" type="application/json" href="/index.json">
                <link rel="alternate" type="application/rss+xml" href="https://EXAMPLE.TEST:443/rss#top">
                <link rel="alternate" type="application/rss+xml" href="/rss">
                <link rel="alternate" type="text/xml" href="/rss/">
                <link rel="alternate" type="application/atom+xml" href="/rss?lang=en%2Bzh">
                <link rel="alternate" type="text/html" href="/feed.xml">
                """)));
        assertEquals(List.of(new Candidate("站点", SITE + "index.json", "JSON Feed"),
                new Candidate("站点", SITE + "rss", "RSS"),
                new Candidate("站点", SITE + "rss/", "XML（待核对）"),
                new Candidate("站点", SITE + "rss?lang=en%2Bzh", "Atom")), finder.find("HTTPS://EXAMPLE.test:443"));
        assertEquals(List.of(SITE), requests);
    }

    @Test
    void rejectsNonPublicTargetsAtEachHopAndSkipsCredentialLinks() {
        var finder = finder(Map.of(SITE, redirect("http://private.test/")));
        for (String url : List.of("file:///test", "ftp://example.test", "https://user:pw@example.test",
                "https://localhost", "https://private.test", "https://mixed.test", "https://example.test:444",
                SITE + "?%74oken=private", SITE + "?Key=secret", SITE + "?X-Amz-Signature=private",
                SITE + "#access_token=private", "not a URL")) {
            assertThrows(IllegalArgumentException.class, () -> finder.find(url));
        }
        assertTrue(requests.isEmpty());
        assertThrows(RouteException.class, () -> finder.find(SITE));
        assertThrows(IllegalArgumentException.class, () -> finder(Map.of(SITE, redirect("https://mixed.test/")))
                .find(SITE));
        assertEquals(List.of(SITE, SITE), requests);
        var result = finder(Map.of(SITE, html("""
                <title>文章</title>
                <link rel="alternate" type="application/rss+xml" href="https://private.test">
                <link rel="alternate" type="application/rss+xml" href="https://name:pass@example.test/rss">
                <link rel="alternate" type="application/feed+json" href="/secret?api_key=private">
                <link rel="alternate" type="application/json" href="/safe.json">
                """))).find(SITE);
        assertEquals(List.of(new Candidate("文章", SITE + "safe.json", "JSON Feed")), result);
    }

    @Test
    void refusesLocalReservedAndPrivateAddressRanges() {
        for (String ip : List.of("0.0.0.0", "127.0.0.1", "10.0.1.2", "169.254.1.1", "172.16.2.3",
                "100.120.0.1", "192.168.0.10", "198.18.0.1", "224.0.0.1", "255.255.255.255",
                "::1", "fe80::1", "fc00::3", "fd00::2", "2001:db8::1", "::ffff:127.0.0.1")) {
            var policy = new WebsitePolicy(host -> new InetAddress[]{InetAddress.ofLiteral(ip)});
            assertThrows(IllegalArgumentException.class, () -> policy.validate(SITE), ip);
        }
    }

    @Test
    void limitsLoopsAndCandidatesAndRendersSafeMarkupWithAnActionableError() throws Exception {
        assertThrows(RouteException.class, () -> finder(Map.of(SITE, redirect(SITE))).find(SITE));
        assertEquals(1, requests.size());
        StringBuilder body = new StringBuilder("<title>&lt;img src=bad&gt;</title>");
        for (int i = 0; i < 30; i++) {
            body.append("<link rel=alternate type='application/rss+xml' href='/feed-").append(i).append("'>");
        }
        var service = finder(Map.of(SITE, html(body.toString())));
        var mvc = MockMvcBuilders.standaloneSetup(new FeedDiscoveryResource(service, TestPages.engine())).build();
        String path = "/index/subscriptions/discover";
        var page = Jsoup.parse(mvc.perform(post(path).param("website", SITE)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertEquals(20, page.select(".feed-candidate").size());
        assertTrue(page.select("img, script").isEmpty());
        assertEquals("<img src=bad>", page.select(".feed-candidate").attr("data-name"));
        var error = mvc.perform(post(path).param("website", SITE + "offline")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();
        assertTrue(error.contains("手动填写"));
        assertFalse(error.contains("internal"));
    }

    private FeedDiscovery finder(Map<String, FetchResponse> fixtures) {
        return new FeedDiscovery(new FetchClient() {
            @Override
            public String get(String url) {
                throw new AssertionError("Do not follow redirects automatically");
            }

            @Override
            public FetchResponse fetchOnce(String url) throws IOException {
                requests.add(url);
                if (!fixtures.containsKey(url)) throw new IOException("internal");
                return fixtures.get(url);
            }
        }, host -> switch (host) {
            case "private.test" -> new InetAddress[]{InetAddress.getLoopbackAddress()};
            case "mixed.test" -> new InetAddress[]{PUBLIC, InetAddress.getLoopbackAddress()};
            default -> new InetAddress[]{PUBLIC};
        });
    }

    private static FetchResponse redirect(String url) {
        return new FetchResponse(302, Map.of("Location", List.of(url)), "");
    }

    private static FetchResponse html(String markup) {
        return new FetchResponse(200, Map.of(), markup);
    }
}
