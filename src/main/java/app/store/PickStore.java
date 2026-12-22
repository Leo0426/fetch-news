package app.store;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Triage labels ({@code item_picks}) and readers' 准/不准 verdicts on them ({@code pick_feedback}).
 */
public final class PickStore {
    private static final int PRUNE_BATCH = 512;
    private final FeedStore store;
    private final TriageBudget budget;
    private long pruneCursor;

    public TriageBudget budget() {
        return budget;
    }

    PickStore(FeedStore store) {
        this.store = store;
        budget = new TriageBudget(store);
    }

    static void createSchema(Statement s) throws SQLException {
        TriageBudget.createSchema(s);
        s.execute("CREATE INDEX IF NOT EXISTS triage_recent ON feed_items(first_seen_at DESC, id DESC)");
        s.execute("""
                CREATE TABLE IF NOT EXISTS item_picks (
                    item_link        TEXT PRIMARY KEY,
                    category         TEXT NOT NULL,
                    evaluated_at     TEXT NOT NULL,
                    model            TEXT,
                    must_know_reason TEXT,
                    quality_reason   TEXT
                )""");
        s.execute("""
                CREATE TABLE IF NOT EXISTS triage_inputs (
                    item_link TEXT PRIMARY KEY,
                    fingerprint TEXT NOT NULL,
                    pending INTEGER NOT NULL,
                    must_know TEXT,
                    quality TEXT
                )""");
        s.execute("""
                CREATE INDEX IF NOT EXISTS current_picks ON item_picks(category)
                WHERE must_know_reason IS NOT NULL OR quality_reason IS NOT NULL""");
        s.execute("""
                CREATE INDEX IF NOT EXISTS recent_picks ON item_picks(evaluated_at)
                WHERE must_know_reason IS NOT NULL OR quality_reason IS NOT NULL""");
        s.execute("""
                CREATE TABLE IF NOT EXISTS pick_feedback (
                    user_id    INTEGER NOT NULL,
                    item_link  TEXT NOT NULL,
                    kind       TEXT NOT NULL,
                    verdict    TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    PRIMARY KEY (user_id, item_link, kind)
                )""");
    }

