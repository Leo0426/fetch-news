package app.subscriptions;

import app.AppRuntime;
import app.core.RouteConfig;
import app.core.RouteException;
import app.routes.RssProxyRoute;
import java.net.URI;
import java.util.List;
import java.util.Set;

final class SubscriptionUrls {
    private static final Set<String> BLOG_FEEDS = Set.of("/feed", "/open-source/feed", "/ai-and-ml/feed",
            "/engineering/feed", "/security/feed", "/news-insights/product-news/feed");

    private SubscriptionUrls() {}

    static URI source(AppRuntime runtime, RouteConfig config) {
        try {
            String url = config.feedUrl();
            if (url == null) {
                var match = runtime.resolveRoute(config.path(), config.sourcePath());
                url = match.handler() instanceof RssProxyRoute proxy
                        ? proxy.feedUrl(match.context()) : runtime.rssFeedUrl(config);
            }
            return url == null ? null : identity(URI.create(url));
        } catch (IllegalArgumentException | RouteException ignored) {
            // A broken mount must not block other subscriptions.
            return null;
        }
    }

    static boolean contains(AppRuntime runtime, List<RouteConfig> configs, String url) {
        URI key = identity(URI.create(url));
        return configs.stream().anyMatch(config -> key.equals(source(runtime, config)));
    }

    // Only collapse known publisher endpoints. Query strings may select independent feeds.
    static URI identity(URI uri) {
        if (uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getPort() != -1
                || uri.getRawUserInfo() != null || !"https".equalsIgnoreCase(uri.getScheme())) return uri;
        String path = uri.getRawPath();
        if (path == null) return uri;
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        if ("github.blog".equalsIgnoreCase(uri.getHost()) && BLOG_FEEDS.contains(path)) {
            return URI.create("https://github.blog/feed/");
        }
        if (("36kr.com".equalsIgnoreCase(uri.getHost()) || "www.36kr.com".equalsIgnoreCase(uri.getHost()))
                && (path.equals("/feed") || path.equals("/feed-newsflash"))) {
            return URI.create("https://www.36kr.com/feed");
        }
        return uri;
    }
}
