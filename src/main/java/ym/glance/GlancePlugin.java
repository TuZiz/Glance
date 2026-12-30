package ym.glance;

import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;
import ym.glance.command.GlanceCommand;
import ym.glance.config.ConfigLoader;
import ym.glance.config.GlanceConfig;
import ym.glance.config.MessageService;
import ym.glance.listener.PlayerActivityListener;
import ym.glance.platform.PerformanceSampler;
import ym.glance.platform.PlaceholderBridge;
import ym.glance.platform.PlatformScheduler;
import ym.glance.service.AnalyticsService;
import ym.glance.service.AuthService;
import ym.glance.service.LifecycleTracker;
import ym.glance.service.MetricsService;
import ym.glance.service.PlanImporter;
import ym.glance.service.SessionTracker;
import ym.glance.storage.DatabaseManager;
import ym.glance.storage.MetricsRepository;
import ym.glance.storage.PlayerRepository;
import ym.glance.storage.RetentionRepository;
import ym.glance.web.ApiRouter;
import ym.glance.web.WebServerManager;

import java.util.logging.Level;

/**
 * Glance 插件主入口：仅负责装配依赖、生命周期启动/重载与停服有序回收。
 */
public final class GlancePlugin extends JavaPlugin {
    private ConfigLoader configLoader;
    private MessageService messageService;
    private PlatformScheduler scheduler;
    private PlaceholderBridge placeholderBridge;
    private DatabaseManager databaseManager;
    private SessionTracker sessionTracker;
    private MetricsService metricsService;
    private PerformanceSampler performanceSampler;
    private LifecycleTracker lifecycleTracker;
    private AnalyticsService analyticsService;
    private AuthService authService;
    private ApiRouter apiRouter;
    private WebServerManager webServer;
    private volatile GlanceConfig currentConfig;

    @Override
    public void onEnable() {
        try {
            this.configLoader = new ConfigLoader(this);
            ConfigLoader.LoadResult loaded = configLoader.load();
            this.currentConfig = loaded.config();

            this.messageService = new MessageService(this);
            this.messageService.reload();

            this.scheduler = new PlatformScheduler(this);
            this.placeholderBridge = new PlaceholderBridge();

            this.databaseManager = new DatabaseManager(getDataFolder().toPath(), currentConfig.storage(), getLogger());
            this.databaseManager.initialize();

            PlayerRepository playerRepo = new PlayerRepository(databaseManager);
            MetricsRepository metricsRepo = new MetricsRepository(databaseManager);
            RetentionRepository retentionRepo = new RetentionRepository(databaseManager);

            this.performanceSampler = new PerformanceSampler(scheduler, getLogger());
            this.sessionTracker = new SessionTracker(
                    databaseManager, playerRepo, scheduler, placeholderBridge,
                    currentConfig, loaded.ipSalt(), getLogger()
            );
            this.metricsService = new MetricsService(
                    databaseManager, metricsRepo, playerRepo, performanceSampler,
                    sessionTracker, currentConfig, getLogger()
            );
            this.lifecycleTracker = new LifecycleTracker(
                    getDataFolder().toPath(), databaseManager, metricsRepo, getLogger()
            );
            this.analyticsService = new AnalyticsService(
                    databaseManager, playerRepo, metricsRepo, retentionRepo,
                    sessionTracker, metricsService, scheduler, currentConfig
            );
            this.authService = new AuthService(currentConfig.web(), loaded.effectiveAdminPassword());
            this.apiRouter = new ApiRouter(
                    getPluginMeta().getVersion(), analyticsService, authService, scheduler, currentConfig
            );
            this.webServer = new WebServerManager(apiRouter, getLogger());

            PlanImporter planImporter = new PlanImporter(databaseManager, metricsRepo, getLogger());

            Bukkit.getPluginManager().registerEvents(new PlayerActivityListener(sessionTracker, metricsService), this);

            GlanceCommand command = new GlanceCommand(this, analyticsService, authService, planImporter, scheduler, messageService);
            PluginCommand cmd = getCommand("glance");
            if (cmd != null) {
                cmd.setExecutor(command);
                cmd.setTabCompleter(command);
            }

            if (currentConfig.web().enabled()) {
                try {
                    this.webServer.start(currentConfig.web());
                    if (currentConfig.web().authEnabled() && loaded.passwordGenerated()) {
                        getLogger().info("未配置 web.admin-password，已自动生成随机密码并保存在 plugins/Glance/.secrets/admin.token（也可直接用 /glance web 免密登录）。");
                    }
                    if (!currentConfig.web().authEnabled() && !currentConfig.web().isLocalhostOnly()) {
                        getLogger().warning("当前 web.auth-enabled=false 且监听地址为 " + currentConfig.web().bindHost()
                                + "，若对外开放请将 web.auth-enabled 设为 true 或将 web.bind-host 改为 127.0.0.1。");
                    }
                } catch (Exception webEx) {
                    getLogger().log(Level.SEVERE,
                            "Glance Web 面板启动失败（地址 " + currentConfig.web().bindHost() + ":" + currentConfig.web().port()
                                    + " 可能已被其他程序或 Plan 占用）。数据采集与游戏内指令将继续运行，请修改 config.yml 中的 web.port 后执行 /glance reload。",
                            webEx);
                }
            }

            sessionTracker.seedOnlinePlayers();
            boolean uncleanRestart = lifecycleTracker.recordStartupAsync(scheduler.platformLabel(), Bukkit.getMinecraftVersion());
            if (uncleanRestart) {
                getLogger().warning("检测到上次服务端未经过正常停服流程（可能异常崩溃或强杀），已在时间线与告警中自动标注。");
            }
            scheduleBackgroundTasks();

            getLogger().info(String.format(
                    "Glance v%s 已启动 | 平台: %s | MC: %s | Java: %s | 存储: %s | 配置版本: v%d | PAPI: %s",
                    getPluginMeta().getVersion(),
                    scheduler.platformLabel(),
                    Bukkit.getMinecraftVersion(),
                    System.getProperty("java.version"),
                    currentConfig.storage().type().name(),
                    currentConfig.schemaVersion(),
                    placeholderBridge.isAvailable() ? "已挂接" : "未安装"
            ));
        } catch (Exception ex) {
            getLogger().log(Level.SEVERE, "Glance 启动失败，已自动禁用插件", ex);
            Bukkit.getPluginManager().disablePlugin(this);
        }
    }

