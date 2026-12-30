package ym.glance.storage;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import ym.glance.model.PlayerModels;

import java.lang.reflect.Type;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 玩家档案、会话记录与同 IP 关联存储仓库。
 */
public final class PlayerRepository {
    private static final Gson GSON = new Gson();
    private static final Type STRING_MAP_TYPE = new TypeToken<Map<String, String>>() {}.getType();

    private final DatabaseManager db;

    public PlayerRepository(DatabaseManager db) {
        this.db = db;
    }

    public record StoredPlayerRow(
            UUID uuid,
            String name,
            long firstSeenMs,
            long lastSeenMs,
            long totalPlayMs,
            long totalAfkMs,
            int sessionCount,
            String lastIpHash,
            String lastWorld,
            Map<String, String> customMetrics
    ) {
    }

    public void upsertPlayerJoin(UUID uuid, String name, long nowMs, String ipHash, String world) throws SQLException {
        String players = db.table("players");
        String ipLinks = db.table("ip_links");
        try (Connection conn = db.getConnection()) {
            boolean exists;
            try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM " + players + " WHERE uuid = ?")) {
                ps.setString(1, uuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    exists = rs.next();
                }
            }
            if (!exists) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO " + players + " (uuid, name, first_seen, last_seen, total_play_ms, total_afk_ms, session_count, last_ip_hash, last_world, custom_metrics_json) "
                                + "VALUES (?, ?, ?, ?, 0, 0, 1, ?, ?, ?)")) {
                    ps.setString(1, uuid.toString());
                    ps.setString(2, name);
                    ps.setLong(3, nowMs);
                    ps.setLong(4, nowMs);
                    ps.setString(5, ipHash);
                    ps.setString(6, world);
                    ps.setString(7, "{}");
                    ps.executeUpdate();
                }
            } else {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE " + players + " SET name = ?, last_seen = ?, session_count = session_count + 1, last_ip_hash = COALESCE(?, last_ip_hash), last_world = ? WHERE uuid = ?")) {
                    ps.setString(1, name);
                    ps.setLong(2, nowMs);
                    ps.setString(3, ipHash);
                    ps.setString(4, world);
                    ps.setString(5, uuid.toString());
                    ps.executeUpdate();
                }
            }

            if (ipHash != null && !ipHash.isBlank()) {
                upsertIpLink(conn, ipLinks, ipHash, uuid.toString(), nowMs);
            }
        }
    }

    private void upsertIpLink(Connection conn, String table, String ipHash, String uuid, long nowMs) throws SQLException {
        if (db.isSqlite()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO " + table + " (ip_hash, uuid, last_seen) VALUES (?, ?, ?) "
                            + "ON CONFLICT(ip_hash, uuid) DO UPDATE SET last_seen = excluded.last_seen")) {
                ps.setString(1, ipHash);
                ps.setString(2, uuid);
                ps.setLong(3, nowMs);
                ps.executeUpdate();
            }
        } else {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO " + table + " (ip_hash, uuid, last_seen) VALUES (?, ?, ?) "
                            + "ON DUPLICATE KEY UPDATE last_seen = VALUES(last_seen)")) {
                ps.setString(1, ipHash);
                ps.setString(2, uuid);
                ps.setLong(3, nowMs);
                ps.executeUpdate();
            }
        }
    }

    public long insertSession(UUID uuid, long joinMs, long quitMs, long playMs, long afkMs,
                              int avgPing, String world, String ipHash) throws SQLException {
        String sessions = db.table("sessions");
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO " + sessions + " (uuid, join_time, quit_time, play_ms, afk_ms, avg_ping, world_name, ip_hash) "
                             + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                     Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, uuid.toString());
            ps.setLong(2, joinMs);
            ps.setLong(3, quitMs);
            ps.setLong(4, playMs);
            ps.setLong(5, afkMs);
            ps.setInt(6, avgPing);
            ps.setString(7, world);
            ps.setString(8, ipHash);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                return keys.next() ? keys.getLong(1) : -1L;
            }
        }
    }

    public void updateSessionAndPlayerProgress(long sessionId, UUID uuid, long nowMs, long deltaPlayMs,
                                               long deltaAfkMs, long totalSessionPlayMs, long totalSessionAfkMs,
                                               int avgPing, String world, Map<String, String> customMetrics) throws SQLException {
        String sessions = db.table("sessions");
        String players = db.table("players");
        String metricsJson = customMetrics == null || customMetrics.isEmpty() ? null : GSON.toJson(customMetrics);

        try (Connection conn = db.getConnection()) {
            if (sessionId > 0) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE " + sessions + " SET quit_time = ?, play_ms = ?, afk_ms = ?, avg_ping = ?, world_name = ? WHERE id = ?")) {
                    ps.setLong(1, nowMs);
                    ps.setLong(2, totalSessionPlayMs);
                    ps.setLong(3, totalSessionAfkMs);
                    ps.setInt(4, avgPing);
                    ps.setString(5, world);
                    ps.setLong(6, sessionId);
                    ps.executeUpdate();
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + players + " SET last_seen = ?, total_play_ms = total_play_ms + ?, total_afk_ms = total_afk_ms + ?, "
                            + "last_world = ?, custom_metrics_json = COALESCE(?, custom_metrics_json) WHERE uuid = ?")) {
                ps.setLong(1, nowMs);
                ps.setLong(2, Math.max(0L, deltaPlayMs));
                ps.setLong(3, Math.max(0L, deltaAfkMs));
                ps.setString(4, world);
                ps.setString(5, metricsJson);
                ps.setString(6, uuid.toString());
                ps.executeUpdate();
            }
        }
    }

    public StoredPlayerRow findByUuid(UUID uuid) throws SQLException {
        String sql = "SELECT * FROM " + db.table("players") + " WHERE uuid = ?";
        try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapPlayer(rs) : null;
            }
        }
    }

    public StoredPlayerRow findByNameIgnoreCase(String name) throws SQLException {
        String sql = "SELECT * FROM " + db.table("players") + " WHERE LOWER(name) = LOWER(?) LIMIT 1";
        try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapPlayer(rs) : null;
            }
        }
    }

    public List<StoredPlayerRow> listAllPlayers(String searchQuery) throws SQLException {
        boolean hasQuery = searchQuery != null && !searchQuery.isBlank();
        String sql = "SELECT * FROM " + db.table("players")
                + (hasQuery ? " WHERE LOWER(name) LIKE LOWER(?)" : "")
                + " ORDER BY last_seen DESC";
        List<StoredPlayerRow> result = new ArrayList<>();
        try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            if (hasQuery) {
                ps.setString(1, "%" + searchQuery.trim() + "%");
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapPlayer(rs));
                }
            }
        }
        return result;
    }

    public int countTotalPlayers() throws SQLException {
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM " + db.table("players"));
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    public List<PlayerModels.SessionItem> findRecentSessions(UUID uuid, int limit) throws SQLException {
        String sql = "SELECT id, join_time, quit_time, play_ms, afk_ms, avg_ping, world_name FROM " + db.table("sessions")
                + " WHERE uuid = ? ORDER BY join_time DESC LIMIT ?";
        List<PlayerModels.SessionItem> items = new ArrayList<>();
        try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, uuid.toString());
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    items.add(new PlayerModels.SessionItem(
                            rs.getLong("id"), rs.getLong("join_time"), rs.getLong("quit_time"),
                            rs.getLong("play_ms"), rs.getLong("afk_ms"), rs.getInt("avg_ping"),
                            rs.getString("world_name")
                    ));
                }
            }
        }
        return items;
    }

    public List<PlayerModels.DailyActivityPoint> findDailyActivity(UUID uuid, int days, ZoneId zone) throws SQLException {
        LocalDate today = LocalDate.now(zone);
        LocalDate start = today.minusDays(days - 1L);
        long startMs = start.atStartOfDay(zone).toInstant().toEpochMilli();

        Map<String, long[]> buckets = new LinkedHashMap<>();
        for (int i = 0; i < days; i++) {
            buckets.put(start.plusDays(i).toString(), new long[]{0L, 0L});
        }

        String sql = "SELECT join_time, play_ms FROM " + db.table("sessions") + " WHERE uuid = ? AND join_time >= ?";
        try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, uuid.toString());
            ps.setLong(2, startMs);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String day = Instant.ofEpochMilli(rs.getLong("join_time")).atZone(zone).toLocalDate().toString();
                    long[] val = buckets.get(day);
                    if (val != null) {
                        val[0] += rs.getLong("play_ms");
                        val[1] += 1L;
                    }
                }
            }
        }
        List<PlayerModels.DailyActivityPoint> out = new ArrayList<>(buckets.size());
        buckets.forEach((d, v) -> out.add(new PlayerModels.DailyActivityPoint(d, v[0], (int) v[1])));
        return out;
    }

    public List<String> findLinkedAccounts(UUID uuid) throws SQLException {
        String ipLinks = db.table("ip_links");
        String players = db.table("players");
        String sql = "SELECT DISTINCT p.name FROM " + ipLinks + " a "
                + "JOIN " + ipLinks + " b ON a.ip_hash = b.ip_hash AND a.uuid <> b.uuid "
                + "JOIN " + players + " p ON p.uuid = b.uuid "
                + "WHERE a.uuid = ? ORDER BY b.last_seen DESC LIMIT 12";
        List<String> linked = new ArrayList<>();
        try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    linked.add(rs.getString(1));
                }
            }
        }
        return linked;
    }

    public int pruneOldSessions(long olderThanMs) throws SQLException {
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM " + db.table("sessions") + " WHERE quit_time < ?")) {
            ps.setLong(1, olderThanMs);
            return ps.executeUpdate();
        }
    }

    private static StoredPlayerRow mapPlayer(ResultSet rs) throws SQLException {
        String json = rs.getString("custom_metrics_json");
        Map<String, String> custom = Map.of();
        if (json != null && !json.isBlank()) {
            try {
                Map<String, String> parsed = GSON.fromJson(json, STRING_MAP_TYPE);
                if (parsed != null) {
                    custom = parsed;
                }
            } catch (Exception ignored) {
            }
        }
        return new StoredPlayerRow(
                UUID.fromString(rs.getString("uuid")),
                rs.getString("name"),
                rs.getLong("first_seen"),
                rs.getLong("last_seen"),
                rs.getLong("total_play_ms"),
                rs.getLong("total_afk_ms"),
                rs.getInt("session_count"),
                rs.getString("last_ip_hash"),
                rs.getString("last_world"),
                custom
        );
    }
}
