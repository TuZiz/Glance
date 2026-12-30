package ym.glance.storage;

import ym.glance.model.AnalyticsModels;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 留存漏斗、回流统计与 7x24 在线时段热力图分析仓库。
 */
public final class RetentionRepository {
    private static final long TEN_MINUTES_MS = 10L * 60_000L;
    private static final long ONE_DAY_MS = 24L * 3_600_000L;

    private final DatabaseManager db;

    public RetentionRepository(DatabaseManager db) {
        this.db = db;
    }

    public record TodayPlayerCounters(int uniquePlayers, int newPlayers) {
    }

    public TodayPlayerCounters queryTodayCounters(ZoneId zone) throws SQLException {
        long startMs = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli();
        int unique = 0;
        int fresh = 0;
        try (Connection conn = db.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(DISTINCT uuid) FROM " + db.table("sessions") + " WHERE join_time >= ?")) {
                ps.setLong(1, startMs);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        unique = rs.getInt(1);
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM " + db.table("players") + " WHERE first_seen >= ?")) {
                ps.setLong(1, startMs);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        fresh = rs.getInt(1);
                    }
                }
            }
        }
        return new TodayPlayerCounters(unique, fresh);
    }

    public AnalyticsModels.RetentionReport computeRetentionReport(int windowDays, ZoneId zone) throws SQLException {
        int clampedDays = Math.max(7, Math.min(60, windowDays));
        long nowMs = System.currentTimeMillis();
        LocalDate today = LocalDate.now(zone);
        LocalDate startDate = today.minusDays(clampedDays - 1L);
        long windowStartMs = startDate.atStartOfDay(zone).toInstant().toEpochMilli();
        // 当窗口短于 14 天（如近 7 天）时，D7 留存需向前回看 7 天以统计在当前窗口内刚好满 7 日的成熟新手批次
        long d7CohortStartMs = clampedDays < 14 ? windowStartMs - 7L * ONE_DAY_MS : windowStartMs;

        Map<String, Long> newPlayersFirstSeen = new HashMap<>();
        Map<String, Long> newPlayersTotalPlay = new HashMap<>();
        Map<String, Long> d7CohortFirstSeen = new HashMap<>();
        try (Connection conn = db.getConnection()) {
            // 1) 窗口内新增玩家与 D7 成熟队列
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT uuid, first_seen, total_play_ms FROM " + db.table("players") + " WHERE first_seen >= ?")) {
                ps.setLong(1, d7CohortStartMs);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String u = rs.getString(1);
                        long fs = rs.getLong(2);
                        d7CohortFirstSeen.put(u, fs);
                        if (fs >= windowStartMs) {
                            newPlayersFirstSeen.put(u, fs);
                            newPlayersTotalPlay.put(u, rs.getLong(3));
                        }
                    }
                }
            }

            // 2) 读取窗口内会话，用于留存判定与 7x24 热力图
            Map<String, List<Long>> sessionsByPlayer = new HashMap<>();
            int[][] heatmap = new int[7][24];
            long sevenDaysAgo = nowMs - 7L * ONE_DAY_MS;
            long thirtyDaysAgo = nowMs - 30L * ONE_DAY_MS;
            Set<String> active7d = new HashSet<>();
            Set<String> returning7d = new HashSet<>();

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT uuid, join_time FROM " + db.table("sessions") + " WHERE join_time >= ?")) {
                ps.setLong(1, Math.min(windowStartMs, thirtyDaysAgo));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String u = rs.getString(1);
                        long join = rs.getLong(2);
                        sessionsByPlayer.computeIfAbsent(u, k -> new ArrayList<>()).add(join);
                        if (join >= windowStartMs) {
                            ZonedDateTime zdt = Instant.ofEpochMilli(join).atZone(zone);
                            int dow = zdt.getDayOfWeek().getValue() - 1; // 0=Mon..6=Sun
                            int hour = zdt.getHour();
                            heatmap[dow][hour]++;
                        }
                        if (join >= sevenDaysAgo) {
                            active7d.add(u);
                        }
                    }
                }
            }

            // 回流玩家：近 7 天活跃，且首次进服在 14 天前、并在近 7~21 天内曾有过沉默间隔
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT uuid, first_seen FROM " + db.table("players") + " WHERE first_seen < ? AND last_seen >= ?")) {
                ps.setLong(1, nowMs - 14L * ONE_DAY_MS);
                ps.setLong(2, sevenDaysAgo);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String u = rs.getString(1);
                        List<Long> joins = sessionsByPlayer.getOrDefault(u, List.of());
                        boolean hadPriorBeforeSilence = joins.stream().anyMatch(t -> t < sevenDaysAgo && t >= nowMs - 21L * ONE_DAY_MS);
                        if (!hadPriorBeforeSilence && active7d.contains(u)) {
                            returning7d.add(u);
                        }
                    }
                }
            }

            int quickDropCount = 0;
            int d1Eligible = 0;
            int d1Retained = 0;
            int d7Eligible = 0;
            int d7Retained = 0;

            for (Map.Entry<String, Long> entry : newPlayersFirstSeen.entrySet()) {
                String u = entry.getKey();
                long firstSeen = entry.getValue();
                long totalPlay = newPlayersTotalPlay.getOrDefault(u, 0L);
                List<Long> joins = sessionsByPlayer.getOrDefault(u, List.of());

                // 10分钟流失：首登已超过1小时，但总游玩不足10分钟且无后续回归
                if (nowMs - firstSeen >= 3_600_000L && totalPlay < TEN_MINUTES_MS && joins.size() <= 1) {
                    quickDropCount++;
                }

                if (nowMs - firstSeen >= 2L * ONE_DAY_MS) {
                    d1Eligible++;
                    boolean backD1 = joins.stream().anyMatch(t -> t >= firstSeen + ONE_DAY_MS && t <= firstSeen + 3L * ONE_DAY_MS);
                    if (backD1) {
                        d1Retained++;
                    }
                }
            }

            for (Map.Entry<String, Long> entry : d7CohortFirstSeen.entrySet()) {
                long firstSeen = entry.getValue();
                if (nowMs - firstSeen >= 8L * ONE_DAY_MS) {
                    d7Eligible++;
                    List<Long> joins = sessionsByPlayer.getOrDefault(entry.getKey(), List.of());
                    boolean backD7 = joins.stream().anyMatch(t -> t >= firstSeen + 6L * ONE_DAY_MS && t <= firstSeen + 10L * ONE_DAY_MS);
                    if (backD7) {
                        d7Retained++;
                    }
                }
            }

            List<AnalyticsModels.DailyStatRow> dailyTrend = loadDailyTrend(conn, startDate, clampedDays);
            int totalNew = newPlayersFirstSeen.size();
            double quickDropRate = totalNew == 0 ? 0.0 : round1(quickDropCount * 100.0 / totalNew);
            double d1Rate = d1Eligible == 0 ? 0.0 : round1(d1Retained * 100.0 / d1Eligible);
            double d7Rate = d7Eligible == 0 ? 0.0 : round1(d7Retained * 100.0 / d7Eligible);

            return new AnalyticsModels.RetentionReport(
                    clampedDays, totalNew, quickDropRate, d1Rate, d7Rate,
                    returning7d.size(), active7d.size(), dailyTrend, heatmap
            );
        }
    }

    private List<AnalyticsModels.DailyStatRow> loadDailyTrend(Connection conn, LocalDate startDate, int days) throws SQLException {
        Map<String, AnalyticsModels.DailyStatRow> map = new LinkedHashMap<>();
        for (int i = 0; i < days; i++) {
            String d = startDate.plusDays(i).toString();
            map.put(d, new AnalyticsModels.DailyStatRow(d, 0, 0, 0, 0L, 0.0, 20.0, 0));
        }
        String sql = "SELECT day_date, unique_players, new_players, peak_online, total_play_ms, avg_mspt, min_tps, spike_count "
                + "FROM " + db.table("daily_stats") + " WHERE day_date >= ? ORDER BY day_date ASC";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, startDate.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String d = rs.getString("day_date");
                    if (map.containsKey(d)) {
                        map.put(d, new AnalyticsModels.DailyStatRow(
                                d, rs.getInt("unique_players"), rs.getInt("new_players"),
                                rs.getInt("peak_online"), rs.getLong("total_play_ms"),
                                rs.getDouble("avg_mspt"), rs.getDouble("min_tps"), rs.getInt("spike_count")
                        ));
                    }
                }
            }
        }
        return new ArrayList<>(map.values());
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
