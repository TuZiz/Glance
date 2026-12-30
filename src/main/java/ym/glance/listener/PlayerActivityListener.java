package ym.glance.listener;

import io.papermc.paper.event.player.AsyncChatEvent;
import org.bukkit.Location;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import ym.glance.service.MetricsService;
import ym.glance.service.SessionTracker;

/**
 * 轻量玩家活跃度监听器：仅更新内存时间戳与位置快照，绝不执行阻塞操作。
 */
public final class PlayerActivityListener implements Listener {
    private final SessionTracker sessionTracker;
    private final MetricsService metricsService;

    public PlayerActivityListener(SessionTracker sessionTracker, MetricsService metricsService) {
        this.sessionTracker = sessionTracker;
        this.metricsService = metricsService;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        sessionTracker.onPlayerJoin(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        sessionTracker.onPlayerQuit(event.getPlayer(), metricsService);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        if (!event.hasChangedBlock()) {
            return;
        }
        Location to = event.getTo();
        String world = to.getWorld() != null ? to.getWorld().getName() : null;
        sessionTracker.onPlayerActivity(
                event.getPlayer().getUniqueId(),
                world,
                to.getBlockX() >> 4,
                to.getBlockZ() >> 4
        );
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        sessionTracker.onPlayerActivity(event.getPlayer().getUniqueId(), null, null, null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        sessionTracker.onPlayerActivity(event.getPlayer().getUniqueId(), null, null, null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onAsyncChat(AsyncChatEvent event) {
        sessionTracker.onPlayerActivity(event.getPlayer().getUniqueId(), null, null, null);
    }
}
