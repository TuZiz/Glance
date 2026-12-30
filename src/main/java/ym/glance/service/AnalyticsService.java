package ym.glance.service;

import ym.glance.config.GlanceConfig;
import ym.glance.model.AnalyticsModels;
import ym.glance.model.PlayerModels;
import ym.glance.model.ServerMetricSample;
import ym.glance.platform.PlatformScheduler;
import ym.glance.storage.DatabaseManager;
import ym.glance.storage.MetricsRepository;
import ym.glance.storage.PlayerRepository;
import ym.glance.storage.RetentionRepository;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * 面向 Web API 与游戏内指令的统一查询与分析聚合服务。
 */
public final class AnalyticsService {
    private static final long ONE_DAY_MS = 86_400_000L;

    private final DatabaseManager db;
    private final PlayerRepository playerRepo;
    private final MetricsRepository metricsRepo;
    private final RetentionRepository retentionRepo;
    private final SessionTracker sessionTracker;
    private final MetricsService metricsService;
    private final PlatformScheduler scheduler;
    private volatile GlanceConfig config;

    public AnalyticsService(DatabaseManager db, PlayerRepository playerRepo,
                            MetricsRepository metricsRepo, RetentionRepository retentionRepo,
                            SessionTracker sessionTracker, MetricsService metricsService,
                            PlatformScheduler scheduler, GlanceConfig config) {
        this.db = db;
        this.playerRepo = playerRepo;
        this.metricsRepo = metricsRepo;
        this.retentionRepo = retentionRepo;
        this.sessionTracker = sessionTracker;
        this.metricsService = metricsService;
        this.scheduler = scheduler;
        this.config = config;
    }

    public void updateConfig(GlanceConfig config) {
        this.config = config;
    }

    public CompletableFuture<AnalyticsModels.OverviewResponse> getOverview(String range) {
        GlanceConfig cfg = this.config;
        ZoneId zone = cfg.server().timezone();
        long rangeMs = parseRangeMs(range);
        long now = System.currentTimeMillis();
        long sinceMs = now - rangeMs;
        long todayStartMs = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli();

        return db.supplyAsync(() -> {
            try {
                List<ServerMetricSample> series = metricsRepo.findSamplesSince(sinceMs, 180);
                if (series.isEmpty()) {
                    series = metricsService.recentMemorySamples();
                }
                List<AnalyticsModels.EventMarker> events = metricsRepo.findEventsSince(sinceMs);
                List<AnalyticsModels.AlertRecord> alerts = metricsRepo.findRecentAlerts(15);
                RetentionRepository.TodayPlayerCounters todayCounters = retentionRepo.queryTodayCounters(zone);
                int todayPeak = Math.max(sessionTracker.onlineCount(), metricsRepo.findPeakOnlineSince(todayStartMs));
                int totalPlayers = playerRepo.countTotalPlayers();
                AnalyticsModels.RetentionReport retention = retentionRepo.computeRetentionReport(14, zone);
                ServerMetricSample latest = metricsService.latestSample();

                return new AnalyticsModels.OverviewResponse(
                        cfg.server().name(),
                        scheduler.platformLabel(),
                        scheduler.isFolia(),
                        sessionTracker.onlineCount(),
                        todayPeak,
                        todayCounters.uniquePlayers(),
                        todayCounters.newPlayers(),
                        totalPlayers,
                        latest.tps(),
                        latest.mspt(),
                        latest.heapUsedMb(),
                        latest.heapMaxMb(),
                        latest.cpuPercent(),
                        latest.entityCount(),
                        latest.chunkCount(),
                        retention.day1RetentionRate(),
                        retention.day7RetentionRate(),
                        latest.hottestRegionLabel(),
                        latest.hottestRegionMspt(),
                        series,
                        events,
                        alerts,
                        metricsService.currentHotspots(),
                        sessionTracker.snapshotOnlineChips()
                );
            } catch (Exception ex) {
                throw new RuntimeException("加载服务器总览数据失败", ex);
            }
        });
    }

