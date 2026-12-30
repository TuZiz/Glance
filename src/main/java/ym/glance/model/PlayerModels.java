package ym.glance.model;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 玩家档案与列表行数据模型。
 */
public final class PlayerModels {
    private PlayerModels() {
    }

    public record PlayerSummary(
            UUID uuid,
            String name,
            boolean online,
            boolean afk,
            long firstSeenMs,
            long lastSeenMs,
            long totalPlayMs,
            long totalAfkMs,
            int sessionCount,
            String lastWorld,
            String activityTier
    ) {
    }

    public record SessionItem(
            long id,
            long joinTimeMs,
            long quitTimeMs,
            long playMs,
            long afkMs,
            int avgPing,
            String worldName
    ) {
    }

    public record CustomMetricValue(String id, String label, String value) {
    }

    public record PlayerDetail(
            PlayerSummary summary,
            int currentPing,
            List<CustomMetricValue> customMetrics,
            List<SessionItem> recentSessions,
            List<DailyActivityPoint> dailyActivity14d,
            List<String> linkedAccounts
    ) {
    }

    public record DailyActivityPoint(String date, long playMs, int sessions) {
    }

    public record PlayerPage(
            List<PlayerSummary> items,
            int page,
            int size,
            int total,
            Map<String, Integer> tierCounts
    ) {
    }
}
