package app.reader;

import app.store.LibraryFilter;
import app.store.LibraryFilter.State;
import app.store.SearchIndex.Order;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Map;

public record LibraryRequest(LibraryFilter filter, String sort, int number, boolean active) {
    static LibraryRequest parse(Map<String, String> params) {
        String state = params.getOrDefault("state", "all");
        String sort = params.getOrDefault("sort", "");
        String source = params.getOrDefault("source", "");
        boolean saved = "1".equals(params.get("saved"));
        try {
            LocalDate from = date(params.get("from"));
            LocalDate to = date(params.get("to"));
            int page = Integer.parseInt(params.getOrDefault("page", "1"));
            long through = Long.parseLong(params.getOrDefault("through", "0"));
            if (page < 1 || page > 1_000_000) throw new IllegalArgumentException("页码无效。");
            State status = switch (state) {
                case "all" -> State.ALL;
                case "read" -> State.READ;
                case "unread" -> State.UNREAD;
                default -> throw new IllegalArgumentException("请选择有效的阅读状态。");
            };
            var filter = new LibraryFilter(source, status, saved, from, to, through);
            boolean active = params.containsKey("state") || !source.isEmpty() || saved || from != null || to != null;
            return new LibraryRequest(filter, sort, page, active);
        } catch (DateTimeException | NumberFormatException e) {
            throw new IllegalArgumentException("请检查日期或页码。");
        }
    }

    private static LocalDate date(String text) {
        if (text == null || text.isEmpty()) return null;
        LocalDate date = LocalDate.parse(text);
        if (date.getYear() < 1 || date.getYear() > 9998) throw new IllegalArgumentException("日期超出可选范围。");
        return date;
    }

    LibraryRequest through(long lastId) {
        if (filter.throughId() > 0) return this;
        var bounded = new LibraryFilter(filter.source(), filter.state(), filter.saved(), filter.from(),
                filter.to(), lastId);
        return new LibraryRequest(bounded, sort, number, active);
    }

    public String state() {
        return filter.state().name().toLowerCase(Locale.ROOT);
    }

    Order order(String query) {
        if ("oldest".equals(sort)) return Order.OLDEST;
        return query.isEmpty() || "recent".equals(sort) ? Order.NEWEST : Order.RELEVANCE;
    }

    public String url(String query, int page, long through) {
        return "/reader/search?" + parameters(query, page, through);
    }

    public boolean sourceUnread() {
        return filter.state() == State.UNREAD && !filter.source().isEmpty() && !filter.saved()
                && filter.from() == null && filter.to() == null && filter.throughId() > 0;
    }

    public String previewUrl() {
        return "/reader/search/read-source?" + parameters("", number, filter.throughId());
    }

    String criteria(String query) {
        return parameters(query, 1, 0);
    }

    private String parameters(String query, int page, long through) {
        StringBuilder url = new StringBuilder("state=").append(state());
        if (!query.isBlank()) url.append("&q=").append(encode(query));
        if (!filter.source().isEmpty()) url.append("&source=").append(encode(filter.source()));
        if (filter.saved()) url.append("&saved=1");
        if (filter.from() != null) url.append("&from=").append(filter.from());
        if (filter.to() != null) url.append("&to=").append(filter.to());
        if ("recent".equals(sort) || "oldest".equals(sort)) url.append("&sort=").append(sort);
        if (through > 0) url.append("&through=").append(through);
        if (page > 1) url.append("&page=").append(page);
        return url.toString();
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }
}
