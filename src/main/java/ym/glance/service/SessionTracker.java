package ym.glance.service;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import ym.glance.config.GlanceConfig;
import ym.glance.model.AnalyticsModels;
import ym.glance.platform.PerformanceSampler;
import ym.glance.platform.PlaceholderBridge;
import ym.glance.platform.PlatformScheduler;
import ym.glance.storage.DatabaseManager;
import ym.glance.storage.PlayerRepository;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 追踪在线玩家会话、AFK 时长、安全位置快照与 PAPI 自定义指标，并批量异步落盘。
 */
public final class SessionTracker {
    private final DatabaseManager db;
    private final PlayerRepository playerRepo;
    private final PlatformScheduler scheduler;
    private final PlaceholderBridge placeholderBridge;
    private final Logger logger;

    private volatile GlanceConfig config;
    private volatile String ipSalt;
    private final ConcurrentHashMap<UUID, ActiveSession> activeSessions = new ConcurrentHashMap<>();
    private final Deque<Long> recentDisconnectTimestamps = new ArrayDeque<>();

    public SessionTracker(DatabaseManager db, PlayerRepository playerRepo,
                          PlatformScheduler scheduler, PlaceholderBridge placeholderBridge,
                          GlanceConfig config, String ipSalt, Logger logger) {
        this.db = db;
        this.playerRepo = playerRepo;
        this.scheduler = scheduler;
        this.placeholderBridge = placeholderBridge;
        this.config = config;
        this.ipSalt = ipSalt;
        this.logger = logger;
    }

    public void updateConfig(GlanceConfig config, String ipSalt) {
        this.config = config;
        this.ipSalt = ipSalt;
    }

    public void onPlayerJoin(Player player) {
        long now = System.currentTimeMillis();
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        Location loc = player.getLocation();
        String world = loc.getWorld() != null ? loc.getWorld().getName() : "world";
        int chunkX = loc.getBlockX() >> 4;
        int chunkZ = loc.getBlockZ() >> 4;
        String ipHash = computeIpHash(player.getAddress());
        int ping = Math.max(0, player.getPing());

        ActiveSession session = new ActiveSession(uuid, name, now, world, chunkX, chunkZ, ipHash, ping);
        activeSessions.put(uuid, session);

        db.runAsync(() -> {
            try {
                playerRepo.upsertPlayerJoin(uuid, name, now, ipHash, world);
                long id = playerRepo.insertSession(uuid, now, now, 0L, 0L, ping, world, ipHash);
                session.sessionId = id;
            } catch (Exception ex) {
                logger.log(Level.WARNING, "写入玩家进服会话失败: " + name, ex);
            }
        });
    }

    public void onPlayerActivity(UUID uuid, String worldName, Integer chunkX, Integer chunkZ) {
        ActiveSession session = activeSessions.get(uuid);
        if (session == null) {
            return;
        }
        long now = System.currentTimeMillis();
        session.lastActivityMs = now;
        if (worldName != null) {
            session.worldName = worldName;
        }
        if (chunkX != null && chunkZ != null) {
            session.chunkX = chunkX;
            session.chunkZ = chunkZ;
        }
    }

    public void onPlayerQuit(Player player, MetricsService metricsService) {
        UUID uuid = player.getUniqueId();
        ActiveSession session = activeSessions.remove(uuid);
        if (session == null) {
            return;
        }
        long now = System.currentTimeMillis();
        int beforeQuitOnline = activeSessions.size() + 1;
        recordDisconnectWaveCheck(now, beforeQuitOnline, metricsService);

        FlushDelta delta = session.snapshotForFlush(now, config.sampling().afkThresholdSeconds() * 1000L);
        db.runAsync(() -> persistDelta(session, delta, now));
    }

