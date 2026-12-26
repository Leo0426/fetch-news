package app.store;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

public record LibraryFilter(String source, State state, boolean saved, LocalDate from, LocalDate to, long throughId) {
    public enum State { ALL, UNREAD, READ }

    public LibraryFilter {
        if (source.length() > 2048 || (!source.isEmpty() && !source.startsWith("/"))) {
            throw new IllegalArgumentException("来源无效，请重新选择。");
        }
        if (from != null && to != null && from.isAfter(to)) {
            throw new IllegalArgumentException("开始日期不能晚于结束日期。");
        }
        if (throughId < 0) throw new IllegalArgumentException("分页范围无效。");
    }

    void appendTo(StringBuilder sql, List<String> parameters) {
        if (!source.isEmpty()) {
            sql.append(" AND fi.route_path = ?");
            parameters.add(source);
        }
        if (state == State.READ) sql.append(" AND r.item_link IS NOT NULL");
        if (state == State.UNREAD) sql.append(" AND r.item_link IS NULL");
        if (saved) sql.append(" AND b.item_link IS NOT NULL");
        if (from != null) {
            sql.append(" AND rtrim(fi.first_seen_at, 'Z') >= ?");
            parameters.add(boundary(from));
        }
        if (to != null) {
            sql.append(" AND rtrim(fi.first_seen_at, 'Z') < ?");
            parameters.add(boundary(to.plusDays(1)));
        }
        if (throughId > 0) {
            sql.append(" AND fi.id <= ?");
            parameters.add(Long.toString(throughId));
        }
        sql.append('\n');
    }

    // UTC instants have varying fractional precision. Match the entire local boundary second.
    private static String boundary(LocalDate date) {
        String instant = date.atStartOfDay(ZoneId.systemDefault()).toInstant().toString();
        return instant.substring(0, instant.length() - 1);
    }
}
