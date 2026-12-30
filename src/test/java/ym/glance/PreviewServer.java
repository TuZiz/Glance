package ym.glance;

import ym.glance.config.ConfigLoader;
import ym.glance.config.GlanceConfig;
import ym.glance.model.RegionHotspotSample;
import ym.glance.model.ServerMetricSample;
import ym.glance.platform.PerformanceSampler;
import ym.glance.platform.PlaceholderBridge;
import ym.glance.platform.PlatformScheduler;
import ym.glance.service.AnalyticsService;
import ym.glance.service.AuthService;
import ym.glance.service.MetricsService;
import ym.glance.service.PlanImporter;
import ym.glance.service.SessionTracker;
import ym.glance.storage.DatabaseManager;
import ym.glance.storage.MetricsRepository;
import ym.glance.storage.PlayerRepository;
import ym.glance.storage.RetentionRepository;
import ym.glance.web.ApiRouter;
import ym.glance.web.WebServerManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * 本地 Web 面板交互预览启动器（仅在 test 源码中，不打入正式插件 JAR）。
 */
public final class PreviewServer {
    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(System.getProperty("preview.port", args.length > 0 ? args[0] : "8810"));
        String planDbArg = System.getProperty("preview.planDb", args.length > 1 ? args[1] : "");
        Path tempDir = Files.createTempDirectory("glance-preview-");
        Logger log = Logger.getLogger("GlancePreview");

        GlanceConfig base = new ConfigLoader(tempDir).load().config();
        GlanceConfig config = new GlanceConfig(
                base.schemaVersion(),
                new GlanceConfig.ServerSettings("Foila · 生存服", ZoneId.of("Asia/Shanghai")),
                base.storage(),
                new GlanceConfig.WebSettings(true, "127.0.0.1", port, "http://127.0.0.1:" + port, true, false, true, "", 24, 600),
                base.sampling(),
                base.retention(),
                base.customMetrics()
        );

        DatabaseManager db = new DatabaseManager(tempDir, config.storage(), log);
        db.initialize();
        PlayerRepository playerRepo = new PlayerRepository(db);
        MetricsRepository metricsRepo = new MetricsRepository(db);
        RetentionRepository retentionRepo = new RetentionRepository(db);

        long now = System.currentTimeMillis();
        boolean usedRealPlan = false;
        if (planDbArg != null && !planDbArg.isBlank() && Files.isRegularFile(Path.of(planDbArg))) {
            PlanImporter importer = new PlanImporter(db, metricsRepo, log);
            PlanImporter.ImportResult res = importer.importFromSqliteAsync(Path.of(planDbArg), config).join();
            System.out.println("IMPORTED_REAL_PLAN=" + res);
            usedRealPlan = true;
            metricsRepo.insertEvent(now - 6 * 3_600_000L, "服务端启动", "系统", "Canvas (Folia 区域调度) · MC 26.3", "Glance");
            metricsRepo.insertEvent(now - 2 * 3_600_000L, "Glance 替换 Plan 迁移上线", "更新", "已导入 " + res.playersMerged() + " 名历史玩家与 89 天汇总", "ymxc");
        } else {
            seedDemoData(playerRepo, metricsRepo, config.server().timezone());
        }

        PlatformScheduler scheduler = new PlatformScheduler(null);
        PerformanceSampler sampler = new PerformanceSampler(scheduler, java.util.logging.Logger.getAnonymousLogger());
        sampler.putHotspots(List.of(
                new RegionHotspotSample("world [-3, 2] 生电红石区", "world", -48, 32, 6, 512, 84, 46.2, 19.3, now,
                        List.of("RedstoneFox", "NekoBuilder"), "VILLAGER×148, ITEM×196, IRON_GOLEM×24, HOPPER_MINECART×18"),
                new RegionHotspotSample("world [0, 0] 主城商业区", "world", 0, 0, 14, 386, 121, 38.4, 19.8, now,
                        List.of("Starlight_YM", "MochiCraft", "CloudWalker"), "ARMOR_STAND×94, ITEM_FRAME×132, VILLAGER×46"),
                new RegionHotspotSample("world_the_end [0, 0] 末地刷怪塔", "world_the_end", 0, 0, 3, 248, 36, 29.1, 20.0, now,
                        List.of("SakuraLeaf"), "ENDERMAN×182, EXPERIENCE_ORB×48"),
                new RegionHotspotSample("world_nether [1, -1] 猪灵交易塔", "world_nether", 16, -16, 4, 194, 49, 24.8, 20.0, now,
                        List.of("AetherKnight"), "PIGLIN×92, ITEM×64, ZOMBIFIED_PIGLIN×22")
        ));

