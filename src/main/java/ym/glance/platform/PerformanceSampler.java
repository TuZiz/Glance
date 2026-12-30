package ym.glance.platform;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import ym.glance.model.RegionHotspotSample;
import ym.glance.model.ServerMetricSample;


import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Paper 与 Folia 统一性能采样器：
 * - Paper: 通过主/全局调度器读取 TPS、MSPT 及分世界负载与 Top 实体。
 * - Folia: 通过 RegionScheduler 对活跃玩家所在区域做 20-tick 漂移探测，并在所属区域线程采集 Top 实体。
 */
public final class PerformanceSampler implements AutoCloseable {
    private static final int MAX_FOLIA_REGIONS_PER_CYCLE = 16;

    public record PlayerLocationSnapshot(String playerName, String worldName, int chunkX, int chunkZ) {
    }

    private final PlatformScheduler scheduler;
    private final JvmCpuSampler cpuSampler;
    private final Map<String, RegionHotspotSample> latestHotspots = new ConcurrentHashMap<>();
    private volatile double lastGlobalMspt = 0.0;
    private volatile double lastGlobalTps = 20.0;

    public PerformanceSampler(PlatformScheduler scheduler, Logger logger) {
        this.scheduler = scheduler;
        this.cpuSampler = new JvmCpuSampler(logger);
    }

    public void scheduleCpuUpdates(int intervalSeconds) {
        cpuSampler.schedule(intervalSeconds);
    }

    @Override
    public void close() {
        cpuSampler.close();
    }

    public List<RegionHotspotSample> currentHotspots() {
        List<RegionHotspotSample> list = new ArrayList<>(latestHotspots.values());
        list.sort(Comparator.comparingDouble(RegionHotspotSample::estimatedMspt).reversed()
                .thenComparing(Comparator.comparingInt(RegionHotspotSample::playerCount).reversed()));
        return List.copyOf(list);
    }

    public void putHotspots(List<RegionHotspotSample> hotspots) {
        latestHotspots.clear();
        for (RegionHotspotSample h : hotspots) {
            latestHotspots.put(h.label(), h);
        }
    }

    public void triggerSample(Supplier<List<PlayerLocationSnapshot>> locationsSupplier,
                              Consumer<ServerMetricSample> onSampleReady) {
        if (!scheduler.isFolia()) {
            samplePaper(onSampleReady);
        } else {
            sampleFolia(locationsSupplier, onSampleReady);
        }
    }

    private void samplePaper(Consumer<ServerMetricSample> onSampleReady) {
        scheduler.runGlobal(() -> {
            long now = System.currentTimeMillis();
            double tps = readSafeTps();
            double mspt = readSafeMspt();
            int online = Bukkit.getOnlinePlayers().size();

            int totalEntities = 0;
            int totalChunks = 0;
            latestHotspots.clear();
            String hottestLabel = "-";
            int maxWorldLoad = -1;

            for (World world : Bukkit.getWorlds()) {
                int chunks = world.getLoadedChunks().length;
                List<Entity> worldEntities = world.getEntities();
                int entities = worldEntities.size();
                List<String> worldPlayers = world.getPlayers().stream()
                        .map(Player::getName)
                        .limit(10)
                        .toList();
                int players = world.getPlayerCount();
                totalChunks += chunks;
                totalEntities += entities;

                String label = world.getName();
                RegionHotspotSample hotspot = new RegionHotspotSample(
                        label, world.getName(), 0, 0, players, entities, chunks, mspt, tps, now,
                        worldPlayers, summarizeTopEntities(worldEntities)
                );
                latestHotspots.put(label, hotspot);
                int score = entities + players * 25;
                if (score > maxWorldLoad) {
                    maxWorldLoad = score;
                    hottestLabel = label;
                }
            }

            MemoryCpu jvm = readJvmSnapshot();
            ServerMetricSample sample = new ServerMetricSample(
                    now, online, round2(tps), round2(mspt),
                    jvm.heapUsedMb, jvm.heapMaxMb, round2(jvm.cpuPercent),
                    totalEntities, totalChunks, round2(mspt), hottestLabel
            );
            scheduler.runAsync(() -> onSampleReady.accept(sample));
        });
    }

