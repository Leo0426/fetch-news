package app.routes.hot;

import app.core.FeedItem;
import app.core.FetchClient;
import app.core.RouteError;
import app.core.RouteException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class HotBoards {
    private static final Duration FRESH = Duration.ofMinutes(5);
    private static final Duration RETRY = Duration.ofMinutes(1);
    private static final Duration MAX_AGE = Duration.ofHours(6);
    private final Semaphore permits = new Semaphore(4);
    private final Map<String, Slot> slots = new ConcurrentHashMap<>();
    private final HotSources sources;
    private final Clock clock;
    private final Duration timeout;

    public HotBoards(FetchClient client, ObjectMapper mapper) {
        this(client, mapper, Clock.systemUTC(), Duration.ofSeconds(12));
    }

    HotBoards(FetchClient client, ObjectMapper mapper, Clock clock, Duration timeout) {
        sources = new HotSources(client, mapper);
        this.clock = clock;
        this.timeout = timeout;
    }

    public record Result(List<FeedItem> items, Instant updatedAt, RouteError failure, String error) {
        boolean usable(Instant now) {
            return updatedAt != null && updatedAt.plus(MAX_AGE).isAfter(now);
        }
    }

    private static final class Slot {
        private volatile Result result = new Result(List.of(), null, null, "");
        private Instant next = Instant.MIN;
    }

    FeedItem find(String id, String link) {
        var slot = slots.get(id);
        if (slot == null) return null;
        var result = slot.result;
        if (!result.usable(clock.instant())) return null;
        return result.items().stream().filter(item -> item.link().equals(link)).findFirst().orElse(null);
    }

    Result load(String id) {
        var slot = slots.computeIfAbsent(id, ignored -> new Slot());
        synchronized (slot) {
            Instant now = clock.instant();
            if (slot.next.isAfter(now)) {
                if (slot.result.updatedAt() != null && !slot.result.usable(now)) {
                    slot.result = new Result(List.of(), null, slot.result.failure(), slot.result.error());
                }
                return slot.result;
            }
            if (!permits.tryAcquire()) {
                return failed(slot, RouteError.UPSTREAM_REQUEST_FAILED, "其他榜单正在刷新，请稍后重试", Duration.ZERO);
            }
            var task = new FutureTask<>(() -> loadItems(id));
            Thread.startVirtualThread(() -> {
                try {
                    task.run();
                } finally {
                    permits.release();
                }
            });
            try {
                List<FeedItem> items = task.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
                slot.result = new Result(items, clock.instant(), null, "");
                slot.next = slot.result.updatedAt().plus(FRESH);
                return slot.result;
            } catch (TimeoutException e) {
                task.cancel(true);
                return failed(slot, RouteError.UPSTREAM_REQUEST_FAILED, "来源响应超时", RETRY);
            } catch (InterruptedException e) {
                task.cancel(true);
                Thread.currentThread().interrupt();
                return failed(slot, RouteError.UPSTREAM_REQUEST_FAILED, "刷新中断", RETRY);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof RouteException ex) {
                    String message = switch (ex.error()) {
                        case EMPTY_FEED -> "来源未返回可用条目";
                        case UPSTREAM_REQUEST_FAILED -> restricted(ex)
                                ? HotRoute.restrictedHint(id) : "暂时无法连接来源";
                        default -> "来源未提供可解析的公开榜单";
                    };
                    return failed(slot, ex.error(), message, RETRY);
                }
                return failed(slot, RouteError.UPSTREAM_INVALID_CONTENT, "来源未提供可解析的公开榜单", RETRY);
            }
        }
    }

    private static boolean restricted(RouteException ex) {
        String message = ex.getMessage();
        return message != null && (message.endsWith("401") || message.endsWith("403")
                || message.endsWith("429") || message.equals("restricted"));
    }

    private Result failed(Slot slot, RouteError failure, String error, Duration delay) {
        Instant now = clock.instant();
        var old = slot.result;
        slot.next = now.plus(delay);
        slot.result = old.usable(now) ? new Result(old.items(), old.updatedAt(), failure, error)
                : new Result(List.of(), null, failure, error);
        return slot.result;
    }

    private List<FeedItem> loadItems(String id) throws Exception {
        var seen = new HashSet<String>();
        var items = sources.fetch(id).stream()
                .filter(item -> item.title() != null && !item.title().isBlank())
                .filter(item -> webLink(item.link()) && seen.add(item.link()))
                .toList();
        if (items.isEmpty()) throw new RouteException(RouteError.EMPTY_FEED);
        return items;
    }

    private static boolean webLink(String link) {
        if (link == null) return false;
        try {
            URI uri = URI.create(link);
            return uri.getHost() != null && uri.getRawUserInfo() == null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
