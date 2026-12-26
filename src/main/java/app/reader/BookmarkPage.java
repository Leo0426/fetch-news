package app.reader;

import app.store.BookmarkedItem;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

public record BookmarkPage(List<BookmarkedItem> items, Set<String> read, List<String> tags,
                           Filter filter, String error) {
    public record Filter(String state, String tag) {
        public Filter {
            if (!"read".equals(state) && !"unread".equals(state)) state = "all";
            if (tag.length() > 48 || tag.codePoints().anyMatch(Character::isISOControl)) tag = "";
        }

        boolean accepts(BookmarkedItem item, Set<String> read) {
            if (!tag.isEmpty() && !item.tags().contains(tag)) return false;
            if (state.equals("all")) return true;
            return read != null && read.contains(item.link()) == state.equals("read");
        }

        public boolean active() {
            return !state.equals("all") || !tag.isEmpty();
        }

        public String url(String label) {
            String encoded = URLEncoder.encode(label, StandardCharsets.UTF_8);
            return "/reader/bookmarks?state=" + state + (label.isEmpty() ? "" : "&tag=" + encoded);
        }
    }

    static BookmarkPage of(List<BookmarkedItem> all, List<String> readLinks, Filter filter, String error) {
        var labels = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (var item : all) labels.addAll(item.tags().values());
        if (!filter.tag().isEmpty()) labels.add(filter.tag());
        var read = readLinks == null ? null : Set.copyOf(readLinks);
        var visible = all.stream().filter(item -> filter.accepts(item, read)).toList();
        return new BookmarkPage(visible, read, List.copyOf(labels), filter, error);
    }

    public String readState(String link) {
        if (read == null) return "unknown";
        return read.contains(link) ? "true" : "false";
    }
}
