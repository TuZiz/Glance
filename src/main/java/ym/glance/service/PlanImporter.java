package ym.glance.service;

import ym.glance.config.GlanceConfig;
import ym.glance.storage.DatabaseManager;
import ym.glance.storage.MetricsRepository;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 幂等、增量、只读的 Plan SQLite 数据库导入器（运行于 Glance 单线程 DB IO 执行器）。
 */
public final class PlanImporter {
    private static final String META_MAX_SESSION_ID = "plan_max_session_id";
    private static final String META_MAX_TPS_TS = "plan_max_tps_ts";
    private static final long ONE_DAY_MS = 86_400_000L;

    public record ImportResult(
            int playersMerged,
            int sessionsImported,
            int samplesImported,
            int daysRolledUp,
            long elapsedMs,
            boolean alreadyUpToDate
    ) {
    }

    private final DatabaseManager db;
    private final MetricsRepository metricsRepo;
    private final Logger logger;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public PlanImporter(DatabaseManager db, MetricsRepository metricsRepo, Logger logger) {
        this.db = db;
        this.metricsRepo = metricsRepo;
        this.logger = logger;
    }

    public boolean isRunning() {
        return running.get();
    }

    public CompletableFuture<ImportResult> importFromSqliteAsync(Path planDbPath, GlanceConfig config) {
        if (!running.compareAndSet(false, true)) {
            return CompletableFuture.failedFuture(new IllegalStateException("Plan 导入任务正在进行中，请稍候"));
        }
        return db.supplyAsync(() -> {
            try {
                return executeImport(planDbPath, config);
            } catch (Exception ex) {
                logger.log(Level.WARNING, "从 Plan 数据库导入失败: " + planDbPath, ex);
                throw new RuntimeException(ex.getMessage(), ex);
            } finally {
                running.set(false);
            }
        });
    }