    /**
     * 启动时补录已在线玩家（兼容插件重载）。
     */
    public void seedOnlinePlayers() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            scheduler.runForPlayer(player, () -> {
                if (!activeSessions.containsKey(player.getUniqueId())) {
                    onPlayerJoin(player);
                }
            });
        }
    }

    /**
     * 在玩家所属线程安全刷新 ping、位置快照与 PAPI 自定义字段。
     */
    public void refreshOnlinePlayerSnapshots(boolean includePapi) {
        GlanceConfig cfg = this.config;
        boolean doPapi = includePapi && cfg.customMetrics().enabled()
                && !cfg.customMetrics().fields().isEmpty() && placeholderBridge.isAvailable();

        for (Player player : Bukkit.getOnlinePlayers()) {
            ActiveSession session = activeSessions.get(player.getUniqueId());
            if (session == null) {
                continue;
            }
            scheduler.runForPlayer(player, () -> {
                Location loc = player.getLocation();
                if (loc.getWorld() != null) {
                    session.worldName = loc.getWorld().getName();
                    session.chunkX = loc.getBlockX() >> 4;
                    session.chunkZ = loc.getBlockZ() >> 4;
                }
                session.recordPing(Math.max(0, player.getPing()));
                if (doPapi) {
                    Map<String, String> evaluated = placeholderBridge.evaluateForPlayer(player, cfg.customMetrics().fields());
                    if (!evaluated.isEmpty()) {
                        session.customMetrics = evaluated;
                        session.customMetricsDirty = true;
                    }
                }
            });
        }
    }

    public void flushActiveSessionsAsync() {
        long now = System.currentTimeMillis();
        long afkMs = config.sampling().afkThresholdSeconds() * 1000L;
        List<SessionFlushItem> batch = new ArrayList<>();
        for (ActiveSession session : activeSessions.values()) {
            FlushDelta delta = session.snapshotForFlush(now, afkMs);
            if (delta.deltaPlayMs > 0 || delta.deltaAfkMs > 0 || session.customMetricsDirty) {
                batch.add(new SessionFlushItem(session, delta));
            }
        }
        if (batch.isEmpty()) {
            return;
        }
        db.runAsync(() -> {
            for (SessionFlushItem item : batch) {
                persistDelta(item.session, item.delta, now);
            }
        });
    }

    /**
     * 供停服最终排空调用（已在 DB IO 线程内执行）。
     */
    public void flushAllSynchronouslyOnIoThread() {
        long now = System.currentTimeMillis();
        long afkMs = config.sampling().afkThresholdSeconds() * 1000L;
        for (ActiveSession session : activeSessions.values()) {
            FlushDelta delta = session.snapshotForFlush(now, afkMs);
            persistDelta(session, delta, now);
        }
        activeSessions.clear();
    }

    private void persistDelta(ActiveSession session, FlushDelta delta, long nowMs) {
        try {
            if (session.sessionId <= 0) {
                session.sessionId = playerRepo.insertSession(
                        session.uuid, session.joinTimeMs, nowMs,
                        delta.totalSessionPlayMs, delta.totalSessionAfkMs,
                        delta.avgPing, session.worldName, session.ipHash
                );
            }
            Map<String, String> metrics = session.customMetrics;
            playerRepo.updateSessionAndPlayerProgress(
                    session.sessionId, session.uuid, nowMs,
                    delta.deltaPlayMs, delta.deltaAfkMs,
                    delta.totalSessionPlayMs, delta.totalSessionAfkMs,
                    delta.avgPing, session.worldName, metrics
            );
            session.customMetricsDirty = false;
        } catch (Exception ex) {
            logger.log(Level.WARNING, "刷新玩家会话进度失败: " + session.name, ex);
        }
    }

    private void recordDisconnectWaveCheck(long nowMs, int beforeQuitOnline, MetricsService metricsService) {
        if (metricsService == null) {
            return;
        }
        int recentCount;
        synchronized (recentDisconnectTimestamps) {
            recentDisconnectTimestamps.addLast(nowMs);
            while (!recentDisconnectTimestamps.isEmpty() && nowMs - recentDisconnectTimestamps.peekFirst() > 60_000L) {
                recentDisconnectTimestamps.removeFirst();
            }
            recentCount = recentDisconnectTimestamps.size();
        }
        GlanceConfig.SamplingSettings s = config.sampling();
        int denominator = Math.max(beforeQuitOnline, recentCount);
        if (recentCount >= s.disconnectWaveMinPlayers() && denominator > 0
                && (double) recentCount / denominator >= s.disconnectWaveRatio()) {
            metricsService.recordDisconnectWaveAlert(nowMs, recentCount, denominator);
        }
    }

    public int onlineCount() {
        return activeSessions.size();
    }

    public ActiveSession getActiveSession(UUID uuid) {
        return activeSessions.get(uuid);
    }

    public boolean isAfk(ActiveSession session, long nowMs) {
        return session != null && (nowMs - session.lastActivityMs) >= config.sampling().afkThresholdSeconds() * 1000L;
    }

    public List<PerformanceSampler.PlayerLocationSnapshot> snapshotPlayerLocations() {
        List<PerformanceSampler.PlayerLocationSnapshot> list = new ArrayList<>(activeSessions.size());
        for (ActiveSession s : activeSessions.values()) {
            list.add(new PerformanceSampler.PlayerLocationSnapshot(s.name, s.worldName, s.chunkX, s.chunkZ));
        }
        return list;
    }

    public List<AnalyticsModels.OnlinePlayerChip> snapshotOnlineChips() {
        long now = System.currentTimeMillis();
        return activeSessions.values().stream()
                .sorted((a, b) -> a.name.compareToIgnoreCase(b.name))
                .map(s -> new AnalyticsModels.OnlinePlayerChip(
                        s.uuid.toString(),
                        s.name,
                        s.worldName == null ? "-" : s.worldName,
                        s.currentPing,
                        isAfk(s, now)
                ))
                .toList();
    }

    public String computeIpHash(InetSocketAddress address) {
        if (!config.retention().trackIpHash() || address == null) {
            return null;
        }
        InetAddress inet = address.getAddress();
        if (inet == null) {
            return null;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((ipSalt + ":" + inet.getHostAddress()).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 32);
        } catch (Exception ex) {
            return null;
        }
    }

    private record SessionFlushItem(ActiveSession session, FlushDelta delta) {
    }

    private record FlushDelta(long deltaPlayMs, long deltaAfkMs, long totalSessionPlayMs,
                              long totalSessionAfkMs, int avgPing) {
    }

    public static final class ActiveSession {
        public final UUID uuid;
        public final String name;
        public final long joinTimeMs;
        public final String ipHash;
        public volatile long sessionId = -1L;
        public volatile long lastActivityMs;
        public volatile String worldName;
        public volatile int chunkX;
        public volatile int chunkZ;
        public volatile int currentPing;
        public volatile Map<String, String> customMetrics = Map.of();
        public volatile boolean customMetricsDirty;

        private long lastFlushedMs;
        private long accumulatedPlayMs;
        private long accumulatedAfkMs;
        private long pingSum;
        private int pingSamples;

        ActiveSession(UUID uuid, String name, long joinTimeMs, String worldName,
                      int chunkX, int chunkZ, String ipHash, int initialPing) {
            this.uuid = uuid;
            this.name = name;
            this.joinTimeMs = joinTimeMs;
            this.lastActivityMs = joinTimeMs;
            this.lastFlushedMs = joinTimeMs;
            this.worldName = worldName;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.ipHash = ipHash;
            recordPing(initialPing);
        }

        synchronized void recordPing(int ping) {
            this.currentPing = ping;
            this.pingSum += ping;
            this.pingSamples++;
        }

        synchronized FlushDelta snapshotForFlush(long nowMs, long afkThresholdMs) {
            long elapsed = Math.max(0L, nowMs - lastFlushedMs);
            lastFlushedMs = nowMs;
            long deltaAfk = 0L;
            if (nowMs - lastActivityMs >= afkThresholdMs) {
                deltaAfk = Math.min(elapsed, nowMs - lastActivityMs - afkThresholdMs + elapsed);
                deltaAfk = Math.min(elapsed, Math.max(0L, deltaAfk));
            }
            accumulatedPlayMs += elapsed;
            accumulatedAfkMs += deltaAfk;
            int avgPing = pingSamples == 0 ? currentPing : (int) (pingSum / pingSamples);
            return new FlushDelta(elapsed, deltaAfk, accumulatedPlayMs, accumulatedAfkMs, avgPing);
        }

        public synchronized long liveUnflushedPlayMs(long nowMs) {
            return Math.max(0L, nowMs - lastFlushedMs);
        }
    }
}
