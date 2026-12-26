package app.reader;

import app.store.BookmarkQuery;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Set;

public record BookmarkPage(BookmarkQuery.Result result, Set<String> read, String error) {
    public BookmarkQuery filter() {
        return result.filter();
    }

    public String readState(String link) {
        if (read == null) return "unknown";
        return read.contains(link) ? "true" : "false";
    }

    public String tagUrl(String label) {
        return url(new BookmarkQuery(filter().state(), label, 1, 0));
    }

    public String pageUrl(int number) {
        return url(new BookmarkQuery(filter().state(), filter().tag(), number, filter().through()));
    }

    static String url(BookmarkQuery filter) {
        String url = "/reader/bookmarks?state=" + filter.state();
        if (!filter.tag().isEmpty()) url += "&tag=" + URLEncoder.encode(filter.tag(), StandardCharsets.UTF_8);
        if (filter.through() > 0) url += "&through=" + filter.through();
        if (filter.page() > 1) url += "&page=" + filter.page();
        return url;
    }
}
