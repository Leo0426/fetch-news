package app;

import app.auth.AuthFilter;
import app.core.CacheService;
import app.core.Feed;
import app.core.FeedItem;
import app.core.FeedRenderer;
import app.core.JsonFeedRenderer;
import app.core.JsonRenderer;
import app.core.RouteConfig;
import app.core.RouteContext;
import app.core.RouteError;
import app.core.RouteException;
import app.core.RouteMatch;
import app.core.RssRenderer;
import app.fetch.FeedFetcher;
import app.store.FeedStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.StringJoiner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Handles public feed requests and renders route output as RSS or JSON.
 */
@RestController
public class RssLiteResource {
    private static final Logger log = LoggerFactory.getLogger(RssLiteResource.class);

    private final CacheService cacheService;
    private final AppRuntime runtime;
    private final FeedFetcher feedFetcher;
    private final FeedStore feedStore;
    private final Map<String, FeedRenderer> renderers;

    /**
     * Creates the public feed resource with persistence support.
     */
    @Autowired
    public RssLiteResource(AppRuntime runtime, ObjectMapper objectMapper, FeedStore feedStore) {
        this.runtime = runtime;
        this.cacheService = runtime.cacheService();
        this.feedFetcher = new FeedFetcher(feedStore, runtime.fetchCoordinator());
        this.feedStore = feedStore;
        RssRenderer rss = new RssRenderer();
        JsonRenderer json = new JsonRenderer(objectMapper);
        JsonFeedRenderer jsonFeed = new JsonFeedRenderer(objectMapper);
        this.renderers = Map.of(rss.format(), rss, json.format(), json, jsonFeed.format(), jsonFeed);
    }

    /** Convenience constructor for unit tests; disables persistence. */
    RssLiteResource(AppRuntime runtime, ObjectMapper objectMapper) {
        this(runtime, objectMapper, null);
    }

    // Explicit HEAD prevents Spring from preferring the GET feed catch-all for retired subpaths.
    @RequestMapping(
            path = {"/reader/radar", "/reader/radar/**", "/radar.css", "/radar.js", "/radar-community.js",
                    "/index/feishu", "/index/feishu/", "/index/feishu/category", "/index/feishu/category/",
                    "/index/feishu/test", "/index/feishu/test/",
                    "/index/items/summarize-batch", "/index/items/summarize-batch/",
                    "/index/users/{id:[0-9]+}/content", "/index/users/{id:[0-9]+}/content/",
                    "/index/users/{id:[0-9]+}/content/{tab:bookmarks|read|feedback}",
                    "/index/users/{id:[0-9]+}/content/{tab:bookmarks|read|feedback}/"},
            method = {RequestMethod.GET, RequestMethod.HEAD, RequestMethod.POST})
    public ResponseEntity<Void> retiredPaths() {
        return ResponseEntity.status(HttpStatus.GONE).cacheControl(CacheControl.noStore()).build();
    }

    public ResponseEntity<?> get(String routePath, String format, String limit) {
        return get(routePath, format, limit, null);
    }

