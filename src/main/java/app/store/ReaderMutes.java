package app.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

public final class ReaderMutes {
    public static final int LIMIT = 50;
    static final String VISIBLE = """
            AND NOT EXISTS (
                SELECT 1 FROM reader_mutes m
                WHERE m.user_id = ? AND (m.source = '' OR m.source = feed_items.route_path)
                  AND (m.term = '' OR instr(lower(feed_items.title), lower(m.term)) > 0)
            )
            """;
    private final FeedStore store;

    ReaderMutes(FeedStore store) {
        this.store = store;
    }

    public record Rule(String source, String term) {
        public Rule {
            source = source.strip();
            term = term.strip();
            if (source.isEmpty() && term.isEmpty()) throw new IllegalArgumentException("请输入标题关键词或选择来源。");
            if (term.codePointCount(0, term.length()) > 80 || term.codePoints().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("关键词最多 80 个字符，不能包含控制字符。");
            }
            if (!source.isEmpty() && (!source.startsWith("/") || source.length() > 2048)) {
                throw new IllegalArgumentException("请选择有效的文章来源。");
            }
        }
    }

    static void createSchema(Statement statement) throws SQLException {
        statement.execute("""
                CREATE TABLE IF NOT EXISTS reader_mutes (
                    user_id INTEGER NOT NULL,
                    source TEXT NOT NULL,
                    term TEXT NOT NULL COLLATE NOCASE,
                    PRIMARY KEY (user_id, source, term)
                ) WITHOUT ROWID
                """);
    }

    public List<Rule> rules(long userId) throws SQLException {
        return store.read(conn -> {
            List<Rule> rules = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT source, term FROM reader_mutes WHERE user_id = ? ORDER BY source, term")) {
                ps.setLong(1, userId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) rules.add(new Rule(rs.getString(1), rs.getString(2)));
                }
            }
            return List.copyOf(rules);
        });
    }

    public List<String> sources() throws SQLException {
        return store.read(conn -> {
            List<String> sources = new ArrayList<>();
            try (Statement s = conn.createStatement();
                 ResultSet rs = s.executeQuery("SELECT DISTINCT route_path FROM feed_items ORDER BY route_path")) {
                while (rs.next()) sources.add(rs.getString(1));
            }
            return List.copyOf(sources);
        });
    }

    static int count(Connection conn, long userId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT count(*) FROM reader_mutes WHERE user_id = ?")) {
            ps.setLong(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    public void add(long userId, Rule rule) throws SQLException {
        synchronized (store) {
            if (count(store.conn, userId) >= LIMIT) throw new IllegalArgumentException("已达 50 条上限，请先移除一条。");
            try (PreparedStatement ps = store.conn.prepareStatement("""
                    INSERT INTO reader_mutes (user_id, source, term)
                    SELECT id, ?, ? FROM users
                    WHERE id = ? AND (? = '' OR EXISTS (SELECT 1 FROM feed_items WHERE route_path = ?))
                    ON CONFLICT DO NOTHING
                    """)) {
                ps.setString(1, rule.source());
                ps.setString(2, rule.term());
                ps.setLong(3, userId);
                ps.setString(4, rule.source());
                ps.setString(5, rule.source());
                if (ps.executeUpdate() == 0) throw new IllegalArgumentException("这条规则已存在，或来源已失效。");
            }
        }
    }

    public void remove(long userId, Rule rule) throws SQLException {
        synchronized (store) {
            try (PreparedStatement ps = store.conn.prepareStatement(
                    "DELETE FROM reader_mutes WHERE user_id = ? AND source = ? AND term = ?")) {
                ps.setLong(1, userId);
                ps.setString(2, rule.source());
                ps.setString(3, rule.term());
                ps.executeUpdate();
            }
        }
    }
}
