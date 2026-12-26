package app.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Creates and migrates the core tables; feature modules add their own tables through their createSchema.
 */
public final class FeedSchema {
    private final FeedStore store;

    FeedSchema(FeedStore store) {
        this.store = store;
    }

    private static void initializeSources(Statement s, boolean legacyItems) throws SQLException {
        boolean upgrade;
        try (ResultSet tables = s.executeQuery("PRAGMA main.table_list('feed_item_sources')")) {
            boolean exists = tables.next();
            upgrade = exists && !tables.getBoolean("wr");
            if (exists && !upgrade && !legacyItems) return;
        }
        if (upgrade) {
            s.execute("ALTER TABLE feed_item_sources RENAME TO feed_item_sources_legacy");
        }
        s.execute("""
                CREATE TABLE IF NOT EXISTS feed_item_sources (
                    item_link TEXT NOT NULL,
                    route_path TEXT NOT NULL,
                    first_seen_at TEXT NOT NULL,
                    last_seen_at TEXT NOT NULL,
                    PRIMARY KEY (item_link, route_path)
                ) WITHOUT ROWID
                """);
        if (upgrade) {
            s.execute("""
                    INSERT INTO feed_item_sources (item_link, route_path, first_seen_at, last_seen_at)
                    SELECT item_link, route_path, first_seen_at, last_seen_at FROM feed_item_sources_legacy
                    """);
            s.execute("DROP TABLE feed_item_sources_legacy");
        }
        // Keep existing per-route timestamps even when the article has since appeared elsewhere.
        s.execute("""
                INSERT INTO feed_item_sources (item_link, route_path, first_seen_at, last_seen_at)
                SELECT item_link, route_path, first_seen_at, last_seen_at FROM feed_items WHERE true
                ON CONFLICT(item_link, route_path) DO NOTHING
                """);
    }

    void initializeSchema() throws SQLException {
        boolean migratedItems = hasOldFeedItemsSchema();
        try (Statement s = store.conn.createStatement()) {
            s.execute("""
                    CREATE TABLE IF NOT EXISTS feed_items (
                        id            INTEGER PRIMARY KEY AUTOINCREMENT,
                        route_path    TEXT    NOT NULL,
                        item_link     TEXT    NOT NULL,
                        title         TEXT,
                        description   TEXT,
                        author        TEXT,
                        pub_date      TEXT,
                        categories    TEXT,
                        first_seen_at TEXT    NOT NULL,
                        last_seen_at  TEXT    NOT NULL,
                        image         TEXT,
                        UNIQUE(item_link)
                    )""");
            // Capture every legacy route before global URL deduplication discards duplicate articles.
            initializeSources(s, migratedItems);
            addColumnIfMissing(s, "feed_items", "image", "TEXT");
            if (migratedItems) migrateToGlobalLinkDedup(s);
            s.execute("""
                    CREATE INDEX IF NOT EXISTS idx_feed_items_route
                        ON feed_items(route_path, last_seen_at DESC)""");
            s.execute("""
                    CREATE TABLE IF NOT EXISTS fetch_log (
                        id             INTEGER PRIMARY KEY AUTOINCREMENT,
                        route_path     TEXT    NOT NULL,
                        fetched_at     TEXT    NOT NULL,
                        duration_ms    INTEGER NOT NULL,
                        item_count     INTEGER NOT NULL,
                        new_item_count INTEGER NOT NULL,
                        status         TEXT    NOT NULL,
                        error_detail   TEXT
                    )""");
            s.execute("""
                    CREATE INDEX IF NOT EXISTS idx_fetch_log_route
                        ON fetch_log(route_path, fetched_at DESC)""");
            s.execute("""
                    CREATE INDEX IF NOT EXISTS idx_fetch_log_time
                        ON fetch_log(fetched_at DESC)""");
            s.execute("""
                    CREATE TABLE IF NOT EXISTS http_feed_snapshots (
                        url           TEXT PRIMARY KEY NOT NULL,
                        body          TEXT NOT NULL,
                        etag          TEXT,
                        last_modified TEXT
                    )""");
            s.execute("""
                    CREATE TABLE IF NOT EXISTS feed_refresh_states (
                        route_path           TEXT NOT NULL,
                        feed_url             TEXT NOT NULL,
                        last_checked_at      TEXT,
                        last_success_at      TEXT,
                        last_changed_at      TEXT,
                        next_retry_at        TEXT,
                        consecutive_failures INTEGER NOT NULL,
                        last_http_status     INTEGER NOT NULL,
                        response_bytes       INTEGER NOT NULL,
                        last_duration_ms     INTEGER NOT NULL,
                        last_error           TEXT,
                        content_fingerprint  TEXT,
                        PRIMARY KEY (route_path, feed_url)
                    )""");
            s.execute("""
                    CREATE TABLE IF NOT EXISTS ai_extracts (
                        item_link  TEXT PRIMARY KEY,
                        content    TEXT NOT NULL,
                        model      TEXT NOT NULL,
                        created_at TEXT NOT NULL
                    )""");
            s.execute("""
                    CREATE TABLE IF NOT EXISTS ai_summaries (
                        item_link  TEXT PRIMARY KEY,
                        summary    TEXT NOT NULL,
                        model      TEXT NOT NULL,
                        created_at TEXT NOT NULL
                    )""");
            s.execute("""
                    CREATE TABLE IF NOT EXISTS cover_backfill_state (
                        id INTEGER PRIMARY KEY CHECK (id = 1),
                        version INTEGER NOT NULL,
                        last_id INTEGER NOT NULL
                    )""");
            SummaryQueue.createSchema(s);
            PickStore.createSchema(s);
            AccountStore.createSchema(s);
            ReadingState.createSchema(s);
            // A reader may still have a bookmark for a trending story with no local article.
            s.execute("""
                    DELETE FROM read_items
                    WHERE item_link NOT IN (SELECT item_link FROM feed_items)
                      AND NOT EXISTS (
                          SELECT 1 FROM bookmarks b
                          WHERE b.user_id = read_items.user_id AND b.item_link = read_items.item_link
                      )""");
        }
        store.searchIndex().initializeSearchIndex(migratedItems);
    }