    /**
     * Resolves a route, applies common parameters, and returns the requested feed format.
     *
     * @param routePath path captured from the root resource
     * @param format optional output format, {@code rss}, {@code json} or {@code jsonfeed}
     * @param limit optional maximum number of items to include
     * @param key RSS key supplied by the caller, retained on same-site feed redirects
     * @return rendered feed response or structured error response
     */
    @GetMapping("/{*routePath}")
    public ResponseEntity<?> get(
            @PathVariable(required = false) String routePath,
            @RequestParam(required = false) String format,
            @RequestParam(required = false) String limit,
            @RequestParam(name = AuthFilter.FEED_KEY_PARAM, required = false) String key) {
        String requested = normalizePath(routePath);
        String path = runtime.routeConfigStore().canonicalPath(requested);
        if (!requested.equals(path) && !requested.startsWith("/newsnow/")) {
            return movedFeed(path, format, limit, key);
        }
        // Open the daily reader by default; keep the legacy administration shortcut.
        if ("/".equals(path) || "/admin".equals(path)) {
            return ResponseEntity.status(HttpStatus.FOUND)
                    .header(HttpHeaders.LOCATION, "/".equals(path) ? "/reader" : "/index")
                    .build();
        }
        String outputFormat = format == null || format.isBlank() ? "rss" : format;
        int itemLimit = 0;
        log.info("[req] {} format={} limit={}", path, format == null ? "rss" : format, limit == null ? "-" : limit);
        try {
            if (!renderers.containsKey(outputFormat)) {
                throw new RouteException(RouteError.INVALID_PARAMETER, "unsupported format: " + outputFormat);
            }
            itemLimit = parseLimit(limit);
            RouteConfig config = runtime.routeConfigStore().get(path);
            RouteMatch match = runtime.resolveRoute(path, config.sourcePath());
            if (!config.enabled()) {
                throw new RouteException(RouteError.ROUTE_DISABLED, "route is disabled: " + path);
            }
            RouteContext context = new RouteContext(
                    path,
                    match.context().pathParams(),
                    Map.of(),
                    Duration.ofSeconds(config.detailCacheTtlSeconds()),
                    config.feedUrl());
            String cacheKey = path
                    + "?source=" + URLEncoder.encode(config.sourcePath(), StandardCharsets.UTF_8)
                    + "&feedUrl=" + URLEncoder.encode(
                            config.feedUrl() == null ? "" : config.feedUrl(), StandardCharsets.UTF_8)
                    + "&routeTtl=" + config.routeCacheTtlSeconds()
                    + "&detailTtl=" + config.detailCacheTtlSeconds();
            boolean[] cacheHit = {true};
            Feed feed = cacheService.getRouteFeed(
                    cacheKey,
                    Duration.ofSeconds(config.routeCacheTtlSeconds()),
                    () -> { cacheHit[0] = false; return feedFetcher.fetch(match, context, path); });
            log.info("[req] {} → {} ({} items)", path, cacheHit[0] ? "cache" : "fetched", feed.items().size());
            feed = applyLimit(feed, itemLimit);
            if (feedStore != null) {
                try {
                    List<FeedItem> merged = feedStore.aiCache().mergeExtracts(feed.items());
                    if (merged != feed.items()) {
                        feed = new Feed(feed.title(), feed.link(), feed.description(), merged);
                    }
                } catch (Exception e) {
                    log.warn("mergeExtracts failed for {}: {}", path, e.getMessage());
                }
            }
            return render(feed, outputFormat, config.routeCacheTtlSeconds());
        } catch (RouteException e) {
            log.warn("[req] {} → error {} {}", path, e.error(), e.getMessage());
            if (feedStore != null && isRecoverableUpstreamError(e)) {
                try {
                    Optional<Feed> offline = feedStore.offlineFeed(path);
                    if (offline.isPresent()) {
                        log.info("[req] {} → offline fallback", path);
                        return render(applyLimit(offline.get(), itemLimit), outputFormat, 60);
                    }
                } catch (Exception dbEx) {
                    log.warn("offline fallback failed for {}: {}", path, dbEx.getMessage());
                }
            }
            return error(e.error(), e.getMessage());
        } catch (Exception e) {
            log.warn("[req] {} → renderer error {}", path, e.getMessage());
            return error(RouteError.RENDERER_FAILED, e.getMessage());
        }
    }

    // ── private helpers ───────────────────────────────────────────────────────

    private static ResponseEntity<Void> movedFeed(String path, String format, String limit, String key) {
        var query = new StringJoiner("&", "?", "").setEmptyValue("");
        if (format != null) query.add("format=" + URLEncoder.encode(format, StandardCharsets.UTF_8));
        if (limit != null) query.add("limit=" + URLEncoder.encode(limit, StandardCharsets.UTF_8));
        if (key != null) query.add(AuthFilter.FEED_KEY_PARAM + "=" + URLEncoder.encode(key, StandardCharsets.UTF_8));
        return ResponseEntity.status(HttpStatus.MOVED_PERMANENTLY)
                .header(HttpHeaders.LOCATION, path + query)
                .cacheControl(CacheControl.noStore()).build();
    }

    private static Feed applyLimit(Feed feed, int limit) {
        if (limit <= 0 || feed.items().size() <= limit) return feed;
        return new Feed(feed.title(), feed.link(), feed.description(), feed.items().subList(0, limit));
    }

    private ResponseEntity<?> render(Feed feed, String outputFormat, int cacheTtlSeconds) {
        FeedRenderer renderer = renderers.get(outputFormat);
        if (renderer == null) {
            throw new RouteException(RouteError.INVALID_PARAMETER, "unsupported format: " + outputFormat);
        }
        try {
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(renderer.contentType()))
                    // Feeds require a token, so shared caches must not reuse them across users.
                    .header(HttpHeaders.CACHE_CONTROL,
                            "private, max-age=" + cacheTtlSeconds + ", stale-while-revalidate=60")
                    .body(renderer.render(feed));
        } catch (RouteException e) {
            throw e;
        } catch (Exception e) {
            throw new RouteException(RouteError.RENDERER_FAILED, e.getMessage(), e);
        }
    }

    private static boolean isRecoverableUpstreamError(RouteException e) {
        return switch (e.error()) {
            case UPSTREAM_REQUEST_FAILED, UPSTREAM_INVALID_CONTENT,
                 PARSER_FAILED, EMPTY_FEED -> true;
            default -> false;
        };
    }

    private int parseLimit(String limit) {
        if (limit == null || limit.isBlank()) return 0;
        try {
            int parsed = Integer.parseInt(limit);
            if (parsed < 1) throw new RouteException(RouteError.INVALID_PARAMETER, "limit must be positive");
            return parsed;
        } catch (NumberFormatException e) {
            throw new RouteException(RouteError.INVALID_PARAMETER, "limit must be a number");
        }
    }

    private String normalizePath(String routePath) {
        if (routePath == null || routePath.isBlank()) return "/";
        return routePath.startsWith("/") ? routePath : "/" + routePath;
    }

    private ResponseEntity<Map<String, String>> error(RouteError error, String detail) {
        return ResponseEntity.status(HttpStatus.valueOf(error.statusCode()))
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.LOCATION, URI.create("/").toString())
                .body(Map.of("error", error.message(), "detail", detail));
    }
}