        SessionTracker sessionTracker = new SessionTracker(db, playerRepo, scheduler, new PlaceholderBridge(), config, "preview-salt", log);
        MetricsService metricsService = new MetricsService(db, metricsRepo, playerRepo, sampler, sessionTracker, config, log);
        if (usedRealPlan) {
            var recent = metricsRepo.findSamplesSince(now - 86_400_000L, 10);
            if (!recent.isEmpty()) {
                metricsService.setLatestSample(recent.getLast());
            } else {
                metricsService.setLatestSample(new ServerMetricSample(now, 12, 19.9, 24.5, 4200, 10240, 26.0, 1450, 3100, 38.4, "world [0, 0] 主城商业区"));
            }
        } else {
            metricsService.setLatestSample(new ServerMetricSample(now, 27, 19.7, 31.4, 3420, 8192, 34.2, 1340, 290, 46.2, "world [-3, 2] 生电红石区"));
        }

        AnalyticsService analytics = new AnalyticsService(db, playerRepo, metricsRepo, retentionRepo, sessionTracker, metricsService, scheduler, config);
        AuthService auth = new AuthService(config.web(), "demo123");
        ApiRouter router = new ApiRouter("1.0.0", analytics, auth, scheduler, config);
        WebServerManager web = new WebServerManager(router, log);

