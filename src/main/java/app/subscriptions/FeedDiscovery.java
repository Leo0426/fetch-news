package app.subscriptions;

import app.core.FeedLinks;
import app.core.FetchClient;
import app.core.FetchResponse;
import app.core.RouteError;
import app.core.RouteException;
import java.net.InetAddress;
import java.net.URI;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

public final class FeedDiscovery {
    private static final int MAX_REDIRECTS = 4;
    private static final int MAX_LINKS = 20;
    private static final int MAX_PAGE_CHARS = 2 * 1024 * 1024;
    private final FetchClient client;
    private final WebsitePolicy policy;

    public record Candidate(String name, String url, String format) {}

    public FeedDiscovery(FetchClient client) {
        this(client, InetAddress::getAllByName);
    }

    FeedDiscovery(FetchClient client, WebsitePolicy.Resolver resolver) {
        this.client = client;
        this.policy = new WebsitePolicy(resolver);
    }

    public List<Candidate> find(String website) {
        URI current = policy.validate(website.strip());
        Set<URI> visited = new HashSet<>();
        for (int hop = 0; hop <= MAX_REDIRECTS && visited.add(current); hop++) {
            var response = request(current);
            int code = response.statusCode();
            if (code >= 200 && code < 300) return candidates(current, response);
            if (!Set.of(301, 302, 303, 307, 308).contains(code) || response.header("Location") == null) {
                throw unavailable();
            }
            URI target;
            try {
                target = current.resolve(response.header("Location"));
            } catch (IllegalArgumentException invalid) {
                throw unavailable();
            }
            if ("https".equalsIgnoreCase(current.getScheme()) && !"https".equalsIgnoreCase(target.getScheme())) {
                throw unavailable();
            }
            current = policy.validate(target.toString());
        }
        throw unavailable();
    }

    private FetchResponse request(URI uri) {
        try {
            return client.fetchOnce(uri.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (Exception e) {
            throw unavailable();
        }
    }

    private List<Candidate> candidates(URI page, FetchResponse response) {
        String body = response.body();
        if (body == null || body.isBlank()) return List.of();
        if (body.length() > MAX_PAGE_CHARS) throw unavailable();
        String type = mediaType(response.header("Content-Type"));
        String direct = format(type);
        if (direct != null && !"application/json".equals(type)) {
            return List.of(new Candidate(page.getHost(), page.toString(), direct));
        }
        Document doc = Jsoup.parse(body, page.toString());
        Element base = doc.selectFirst("base[href]");
        if (base != null && !noCredentials(base.attr("href"))) return List.of();
        var links = doc.select("link[rel][href][type]").stream()
                .filter(FeedDiscovery::alternate)
                .filter(el -> declarationFormat(mediaType(el.attr("type"))) != null)
                .limit(MAX_LINKS)
                .toList();
        boolean specificJson = false;
        var result = new LinkedHashMap<URI, Candidate>();
        var fallbackJson = new HashSet<URI>();
        for (Element el : links) {
            String mime = mediaType(el.attr("type"));
            String href = el.attr("href").strip();
            if (href.isEmpty() || href.startsWith("#") || !noCredentials(href)) continue;
            URI feed;
            try {
                feed = policy.validate(el.absUrl("href"));
            } catch (IllegalArgumentException unsupported) {
                continue;
            }
            String name = el.attr("title").strip();
            if (name.isEmpty()) name = doc.title().strip();
            if (name.isEmpty() || name.codePointCount(0, name.length()) > 80) name = feed.getHost();
            if (mime.equals("application/feed+json")) specificJson = true;
            if (mime.equals("application/json")) {
                if (!result.containsKey(feed)) fallbackJson.add(feed);
            } else if (fallbackJson.remove(feed)) {
                result.remove(feed);
            }
            result.putIfAbsent(feed, new Candidate(name, feed.toString(), declarationFormat(mime)));
        }
        if (specificJson) fallbackJson.forEach(result::remove);
        return List.copyOf(result.values());
    }

    // Jsoup may strip user information when it resolves a relative link. Check the original first.
    private static boolean noCredentials(String value) {
        try {
            return !FeedLinks.hasCredentials(URI.create(value.strip()));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean alternate(Element link) {
        var rel = Arrays.asList(link.attr("rel").toLowerCase(Locale.ROOT).split("\\s+"));
        return rel.contains("alternate") && !rel.contains("stylesheet");
    }

    private static String mediaType(String value) {
        return value == null ? "" : value.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
    }

    private static String declarationFormat(String mime) {
        if ("text/xml".equals(mime) || "application/xml".equals(mime)) return "XML（待核对）";
        return format(mime);
    }

    private static String format(String mime) {
        return switch (mime) {
            case "application/rss+xml" -> "RSS";
            case "application/atom+xml" -> "Atom";
            case "application/feed+json", "application/json" -> "JSON Feed";
            default -> null;
        };
    }

    private static RouteException unavailable() {
        return new RouteException(RouteError.UPSTREAM_REQUEST_FAILED, "网站暂时无法读取，请检查地址或手动填写订阅地址。");
    }
}