    @Override
    public void onDisable() {
        if (scheduler != null) {
            scheduler.beginShutdown();
        }
        if (performanceSampler != null) {
            performanceSampler.close();
        }
        if (webServer != null) {
            webServer.stop();
        }
        if (databaseManager != null) {
            databaseManager.shutdownWithFinalFlush(() -> {
                if (sessionTracker != null) {
                    sessionTracker.flushAllSynchronouslyOnIoThread();
                }
                if (lifecycleTracker != null) {
                    lifecycleTracker.recordCleanShutdownOnIoThread();
                }
            });
        }
        getLogger().info("Glance 已安全停止并完成数据落盘。");
    }

    public void reloadGlance() throws Exception {
        ConfigLoader.LoadResult loaded = configLoader.load();
        GlanceConfig nextConfig = loaded.config();
        messageService.reload();

        this.currentConfig = nextConfig;
        this.placeholderBridge.reset();
        this.sessionTracker.updateConfig(nextConfig, loaded.ipSalt());
        this.metricsService.updateConfig(nextConfig);
        this.analyticsService.updateConfig(nextConfig);
        this.authService.update(nextConfig.web(), loaded.effectiveAdminPassword());
        this.apiRouter.updateConfig(nextConfig);

        if (nextConfig.web().enabled()) {
            this.webServer.start(nextConfig.web());
        } else {
            this.webServer.stop();
        }

        this.scheduler.resetForReload();
        scheduleBackgroundTasks();
    }

    private void scheduleBackgroundTasks() {
        GlanceConfig cfg = this.currentConfig;
        int sampleInterval = cfg.sampling().sampleIntervalSeconds();
        int flushInterval = cfg.sampling().sessionFlushSeconds();
        int papiRefresh = cfg.customMetrics().refreshSeconds();

        performanceSampler.scheduleCpuUpdates(sampleInterval);
        scheduler.runAsyncAtFixedRate(metricsService::collectOnce, 3L, sampleInterval);
        scheduler.runAsyncAtFixedRate(() -> {
            sessionTracker.refreshOnlinePlayerSnapshots(false);
            sessionTracker.flushActiveSessionsAsync();
        }, flushInterval, flushInterval);

        if (cfg.customMetrics().enabled()) {
            scheduler.runAsyncAtFixedRate(() -> sessionTracker.refreshOnlinePlayerSnapshots(true), 15L, papiRefresh);
        }

        // 每 30 分钟执行一次当日汇总与过期明细清理
        scheduler.runAsyncAtFixedRate(metricsService::runRollupAndPruneAsync, 60L, 1800L);
    }

    public GlanceConfig currentConfig() {
        return currentConfig;
    }

    public boolean isWebRunning() {
        return webServer != null && webServer.isRunning();
    }
}
