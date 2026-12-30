package ym.glance.model;

import java.util.List;

/**
 * Folia 区域热点或 Paper 世界负载快照（含区域玩家与 Top 实体分布）。
 */
public record RegionHotspotSample(
        String label,
        String world,
        int chunkX,
        int chunkZ,
        int playerCount,
        int entityCount,
        int chunkCount,
        double estimatedMspt,
        double estimatedTps,
        long sampledAtMs,
        List<String> players,
        String topEntities
) {
    public RegionHotspotSample {
        players = players == null ? List.of() : List.copyOf(players);
        topEntities = topEntities == null ? "" : topEntities;
    }
}
