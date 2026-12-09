package app.routes;

import app.core.Feed;
import app.core.FeedItem;
import app.core.FetchClient;
import app.core.RouteContext;
import app.core.RouteError;
import app.core.RouteException;
import app.core.RouteHandler;
import app.support.DateParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Adapts one NewsNow source to a feed while keeping the original article links. */
public final class NewsNowRoute implements RouteHandler {
    private static final String PUBLIC_ORIGIN = "https://newsnow.busiyi.world";

    private final FetchClient client;
    private final ObjectMapper mapper;
    private final String sourceId;
    private final String title;
    private final String sourceHome;
    private final String endpoint;

    public NewsNowRoute(FetchClient client, ObjectMapper mapper, String origin,
                        String sourceId, String title, String sourceHome) {
        this.client = client;
        this.mapper = mapper;
        this.sourceId = sourceId;
        this.title = title;
        this.sourceHome = sourceHome;
        boolean configured = origin != null && !origin.isBlank();
        String base = configured ? origin.strip().replaceFirst("/+$", "") : PUBLIC_ORIGIN;
        this.endpoint = base + "/api/s?id=" + sourceId + (configured ? "&latest=true" : "");
    }

    @Override
    public Feed handle(RouteContext context) throws Exception {
        String body = client.get(endpoint);
        JsonNode response;
        try {
            response = mapper.readTree(body);
        } catch (JsonProcessingException e) {
            throw new RouteException(RouteError.UPSTREAM_INVALID_CONTENT, "NewsNow did not return JSON", e);
        }
        if (response == null || !sourceId.equals(response.path("id").textValue())
                || !response.path("items").isArray()) {
            throw new RouteException(RouteError.UPSTREAM_INVALID_CONTENT,
                    "NewsNow did not return an item list for " + sourceId);
        }

        List<FeedItem> items = new ArrayList<>();
        Set<String> links = new HashSet<>();
        for (JsonNode entry : response.path("items")) {
            String headline = entry.path("title").textValue();
            String link = entry.path("url").textValue();
            if (headline != null && !headline.isBlank() && isWebUrl(link) && links.add(link)) {
                items.add(new FeedItem(headline, link, null, publicationDate(entry.path("pubDate")), null, List.of()));
            }
        }
        if (items.isEmpty()) {
            throw new RouteException(RouteError.EMPTY_FEED, "NewsNow has no usable items for " + sourceId);
        }
        return new Feed(title, sourceHome, "NewsNow · " + title, items);
    }

    private static Instant publicationDate(JsonNode date) {
        if (date.isIntegralNumber() && date.canConvertToLong() && date.longValue() > 0) {
            return Instant.ofEpochMilli(date.longValue());
        }
        return DateParser.parseDateOrNull(date.textValue());
    }

    private static boolean isWebUrl(String url) {
        if (url == null) return false;
        try {
            URI uri = URI.create(url);
            return uri.getHost() != null && uri.getRawUserInfo() == null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()));
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }
}
