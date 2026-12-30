package ym.glance.platform;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 统一 Paper 与 Folia 调度抽象，追踪全部周期与一次性任务并在停用时安全取消。
 */
public final class PlatformScheduler {
    private final Plugin plugin;
    private final boolean folia;
    private final Set<ScheduledTask> tasks = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

    public PlatformScheduler(Plugin plugin) {
        this.plugin = plugin;
        this.folia = detectFolia();
    }

    public static boolean detectFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (ClassNotFoundException ignored) {
            return false;
        }
    }

    public boolean isFolia() {
        return folia;
    }

    public String platformLabel() {
        String name = Bukkit.getServer() != null ? Bukkit.getName() : "Standalone";
        return folia ? name + " (Folia 区域调度)" : name + " (Paper)";
    }

    public void runAsync(Runnable action) {
        if (shuttingDown.get() || !plugin.isEnabled()) {
            return;
        }
        ScheduledTask task = Bukkit.getAsyncScheduler().runNow(plugin, t -> {
            try {
                action.run();
            } finally {
                tasks.remove(t);
            }
        });
        tasks.add(task);
    }

    public ScheduledTask runAsyncAtFixedRate(Runnable action, long initialDelaySec, long periodSec) {
        if (shuttingDown.get() || !plugin.isEnabled()) {
            return null;
        }
        ScheduledTask task = Bukkit.getAsyncScheduler().runAtFixedRate(
                plugin,
                t -> {
                    if (shuttingDown.get() || !plugin.isEnabled()) {
                        t.cancel();
                        return;
                    }
                    action.run();
                },
                Math.max(1L, initialDelaySec),
                Math.max(1L, periodSec),
                TimeUnit.SECONDS
        );
        tasks.add(task);
        return task;
    }

    public void runGlobal(Runnable action) {
        if (shuttingDown.get() || !plugin.isEnabled()) {
            return;
        }
        ScheduledTask task = Bukkit.getGlobalRegionScheduler().run(plugin, t -> {
            try {
                action.run();
            } finally {
                tasks.remove(t);
            }
        });
        tasks.add(task);
    }

    public ScheduledTask runGlobalAtFixedRate(Runnable action, long initialDelayTicks, long periodTicks) {
        if (shuttingDown.get() || !plugin.isEnabled()) {
            return null;
        }
        ScheduledTask task = Bukkit.getGlobalRegionScheduler().runAtFixedRate(
                plugin,
                t -> {
                    if (shuttingDown.get() || !plugin.isEnabled()) {
                        t.cancel();
                        return;
                    }
                    action.run();
                },
                Math.max(1L, initialDelayTicks),
                Math.max(1L, periodTicks)
        );
        tasks.add(task);
        return task;
    }

    public void runForRegion(World world, int chunkX, int chunkZ, Runnable action) {
        if (shuttingDown.get() || !plugin.isEnabled() || world == null) {
            return;
        }
        ScheduledTask task = Bukkit.getRegionScheduler().run(plugin, world, chunkX, chunkZ, t -> {
            try {
                action.run();
            } finally {
                tasks.remove(t);
            }
        });
        tasks.add(task);
    }

    public void runForRegionDelayed(World world, int chunkX, int chunkZ, long delayTicks, Runnable action) {
        if (shuttingDown.get() || !plugin.isEnabled() || world == null) {
            return;
        }
        ScheduledTask task = Bukkit.getRegionScheduler().runDelayed(plugin, world, chunkX, chunkZ, t -> {
            try {
                action.run();
            } finally {
                tasks.remove(t);
            }
        }, Math.max(1L, delayTicks));
        tasks.add(task);
    }

    public void runForPlayer(Player player, Runnable action) {
        if (shuttingDown.get() || !plugin.isEnabled() || player == null || !player.isOnline()) {
            return;
        }
        if (Bukkit.isStopping()) {
            return;
        }
        player.getScheduler().run(plugin, t -> {
            if (!shuttingDown.get() && plugin.isEnabled() && player.isOnline()) {
                action.run();
            }
        }, null);
    }

    public void beginShutdown() {
        shuttingDown.set(true);
        cancelAll();
    }

    public void cancelAll() {
        for (ScheduledTask task : tasks) {
            try {
                task.cancel();
            } catch (Throwable ignored) {
            }
        }
        tasks.clear();
    }

    public void resetForReload() {
        cancelAll();
        shuttingDown.set(false);
    }
}
