package ym.glance.model;

import java.util.List;

/**
 * 单个性能采样点快照。
 */
public record ServerMetricSample(
        long timestampMs,
        int onlineCount,
        double tps,
        double mspt,
        long heapUsedMb,
        long heapMaxMb,
        double cpuPercent,
        int entityCount,
        int chunkCount,
        double hottestRegionMspt,
        String hottestRegionLabel
) {
}
