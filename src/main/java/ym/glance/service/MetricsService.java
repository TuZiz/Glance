package ym.glance.service;

import ym.glance.config.GlanceConfig;
import ym.glance.model.RegionHotspotSample;
import ym.glance.model.ServerMetricSample;
import ym.glance.platform.PerformanceSampler;
import ym.glance.storage.DatabaseManager;
import ym.glance.storage.MetricsRepository;
import ym.glance.storage.PlayerRepository;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 协调周期性能采样、内存环形缓存、卡顿/掉线潮告警检测与冷热数据定期聚合清理。
 */
public final class MetricsService {
    private static final int RING_CAPACITY = 360;
    private static final long ALERT_COOLDOWN_MS = 180_000L;

    private final DatabaseManager db;
    private final MetricsRepository metricsRepo;
    private final PlayerRepository playerRepo;
    private final PerformanceSampler sampler;
    private final SessionTracker sessionTracker;
    private final Logger logger;

    private volatile GlanceConfig config;
    private final Deque<ServerMetricSample> recentRing = new ArrayDeque<>(RING_CAPACITY);
    private volatile ServerMetricSample latestSample;
    private final AtomicLong lastSpikeAlertMs = new AtomicLong(0L);
    private final AtomicLong lastWaveAlertMs = new AtomicLong(0L);

    public MetricsService(DatabaseManager db, MetricsRepository metricsRepo, PlayerRepository playerRepo,
                          PerformanceSampler sampler, SessionTracker sessionTracker,
                          GlanceConfig config, Logger logger) {
        this.db = db;
        this.metricsRepo = metricsRepo;
        this.playerRepo = playerRepo;
        this.sampler = sampler;
        this.sessionTracker = sessionTracker;
        this.config = config;
        this.logger = logger;
    }

    public void updateConfig(GlanceConfig config) {
        this.config = config;
    }

    public void setLatestSample(ServerMetricSample sample) {
        this.latestSample = sample;
    }

    public void collectOnce() {
        sampler.triggerSample(sessionTracker::snapshotPlayerLocations, this::handleSample);
    }

    private void handleSample(ServerMetricSample sample) {
        this.latestSample = sample;
        synchronized (recentRing) {
            if (recentRing.size() >= RING_CAPACITY) {
                recentRing.removeFirst();
            }
            recentRing.addLast(sample);
        }

        GlanceConfig.SamplingSettings sampling = config.sampling();
        boolean isSpike = sample.mspt() >= sampling.spikeMsptThreshold()
                || sample.hottestRegionMspt() >= sampling.spikeMsptThreshold();
        List<RegionHotspotSample> hotspotsAtSpike = isSpike ? sampler.currentHotspots() : List.of();

        db.runAsync(() -> {
            try {
                metricsRepo.insertSample(sample);
                if (isSpike && shouldEmitAlert(lastSpikeAlertMs, sample.timestampMs())) {
                    double peak = Math.max(sample.mspt(), sample.hottestRegionMspt());
                    String severity = peak >= sampling.spikeMsptThreshold() * 1.4 ? "critical" : "warning";
                    String summary = String.format("检测到卡顿尖峰：MSPT %.1f ms（热点：%s，在线 %d 人）",
                            peak, sample.hottestRegionLabel(), sample.onlineCount());
                    String detail = buildSpikeDetail(sample, hotspotsAtSpike);
                    metricsRepo.insertAlert(sample.timestampMs(), severity, "MSPT_SPIKE", summary, detail);
                }
            } catch (Exception ex) {
                logger.log(Level.WARNING, "写入性能采样数据失败", ex);
            }
        });
    }

    public static String buildSpikeDetail(ServerMetricSample sample, List<RegionHotspotSample> hotspots) {
        StringBuilder sb = new StringBuilder(String.format("TPS=%.2f, 堆内存=%d/%d MB, 实体=%d, 区块=%d",
                sample.tps(), sample.heapUsedMb(), sample.heapMaxMb(),
                sample.entityCount(), sample.chunkCount()));
        if (hotspots != null && !hotspots.isEmpty()) {
            RegionHotspotSample top = hotspots.getFirst();
            if (!top.players().isEmpty()) {
                sb.append(" | 区域玩家: ").append(String.join("、", top.players()));
            }
            if (!top.topEntities().isBlank()) {
                sb.append(" | 实体Top5: ").append(top.topEntities());
            }
        }
        return sb.toString();
    }

    public void recordDisconnectWaveAlert(long nowMs, int droppedCount, int baselineOnline) {
        if (!shouldEmitAlert(lastWaveAlertMs, nowMs)) {
            return;
        }
        db.runAsync(() -> {
            try {
                int pct = baselineOnline <= 0 ? 100 : (int) Math.round(droppedCount * 100.0 / baselineOnline);
                String summary = String.format("检测到集中掉线：1 分钟内 %d 人离线（占在线 %d%%）", droppedCount, pct);
                String detail = "可能存在网络波动、代理节点抖动或区域异常";
                metricsRepo.insertAlert(nowMs, "warning", "DISCONNECT_WAVE", summary, detail);
            } catch (Exception ex) {
                logger.log(Level.WARNING, "写入掉线潮告警失败", ex);
            }
        });
    }

    /**
     * 定期执行当日/昨日数据汇总与过期明细裁剪，防止数据库无限膨胀。
     */
    public void runRollupAndPruneAsync() {
        GlanceConfig cfg = this.config;
        ZoneId zone = cfg.server().timezone();
        long now = System.currentTimeMillis();
        long samplesCutoff = now - cfg.retention().rawSamplesDays() * 86_400_000L;
        long sessionsCutoff = now - cfg.retention().rawSessionsDays() * 86_400_000L;
        long alertsCutoff = now - cfg.retention().alertsDays() * 86_400_000L;

        db.runAsync(() -> {
            try {
                LocalDate today = LocalDate.now(zone);
                metricsRepo.rollupDay(today.minusDays(1), zone);
                metricsRepo.rollupDay(today, zone);

                int prunedSamples = metricsRepo.pruneOldSamples(samplesCutoff);
                int prunedSessions = playerRepo.pruneOldSessions(sessionsCutoff);
                int prunedAlerts = metricsRepo.pruneOldAlerts(alertsCutoff);
                if (prunedSamples + prunedSessions + prunedAlerts > 0) {
                    logger.info(String.format("Glance 冷热数据维护完成：清理采样 %d 条、旧会话 %d 条、旧告警 %d 条。",
                            prunedSamples, prunedSessions, prunedAlerts));
                }
            } catch (Exception ex) {
                logger.log(Level.WARNING, "Glance 每日聚合与清理失败", ex);
            }
        });
    }

    public ServerMetricSample latestSample() {
        ServerMetricSample cur = latestSample;
        if (cur != null) {
            return cur;
        }
        Runtime rt = Runtime.getRuntime();
        long used = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
        long max = rt.maxMemory() / (1024L * 1024L);
        return new ServerMetricSample(System.currentTimeMillis(), sessionTracker.onlineCount(),
                20.0, 0.0, used, max, 0.0, 0, 0, 0.0, "-");
    }

    public List<RegionHotspotSample> currentHotspots() {
        return sampler.currentHotspots();
    }

    public List<ServerMetricSample> recentMemorySamples() {
        synchronized (recentRing) {
            return new ArrayList<>(recentRing);
        }
    }

    private static boolean shouldEmitAlert(AtomicLong lastRef, long nowMs) {
        long prev = lastRef.get();
        if (nowMs - prev < ALERT_COOLDOWN_MS) {
            return false;
        }
        return lastRef.compareAndSet(prev, nowMs);
    }
}
