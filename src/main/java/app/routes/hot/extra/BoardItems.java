package app.routes.hot.extra;

import app.core.FeedItem;
import app.support.DateParser;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jsoup.Jsoup;

final class BoardItems {
    private final Map<String, FeedItem> items = new LinkedHashMap<>();

    List<FeedItem> result() {
        return List.copyOf(items.values());
    }

    void add(String title, String link, String domain) {
        add(title, link, domain, null);
    }

    void add(String title, String link, String domain, Instant time) {
        if (title.isBlank() || link.isBlank()) return;
        try {
            URI uri = URI.create(link.strip());
            String host = uri.getHost();
            if (host == null || !(host.equals(domain) || host.endsWith("." + domain))
                    || uri.getRawUserInfo() != null || uri.getPort() != -1
                    || !("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                    || uri.getPath().length() <= 1) return;
            items.putIfAbsent(link, new FeedItem(title, link, null, time, null, List.of()));
        } catch (IllegalArgumentException ignored) {
            // An invalid article URL must not discard the rest of the board.
        }
    }

    void article(JsonNode item, String domain, String path, Instant time) {
        String id = item.path("id").asText("");
        if (id.matches("[1-9][0-9]*")) {
            add(item.path("title").asText(""), "https://" + domain + path + id, domain, time);
        }
    }

    static Instant seconds(JsonNode value) {
        long time = value.asLong();
        return time > 0 && time < 10_000_000_000L ? Instant.ofEpochSecond(time) : null;
    }

    static Instant chinaTime(JsonNode value) {
        return DateParser.parseDateOrNull(value.asText("") + " +0800");
    }

    static String query(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    }

    static String flashTitle(JsonNode data) {
        String title = data.path("title").asText("");
        String html = title.isBlank() ? data.path("content").asText("") : title;
        return Jsoup.parseBodyFragment(html).text();
    }
}