    static boolean addColumnIfMissing(Statement s, String table, String column, String type)
            throws SQLException {
        try (ResultSet rs = s.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equals(rs.getString("name"))) return false;
            }
        }
        s.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
        return true;
    }

    private boolean hasOldFeedItemsSchema() throws SQLException {
        try (Statement s = store.conn.createStatement();
             ResultSet rs = s.executeQuery("""
                     SELECT group_concat(col.name, ',' ORDER BY col.seqno) AS columns
                     FROM pragma_index_list('feed_items') idx
                     JOIN pragma_index_info(idx.name) col
                     WHERE idx."unique" = 1 AND idx.partial = 0
                     GROUP BY idx.name
                     """)) {
            boolean perRoute = false;
            while (rs.next()) {
                String columns = rs.getString(1);
                if ("item_link".equals(columns)) return false;
                if ("route_path,item_link".equals(columns)) perRoute = true;
            }
            return perRoute;
        }
    }

    private void migrateToGlobalLinkDedup(Statement s) throws SQLException {
        s.execute("""
                CREATE TABLE feed_items_v2 (
                    id            INTEGER PRIMARY KEY AUTOINCREMENT,
                    route_path    TEXT    NOT NULL,
                    item_link     TEXT    NOT NULL,
                    title         TEXT,
                    description   TEXT,
                    author        TEXT,
                    pub_date      TEXT,
                    categories    TEXT,
                    first_seen_at TEXT    NOT NULL,
                    last_seen_at  TEXT    NOT NULL,
                    image         TEXT,
                    UNIQUE(item_link)
                )""");
        // Keep the earliest-seen row per item_link; update last_seen_at to the global max.
        s.execute("""
                INSERT INTO feed_items_v2
                    (route_path,item_link,title,description,author,pub_date,
                     categories,first_seen_at,last_seen_at,image)
                SELECT fi.route_path, fi.item_link, fi.title, fi.description, fi.author,
                       fi.pub_date, fi.categories, fi.first_seen_at,
                       grouped.last_seen_at, fi.image
                FROM (
                    SELECT MIN(id) AS first_id, MAX(last_seen_at) AS last_seen_at
                    FROM feed_items GROUP BY item_link
                ) grouped
                JOIN feed_items fi ON fi.id = grouped.first_id
                ORDER BY fi.id
                """);
        s.execute("DROP TABLE feed_items");
        s.execute("ALTER TABLE feed_items_v2 RENAME TO feed_items");
    }
}
