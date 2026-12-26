package app.core;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.StringWriter;
import java.net.URI;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** JSON Feed 1.1. The original JSON API keeps its own wire format. */
public final class JsonFeedRenderer implements FeedRenderer {
    private static final Pattern PRIVATE_PARAMETER = Pattern.compile(
            "(?i)(?:^|[?&;])(?:key|token|access_token|api[_-]?key|auth|password|secret|signature|sig|passkey)=");
    private final ObjectMapper mapper;

    public JsonFeedRenderer(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public String format() {
        return "jsonfeed";
    }

    @Override
    public String contentType() {
        return "application/feed+json; charset=UTF-8";
    }

    @Override
    public String render(Feed feed) throws IOException {
        StringWriter out = new StringWriter();
        try (JsonGenerator json = mapper.getFactory().createGenerator(out)) {
            json.writeStartObject();
            json.writeStringField("version", "https://jsonfeed.org/version/1.1");
            json.writeStringField("title", present(feed.title()) ? feed.title() : "fetch-news");
            // The request URL may carry a personal feed key. Never synthesize feed_url from it.
            if (webLink(feed.link())) json.writeStringField("home_page_url", feed.link());
            if (present(feed.description())) json.writeStringField("description", feed.description());
            json.writeArrayFieldStart("items");
            Set<String> ids = new HashSet<>();
            for (FeedItem item : feed.items()) {
                if (webLink(item.link()) && ids.add(item.link())) writeItem(json, item);
            }
            json.writeEndArray();
            json.writeEndObject();
        }
        return out.toString();
    }

    private static void writeItem(JsonGenerator json, FeedItem item) throws IOException {
        json.writeStartObject();
        json.writeStringField("id", item.link());
        json.writeStringField("url", item.link());
        if (present(item.title())) json.writeStringField("title", item.title());
        if (present(item.description())) {
            json.writeStringField("content_html", item.description());
        } else {
            json.writeStringField("content_text", present(item.title()) ? item.title() : item.link());
        }
        if (item.pubDate() != null) json.writeStringField("date_published", item.pubDate().toString());
        if (webLink(item.image())) json.writeStringField("image", item.image());
        if (present(item.author())) {
            json.writeArrayFieldStart("authors");
            json.writeStartObject();
            json.writeStringField("name", item.author());
            json.writeEndObject();
            json.writeEndArray();
        }
        if (!item.categories().isEmpty()) {
            json.writeArrayFieldStart("tags");
            for (String tag : item.categories()) {
                if (present(tag)) json.writeString(tag);
            }
            json.writeEndArray();
        }
        json.writeEndObject();
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    private static boolean webLink(String value) {
        if (!present(value)) return false;
        try {
            URI uri = URI.create(value);
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getUserInfo() == null
                    && (uri.getQuery() == null || !PRIVATE_PARAMETER.matcher(uri.getQuery()).find());
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}