    private ImportResult executeImport(Path planDbPath, GlanceConfig config) throws Exception {
        long startNs = System.nanoTime();
        if (planDbPath == null || !Files.isRegularFile(planDbPath)) {
            throw new IllegalArgumentException("未找到 Plan 数据库文件：" + planDbPath);
        }

        ZoneId zone = config.server().timezone();
        long now = System.currentTimeMillis();
        long sessionCutoffMs = now - config.retention().rawSessionsDays() * ONE_DAY_MS;
        long sampleCutoffMs = now - config.retention().rawSamplesDays() * ONE_DAY_MS;

        Set<LocalDate> touchedDays = new HashSet<>();
        int playersMerged;
        int sessionsImported = 0;
        int samplesImported;

        String jdbcUrl = "jdbc:sqlite:" + planDbPath.toAbsolutePath();
        try (Connection planConn = DriverManager.getConnection(jdbcUrl);
             Connection glanceConn = db.getConnection()) {

            long prevMaxSessionId = readMetaLong(glanceConn, META_MAX_SESSION_ID, 0L);
            long prevMaxTpsTs = readMetaLong(glanceConn, META_MAX_TPS_TS, 0L);

            Map<Integer, String> worldIdToName = loadPlanWorlds(planConn);
            Map<Long, String> sessionPrimaryWorld = loadSessionPrimaryWorlds(planConn, prevMaxSessionId, worldIdToName);
            Map<Integer, PlanUser> usersById = loadPlanUsers(planConn);

            Map<Integer, PlayerAgg> aggs = new HashMap<>();
            long newMaxSessionId = prevMaxSessionId;

            boolean origAutoCommit = glanceConn.getAutoCommit();
            glanceConn.setAutoCommit(false);
            try {
                String insertSessSql = "INSERT INTO " + db.table("sessions")
                        + " (uuid, join_time, quit_time, play_ms, afk_ms, avg_ping, world_name, ip_hash) VALUES (?, ?, ?, ?, ?, ?, ?, NULL)";
                try (PreparedStatement planSessPs = planConn.prepareStatement(
                        "SELECT id, user_id, session_start, session_end, afk_time FROM plan_sessions WHERE id > ? ORDER BY id ASC");
                     PreparedStatement glanceSessPs = glanceConn.prepareStatement(insertSessSql)) {
                    planSessPs.setLong(1, prevMaxSessionId);
                    try (ResultSet rs = planSessPs.executeQuery()) {
                        while (rs.next()) {
                            long sid = rs.getLong("id");
                            int userId = rs.getInt("user_id");
                            long joinMs = rs.getLong("session_start");
                            long quitMs = Math.max(joinMs, rs.getLong("session_end"));
                            long playMs = Math.max(0L, quitMs - joinMs);
                            long afkMs = Math.min(playMs, Math.max(0L, rs.getLong("afk_time")));
                            if (sid > newMaxSessionId) {
                                newMaxSessionId = sid;
                            }

                            PlanUser user = usersById.get(userId);
                            if (user == null) {
                                continue;
                            }
                            String world = sessionPrimaryWorld.getOrDefault(sid, "world");
                            PlayerAgg agg = aggs.computeIfAbsent(userId, k -> new PlayerAgg());
                            agg.playMs += playMs;
                            agg.afkMs += afkMs;
                            agg.sessions++;
                            if (quitMs > agg.lastSeenMs) {
                                agg.lastSeenMs = quitMs;
                                agg.lastWorld = world;
                            }
                            if (agg.firstSeenMs == 0L || joinMs < agg.firstSeenMs) {
                                agg.firstSeenMs = joinMs;
                            }

                            if (joinMs >= sessionCutoffMs) {
                                glanceSessPs.setString(1, user.uuid);
                                glanceSessPs.setLong(2, joinMs);
                                glanceSessPs.setLong(3, quitMs);
                                glanceSessPs.setLong(4, playMs);
                                glanceSessPs.setLong(5, afkMs);
                                glanceSessPs.setInt(6, 0);
                                glanceSessPs.setString(7, world);
                                glanceSessPs.addBatch();
                                sessionsImported++;
                                if (sessionsImported % 1000 == 0) {
                                    glanceSessPs.executeBatch();
                                }
                                touchedDays.add(Instant.ofEpochMilli(joinMs).atZone(zone).toLocalDate());
                            }
                        }
                    }
                    glanceSessPs.executeBatch();
                }

                playersMerged = mergePlayers(glanceConn, usersById, aggs, prevMaxSessionId == 0L);

                TpsImportOutcome tpsOutcome = importTpsSamples(planConn, glanceConn, Math.max(sampleCutoffMs, prevMaxTpsTs + 1L), zone, touchedDays);
                samplesImported = tpsOutcome.count;
                long newMaxTpsTs = Math.max(prevMaxTpsTs, tpsOutcome.maxTs);

                writeMetaLong(glanceConn, META_MAX_SESSION_ID, newMaxSessionId);
                writeMetaLong(glanceConn, META_MAX_TPS_TS, newMaxTpsTs);
                glanceConn.commit();
            } catch (Exception ex) {
                try {
                    glanceConn.rollback();
                } catch (SQLException ignored) {
                }
                throw ex;
            } finally {
                try {
                    glanceConn.setAutoCommit(origAutoCommit);
                } catch (SQLException ignored) {
                }
            }
        }

        // 连接已归还连接池，再安全执行受影响日期的每日统计汇总
        int daysRolledUp = 0;
        for (LocalDate day : touchedDays) {
            metricsRepo.rollupDay(day, zone);
            daysRolledUp++;
        }

        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        boolean upToDate = playersMerged == 0 && sessionsImported == 0 && samplesImported == 0;
        return new ImportResult(playersMerged, sessionsImported, samplesImported, daysRolledUp, elapsedMs, upToDate);
    }

    private int mergePlayers(Connection glanceConn, Map<Integer, PlanUser> usersById,
                             Map<Integer, PlayerAgg> aggs, boolean firstImport) throws SQLException {
        String players = db.table("players");
        Set<String> existingUuids = new HashSet<>();
        try (PreparedStatement ps = glanceConn.prepareStatement("SELECT uuid FROM " + players);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                existingUuids.add(rs.getString(1));
            }
        }

        int merged = 0;
        String insertSql = "INSERT INTO " + players
                + " (uuid, name, first_seen, last_seen, total_play_ms, total_afk_ms, session_count, last_ip_hash, last_world, custom_metrics_json) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, '{}')";
        String updateSql = "UPDATE " + players + " SET "
                + "first_seen = CASE WHEN ? < first_seen THEN ? ELSE first_seen END, "
                + "last_seen = CASE WHEN ? > last_seen THEN ? ELSE last_seen END, "
                + "total_play_ms = total_play_ms + ?, total_afk_ms = total_afk_ms + ?, "
                + "session_count = session_count + ?, last_world = COALESCE(last_world, ?) WHERE uuid = ?";