    /** Include active checkpoints beyond the discovery limit, even when a busy feed fills the window. */
    public List<StoredItem> window(Instant since) throws SQLException {
        return store.read(conn -> {
            List<StoredItem> result = new ArrayList<>();
            try (var ps = conn.prepareStatement(FeedStore.selectItems("""
                    FROM feed_items WHERE id IN (
                        SELECT id FROM feed_items WHERE first_seen_at >= ?
                        ORDER BY first_seen_at DESC, id DESC LIMIT 500
                    )
                    UNION SELECT %s FROM feed_items f
                    JOIN (SELECT item_link FROM triage_inputs
                          UNION SELECT item_link FROM item_picks
                          WHERE evaluated_at >= ? AND (must_know_reason IS NOT NULL OR quality_reason IS NOT NULL)) a
                      ON a.item_link = f.item_link
                    WHERE f.first_seen_at >= ?
                    """.formatted(FeedStore.itemColumns("f."))))) {
                ps.setString(1, since.toString());
                ps.setString(2, since.toString());
                ps.setString(3, since.toString());
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) result.add(FeedStore.readStoredItem(rs));
                }
            }
            return result;
        });
    }

    /** Walk a bounded rowid range per scan, including orphaned and unfinished batches. */
    public void pruneInputs(Instant since) throws SQLException {
        synchronized (store) {
            long end;
            boolean more;
            try (PreparedStatement ps = store.conn.prepareStatement("""
                    SELECT max(rowid), count(*) FROM (
                        SELECT rowid FROM triage_inputs WHERE rowid > ? ORDER BY rowid LIMIT ?
                    )
                    """)) {
                ps.setLong(1, pruneCursor);
                ps.setInt(2, PRUNE_BATCH);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    end = rs.getLong(1);
                    more = rs.getInt(2) == PRUNE_BATCH;
                }
            }
            if (end > pruneCursor) {
                try (PreparedStatement ps = store.conn.prepareStatement("""
                        DELETE FROM triage_inputs WHERE rowid > ? AND rowid <= ?
                          AND NOT EXISTS (SELECT 1 FROM feed_items f
                                          WHERE f.item_link = triage_inputs.item_link AND f.first_seen_at >= ?)
                        """)) {
                    ps.setLong(1, pruneCursor);
                    ps.setLong(2, end);
                    ps.setString(3, since.toString());
                    ps.executeUpdate();
                }
            }
            pruneCursor = more ? end : 0;
        }
    }

    public void retireDisplaced(Instant since, Set<String> candidates, Set<String> reprints,
                                Function<String, String> categoryOf) throws SQLException {
        List<String> displaced = new ArrayList<>();
        synchronized (store) {
            try (PreparedStatement ps = store.conn.prepareStatement("""
                    SELECT p.item_link, p.category, f.route_path
                    FROM item_picks p JOIN feed_items f ON f.item_link = p.item_link
                    WHERE (must_know_reason IS NOT NULL OR quality_reason IS NOT NULL)
                      AND p.evaluated_at >= ? AND f.first_seen_at >= ?
                    """)) {
                ps.setString(1, since.toString());
                ps.setString(2, since.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String link = rs.getString(1);
                        if (reprints.contains(link) || (!candidates.contains(link)
                                && !rs.getString(2).equals(categoryOf.apply(rs.getString(3))))) {
                            displaced.add(link);
                        }
                    }
                }
            }
            if (displaced.isEmpty()) return;
            store.inTransaction(() -> {
                for (String link : displaced) retireWinners("p.item_link", link, since);
                return null;
            });
        }
    }

    public record Evaluation(String fingerprint, boolean pending, ItemPick pick) {}

    /** Completed inputs compete only through their published labels. A losing nomination stays retired. */
    public Map<String, Evaluation> evaluations(List<String> links) throws SQLException {
        synchronized (store) {
            Map<String, Evaluation> result = new HashMap<>();
            String placeholders = String.join(",", Collections.nCopies(links.size(), "?"));
            try (PreparedStatement ps = store.conn.prepareStatement("""
                    SELECT t.item_link, fingerprint, pending,
                           CASE WHEN pending THEN must_know ELSE must_know_reason END,
                           CASE WHEN pending THEN quality ELSE quality_reason END
                    FROM triage_inputs t LEFT JOIN item_picks p USING(item_link)
                    WHERE t.item_link IN (%s)
                    """.formatted(placeholders))) {
                for (int i = 0; i < links.size(); i++) ps.setString(i + 1, links.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.put(rs.getString(1), new Evaluation(rs.getString(2), rs.getBoolean(3),
                                new ItemPick(rs.getString(4), rs.getString(5))));
                    }
                }
            }
            return result;
        }
    }

    public void stageBatch(Map<String, Evaluation> batch) throws SQLException {
        synchronized (store) {
            store.inTransaction(() -> {
                try (PreparedStatement ps = store.conn.prepareStatement("""
                        INSERT OR REPLACE INTO triage_inputs(item_link, fingerprint, pending, must_know, quality)
                        VALUES (?, ?, 1, ?, ?)
                        """)) {
                    for (var entry : batch.entrySet()) {
                        Evaluation evaluation = entry.getValue();
                        ps.setString(1, entry.getKey());
                        ps.setString(2, evaluation.fingerprint());
                        ps.setString(3, evaluation.pick().mustKnowReason());
                        ps.setString(4, evaluation.pick().qualityReason());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                return null;
            });
        }
    }

    /**
     * Returns which of {@code links} were evaluated as part of {@code category}; an article triaged
     * under a category that has since been renamed or regrouped counts as unseen.
     */
    public Set<String> triagedLinks(List<String> links, String category) throws SQLException {
        synchronized (store) {
            Set<String> result = new HashSet<>();
            if (links.isEmpty()) return result;
            String placeholders = String.join(",", Collections.nCopies(links.size(), "?"));
            try (PreparedStatement ps = store.conn.prepareStatement(
                    "SELECT item_link FROM item_picks WHERE category = ? AND item_link IN (" + placeholders + ")")) {
                ps.setString(1, category);
                for (int i = 0; i < links.size(); i++) ps.setString(i + 2, links.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) result.add(rs.getString("item_link"));
                }
            }
            return result;
        }
    }

    /** Returns picks for the given links; links evaluated without a pick are omitted. */
    public Map<String, ItemPick> labels(List<String> links) throws SQLException {
        return store.read(conn -> {
            Map<String, ItemPick> result = new HashMap<>();
            if (links.isEmpty()) return result;
            String placeholders = String.join(",", Collections.nCopies(links.size(), "?"));
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT item_link, must_know_reason, quality_reason FROM item_picks
                    WHERE (must_know_reason IS NOT NULL OR quality_reason IS NOT NULL) AND item_link IN (%s)
                    """.formatted(placeholders))) {
                for (int i = 0; i < links.size(); i++) ps.setString(i + 1, links.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.put(rs.getString("item_link"),
                                new ItemPick(rs.getString("must_know_reason"), rs.getString("quality_reason")));
                    }
                }
            }
            return result;
        });
    }

    /**
     * Records one triage pass over a category: every evaluated link is stored, and its previous
     * pick is replaced, so re-ranking a window can move a label to a more important article.
     */
    public void saveTriage(String category, List<String> evaluated, Map<String, ItemPick> picks,
                                        String model, Instant evaluatedAt) throws SQLException {
        publish(category, evaluated, picks, model, evaluatedAt, null);
    }

    public void publish(String category, List<String> evaluated, Map<String, ItemPick> picks,
                        String model, Instant evaluatedAt, Instant since) throws SQLException {
        synchronized (store) {
            store.inTransaction(() -> {
                if (since != null) retireWinners("p.category", category, since);
                // Feedback can commit after the model answered but before publication acquired the store lock.
                Set<String> noMust = rejected(evaluated, PickKind.MUST_KNOW);
                Set<String> noQuality = rejected(evaluated, PickKind.QUALITY);
                try (PreparedStatement ps = store.conn.prepareStatement("""
                        UPDATE triage_inputs SET pending = 0, must_know = NULL, quality = NULL
                        WHERE pending AND item_link IN (%s)
                        """.formatted(String.join(",", Collections.nCopies(evaluated.size(), "?"))))) {
                    for (int i = 0; i < evaluated.size(); i++) ps.setString(i + 1, evaluated.get(i));
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = store.conn.prepareStatement("""
                        INSERT INTO item_picks(item_link, category, evaluated_at, model, must_know_reason, quality_reason)
                        VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT(item_link) DO UPDATE SET
                            category = excluded.category, evaluated_at = excluded.evaluated_at, model = excluded.model,
                            must_know_reason = excluded.must_know_reason, quality_reason = excluded.quality_reason
                        """)) {
                    for (String link : evaluated) {
                        ItemPick pick = picks.get(link);
                        ps.setString(1, link);
                        ps.setString(2, category);
                        ps.setString(3, evaluatedAt.toString());
                        ps.setString(4, model);
                        ps.setString(5, pick == null || noMust.contains(link) ? null : pick.mustKnowReason());
                        ps.setString(6, pick == null || noQuality.contains(link) ? null : pick.qualityReason());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                return null;
            });
        }
    }

    // Winners displaced by a scan limit can compete again on re-entry. Never overwrite newer staged input.
    // The publication transaction settles in-window links immediately and leaves displaced winners pending.
    private void retireWinners(String column, String value, Instant since) throws SQLException {
        String recentWinners = """
                SELECT p.item_link, must_know_reason, quality_reason
                FROM item_picks p JOIN feed_items f ON f.item_link = p.item_link
                WHERE %s = ? AND (must_know_reason IS NOT NULL OR quality_reason IS NOT NULL)
                  AND first_seen_at >= ?
                """.formatted(column);
        try (PreparedStatement ps = store.conn.prepareStatement("""
                UPDATE triage_inputs AS t
                SET pending = 1, must_know = w.must_know_reason, quality = w.quality_reason
                FROM (%s) AS w WHERE t.item_link = w.item_link AND t.pending = 0
                """.formatted(recentWinners))) {
            ps.setString(1, value);
            ps.setString(2, since.toString());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = store.conn.prepareStatement("""
                UPDATE item_picks SET must_know_reason = NULL, quality_reason = NULL
                WHERE item_link IN (SELECT item_link FROM (%s))
                """.formatted(recentWinners))) {
            ps.setString(1, value);
            ps.setString(2, since.toString());
            ps.executeUpdate();
        }
    }

    /**
     * Records whether a reader agrees ({@code up}) or disagrees ({@code down}) with a triage label;
     * {@code null} clears the verdict.
     */
    public void setFeedback(long userId, String link, PickKind kind, String verdict, Instant at)
            throws SQLException {
        synchronized (store) {
            if (verdict == null) {
                try (PreparedStatement ps = store.conn.prepareStatement(
                        "DELETE FROM pick_feedback WHERE user_id = ? AND item_link = ? AND kind = ?")) {
                    ps.setLong(1, userId);
                    ps.setString(2, link);
                    ps.setString(3, kind.id());
                    ps.executeUpdate();
                }
                return;
            }
            if (!PickFeedback.VERDICTS.contains(verdict)) throw new IllegalArgumentException("Unknown verdict: " + verdict);
            try (PreparedStatement ps = store.conn.prepareStatement("""
                    INSERT INTO pick_feedback(user_id, item_link, kind, verdict, created_at) VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT(user_id, item_link, kind) DO UPDATE SET verdict = excluded.verdict, created_at = excluded.created_at
                    """)) {
                ps.setLong(1, userId);
                ps.setString(2, link);
                ps.setString(3, kind.id());
                ps.setString(4, verdict);
                ps.setString(5, at.toString());
                ps.executeUpdate();
            }
        }
    }

    /** Returns one reader's verdicts on the given links, keyed by link. */
    public Map<String, PickFeedback> feedback(long userId, List<String> links)
            throws SQLException {
        return store.read(conn -> {
            Map<String, PickFeedback> result = new HashMap<>();
            if (links.isEmpty()) return result;
            String placeholders = String.join(",", Collections.nCopies(links.size(), "?"));
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT item_link, kind, verdict FROM pick_feedback WHERE user_id = ? AND item_link IN (" + placeholders + ")")) {
                ps.setLong(1, userId);
                for (int i = 0; i < links.size(); i++) ps.setString(i + 2, links.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        PickFeedback current = result.getOrDefault(rs.getString("item_link"), PickFeedback.NONE);
                        result.put(rs.getString("item_link"),
                                current.with(PickKind.of(rs.getString("kind")), rs.getString("verdict")));
                    }
                }
            }
            return result;
        });
    }

    /**
     * Returns recent reader verdicts on a category's labels, newest first, at most {@code perBucket}
     * per kind and verdict. Triage shows them to the model as examples of the readers' taste.
     */
    public List<PickFeedback.Example> feedbackExamples(String category, Instant since,
                                                                           int perBucket) throws SQLException {
        synchronized (store) {
            List<PickFeedback.Example> result = new ArrayList<>();
            try (PreparedStatement ps = store.conn.prepareStatement("""
                    SELECT kind, verdict, title FROM (
                        SELECT f.kind, f.verdict, fi.title,
                               ROW_NUMBER() OVER (PARTITION BY f.kind, f.verdict ORDER BY max(f.created_at) DESC) AS n
                        FROM pick_feedback f
                        JOIN item_picks p ON p.item_link = f.item_link
                        JOIN feed_items fi ON fi.item_link = f.item_link
                        WHERE p.category = ? AND f.created_at >= ?
                        GROUP BY f.item_link, f.kind, f.verdict)
                    WHERE n <= ? ORDER BY kind, verdict, n
                    """)) {
                ps.setString(1, category);
                ps.setString(2, since.toString());
                ps.setInt(3, perBucket);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(new PickFeedback.Example(PickKind.of(rs.getString("kind")),
                                rs.getString("verdict"), rs.getString("title")));
                    }
                }
            }
            return result;
        }
    }

    /** Returns links some reader marked as wrongly labelled with {@code kind}. */
    public Set<String> rejected(List<String> links, PickKind kind) throws SQLException {
        synchronized (store) {
            Set<String> result = new HashSet<>();
            if (links.isEmpty()) return result;
            String placeholders = String.join(",", Collections.nCopies(links.size(), "?"));
            try (PreparedStatement ps = store.conn.prepareStatement("SELECT DISTINCT item_link FROM pick_feedback"
                    + " WHERE kind = ? AND verdict = 'down' AND item_link IN (" + placeholders + ")")) {
                ps.setString(1, kind.id());
                for (int i = 0; i < links.size(); i++) ps.setString(i + 2, links.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) result.add(rs.getString("item_link"));
                }
            }
            return result;
        }
    }

    /** Counts one reader's verdicts since {@code since}: [agreed, disagreed]. */
    public int[] countFeedback(long userId, Instant since) throws SQLException {
        return store.read(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT coalesce(sum(verdict = 'up'), 0) AS up, coalesce(sum(verdict = 'down'), 0) AS down
                    FROM pick_feedback WHERE user_id = ? AND created_at >= ?
                    """)) {
                ps.setLong(1, userId);
                ps.setString(2, since.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return new int[]{rs.getInt("up"), rs.getInt("down")};
                }
            }
        });
    }
}
