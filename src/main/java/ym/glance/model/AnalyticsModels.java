package ym.glance.model;

import java.util.List;

/**
 * 事件标注、告警与留存分析模型。
 */
public final class AnalyticsModels {
    private AnalyticsModels() {
    }

    public record EventMarker(
            long id,
            long timestampMs,
            String title,
            String category,
            String note,
            String creator
    ) {
    }

    public record AlertRecord(
            long id,
            long timestampMs,
            String severity,
            String type,
            String summary,
            String detail
    ) {
    }

    public record DailyStatRow(
            String dayDate,
            int uniquePlayers,
            int newPlayers,
            int peakOnline,
            long totalPlayMs,
            double avgMspt,
            double minTps,
            int spikeCount
    ) {
    }

    public record RetentionReport(
            int windowDays,
            int newPlayersTotal,
            double quickDropRate10m,
            double day1RetentionRate,
            double day7RetentionRate,
            int returningPlayers7d,
            int activePlayers7d,
            List<DailyStatRow> dailyTrend,
            int[][] heatmap7x24
    ) {
    }

    public record OnlinePlayerChip(
            String uuid,
            String name,
            String world,
            int ping,
            boolean afk
    ) {
    }

    public record OverviewResponse(
            String serverName,
            String platform,
            boolean folia,
            int onlineCount,
            int todayPeakOnline,
            int todayUniquePlayers,
            int todayNewPlayers,
            int totalPlayers,
            double currentTps,
            double currentMspt,
            long heapUsedMb,
            long heapMaxMb,
            double cpuPercent,
            int entityCount,
            int chunkCount,
            double day1Retention,
            double day7Retention,
            String hottestRegionLabel,
            double hottestRegionMspt,
            List<ServerMetricSample> series,
            List<EventMarker> events,
            List<AlertRecord> recentAlerts,
            List<RegionHotspotSample> hotspots,
            List<OnlinePlayerChip> onlinePlayers
    ) {
    }
}