        web.start(config.web());
        String magic = auth.createMagicToken();
        System.out.println("PREVIEW_READY http://127.0.0.1:" + port);
        System.out.println("MAGIC_URL http://127.0.0.1:" + port + "/api/auth/magic?token=" + magic);
        Thread.currentThread().join();
    }

    private static void seedDemoData(PlayerRepository playerRepo, MetricsRepository metricsRepo, ZoneId zone) throws Exception {
        long now = System.currentTimeMillis();
        Random rnd = new Random(42);

        // 1) 过去 24 小时每 10 分钟一条性能与在线曲线
        for (int i = 144; i >= 0; i--) {
            long ts = now - i * 600_000L;
            double wave = Math.sin((144 - i) / 144.0 * Math.PI * 2.0 - 1.1);
            int online = Math.max(4, (int) Math.round(18 + wave * 12 + rnd.nextInt(5) - 2));
            boolean spike = (i == 42 || i == 96);
            double mspt = spike ? (58.5 + rnd.nextDouble() * 9.0) : (16.0 + online * 0.62 + rnd.nextDouble() * 4.5);
            double hot = mspt + 6.5 + rnd.nextDouble() * 5.0;
            double tps = mspt > 50 ? Math.max(15.2, 1000.0 / mspt) : Math.min(20.0, 19.6 + rnd.nextDouble() * 0.4);
            long heap = 2400 + online * 35L + rnd.nextInt(320);
            metricsRepo.insertSample(new ServerMetricSample(
                    ts, online, Math.round(tps * 100.0) / 100.0, Math.round(mspt * 100.0) / 100.0,
                    heap, 8192, 18.0 + online * 0.8, 600 + online * 28, 180 + online * 6,
                    Math.round(hot * 100.0) / 100.0, spike ? "world [-3, 2] 生电红石区" : "world [0, 0] 主城商业区"
            ));
        }

        // 2) 事件标注与告警
        metricsRepo.insertEvent(now - 18 * 3_600_000L, "26.3 资源包轻量化更新", "更新", "修复图集卡顿，实测加载缩短 40%", "ymxc");
        metricsRepo.insertEvent(now - 6 * 3_600_000L, "周末双倍经验与钓鱼大赛", "活动", "晚间黄金时段开启全服双倍", "ymxc");
        metricsRepo.insertAlert(now - 96 * 600_000L, "warning", "MSPT_SPIKE",
                "检测到卡顿尖峰：MSPT 61.4 ms（热点：world [-3, 2] 生电红石区，在线 26 人）",
                "TPS=16.80, 堆内存=3580/8192 MB, 实体=1420, 区块=320");
        metricsRepo.insertAlert(now - 42 * 600_000L, "critical", "MSPT_SPIKE",
                "检测到卡顿尖峰：MSPT 67.2 ms（热点：world [-3, 2] 生电红石区，在线 31 人）",
                "TPS=15.40, 堆内存=3910/8192 MB, 实体=1680, 区块=356");

        // 3) 演示玩家与会话（覆盖核心活跃、常驻、新玩家、沉默流失与同 IP 小号）
        String[][] roster = {
                {"Starlight_YM", "world", "vip_gold", "128,400", "20", "18"},
                {"NekoBuilder", "world", "builder", "54,200", "15", "12"},
                {"RedstoneFox", "world", "default", "89,650", "12", "10"},
                {"AetherKnight", "world_nether", "vip", "31,800", "9", "7"},
                {"MochiCraft", "world", "default", "12,300", "6", "5"},
                {"SakuraLeaf", "world_the_end", "vip", "45,900", "5", "4"},
                {"CloudWalker", "world", "default", "6,800", "3", "3"},
                {"FreshNewbie01", "world", "default", "500", "2", "1"},
                {"QuickLeave02", "world", "default", "100", "3", "0"},
                {"SilentOldMan", "world", "vip", "210,000", "25", "16"}
        };

        for (int idx = 0; idx < roster.length; idx++) {
            String[] p = roster[idx];
            UUID uuid = UUID.nameUUIDFromBytes(("glance-demo-" + p[0]).getBytes());
            long firstSeen = now - Long.parseLong(p[4]) * 86_400_000L;
            String ipHash = (idx == 0 || idx == 7) ? "shared_demo_ip_hash" : "ip_" + idx;
            playerRepo.upsertPlayerJoin(uuid, p[0], firstSeen, ipHash, p[1]);

            int sessCount = Integer.parseInt(p[5]);
            if (sessCount == 0) {
                // 模拟 10 分钟快速流失新玩家
                long sId = playerRepo.insertSession(uuid, firstSeen, firstSeen + 300_000L, 300_000L, 0L, 48, p[1], ipHash);
                playerRepo.updateSessionAndPlayerProgress(sId, uuid, firstSeen + 300_000L, 300_000L, 0L, 300_000L, 0L, 48, p[1],
                        Map.of("balance", p[3], "group", p[2]));
                continue;
            }
            for (int s = 0; s < sessCount; s++) {
                long offsetDays = (idx == 9) ? (16 + s / 2) : (s % Math.max(1, Integer.parseInt(p[4])));
                long join = now - offsetDays * 86_400_000L - rnd.nextInt(12) * 3_600_000L;
                long dur = (45 + rnd.nextInt(140)) * 60_000L;
                long afk = dur / (5 + rnd.nextInt(6));
                long sId = playerRepo.insertSession(uuid, join, join + dur, dur, afk, 22 + rnd.nextInt(38), p[1], ipHash);
                playerRepo.updateSessionAndPlayerProgress(sId, uuid, join + dur, dur, afk, dur, afk, 28, p[1],
                        Map.of("balance", p[3], "group", p[2]));
            }
        }

        // 4) 过去 14 天每日汇总
        LocalDate today = LocalDate.now(zone);
        for (int d = 13; d >= 0; d--) {
            metricsRepo.rollupDay(today.minusDays(d), zone);
        }
    }
}
