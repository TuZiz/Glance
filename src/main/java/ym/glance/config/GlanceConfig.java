package ym.glance.config;

import java.time.ZoneId;
import java.util.List;

/**
 * 不可变配置快照，启动或重载时整体替换。
 */
public record GlanceConfig(
        int schemaVersion,
        ServerSettings server,
        StorageSettings storage,
        WebSettings web,
        SamplingSettings sampling,
        RetentionSettings retention,
        CustomMetricsSettings customMetrics
) {
    public record ServerSettings(String name, ZoneId timezone) {
    }

    public enum StorageType {
        SQLITE,
        MYSQL,
        MARIADB
    }

    public record StorageSettings(
            StorageType type,
            String sqliteFile,
            String host,
            int port,
            String database,
            String username,
            String password,
            boolean useSsl,
            int maxPoolSize,
            String tablePrefix
    ) {
    }

    public record WebSettings(
            boolean enabled,
            String bindHost,
            int port,
            String publicUrl,
            boolean trustProxyHeaders,
            boolean authEnabled,
            boolean publicRead,
            String adminPassword,
            int sessionHours,
            int magicLinkTtlSeconds
    ) {
        public String resolvedPublicUrl() {
            if (publicUrl != null && !publicUrl.isBlank()) {
                return publicUrl.endsWith("/") ? publicUrl.substring(0, publicUrl.length() - 1) : publicUrl;
            }
            String host = ("0.0.0.0".equals(bindHost) || "::".equals(bindHost)) ? "127.0.0.1" : bindHost;
            return "http://" + host + ":" + port;
        }

        public boolean isLocalhostOnly() {
            String h = bindHost == null ? "" : bindHost.trim().toLowerCase();
            return "127.0.0.1".equals(h) || "localhost".equals(h) || "::1".equals(h);
        }
    }

    public record SamplingSettings(
            int sampleIntervalSeconds,
            int sessionFlushSeconds,
            int afkThresholdSeconds,
            double spikeMsptThreshold,
            int disconnectWaveMinPlayers,
            double disconnectWaveRatio
    ) {
    }

    public record RetentionSettings(
            int rawSamplesDays,
            int rawSessionsDays,
            int alertsDays,
            boolean trackIpHash
    ) {
    }

    public record CustomMetricField(String id, String label, String placeholder) {
    }

    public record CustomMetricsSettings(
            boolean enabled,
            int refreshSeconds,
            List<CustomMetricField> fields
    ) {
    }
}