    private void sampleFolia(Supplier<List<PlayerLocationSnapshot>> locationsSupplier,
                             Consumer<ServerMetricSample> onSampleReady) {
        long probeStartNs = System.nanoTime();
        List<PlayerLocationSnapshot> locations = locationsSupplier.get();
        int onlineCount = locations.size();

        // 1) 按 16x16 区块扇区去重并对活跃区域发起轻量 RegionScheduler 探针
        Map<String, SectorAccumulator> sectors = new LinkedHashMap<>();
        for (PlayerLocationSnapshot loc : locations) {
            int sectorX = loc.chunkX() >> 4;
            int sectorZ = loc.chunkZ() >> 4;
            String key = loc.worldName() + " [" + sectorX + ", " + sectorZ + "]";
            sectors.computeIfAbsent(key, k -> new SectorAccumulator(k, loc.worldName(), loc.chunkX(), loc.chunkZ()))
                    .addPlayer(loc.playerName());
        }

        // 清理已无人区域
        latestHotspots.keySet().retainAll(sectors.keySet());

        sectors.values().stream()
                .sorted(Comparator.comparingInt(SectorAccumulator::count).reversed())
                .limit(MAX_FOLIA_REGIONS_PER_CYCLE)
                .forEach(this::probeFoliaRegion);

        // 2) 通过 GlobalRegionScheduler 估算全局调度延迟并汇总已有区域热点
        scheduler.runGlobal(() -> {
            long globalStart = System.nanoTime();
            double safeTps = readSafeTpsOrFallback(lastGlobalTps);
            double safeMspt = readSafeMsptOrFallback(lastGlobalMspt);
            // 若 GlobalRegionScheduler 回调耗时异常，反映在估算值中
            double scheduleLatencyMs = (globalStart - probeStartNs) / 1_000_000.0;

            List<RegionHotspotSample> hotspots = currentHotspots();
            int sumEntities = 0;
            int sumChunks = 0;
            double hottestMspt = safeMspt;
            String hottestLabel = hotspots.isEmpty() ? "全局区域" : hotspots.getFirst().label();
            double minRegionTps = safeTps;

            for (RegionHotspotSample h : hotspots) {
                sumEntities += h.entityCount();
                sumChunks += h.chunkCount();
                if (h.estimatedMspt() > hottestMspt) {
                    hottestMspt = h.estimatedMspt();
                    hottestLabel = h.label();
                }
                if (h.estimatedTps() < minRegionTps) {
                    minRegionTps = h.estimatedTps();
                }
            }

            double effectiveMspt = hotspots.isEmpty()
                    ? Math.max(safeMspt, Math.min(200.0, scheduleLatencyMs))
                    : hottestMspt;
            double effectiveTps = hotspots.isEmpty() ? safeTps : minRegionTps;
            lastGlobalMspt = effectiveMspt;
            lastGlobalTps = effectiveTps;

            MemoryCpu jvm = readJvmSnapshot();
            ServerMetricSample sample = new ServerMetricSample(
                    System.currentTimeMillis(),
                    onlineCount,
                    round2(effectiveTps),
                    round2(effectiveMspt),
                    jvm.heapUsedMb,
                    jvm.heapMaxMb,
                    round2(jvm.cpuPercent),
                    sumEntities,
                    sumChunks,
                    round2(hottestMspt),
                    hottestLabel
            );
            scheduler.runAsync(() -> onSampleReady.accept(sample));
        });
    }

