package app.support;

import app.core.Feed;
import app.core.FeedItem;
import app.core.RouteError;
import app.core.RouteException;
import app.core.XmlEscaper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import org.jsoup.Jsoup;

final class JsonFeedParser {
    private static final ObjectReader READER = new ObjectMapper().readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private JsonFeedParser() {}

    static Feed parse(String body, String baseUrl) {
        JsonNode root;
        try {
            root = READER.readTree(body);
        } catch (JsonProcessingException invalid) {
            throw new RouteException(RouteError.UPSTREAM_INVALID_CONTENT, "invalid JSON Feed document");
        }
        String version = text(root, "version");
        if (!"https://jsonfeed.org/version/1".equals(version) && !"https://jsonfeed.org/version/1.1".equals(version)) {
            throw new RouteException(RouteError.UPSTREAM_INVALID_CONTENT, "expected JSON Feed version 1 or 1.1");
        }
        String title = text(root, "title");
        if (title == null || !root.path("items").isArray()) {
            throw new RouteException(RouteError.UPSTREAM_INVALID_CONTENT, "JSON Feed needs a title and items array");
        }

        String home = webUrl(text(root, "home_page_url"), baseUrl);
        String site = home != null ? home : webUrl("/", baseUrl);
        String feedUrl = webUrl(text(root, "feed_url"), baseUrl);
        String authors = authors(root, null);
        var items = new LinkedHashMap<String, FeedItem>();
        for (JsonNode entry : root.path("items")) {
            String id = text(entry, "id");
            if (id == null) continue;
            String link = webUrl(text(entry, "url"), baseUrl);
            if (link == null) link = webUrl(text(entry, "external_url"), baseUrl);
            if (link == null) link = webUrl(id, null);
            if (link == null || link.equals(baseUrl) || link.equals(feedUrl) || items.containsKey(link)) continue;
            items.put(link, article(entry, link, authors, baseUrl));
        }
        String description = text(root, "description");
        return new Feed(title, site, description == null ? "" : description, List.copyOf(items.values()));
    }

    private static FeedItem article(JsonNode entry, String link, String authors, String baseUrl) {
        String html = text(entry, "content_html");
        String plain = text(entry, "content_text");
        String summary = text(entry, "summary");
        if (html == null) {
            html = XmlEscaper.escape(plain != null ? plain : summary)
                    .replace("\r\n", "\n").replace('\r', '\n').replace("\n", "<br>");
        }
        String title = text(entry, "title");
        if (title == null) {
            // Untitled microblog entries need a readable label without copying a long body into the title.
            String fallback = summary;
            if (fallback == null && html.length() <= 2048) fallback = Jsoup.parseBodyFragment(html).text();
            title = fallback == null || fallback.isBlank() ? link : fallback;
        }
        Instant published = DateParser.parseInstantOrNull(text(entry, "date_published"));
        if (published == null) published = DateParser.parseInstantOrNull(text(entry, "date_modified"));
        String image = webUrl(text(entry, "image"), baseUrl);
        if (image == null) image = webUrl(text(entry, "banner_image"), baseUrl);
        return new FeedItem(title, link, html, published, authors(entry, authors), tags(entry), image);
    }

    private static String authors(JsonNode node, String inherited) {
        JsonNode authors = node.path("authors");
        if (!authors.isArray()) {
            if (!node.has("author")) return inherited;
            return text(node.path("author"), "name");
        }
        var names = new ArrayList<String>();
        for (JsonNode author : authors) {
            String name = text(author, "name");
            if (name != null) names.add(name);
        }
        return names.isEmpty() ? null : String.join(", ", names);
    }

    private static List<String> tags(JsonNode node) {
        if (!node.path("tags").isArray()) return List.of();
        var values = new LinkedHashSet<String>();
        for (JsonNode tag : node.path("tags")) {
            if (tag.isTextual() && !tag.textValue().isBlank()) values.add(tag.textValue());
        }
        return List.copyOf(values);
    }

    private static String webUrl(String value, String base) {
        if (value == null) return null;
        try {
            URI uri = URI.create(value.strip());
            if (base != null && !uri.isAbsolute()) uri = URI.create(base).resolve(uri);
            if (uri.getHost() == null || uri.getUserInfo() != null) return null;
            if ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) {
                return uri.toString();
            }
        } catch (IllegalArgumentException ignored) {
            // A bad optional URL should not discard other articles.
        }
        return null;
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node.path(name);
        return value.isTextual() && !value.textValue().isBlank() ? value.textValue() : null;
    }
}
