package app.store;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

public record BookmarkTags(List<String> values) {
    public BookmarkTags {
        values = List.copyOf(values);
        if (values.size() > 10) throw new IllegalArgumentException("每条收藏最多添加 10 个标签。");
        for (String value : values) {
            if (value.isBlank() || value.contains(",") || value.contains("，")
                    || value.codePoints().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("标签不能包含控制字符或逗号。");
            }
            if (value.codePointCount(0, value.length()) > 24) {
                throw new IllegalArgumentException("每个标签最多 24 个字符。");
            }
        }
    }

    public static BookmarkTags parse(String input) {
        if (input == null || input.isBlank()) return new BookmarkTags(List.of());
        if (input.length() > 1024) throw new IllegalArgumentException("标签内容过长。");
        var seen = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        var tags = new ArrayList<String>();
        for (String part : input.split("[,，]")) {
            String tag = part.strip();
            if (!tag.isEmpty() && seen.add(tag)) tags.add(tag);
        }
        return new BookmarkTags(tags);
    }

    public String text() {
        return String.join(", ", values);
    }

    public boolean contains(String tag) {
        return values.stream().anyMatch(tag::equalsIgnoreCase);
    }
}
