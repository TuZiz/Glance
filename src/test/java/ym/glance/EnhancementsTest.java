package ym.glance;

import org.bukkit.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ym.glance.config.GlanceConfig;
import ym.glance.model.AnalyticsModels;
import ym.glance.model.PlayerModels;
import ym.glance.model.RegionHotspotSample;
import ym.glance.model.ServerMetricSample;
import ym.glance.platform.PerformanceSampler;
import ym.glance.platform.PlatformScheduler;
import ym.glance.service.AnalyticsService;
import ym.glance.service.LifecycleTracker;
import ym.glance.service.MetricsService;
import ym.glance.storage.DatabaseManager;
import ym.glance.storage.MetricsRepository;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class EnhancementsTest {

    @Test
    void hotspotSortingAndSpikeSnapshotDetailWork() {
        PerformanceSampler sampler = new PerformanceSampler(new PlatformScheduler(null), java.util.logging.Logger.getAnonymousLogger());
        long now = System.currentTimeMillis();
        sampler.putHotspots(List.of(
                new RegionHotspotSample("low", "world", 0, 0, 2, 50, 10, 12.0, 20.0, now, List.of("A"), "ZOMBIE×5"),
                new RegionHotspotSample("hot", "world", -3, 2, 6, 480, 30, 58.5, 16.5, now, List.of("RedstoneFox", "Neko"), "VILLAGER×140, ITEM×220")
        ));

        List<RegionHotspotSample> sorted = sampler.currentHotspots();
        assertEquals("hot", sorted.getFirst().label());

        ServerMetricSample sample = new ServerMetricSample(now, 8, 16.5, 58.5, 2000, 4096, 40.0, 530, 40, 58.5, "hot");
        String detail = MetricsService.buildSpikeDetail(sample, sorted);
        assertTrue(detail.contains("区域玩家: RedstoneFox、Neko"));
        assertTrue(detail.contains("实体Top5: VILLAGER×140, ITEM×220"));

        Map<EntityType, Integer> counts = new EnumMap<>(EntityType.class);
        counts.put(EntityType.VILLAGER, 80);
        counts.put(EntityType.ITEM, 120);
        counts.put(EntityType.ZOMBIE, 30);
        String top = PerformanceSampler.formatTopEntities(counts);
        assertTrue(top.startsWith("ITEM×120, VILLAGER×80"));
    }

    @Test
    void lifecycleTrackerDetectsCleanAndUncleanRestarts(@TempDir Path tempDir) throws Exception {
        GlanceConfig.StorageSettings storage = new GlanceConfig.StorageSettings(
                GlanceConfig.StorageType.SQLITE, "lifecycle.db",
                "127.0.0.1", 3306, "glance", "root", "", false, 4, "glance_"
        );
        Logger log = Logger.getLogger("GlanceLifecycleTest");
        DatabaseManager db = new DatabaseManager(tempDir, storage, log);
        db.initialize();
        MetricsRepository metricsRepo = new MetricsRepository(db);
        LifecycleTracker tracker = new LifecycleTracker(tempDir, db, metricsRepo, log);

        // 1) 首次干净启动
        assertFalse(tracker.recordStartupAsync("Canvas (Folia 区域调度)", "26.3"));
        assertTrue(Files.exists(tempDir.resolve(".runtime-running")));
        // 排空异步事件写入
        db.runAsync(() -> {}).join();

        // 2) 模拟未调用 recordCleanShutdownOnIoThread 直接再次启动（崩溃强杀）
        assertTrue(tracker.recordStartupAsync("Canvas (Folia 区域调度)", "26.3"));
        db.runAsync(() -> {}).join();

        List<AnalyticsModels.EventMarker> events = metricsRepo.findEventsSince(0L);
        assertTrue(events.stream().anyMatch(e -> "服务端启动".equals(e.title())));
        assertTrue(events.stream().anyMatch(e -> "检测到异常重启".equals(e.title())));

        List<AnalyticsModels.AlertRecord> alerts = metricsRepo.findRecentAlerts(10);
        assertTrue(alerts.stream().anyMatch(a -> "UNCLEAN_RESTART".equals(a.type())));

        // 3) 正常停服应清理锁文件并记录关闭事件
        db.shutdownWithFinalFlush(tracker::recordCleanShutdownOnIoThread);
        assertFalse(Files.exists(tempDir.resolve(".runtime-running")));
    }

    @Test
    void playerTableSortingSupportsAllColumnsAndDirections() {
        var p1 = new PlayerModels.PlayerSummary(java.util.UUID.randomUUID(), "Alpha", false, false, 1000L, 5000L, 10_000L, 8_000L, 2, "world_nether", "新玩家");
        var p2 = new PlayerModels.PlayerSummary(java.util.UUID.randomUUID(), "Beta", false, false, 1000L, 9000L, 50_000L, 5_000L, 20, "world", "核心活跃");
        var p3 = new PlayerModels.PlayerSummary(java.util.UUID.randomUUID(), "Charlie", false, false, 1000L, 2000L, 30_000L, 0L, 8, "world_the_end", "沉默流失");

        var list = new java.util.ArrayList<>(List.of(p1, p2, p3));
        AnalyticsService.sortPlayerSummaries(list, "play_time", false);
        assertEquals("Beta", list.getFirst().name());

        AnalyticsService.sortPlayerSummaries(list, "afk_ratio", false);
        assertEquals("Alpha", list.getFirst().name()); // 80% AFK

        AnalyticsService.sortPlayerSummaries(list, "sessions", true);
        assertEquals("Alpha", list.getFirst().name()); // 2 sessions

        AnalyticsService.sortPlayerSummaries(list, "tier", false);
        assertEquals("Beta", list.getFirst().name()); // 核心活跃
        assertEquals("Charlie", list.getLast().name()); // 沉默流失

        AnalyticsService.sortPlayerSummaries(list, "world", true);
        assertEquals("Beta", list.getFirst().name()); // world
    }
}
