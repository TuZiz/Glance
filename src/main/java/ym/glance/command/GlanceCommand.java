package ym.glance.command;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import ym.glance.GlancePlugin;
import ym.glance.config.GlanceConfig;
import ym.glance.config.MessageService;
import ym.glance.model.PlayerModels;
import ym.glance.platform.PlatformScheduler;
import ym.glance.service.AnalyticsService;
import ym.glance.service.AuthService;
import ym.glance.service.PlanImporter;

import java.nio.file.Path;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * /glance 命令入口与补全：统一使用 glance.use（普通入口）与 glance.admin（管理入口）。
 */
public final class GlanceCommand implements CommandExecutor, TabCompleter {
    private static final String PERM_USE = "glance.use";
    private static final String PERM_ADMIN = "glance.admin";
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final GlancePlugin plugin;
    private final AnalyticsService analytics;
    private final AuthService authService;
    private final PlanImporter planImporter;
    private final PlatformScheduler scheduler;
    private final MessageService messages;

    public GlanceCommand(GlancePlugin plugin, AnalyticsService analytics, AuthService authService,
                         PlanImporter planImporter, PlatformScheduler scheduler, MessageService messages) {
        this.plugin = plugin;
        this.analytics = analytics;
        this.authService = authService;
        this.planImporter = planImporter;
        this.scheduler = scheduler;
        this.messages = messages;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission(PERM_USE)) {
            messages.send(sender, "no-permission");
            return true;
        }
        if (args.length == 0 || "help".equalsIgnoreCase(args[0])) {
            sendHelp(sender);
            return true;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "status" -> handleStatus(sender);
            case "me" -> handleMe(sender);
            case "player" -> handlePlayer(sender, args);
            case "web" -> handleWeb(sender);
            case "mark" -> handleMark(sender, args);
            case "import-plan" -> handleImportPlan(sender);
            case "reload" -> handleReload(sender);
            default -> messages.send(sender, "unknown-subcommand");
        }
        return true;
    }

    private void sendHelp(CommandSender sender) {
        messages.sendLines(sender, "help.user", Map.of());
        if (sender.hasPermission(PERM_ADMIN)) {
            messages.sendLines(sender, "help.admin", Map.of());
        }
    }

    private void handleStatus(CommandSender sender) {
        analytics.getOverview("24h").whenComplete((overview, err) -> {
            if (err != null || overview == null) {
                return;
            }
            String webStatus = plugin.isWebRunning()
                    ? plugin.currentConfig().web().resolvedPublicUrl()
                    : "未启用";
            String hotspotText = overview.hottestRegionLabel() + " (" + String.format("%.1f ms", overview.hottestRegionMspt()) + ")";
            Map<String, String> ph = Map.ofEntries(
                    Map.entry("server", overview.serverName()),
                    Map.entry("platform", overview.platform()),
                    Map.entry("online", String.valueOf(overview.onlineCount())),
                    Map.entry("peak", String.valueOf(overview.todayPeakOnline())),
                    Map.entry("total_players", String.valueOf(overview.totalPlayers())),
                    Map.entry("tps", String.format("%.1f", overview.currentTps())),
                    Map.entry("mspt", String.format("%.1f", overview.currentMspt())),
                    Map.entry("heap_used", String.valueOf(overview.heapUsedMb())),
                    Map.entry("heap_max", String.valueOf(overview.heapMaxMb())),
                    Map.entry("hotspot", hotspotText),
                    Map.entry("d1", String.format("%.1f", overview.day1Retention())),
                    Map.entry("d7", String.format("%.1f", overview.day7Retention())),
                    Map.entry("web_status", webStatus)
            );
            deliverToSender(sender, () -> {
                messages.send(sender, "status.header", false, ph);
                messages.sendLines(sender, "status.lines", ph);
            });
        });
    }

    private void handleMe(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            messages.send(sender, "only-player");
            return;
        }
        analytics.getPlayerDetailByUuid(player.getUniqueId(), false).whenComplete((detail, err) -> {
            deliverToSender(sender, () -> {
                if (err != null || detail == null) {
                    messages.send(sender, "player-not-found", true, Map.of("player", player.getName()));
                    return;
                }
                sendPlayerCard(sender, detail, false);
            });
        });
    }

    private void handlePlayer(CommandSender sender, String[] args) {
        if (!sender.hasPermission(PERM_ADMIN)) {
            messages.send(sender, "no-permission");
            return;
        }
        if (args.length < 2) {
            messages.send(sender, "unknown-subcommand");
            return;
        }
        String targetName = args[1];
        analytics.getPlayerDetailByName(targetName, true).whenComplete((detail, err) -> {
            deliverToSender(sender, () -> {
                if (err != null || detail == null) {
                    messages.send(sender, "player-not-found", true, Map.of("player", targetName));
                    return;
                }
                sendPlayerCard(sender, detail, true);
            });
        });
    }

    private void handleWeb(CommandSender sender) {
        if (!sender.hasPermission(PERM_ADMIN)) {
            messages.send(sender, "no-permission");
            return;
        }
        GlanceConfig.WebSettings web = plugin.currentConfig().web();
        if (!web.enabled() || !plugin.isWebRunning()) {
            messages.send(sender, "web.disabled");
            return;
        }
        if (!web.authEnabled()) {
            String url = web.resolvedPublicUrl();
            Component link = Component.text(url)
                    .color(TextColor.color(0x38BDF8))
                    .decorate(TextDecoration.UNDERLINED)
                    .clickEvent(ClickEvent.openUrl(url))
                    .hoverEvent(HoverEvent.showText(
                            Component.text("点击打开 Glance 本机面板", TextColor.color(0xE2E8F0))
                    ));
            messages.sendLines(sender, "web.direct-link", Map.of(), Placeholder.component("url_link", link));
            return;
        }
        String token = authService.createMagicToken();
        String url = web.resolvedPublicUrl() + "/api/auth/magic?token=" + token;
        Component link = Component.text(url)
                .color(TextColor.color(0x38BDF8))
                .decorate(TextDecoration.UNDERLINED)
                .clickEvent(ClickEvent.openUrl(url))
                .hoverEvent(HoverEvent.showText(
                        Component.text("点击在浏览器中直接登录 Glance 面板", TextColor.color(0xE2E8F0))
                ));
        messages.sendLines(sender, "web.magic-link",
                Map.of("ttl", String.valueOf(web.magicLinkTtlSeconds())),
                Placeholder.component("url_link", link));
    }

    private void handleMark(CommandSender sender, String[] args) {
        if (!sender.hasPermission(PERM_ADMIN)) {
            messages.send(sender, "no-permission");
            return;
        }
        if (args.length < 2) {
            messages.send(sender, "mark.usage");
            return;
        }
        String title = args[1];
        String note = args.length > 2 ? String.join(" ", Arrays.copyOfRange(args, 2, args.length)) : "";
        analytics.createEventMarker(title, "活动", note, sender.getName()).whenComplete((marker, err) -> {
            deliverToSender(sender, () -> {
                if (err != null || marker == null) {
                    messages.send(sender, "mark.failed");
                } else {
                    messages.send(sender, "mark.created", true, Map.of("title", marker.title()));
                }
            });
        });
    }

    private void handleImportPlan(CommandSender sender) {
        if (!sender.hasPermission(PERM_ADMIN)) {
            messages.send(sender, "no-permission");
            return;
        }
        if (planImporter.isRunning()) {
            messages.send(sender, "import-plan.running");
            return;
        }
        Path planDb = plugin.getDataFolder().toPath().getParent().resolve("Plan").resolve("database.db").normalize();
        messages.send(sender, "import-plan.started", true, Map.of("path", "plugins/Plan/database.db"));
        planImporter.importFromSqliteAsync(planDb, plugin.currentConfig()).whenComplete((res, err) -> deliverToSender(sender, () -> {
            if (err != null || res == null) {
                Throwable cause = err != null && err.getCause() != null ? err.getCause() : err;
                String reason = cause == null || cause.getMessage() == null ? "未知错误" : cause.getMessage();
                messages.send(sender, "import-plan.failed", true, Map.of("reason", reason));
                return;
            }
            if (res.alreadyUpToDate()) {
                messages.send(sender, "import-plan.up-to-date");
                return;
            }
            messages.sendLines(sender, "import-plan.success", Map.of(
                    "ms", String.valueOf(res.elapsedMs()),
                    "players", String.valueOf(res.playersMerged()),
                    "sessions", String.valueOf(res.sessionsImported()),
                    "samples", String.valueOf(res.samplesImported()),
                    "days", String.valueOf(res.daysRolledUp())
            ));
        }));
    }

    private void handleReload(CommandSender sender) {
        if (!sender.hasPermission(PERM_ADMIN)) {
            messages.send(sender, "no-permission");
            return;
        }
        try {
            plugin.reloadGlance();
            messages.send(sender, "reload-success");
        } catch (Exception ex) {
            messages.send(sender, "reload-failed", true, Map.of("reason", ex.getMessage() == null ? "未知错误" : ex.getMessage()));
        }
    }

    private void sendPlayerCard(CommandSender sender, PlayerModels.PlayerDetail detail, boolean showAlts) {
        PlayerModels.PlayerSummary s = detail.summary();
        ZoneId zone = plugin.currentConfig().server().timezone();
        String state = s.online() ? (s.afk() ? "在线 · 挂机" : "在线") : "离线";
        double afkRatio = s.totalPlayMs() <= 0 ? 0.0 : Math.min(100.0, s.totalAfkMs() * 100.0 / s.totalPlayMs());
        Map<String, String> ph = Map.of(
                "name", s.name(),
                "state", state,
                "play_time", formatDuration(s.totalPlayMs()),
                "afk_ratio", String.format("%.1f", afkRatio),
                "sessions", String.valueOf(s.sessionCount()),
                "first_seen", TIME_FMT.format(Instant.ofEpochMilli(s.firstSeenMs()).atZone(zone)),
                "last_seen", TIME_FMT.format(Instant.ofEpochMilli(s.lastSeenMs()).atZone(zone)),
                "world", s.lastWorld(),
                "activity_tier", s.activityTier()
        );
        messages.send(sender, "player-card.header", false, ph);
        messages.sendLines(sender, "player-card.lines", ph);
        if (showAlts && !detail.linkedAccounts().isEmpty()) {
            messages.send(sender, "player-card.alt-line", false,
                    Map.of("alts", String.join("、", detail.linkedAccounts())));
        }
    }

    private void deliverToSender(CommandSender sender, Runnable task) {
        if (sender instanceof Player player) {
            scheduler.runForPlayer(player, task);
        } else {
            scheduler.runGlobal(task);
        }
    }

    public static String formatDuration(long ms) {
        long totalMinutes = Math.max(0L, ms / 60_000L);
        long hours = totalMinutes / 60L;
        long mins = totalMinutes % 60L;
        if (hours == 0) {
            return mins + " 分钟";
        }
        return hours + " 小时 " + mins + " 分钟";
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission(PERM_USE)) {
            return List.of();
        }
        if (args.length == 1) {
            List<String> subs = new ArrayList<>(List.of("status", "me", "help"));
            if (sender.hasPermission(PERM_ADMIN)) {
                subs.addAll(List.of("player", "web", "mark", "import-plan", "reload"));
            }
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return subs.stream().filter(s -> s.startsWith(prefix)).toList();
        }
        if (args.length == 2 && "player".equalsIgnoreCase(args[0]) && sender.hasPermission(PERM_ADMIN)) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            return Bukkit.getOnlinePlayers().stream()
                    .map(Player::getName)
                    .filter(n -> n.toLowerCase(Locale.ROOT).startsWith(prefix))
                    .toList();
        }
        return List.of();
    }
}