    private void probeFoliaRegion(SectorAccumulator sector) {
        World world = Bukkit.getWorld(sector.worldName);
        if (world == null) {
            return;
        }
        scheduler.runForRegion(world, sector.repChunkX, sector.repChunkZ, () -> {
            long t0 = System.nanoTime();
            scheduler.runForRegionDelayed(world, sector.repChunkX, sector.repChunkZ, 20L, () -> {
                long elapsedNs = System.nanoTime() - t0;
                double elapsedMs = Math.max(1.0, elapsedNs / 1_000_000.0);
                // 20 ticks 理想耗时 1000ms；若耗时超出 1000ms 说明区域满载或降速
                double estTps = Math.min(20.0, 20_000.0 / Math.max(1000.0, elapsedMs));
                double estMspt = Math.max(1.0, elapsedMs / 20.0);

                int entities = 0;
                int chunks = 0;
                Map<EntityType, Integer> entityCounts = new EnumMap<>(EntityType.class);
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        int cx = sector.repChunkX + dx;
                        int cz = sector.repChunkZ + dz;
                        if (Bukkit.isOwnedByCurrentRegion(world, cx, cz) && world.isChunkLoaded(cx, cz)) {
                            Chunk chunk = world.getChunkAt(cx, cz);
                            chunks++;
                            Entity[] chunkEntities = chunk.getEntities();
                            entities += chunkEntities.length;
                            for (Entity entity : chunkEntities) {
                                EntityType type = entity.getType();
                                if (type != EntityType.PLAYER) {
                                    entityCounts.merge(type, 1, Integer::sum);
                                }
                            }
                        }
                    }
                }
                latestHotspots.put(sector.key, new RegionHotspotSample(
                        sector.key, sector.worldName, sector.repChunkX, sector.repChunkZ,
                        sector.count(), entities, chunks, round2(estMspt), round2(estTps),
                        System.currentTimeMillis(), sector.playersSnapshot(), formatTopEntities(entityCounts)
                ));
            });
        });
    }

    private static double readSafeTps() {
        return readSafeTpsOrFallback(20.0);
    }

    private static double readSafeTpsOrFallback(double fallback) {
        try {
            double[] tps = Bukkit.getTPS();
            if (tps.length > 0 && Double.isFinite(tps[0])) {
                return Math.min(20.0, Math.max(0.0, tps[0]));
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private static double readSafeMspt() {
        return readSafeMsptOrFallback(0.0);
    }

    private static double readSafeMsptOrFallback(double fallback) {
        try {
            double mspt = Bukkit.getAverageTickTime();
            if (Double.isFinite(mspt) && mspt >= 0.0) {
                return mspt;
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private record MemoryCpu(long heapUsedMb, long heapMaxMb, double cpuPercent) {
    }

    private MemoryCpu readJvmSnapshot() {
        Runtime rt = Runtime.getRuntime();
        long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
        long maxMb = rt.maxMemory() / (1024L * 1024L);
        return new MemoryCpu(usedMb, maxMb, cpuSampler.percent());
    }

    private static String summarizeTopEntities(List<Entity> entities) {
        Map<EntityType, Integer> counts = new EnumMap<>(EntityType.class);
        for (Entity entity : entities) {
            EntityType type = entity.getType();
            if (type != EntityType.PLAYER) {
                counts.merge(type, 1, Integer::sum);
            }
        }
        return formatTopEntities(counts);
    }

    public static String formatTopEntities(Map<EntityType, Integer> counts) {
        if (counts == null || counts.isEmpty()) {
            return "";
        }
        return counts.entrySet().stream()
                .sorted(Map.Entry.<EntityType, Integer>comparingByValue().reversed())
                .limit(5)
                .map(e -> e.getKey().name() + "×" + e.getValue())
                .collect(Collectors.joining(", "));
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static final class SectorAccumulator {
        final String key;
        final String worldName;
        final int repChunkX;
        final int repChunkZ;
        final List<String> playerNames = new ArrayList<>();
        int count;

        SectorAccumulator(String key, String worldName, int repChunkX, int repChunkZ) {
            this.key = key;
            this.worldName = worldName;
            this.repChunkX = repChunkX;
            this.repChunkZ = repChunkZ;
        }

        void addPlayer(String name) {
            count++;
            if (name != null && !name.isBlank() && playerNames.size() < 10) {
                playerNames.add(name);
            }
        }

        int count() {
            return count;
        }

        List<String> playersSnapshot() {
            return List.copyOf(playerNames);
        }
    }
}