        try (PreparedStatement ins = glanceConn.prepareStatement(insertSql);
             PreparedStatement upd = glanceConn.prepareStatement(updateSql)) {
            for (Map.Entry<Integer, PlanUser> entry : usersById.entrySet()) {
                PlanUser user = entry.getValue();
                PlayerAgg agg = aggs.get(entry.getKey());
                boolean exists = existingUuids.contains(user.uuid);
                if (!firstImport && exists && agg == null) {
                    continue;
                }
                long firstSeen = user.registered;
                if (agg != null && agg.firstSeenMs > 0 && agg.firstSeenMs < firstSeen) {
                    firstSeen = agg.firstSeenMs;
                }
                long lastSeen = agg != null && agg.lastSeenMs > firstSeen ? agg.lastSeenMs : firstSeen;
                long playMs = agg != null ? agg.playMs : 0L;
                long afkMs = agg != null ? agg.afkMs : 0L;
                int sessCnt = agg != null ? agg.sessions : 0;
                String world = agg != null && agg.lastWorld != null ? agg.lastWorld : "world";

                if (!exists) {
                    ins.setString(1, user.uuid);
                    ins.setString(2, user.name);
                    ins.setLong(3, firstSeen);
                    ins.setLong(4, lastSeen);
                    ins.setLong(5, playMs);
                    ins.setLong(6, afkMs);
                    ins.setInt(7, sessCnt);
                    ins.setString(8, world);
                    ins.addBatch();
                    existingUuids.add(user.uuid);
                    merged++;
                } else if (agg != null) {
                    upd.setLong(1, firstSeen);
                    upd.setLong(2, firstSeen);
                    upd.setLong(3, lastSeen);
                    upd.setLong(4, lastSeen);
                    upd.setLong(5, playMs);
                    upd.setLong(6, afkMs);
                    upd.setInt(7, sessCnt);
                    upd.setString(8, world);
                    upd.setString(9, user.uuid);
                    upd.addBatch();
                    merged++;
                }
                if (merged % 500 == 0 && merged > 0) {
                    ins.executeBatch();
                    upd.executeBatch();
                }
            }
            ins.executeBatch();
            upd.executeBatch();
        }
        return merged;
    }

    private record TpsImportOutcome(int count, long maxTs) {
    }

    private TpsImportOutcome importTpsSamples(Connection planConn, Connection glanceConn,
                                              long minTs, ZoneId zone, Set<LocalDate> touchedDays) throws SQLException {
        String samples = db.table("samples");
        String insertSql = db.isSqlite()
                ? "INSERT OR IGNORE INTO " + samples + " (ts, online_count, tps, mspt, heap_used_mb, heap_max_mb, cpu_percent, entities, chunks, hottest_region_mspt, hottest_region_label) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                : "INSERT IGNORE INTO " + samples + " (ts, online_count, tps, mspt, heap_used_mb, heap_max_mb, cpu_percent, entities, chunks, hottest_region_mspt, hottest_region_label) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        long maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
        int count = 0;
        long maxTs = 0L;
        try (PreparedStatement readPs = planConn.prepareStatement(
                "SELECT date, tps, players_online, cpu_usage, ram_usage, entities, chunks_loaded, mspt_average FROM plan_tps WHERE date >= ? ORDER BY date ASC");
             PreparedStatement writePs = glanceConn.prepareStatement(insertSql)) {
            readPs.setLong(1, minTs);
            try (ResultSet rs = readPs.executeQuery()) {
                while (rs.next()) {
                    long ts = rs.getLong("date");
                    double rawTps = rs.getDouble("tps");
                    double tps = (rawTps < 0 || !Double.isFinite(rawTps)) ? 20.0 : Math.min(20.0, rawTps);
                    int online = Math.max(0, rs.getInt("players_online"));
                    double cpu = Math.max(0.0, rs.getDouble("cpu_usage"));
                    long ramMb = Math.max(0L, rs.getLong("ram_usage"));
                    int entities = Math.max(0, rs.getInt("entities"));
                    int chunks = Math.max(0, rs.getInt("chunks_loaded"));
                    Object rawMsptObj = rs.getObject("mspt_average");
                    double mspt;
                    if (rawMsptObj instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() >= 0.0) {
                        mspt = n.doubleValue();
                    } else {
                        mspt = (tps > 0.1 && tps < 19.9) ? Math.min(200.0, 1000.0 / tps) : 0.0;
                    }

                    writePs.setLong(1, ts);
                    writePs.setInt(2, online);
                    writePs.setDouble(3, round2(tps));
                    writePs.setDouble(4, round2(mspt));
                    writePs.setLong(5, ramMb);
                    writePs.setLong(6, Math.max(maxHeapMb, ramMb));
                    writePs.setDouble(7, round2(cpu));
                    writePs.setInt(8, entities);
                    writePs.setInt(9, chunks);
                    writePs.setDouble(10, round2(mspt));
                    writePs.setString(11, "Plan 历史导入");
                    writePs.addBatch();
                    count++;
                    if (ts > maxTs) {
                        maxTs = ts;
                    }
                    if (count % 1000 == 0) {
                        writePs.executeBatch();
                    }
                    touchedDays.add(Instant.ofEpochMilli(ts).atZone(zone).toLocalDate());
                }
            }
            writePs.executeBatch();
        }
        return new TpsImportOutcome(count, maxTs);
    }

    private static Map<Integer, String> loadPlanWorlds(Connection planConn) {
        Map<Integer, String> map = new HashMap<>();
        try (PreparedStatement ps = planConn.prepareStatement("SELECT id, world_name FROM plan_worlds");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                map.put(rs.getInt("id"), rs.getString("world_name"));
            }
        } catch (SQLException ignored) {
        }
        return map;
    }

    private static Map<Long, String> loadSessionPrimaryWorlds(Connection planConn, long minSessionId, Map<Integer, String> worlds) {
        Map<Long, String> result = new HashMap<>();
        Map<Long, Long> bestTime = new HashMap<>();
        try (PreparedStatement ps = planConn.prepareStatement(
                "SELECT session_id, world_id, (survival_time + creative_time + adventure_time + spectator_time) AS dur "
                        + "FROM plan_world_times WHERE session_id > ?")) {
            ps.setLong(1, minSessionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long sid = rs.getLong("session_id");
                    long dur = rs.getLong("dur");
                    String name = worlds.get(rs.getInt("world_id"));
                    if (name != null && dur >= bestTime.getOrDefault(sid, -1L)) {
                        bestTime.put(sid, dur);
                        result.put(sid, name);
                    }
                }
            }
        } catch (SQLException ignored) {
        }
        return result;
    }

    private static Map<Integer, PlanUser> loadPlanUsers(Connection planConn) throws SQLException {
        Map<Integer, PlanUser> map = new HashMap<>();
        try (PreparedStatement ps = planConn.prepareStatement("SELECT id, uuid, registered, name FROM plan_users");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String rawUuid = rs.getString("uuid");
                try {
                    UUID parsed = UUID.fromString(rawUuid);
                    map.put(rs.getInt("id"), new PlanUser(parsed.toString(), rs.getString("name"), rs.getLong("registered")));
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
        return map;
    }

    private long readMetaLong(Connection conn, String key, long fallback) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT meta_value FROM " + db.table("meta") + " WHERE meta_key = ?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Long.parseLong(rs.getString(1)) : fallback;
            }
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private void writeMetaLong(Connection conn, String key, long value) throws SQLException {
        String meta = db.table("meta");
        String sql = db.isSqlite()
                ? "INSERT INTO " + meta + " (meta_key, meta_value) VALUES (?, ?) ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value"
                : "INSERT INTO " + meta + " (meta_key, meta_value) VALUES (?, ?) ON DUPLICATE KEY UPDATE meta_value = VALUES(meta_value)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, key);
            ps.setString(2, String.valueOf(value));
            ps.executeUpdate();
        }
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private record PlanUser(String uuid, String name, long registered) {
    }

    private static final class PlayerAgg {
        long playMs;
        long afkMs;
        int sessions;
        long firstSeenMs;
        long lastSeenMs;
        String lastWorld;
    }
}