    public CompletableFuture<PlayerModels.PlayerPage> queryPlayers(String search, String filter, int page, int size) {
        return queryPlayers(search, filter, page, size, "last_seen", "desc");
    }

    public CompletableFuture<PlayerModels.PlayerPage> queryPlayers(String search, String filter, int page, int size,
                                                                 String sortBy, String sortOrder) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(5, Math.min(100, size));
        String normFilter = filter == null ? "all" : filter.trim().toLowerCase(Locale.ROOT);
        String normSort = sortBy == null ? "last_seen" : sortBy.trim().toLowerCase(Locale.ROOT);
        boolean asc = "asc".equalsIgnoreCase(sortOrder);

        return db.supplyAsync(() -> {
            try {
                long now = System.currentTimeMillis();
                List<PlayerRepository.StoredPlayerRow> all = playerRepo.listAllPlayers(search);
                Map<String, Integer> tierCounts = new LinkedHashMap<>();
                tierCounts.put("all", 0);
                tierCounts.put("online", 0);
                tierCounts.put("active", 0);
                tierCounts.put("new", 0);
                tierCounts.put("inactive", 0);

                List<PlayerModels.PlayerSummary> filtered = new ArrayList<>();
                for (PlayerRepository.StoredPlayerRow row : all) {
                    PlayerModels.PlayerSummary summary = toSummary(row, now);
                    tierCounts.merge("all", 1, Integer::sum);
                    if (summary.online()) {
                        tierCounts.merge("online", 1, Integer::sum);
                    }
                    if ("核心活跃".equals(summary.activityTier()) || "常驻活跃".equals(summary.activityTier())) {
                        tierCounts.merge("active", 1, Integer::sum);
                    }
                    if (now - summary.firstSeenMs() <= 7L * ONE_DAY_MS) {
                        tierCounts.merge("new", 1, Integer::sum);
                    }
                    if ("沉默流失".equals(summary.activityTier())) {
                        tierCounts.merge("inactive", 1, Integer::sum);
                    }
                    if (matchesFilter(summary, normFilter, now)) {
                        filtered.add(summary);
                    }
                }

                sortPlayerSummaries(filtered, normSort, asc);

                int total = filtered.size();
                int from = Math.min(total, (safePage - 1) * safeSize);
                int to = Math.min(total, from + safeSize);
                return new PlayerModels.PlayerPage(filtered.subList(from, to), safePage, safeSize, total, tierCounts);
            } catch (Exception ex) {
                throw new RuntimeException("查询玩家列表失败", ex);
            }
        });
    }

    public CompletableFuture<PlayerModels.PlayerDetail> getPlayerDetailByUuid(UUID uuid, boolean includeLinkedAccounts) {
        return db.supplyAsync(() -> {
            try {
                PlayerRepository.StoredPlayerRow row = playerRepo.findByUuid(uuid);
                return row == null ? null : buildDetail(row, includeLinkedAccounts);
            } catch (Exception ex) {
                throw new RuntimeException("读取玩家详情失败", ex);
            }
        });
    }

    public CompletableFuture<PlayerModels.PlayerDetail> getPlayerDetailByName(String name, boolean includeLinkedAccounts) {
        return db.supplyAsync(() -> {
            try {
                PlayerRepository.StoredPlayerRow row = playerRepo.findByNameIgnoreCase(name);
                return row == null ? null : buildDetail(row, includeLinkedAccounts);
            } catch (Exception ex) {
                throw new RuntimeException("按名称读取玩家详情失败", ex);
            }
        });
    }

    public CompletableFuture<AnalyticsModels.RetentionReport> getRetentionReport(int days) {
        ZoneId zone = config.server().timezone();
        return db.supplyAsync(() -> {
            try {
                return retentionRepo.computeRetentionReport(days, zone);
            } catch (Exception ex) {
                throw new RuntimeException("计算留存报告失败", ex);
            }
        });
    }

    public CompletableFuture<AnalyticsModels.EventMarker> createEventMarker(String title, String category, String note, String creator) {
        long now = System.currentTimeMillis();
        String safeCategory = (category == null || category.isBlank()) ? "活动" : category.trim();
        String safeNote = note == null ? "" : note.trim();
        return db.supplyAsync(() -> {
            try {
                return metricsRepo.insertEvent(now, title.trim(), safeCategory, safeNote, creator);
            } catch (Exception ex) {
                throw new RuntimeException("保存事件标注失败", ex);
            }
        });
    }

    public CompletableFuture<Boolean> deleteEventMarker(long id) {
        return db.supplyAsync(() -> {
            try {
                return metricsRepo.deleteEvent(id);
            } catch (Exception ex) {
                throw new RuntimeException("删除事件标注失败", ex);
            }
        });
    }

    public CompletableFuture<List<AnalyticsModels.EventMarker>> listEvents(int days) {
        long since = System.currentTimeMillis() - Math.max(1, days) * ONE_DAY_MS;
        return db.supplyAsync(() -> {
            try {
                return metricsRepo.findEventsSince(since);
            } catch (Exception ex) {
                throw new RuntimeException("读取事件标注失败", ex);
            }
        });
    }

    public CompletableFuture<List<AnalyticsModels.AlertRecord>> listAlerts(int limit) {
        return db.supplyAsync(() -> {
            try {
                return metricsRepo.findRecentAlerts(Math.max(1, Math.min(100, limit)));
            } catch (Exception ex) {
                throw new RuntimeException("读取告警列表失败", ex);
            }
        });
    }

    private PlayerModels.PlayerDetail buildDetail(PlayerRepository.StoredPlayerRow row, boolean includeLinkedAccounts) throws Exception {
        long now = System.currentTimeMillis();
        PlayerModels.PlayerSummary summary = toSummary(row, now);
        SessionTracker.ActiveSession live = sessionTracker.getActiveSession(row.uuid());
        int ping = live != null ? live.currentPing : 0;

        Map<String, String> merged = new LinkedHashMap<>(row.customMetrics());
        if (live != null && !live.customMetrics.isEmpty()) {
            merged.putAll(live.customMetrics);
        }
        List<PlayerModels.CustomMetricValue> customList = new ArrayList<>();
        for (GlanceConfig.CustomMetricField field : config.customMetrics().fields()) {
            String value = merged.get(field.id());
            if (value != null && !value.isBlank()) {
                customList.add(new PlayerModels.CustomMetricValue(field.id(), field.label(), value));
            }
        }

        List<PlayerModels.SessionItem> sessions = playerRepo.findRecentSessions(row.uuid(), 15);
        List<PlayerModels.DailyActivityPoint> daily14d = playerRepo.findDailyActivity(row.uuid(), 14, config.server().timezone());
        List<String> linked = includeLinkedAccounts ? playerRepo.findLinkedAccounts(row.uuid()) : List.of();
        return new PlayerModels.PlayerDetail(summary, ping, customList, sessions, daily14d, linked);
    }

    private PlayerModels.PlayerSummary toSummary(PlayerRepository.StoredPlayerRow row, long now) {
        SessionTracker.ActiveSession live = sessionTracker.getActiveSession(row.uuid());
        boolean online = live != null;
        boolean afk = online && sessionTracker.isAfk(live, now);
        long playMs = row.totalPlayMs() + (live != null ? live.liveUnflushedPlayMs(now) : 0L);
        long lastSeen = online ? now : row.lastSeenMs();
        String world = live != null ? live.worldName : (row.lastWorld() == null ? "-" : row.lastWorld());
        String tier = classifyTier(now, row.firstSeenMs(), lastSeen, playMs, row.sessionCount());
        return new PlayerModels.PlayerSummary(
                row.uuid(), row.name(), online, afk,
                row.firstSeenMs(), lastSeen, playMs, row.totalAfkMs(),
                row.sessionCount(), world, tier
        );
    }

    public static void sortPlayerSummaries(List<PlayerModels.PlayerSummary> list, String sortBy, boolean asc) {
        java.util.Comparator<PlayerModels.PlayerSummary> cmp = switch (sortBy) {
            case "name" -> java.util.Comparator.comparing(s -> s.name().toLowerCase(Locale.ROOT));
            case "tier" -> java.util.Comparator.comparingInt((PlayerModels.PlayerSummary s) -> tierRank(s.activityTier()))
                    .thenComparingLong(PlayerModels.PlayerSummary::totalPlayMs);
            case "play_time" -> java.util.Comparator.comparingLong(PlayerModels.PlayerSummary::totalPlayMs);
            case "afk_ratio" -> java.util.Comparator.comparingDouble(AnalyticsService::afkRatioOf)
                    .thenComparingLong(PlayerModels.PlayerSummary::totalAfkMs);
            case "sessions" -> java.util.Comparator.comparingInt(PlayerModels.PlayerSummary::sessionCount)
                    .thenComparingLong(PlayerModels.PlayerSummary::totalPlayMs);
            case "world" -> java.util.Comparator.comparing(s -> (s.lastWorld() == null ? "" : s.lastWorld()).toLowerCase(Locale.ROOT));
            default -> {
                if (!asc) {
                    yield java.util.Comparator.comparing((PlayerModels.PlayerSummary s) -> s.online() ? 1 : 0)
                            .thenComparingLong(PlayerModels.PlayerSummary::lastSeenMs);
                }
                yield java.util.Comparator.comparingLong(PlayerModels.PlayerSummary::lastSeenMs);
            }
        };
        list.sort(asc ? cmp : cmp.reversed());
    }

    private static int tierRank(String tier) {
        if (tier == null) {
            return 0;
        }
        return switch (tier) {
            case "核心活跃" -> 5;
            case "常驻活跃" -> 4;
            case "新玩家" -> 3;
            case "低频活跃" -> 2;
            case "沉默流失" -> 1;
            default -> 0;
        };
    }

    private static double afkRatioOf(PlayerModels.PlayerSummary s) {
        if (s.totalPlayMs() <= 0L) {
            return 0.0;
        }
        return Math.min(1.0, (double) s.totalAfkMs() / s.totalPlayMs());
    }

    public static String classifyTier(long nowMs, long firstSeenMs, long lastSeenMs, long totalPlayMs, int sessions) {
        long daysSinceLast = (nowMs - lastSeenMs) / ONE_DAY_MS;
        if (daysSinceLast >= 14) {
            return "沉默流失";
        }
        if (daysSinceLast <= 7 && totalPlayMs >= 10L * 3_600_000L && sessions >= 5) {
            return "核心活跃";
        }
        if (daysSinceLast <= 7 && (totalPlayMs >= 2L * 3_600_000L || sessions >= 2)) {
            return "常驻活跃";
        }
        if ((nowMs - firstSeenMs) <= 7L * ONE_DAY_MS) {
            return "新玩家";
        }
        return "低频活跃";
    }

    private static boolean matchesFilter(PlayerModels.PlayerSummary s, String filter, long now) {
        return switch (filter) {
            case "online" -> s.online();
            case "active" -> "核心活跃".equals(s.activityTier()) || "常驻活跃".equals(s.activityTier());
            case "new" -> (now - s.firstSeenMs()) <= 7L * ONE_DAY_MS;
            case "inactive" -> "沉默流失".equals(s.activityTier());
            default -> true;
        };
    }

    public static long parseRangeMs(String range) {
        if (range == null) {
            return ONE_DAY_MS;
        }
        return switch (range.trim().toLowerCase(Locale.ROOT)) {
            case "6h" -> 6L * 3_600_000L;
            case "7d" -> 7L * ONE_DAY_MS;
            case "30d" -> 30L * ONE_DAY_MS;
            default -> ONE_DAY_MS;
        };
    }
}
