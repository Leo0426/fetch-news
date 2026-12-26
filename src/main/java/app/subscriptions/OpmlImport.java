package app.subscriptions;

import app.AppRuntime;
import app.core.RouteConfig;
import app.core.RouteException;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

@Service
public final class OpmlImport {
    private static final Pattern PRIVATE = Pattern.compile(
            "(?i)(?:^|[?&;])(?:key|token|access_token|api[_-]?key|auth|password|secret|signature|sig|passkey)=");
    private final AppRuntime runtime;
    private final Cache<DraftKey, Preview> drafts = Caffeine.newBuilder()
            .maximumSize(32).expireAfterWrite(Duration.ofMinutes(10)).build();

    private record DraftKey(long userId, String id) {}

    public record Group(int index, String folder, String category) {}

    public record Row(int index, String name, String url, int group, String reason) {}

    public record Preview(String id, List<Group> groups, List<Row> rows, int available, List<String> topics) {}

    public OpmlImport(AppRuntime runtime) {
        this.runtime = runtime;
    }

    public Preview preview(long userId, byte[] bytes) {
        List<OpmlReader.Entry> entries = OpmlReader.parse(bytes);
        Catalog catalog = catalog();
        Map<String, Group> groups = new LinkedHashMap<>();
        List<Row> rows = new ArrayList<>();
        int available = 0;
        for (var entry : entries) {
            Row row = candidate(entry, rows.size(), groups, catalog);
            rows.add(row);
            if (row.reason() == null) available++;
        }
        var preview = new Preview(UUID.randomUUID().toString(), List.copyOf(groups.values()),
                List.copyOf(rows), available, runtime.topics());
        if (available > 0) drafts.put(new DraftKey(userId, preview.id()), preview);
        return preview;
    }

    private Row candidate(OpmlReader.Entry entry, int index, Map<String, Group> groups, Catalog catalog) {
        String url = entry.url();
        try {
            SubscriptionService.validateRssUrl(url);
        } catch (IllegalArgumentException error) {
            return new Row(index, "第 " + (index + 1) + " 项", null, -1, "地址缺失、无效或含登录信息");
        }
        URI uri = URI.create(url);
        if (uri.getFragment() != null || (uri.getQuery() != null && PRIVATE.matcher(uri.getQuery()).find())) {
            return new Row(index, "第 " + (index + 1) + " 项", null, -1, "地址含密钥参数或片段，已跳过");
        }
        String name = entry.name().isEmpty() ? uri.getHost() : entry.name();
        String reason = catalog.reserve(name, uri);
        if (reason != null) return new Row(index, OpmlReader.shortLabel(name), null, -1, reason);
        Group group = groups.computeIfAbsent(entry.folder(), folder -> {
            String label = folder.substring(folder.lastIndexOf('/') + 1).strip();
            return new Group(groups.size(), folder, runtime.topics().contains(label) ? label : "");
        });
        return new Row(index, name, url, group.index(), null);
    }

    public List<RouteConfig> confirm(long userId, String id, List<Integer> selected, Map<String, String> fields) {
        DraftKey key = new DraftKey(userId, id);
        synchronized (runtime.routeConfigStore()) {
            Preview preview = drafts.getIfPresent(key);
            if (preview == null) throw new IllegalArgumentException("预览已失效，请重新选择 OPML 文件。");
            Set<Integer> ids = new HashSet<>(selected);
            if (ids.isEmpty()) throw new IllegalArgumentException("请至少选择一个来源。");
            Catalog catalog = catalog();
            List<RouteConfig> added = new ArrayList<>();
            for (Row row : preview.rows()) {
                if (row.reason() != null || !ids.remove(row.index())) continue;
                String category = fields.getOrDefault("category" + row.group(),
                        preview.groups().get(row.group()).category());
                if (!category.isEmpty() && !runtime.topics().contains(category)) {
                    throw new IllegalArgumentException("请选择列表中的分类。");
                }
                if (catalog.reserve(row.name(), URI.create(row.url())) != null) continue;
                added.add(new RouteConfig(SubscriptionService.rssPath(row.url()), "/rss", false,
                        RouteConfig.DEFAULT_ROUTE_CACHE_TTL_SECONDS, RouteConfig.DEFAULT_DETAIL_CACHE_TTL_SECONDS,
                        0, null, row.url(), row.name(), false, category));
            }
            if (!ids.isEmpty()) throw new IllegalArgumentException("所选来源无效，请重新预览。");
            runtime.routeConfigStore().addAll(added);
            drafts.invalidate(key);
            return List.copyOf(added);
        }
    }

    private Catalog catalog() {
        var registry = runtime.routeRegistry();
        registry.resolve("/rss");
        Catalog catalog = new Catalog();
        for (RouteConfig config : runtime.routeConfigStore().list(registry.paths())) {
            catalog.names.add(config.displayName().toLowerCase(Locale.ROOT));
            catalog.paths.add(config.path());
            try {
                String url = config.feedUrl() != null ? config.feedUrl() : runtime.rssFeedUrl(config);
                if (url != null) catalog.urls.add(URI.create(url));
            } catch (IllegalArgumentException | RouteException ignored) {
                // An unrelated invalid route must not prevent importing working feeds.
            }
        }
        return catalog;
    }

    private static final class Catalog {
        private final Set<URI> urls = new HashSet<>();
        private final Set<String> paths = new HashSet<>();
        private final Set<String> names = new HashSet<>();

        String reserve(String name, URI url) {
            String path = SubscriptionService.rssPath(url.toString());
            if (urls.contains(url) || paths.contains(path)) return "地址已存在或重复";
            if (name.codePointCount(0, name.length()) > 80) return "来源名称过长";
            if (!names.add(name.toLowerCase(Locale.ROOT))) return "来源名称重复，请在文件中改名";
            urls.add(url);
            paths.add(path);
            return null;
        }
    }
}
