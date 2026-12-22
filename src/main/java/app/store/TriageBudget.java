package app.store;

import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.List;

/** Charges article appearances before dispatch. A crash can waste credit but cannot refund it. */
public final class TriageBudget {
    public static final int MAX_ARTICLES = 100;
    private final FeedStore store;

    TriageBudget(FeedStore store) {
        this.store = store;
    }

    static void createSchema(Statement s) throws SQLException {
        s.execute("""
                CREATE TABLE IF NOT EXISTS triage_usage (
                    day TEXT PRIMARY KEY, screened INTEGER NOT NULL, finalists INTEGER NOT NULL
                )""");
        s.execute("""
                CREATE TABLE IF NOT EXISTS triage_seen (
                    day TEXT NOT NULL, article INTEGER NOT NULL, PRIMARY KEY(day, article)
                )""");
        s.execute("""
                CREATE TABLE IF NOT EXISTS triage_pause (
                    id INTEGER PRIMARY KEY CHECK(id = 1), reason TEXT NOT NULL, until_epoch INTEGER NOT NULL
                )""");
    }

    public boolean paused(Instant now) throws SQLException {
        synchronized (store) {
            try (var ps = store.conn.prepareStatement("SELECT until_epoch FROM triage_pause WHERE id = 1");
                 var rs = ps.executeQuery()) {
                return rs.next() && rs.getLong(1) > now.getEpochSecond();
            }
        }
    }

    public void pause(boolean quota, Instant until) throws SQLException {
        synchronized (store) {
            try (var ps = store.conn.prepareStatement("""
                    INSERT OR REPLACE INTO triage_pause VALUES (1, ?, ?)
                    """)) {
                ps.setString(1, quota ? "quota" : "rate");
                ps.setLong(2, until.getEpochSecond());
                ps.executeUpdate();
            }
        }
    }

    private static int released(ZonedDateTime now) {
        return (now.getHour() + 1) * 4;
    }

    public record Usage(int screened, int finalists, int articles, int available) {}

    public Usage usage(ZonedDateTime now) throws SQLException {
        synchronized (store) {
            try (var ps = store.conn.prepareStatement("""
                    SELECT screened, finalists, (SELECT count(*) FROM triage_seen s WHERE s.day = u.day)
                    FROM triage_usage u WHERE day = ?
                    """)) {
                ps.setString(1, now.toLocalDate().toString());
                try (var rs = ps.executeQuery()) {
                    if (!rs.next()) return new Usage(0, 0, 0, released(now));
                    int available = Math.min(MAX_ARTICLES - rs.getInt(3), released(now) - rs.getInt(1));
                    return new Usage(rs.getInt(1), rs.getInt(2), rs.getInt(3), Math.max(0, available));
                }
            }
        }
    }

    public static final class Exhausted extends RuntimeException {}

    public LocalDate charge(Clock clock, List<String> links, boolean runoff) throws SQLException {
        synchronized (store) {
            ZonedDateTime now = ZonedDateTime.now(clock);
            store.inTransaction(() -> {
                String day = now.toLocalDate().toString();
                try (var ps = store.conn.prepareStatement("""
                        INSERT INTO triage_usage(day, screened, finalists) VALUES (?, ?, ?)
                        ON CONFLICT(day) DO UPDATE SET screened = screened + excluded.screened,
                            finalists = finalists + excluded.finalists
                        """)) {
                    ps.setString(1, day);
                    ps.setInt(2, runoff ? 0 : links.size());
                    ps.setInt(3, runoff ? links.size() : 0);
                    ps.executeUpdate();
                }
                try (var ps = store.conn.prepareStatement("""
                        INSERT INTO triage_seen VALUES (?, (SELECT id FROM feed_items WHERE item_link = ?))
                        ON CONFLICT(day, article) DO NOTHING
                        """)) {
                    for (String link : links) {
                        ps.setString(1, day);
                        ps.setString(2, link);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                Usage used = usage(now);
                if (used.articles() > MAX_ARTICLES || used.finalists() > 192
                        || (!runoff && used.screened() > released(now)))
                    throw new Exhausted();
                try (var ps = store.conn.prepareStatement("DELETE FROM triage_seen WHERE day < ?")) {
                    ps.setString(1, now.minusDays(2).toLocalDate().toString());
                    ps.executeUpdate();
                }
                return null;
            });
            // A SQLite writer outside this process can hold the transaction across midnight.
            if (!now.toLocalDate().equals(LocalDate.now(clock))) throw new Exhausted();
            return now.toLocalDate();
        }
    }
}
