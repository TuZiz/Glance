package ym.glance.storage;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 初始化 SQLite 与 MySQL/MariaDB 兼容表结构与索引。
 */
public final class SchemaInitializer {
    private SchemaInitializer() {
    }

    public static void initialize(DatabaseManager db) throws SQLException {
        boolean sqlite = db.isSqlite();
        String autoId = sqlite ? "INTEGER PRIMARY KEY AUTOINCREMENT" : "BIGINT PRIMARY KEY AUTO_INCREMENT";
        String textType = sqlite ? "TEXT" : "VARCHAR(255)";
        String longTextType = sqlite ? "TEXT" : "MEDIUMTEXT";
        String uuidType = sqlite ? "TEXT" : "VARCHAR(36)";
        String dateType = sqlite ? "TEXT" : "VARCHAR(16)";

        String players = db.table("players");
        String sessions = db.table("sessions");
        String samples = db.table("samples");
        String daily = db.table("daily_stats");
        String events = db.table("events");
        String alerts = db.table("alerts");
        String ipLinks = db.table("ip_links");
        String meta = db.table("meta");

        try (Connection conn = db.getConnection(); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS " + players + " ("
                    + "uuid " + uuidType + " PRIMARY KEY,"
                    + "name " + textType + " NOT NULL,"
                    + "first_seen BIGINT NOT NULL,"
                    + "last_seen BIGINT NOT NULL,"
                    + "total_play_ms BIGINT NOT NULL DEFAULT 0,"
                    + "total_afk_ms BIGINT NOT NULL DEFAULT 0,"
                    + "session_count INT NOT NULL DEFAULT 0,"
                    + "last_ip_hash " + textType + ","
                    + "last_world " + textType + ","
                    + "custom_metrics_json " + longTextType
                    + ")");

            st.execute("CREATE TABLE IF NOT EXISTS " + sessions + " ("
                    + "id " + autoId + ","
                    + "uuid " + uuidType + " NOT NULL,"
                    + "join_time BIGINT NOT NULL,"
                    + "quit_time BIGINT NOT NULL,"
                    + "play_ms BIGINT NOT NULL DEFAULT 0,"
                    + "afk_ms BIGINT NOT NULL DEFAULT 0,"
                    + "avg_ping INT NOT NULL DEFAULT 0,"
                    + "world_name " + textType + ","
                    + "ip_hash " + textType
                    + ")");

            st.execute("CREATE TABLE IF NOT EXISTS " + samples + " ("
                    + "ts BIGINT PRIMARY KEY,"
                    + "online_count INT NOT NULL,"
                    + "tps DOUBLE NOT NULL,"
                    + "mspt DOUBLE NOT NULL,"
                    + "heap_used_mb BIGINT NOT NULL,"
                    + "heap_max_mb BIGINT NOT NULL,"
                    + "cpu_percent DOUBLE NOT NULL,"
                    + "entities INT NOT NULL,"
                    + "chunks INT NOT NULL,"
                    + "hottest_region_mspt DOUBLE NOT NULL,"
                    + "hottest_region_label " + textType
                    + ")");

            st.execute("CREATE TABLE IF NOT EXISTS " + daily + " ("
                    + "day_date " + dateType + " PRIMARY KEY,"
                    + "unique_players INT NOT NULL DEFAULT 0,"
                    + "new_players INT NOT NULL DEFAULT 0,"
                    + "peak_online INT NOT NULL DEFAULT 0,"
                    + "total_play_ms BIGINT NOT NULL DEFAULT 0,"
                    + "avg_mspt DOUBLE NOT NULL DEFAULT 0,"
                    + "min_tps DOUBLE NOT NULL DEFAULT 20,"
                    + "spike_count INT NOT NULL DEFAULT 0"
                    + ")");

            st.execute("CREATE TABLE IF NOT EXISTS " + events + " ("
                    + "id " + autoId + ","
                    + "ts BIGINT NOT NULL,"
                    + "title " + textType + " NOT NULL,"
                    + "category " + textType + " NOT NULL,"
                    + "note " + longTextType + ","
                    + "creator " + textType + " NOT NULL"
                    + ")");

            st.execute("CREATE TABLE IF NOT EXISTS " + alerts + " ("
                    + "id " + autoId + ","
                    + "ts BIGINT NOT NULL,"
                    + "severity " + textType + " NOT NULL,"
                    + "type " + textType + " NOT NULL,"
                    + "summary " + textType + " NOT NULL,"
                    + "detail " + longTextType
                    + ")");

            st.execute("CREATE TABLE IF NOT EXISTS " + ipLinks + " ("
                    + "ip_hash " + (sqlite ? "TEXT" : "VARCHAR(64)") + " NOT NULL,"
                    + "uuid " + uuidType + " NOT NULL,"
                    + "last_seen BIGINT NOT NULL,"
                    + "PRIMARY KEY (ip_hash, uuid)"
                    + ")");

            st.execute("CREATE TABLE IF NOT EXISTS " + meta + " ("
                    + "meta_key " + (sqlite ? "TEXT" : "VARCHAR(64)") + " PRIMARY KEY,"
                    + "meta_value " + textType + " NOT NULL"
                    + ")");

            createIndexQuietly(st, "CREATE INDEX IF NOT EXISTS idx_glance_players_name ON " + players + " (name)");
            createIndexQuietly(st, "CREATE INDEX IF NOT EXISTS idx_glance_players_last ON " + players + " (last_seen)");
            createIndexQuietly(st, "CREATE INDEX IF NOT EXISTS idx_glance_sessions_uuid ON " + sessions + " (uuid, join_time)");
            createIndexQuietly(st, "CREATE INDEX IF NOT EXISTS idx_glance_sessions_join ON " + sessions + " (join_time)");
            createIndexQuietly(st, "CREATE INDEX IF NOT EXISTS idx_glance_events_ts ON " + events + " (ts)");
            createIndexQuietly(st, "CREATE INDEX IF NOT EXISTS idx_glance_alerts_ts ON " + alerts + " (ts)");
        }
    }

    private static void createIndexQuietly(Statement st, String sql) {
        try {
            st.execute(sql);
        } catch (SQLException ignored) {
            // 部分旧 MySQL 不支持 CREATE INDEX IF NOT EXISTS，重复建索引时可安全忽略
            String fallback = sql.replace(" IF NOT EXISTS", "");
            try {
                st.execute(fallback);
            } catch (SQLException ignoredAgain) {
            }
        }
    }
}
