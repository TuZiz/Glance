package ym.glance.service;

import ym.glance.storage.DatabaseManager;
import ym.glance.storage.MetricsRepository;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 服务端启动、正常关闭与异常崩溃重启自动打点追踪器。
 */
public final class LifecycleTracker {
    private static final String LOCK_FILE_NAME = ".runtime-running";

    private final Path lockFile;
    private final DatabaseManager db;
    private final MetricsRepository metricsRepo;
    private final Logger logger;

    public LifecycleTracker(Path dataFolder, DatabaseManager db, MetricsRepository metricsRepo, Logger logger) {
        this.lockFile = dataFolder.resolve(LOCK_FILE_NAME);
        this.db = db;
        this.metricsRepo = metricsRepo;
        this.logger = logger;
    }

    /**
     * 启动时检测上次运行锁文件是否残留，自动区分正常启动与异常崩溃重启并写入事件时间线。
     */
    public boolean recordStartupAsync(String platformLabel, String mcVersion) {
        boolean unclean = Files.exists(lockFile);
        long now = System.currentTimeMillis();
        String previousStart = "";
        if (unclean) {
            try {
                previousStart = Files.readString(lockFile, StandardCharsets.UTF_8).trim();
            } catch (Exception ignored) {
            }
        }
        try {
            Files.createDirectories(lockFile.getParent());
            Files.writeString(lockFile, String.valueOf(now), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            logger.log(Level.WARNING, "写入 Glance 运行状态标记失败", ex);
        }

        final String prevNote = previousStart;
        db.runAsync(() -> {
            try {
                if (unclean) {
                    String note = "上次运行未经过正常停服流程（可能发生崩溃或强杀）· " + platformLabel + " · MC " + mcVersion;
                    metricsRepo.insertEvent(now, "检测到异常重启", "系统", note, "Glance");
                    String detail = prevNote.isBlank()
                            ? "未检测到上次正常停服标记，请排查 crash-reports 或日志"
                            : "上次启动时间戳=" + prevNote + "，未正常关闭，请排查崩溃日志";
                    metricsRepo.insertAlert(now, "warning", "UNCLEAN_RESTART",
                            "检测到服务端异常中断后重启（MC " + mcVersion + "）", detail);
                } else {
                    metricsRepo.insertEvent(now, "服务端启动", "系统", platformLabel + " · MC " + mcVersion, "Glance");
                }
            } catch (Exception ex) {
                logger.log(Level.WARNING, "写入服务端启动事件失败", ex);
            }
        });
        return unclean;
    }

    /**
     * 供停服最终排空在单线程 IO 执行器内同步调用：记录正常关闭事件并清理运行锁文件。
     */
    public void recordCleanShutdownOnIoThread() {
        long now = System.currentTimeMillis();
        try {
            metricsRepo.insertEvent(now, "服务端正常关闭", "系统", "已完成全部在线会话与统计数据落盘", "Glance");
        } catch (Exception ex) {
            logger.log(Level.WARNING, "写入服务端关闭事件失败", ex);
        }
        try {
            Files.deleteIfExists(lockFile);
        } catch (Exception ex) {
            logger.log(Level.WARNING, "清理 Glance 运行状态标记失败", ex);
        }
    }
}
