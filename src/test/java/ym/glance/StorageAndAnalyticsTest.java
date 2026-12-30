package ym.glance;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ym.glance.config.GlanceConfig;
import ym.glance.model.AnalyticsModels;
import ym.glance.model.ServerMetricSample;
import ym.glance.storage.DatabaseManager;
import ym.glance.storage.MetricsRepository;
import ym.glance.storage.PlayerRepository;
import ym.glance.storage.RetentionRepository;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class StorageAndAnalyticsTest {

    @Test
    void sqliteRepositoriesAndRetentionAndShutdownWork(@TempDir Path tempDir) throws Exception {
        GlanceConfig.StorageSettings storage = new GlanceConfig.StorageSettings(
                GlanceConfig.StorageType.SQLITE, "test.db",
                "127.0.0.1", 3306, "glance", "root", "", false, 4, "glance_"
        );
        DatabaseManager db = new DatabaseManager(tempDir, storage, Logger.getLogger("GlanceTest"));
        db.initialize();

        PlayerRepository playerRepo = new PlayerRepository(db);
        MetricsRepository metricsRepo = new MetricsRepository(db);
        RetentionRepository retentionRepo = new RetentionRepository(db);

        ZoneId zone = ZoneId.of("Asia/Shanghai");
        long now = System.currentTimeMillis();
        long threeDaysAgo = now - 3L * 86_400_000L;
        long oneDayAgo = now - 86_400_000L;

        UUID u1 = UUID.randomUUID();
        UUID u2 = UUID.randomUUID();
        playerRepo.upsertPlayerJoin(u1, "Steve", threeDaysAgo, "hash_same_ip", "world");
        long s1 = playerRepo.insertSession(u1, threeDaysAgo, threeDaysAgo + 3_600_000L, 3_600_000L, 60_000L, 25, "world", "hash_same_ip");
        playerRepo.updateSessionAndPlayerProgress(s1, u1, threeDaysAgo + 3_600_000L, 3_600_000L, 60_000L,
                3_600_000L, 60_000L, 25, "world", Map.of("balance", "12,500"));
        // 次日回归会话
        playerRepo.insertSession(u1, oneDayAgo, oneDayAgo + 1_800_000L, 1_800_000L, 0L, 30, "world_nether", "hash_same_ip");

        // 同 IP 小号（首登 2 分钟即流失）
        playerRepo.upsertPlayerJoin(u2, "AlexAlt", threeDaysAgo, "hash_same_ip", "world");
        long s2 = playerRepo.insertSession(u2, threeDaysAgo, threeDaysAgo + 120_000L, 120_000L, 0L, 40, "world", "hash_same_ip");
        playerRepo.updateSessionAndPlayerProgress(s2, u2, threeDaysAgo + 120_000L, 120_000L, 0L,
                120_000L, 0L, 40, "world", Map.of());

        assertEquals(2, playerRepo.countTotalPlayers());
        List<String> linked = playerRepo.findLinkedAccounts(u1);
        assertEquals(List.of("AlexAlt"), linked);

        PlayerRepository.StoredPlayerRow loaded = playerRepo.findByUuid(u1);
        assertNotNull(loaded);
        assertEquals("12,500", loaded.customMetrics().get("balance"));

        // 性能采样、事件标注与告警
        metricsRepo.insertSample(new ServerMetricSample(now - 60_000L, 12, 19.8, 18.4, 1200, 4096, 22.5, 420, 640, 21.3, "world [0, 0]"));
        AnalyticsModels.EventMarker ev = metricsRepo.insertEvent(now - 30_000L, "周末双倍活动", "活动", "经验双倍", "Admin");
        assertTrue(ev.id() > 0);
        metricsRepo.insertAlert(now - 10_000L, "warning", "MSPT_SPIKE", "测试卡顿告警", "detail");
        metricsRepo.rollupDay(LocalDate.now(zone), zone);

        AnalyticsModels.RetentionReport report = retentionRepo.computeRetentionReport(14, zone);
        assertEquals(2, report.newPlayersTotal());
        assertEquals(50.0, report.quickDropRate10m(), 0.1);
        assertEquals(50.0, report.day1RetentionRate(), 0.1);
        assertEquals(7, report.heatmap7x24().length);

        assertTrue(metricsRepo.deleteEvent(ev.id()));
        assertEquals(1, metricsRepo.findRecentAlerts(10).size());

        AtomicBoolean finalFlushRan = new AtomicBoolean(false);
        db.shutdownWithFinalFlush(() -> finalFlushRan.set(true));
        assertTrue(finalFlushRan.get());
    }
}
