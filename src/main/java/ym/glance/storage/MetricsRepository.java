package ym.glance.storage;

import ym.glance.model.AnalyticsModels;
import ym.glance.model.ServerMetricSample;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * 性能采样点、每日冷热汇总、事件标注与告警记录存储仓库。
 */
public final class MetricsRepository {
    private final DatabaseManager db;

    public MetricsRepository(DatabaseManager db) {
        this.db = db;
    }

    public void insertSample(ServerMetricSample sample) throws SQLException {
        String sql = "INSERT INTO " + db.table("samples")
                + " (ts, online_count, tps, mspt, heap_used_mb, heap_max_mb, cpu_percent, entities, chunks, hottest_region_mspt, hottest_region_label) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, sample.timestampMs());
            ps.setInt(2, sample.onlineCount());
            ps.setDouble(3, sample.tps());
            ps.setDouble(4, sample.mspt());
            ps.setLong(5, sample.heapUsedMb());
            ps.setLong(6, sample.heapMaxMb());
            ps.setDouble(7, sample.cpuPercent());
            ps.setInt(8, sample.entityCount());
            ps.setInt(9, sample.chunkCount());
            ps.setDouble(10, sample.hottestRegionMspt());
            ps.setString(11, sample.hottestRegionLabel());
            ps.executeUpdate();
        }
    }

    public List<ServerMetricSample> findSamplesSince(long sinceMs, int maxPoints) throws SQLException {
        String sql = "SELECT * FROM " + db.table("samples") + " WHERE ts >= ? ORDER BY ts ASC";
        List<ServerMetricSample> raw = new ArrayList<>();
        try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, sinceMs);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    raw.add(new ServerMetricSample(
                            rs.getLong("ts"), rs.getInt("online_count"), rs.getDouble("tps"),
                            rs.getDouble("mspt"), rs.getLong("heap_used_mb"), rs.getLong("heap_max_mb"),
                            rs.getDouble("cpu_percent"), rs.getInt("entities"), rs.getInt("chunks"),
                            rs.getDouble("hottest_region_mspt"), rs.getString("hottest_region_label")
                    ));
                }
            }
        }
        return downsample(raw, maxPoints);
    }

    public int findPeakOnlineSince(long sinceMs) throws SQLException {
        String sql = "SELECT COALESCE(MAX(online_count), 0) FROM " + db.table("samples") + " WHERE ts >= ?";
        try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, sinceMs);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    public AnalyticsModels.EventMarker insertEvent(long tsMs, String title, String category, String note, String creator) throws SQLException {
        String sql = "INSERT INTO " + db.table("events") + " (ts, title, category, note, creator) VALUES (?, ?, ?, ?, ?)";
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, tsMs);
            ps.setString(2, title);
            ps.setString(3, category);
            ps.setString(4, note);
            ps.setString(5, creator);
            ps.executeUpdate();
            long id = -1L;
            try (ResultSet rs = ps.getGeneratedKeys()) {
                if (rs.next()) {
                    id = rs.getLong(1);
                }
            }
            return new AnalyticsModels.EventMarker(id, tsMs, title, category, note, creator);
        }
    }

    public boolean deleteEvent(long id) throws SQLException {
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM " + db.table("events") + " WHERE id = ?")) {
            ps.setLong(1, id);
            return ps.executeUpdate() > 0;
        }
    }

    public List<AnalyticsModels.EventMarker> findEventsSince(long sinceMs) throws SQLException {
        String sql = "SELECT id, ts, title, category, note, creator FROM " + db.table("events")
                + " WHERE ts >= ? ORDER BY ts DESC LIMIT 100";
        List<AnalyticsModels.EventMarker> out = new ArrayList<>();
        try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, sinceMs);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new AnalyticsModels.EventMarker(
                            rs.getLong("id"), rs.getLong("ts"), rs.getString("title"),
                            rs.getString("category"), rs.getString("note"), rs.getString("creator")
                    ));
                }
            }
        }
        return out;
    }

    public AnalyticsModels.AlertRecord insertAlert(long tsMs, String severity, String type, String summary, String detail) throws SQLException {
        String sql = "INSERT INTO " + db.table("alerts") + " (ts, severity, type, summary, detail) VALUES (?, ?, ?, ?, ?)";
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, tsMs);
            ps.setString(2, severity);
            ps.setString(3, type);
            ps.setString(4, summary);
            ps.setString(5, detail);
            ps.executeUpdate();
            long id = -1L;
            try (ResultSet rs = ps.getGeneratedKeys()) {
                if (rs.next()) {
                    id = rs.getLong(1);
                }
            }
            return new AnalyticsModels.AlertRecord(id, tsMs, severity, type, summary, detail);
        }
    }

    public List<AnalyticsModels.AlertRecord> findRecentAlerts(int limit) throws SQLException {
        String sql = "SELECT id, ts, severity, type, summary, detail FROM " + db.table("alerts")
                + " ORDER BY ts DESC LIMIT ?";
        List<AnalyticsModels.AlertRecord> out = new ArrayList<>();
        try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new AnalyticsModels.AlertRecord(
                            rs.getLong("id"), rs.getLong("ts"), rs.getString("severity"),
                            rs.getString("type"), rs.getString("summary"), rs.getString("detail")
                    ));
                }
            }
        }
        return out;
    }

    public void rollupDay(LocalDate day, ZoneId zone) throws SQLException {
        long startMs = day.atStartOfDay(zone).toInstant().toEpochMilli();
        long endMs = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();

        int uniquePlayers = 0;
        long totalPlayMs = 0L;
        int newPlayers = 0;
        int peakOnline = 0;
        double avgMspt = 0.0;
        double minTps = 20.0;
        int spikeCount = 0;

        try (Connection conn = db.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(DISTINCT uuid), COALESCE(SUM(play_ms), 0) FROM " + db.table("sessions")
                            + " WHERE join_time >= ? AND join_time < ?")) {
                ps.setLong(1, startMs);
                ps.setLong(2, endMs);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        uniquePlayers = rs.getInt(1);
                        totalPlayMs = rs.getLong(2);
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM " + db.table("players") + " WHERE first_seen >= ? AND first_seen < ?")) {
                ps.setLong(1, startMs);
                ps.setLong(2, endMs);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        newPlayers = rs.getInt(1);
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COALESCE(MAX(online_count), 0), COALESCE(AVG(mspt), 0), COALESCE(MIN(tps), 20) FROM "
                            + db.table("samples") + " WHERE ts >= ? AND ts < ?")) {
                ps.setLong(1, startMs);
                ps.setLong(2, endMs);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        peakOnline = rs.getInt(1);
                        avgMspt = Math.round(rs.getDouble(2) * 100.0) / 100.0;
                        minTps = Math.round(rs.getDouble(3) * 100.0) / 100.0;
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM " + db.table("alerts") + " WHERE ts >= ? AND ts < ? AND type = 'MSPT_SPIKE'")) {
                ps.setLong(1, startMs);
                ps.setLong(2, endMs);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        spikeCount = rs.getInt(1);
                    }
                }
            }

            String daily = db.table("daily_stats");
            String upsert = db.isSqlite()
                    ? "INSERT INTO " + daily + " (day_date, unique_players, new_players, peak_online, total_play_ms, avg_mspt, min_tps, spike_count) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(day_date) DO UPDATE SET "
                    + "unique_players=excluded.unique_players, new_players=excluded.new_players, peak_online=excluded.peak_online, "
                    + "total_play_ms=excluded.total_play_ms, avg_mspt=excluded.avg_mspt, min_tps=excluded.min_tps, spike_count=excluded.spike_count"
                    : "INSERT INTO " + daily + " (day_date, unique_players, new_players, peak_online, total_play_ms, avg_mspt, min_tps, spike_count) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE "
                    + "unique_players=VALUES(unique_players), new_players=VALUES(new_players), peak_online=VALUES(peak_online), "
                    + "total_play_ms=VALUES(total_play_ms), avg_mspt=VALUES(avg_mspt), min_tps=VALUES(min_tps), spike_count=VALUES(spike_count)";
            try (PreparedStatement ps = conn.prepareStatement(upsert)) {
                ps.setString(1, day.toString());
                ps.setInt(2, uniquePlayers);
                ps.setInt(3, newPlayers);
                ps.setInt(4, peakOnline);
                ps.setLong(5, totalPlayMs);
                ps.setDouble(6, avgMspt);
                ps.setDouble(7, minTps);
                ps.setInt(8, spikeCount);
                ps.executeUpdate();
            }
        }
    }

    public int pruneOldSamples(long olderThanMs) throws SQLException {
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM " + db.table("samples") + " WHERE ts < ?")) {
            ps.setLong(1, olderThanMs);
            return ps.executeUpdate();
        }
    }

    public int pruneOldAlerts(long olderThanMs) throws SQLException {
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM " + db.table("alerts") + " WHERE ts < ?")) {
            ps.setLong(1, olderThanMs);
            return ps.executeUpdate();
        }
    }

    private static List<ServerMetricSample> downsample(List<ServerMetricSample> list, int maxPoints) {
        if (list.size() <= maxPoints || maxPoints <= 2) {
            return list;
        }
        List<ServerMetricSample> out = new ArrayList<>(maxPoints);
        double step = (double) (list.size() - 1) / (maxPoints - 1);
        for (int i = 0; i < maxPoints; i++) {
            int idx = Math.min(list.size() - 1, (int) Math.round(i * step));
            out.add(list.get(idx));
        }
        return out;
    }
}
