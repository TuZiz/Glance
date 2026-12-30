package ym.glance.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import ym.glance.config.GlanceConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 负责 HikariCP 连接池与单线程串行 IO 执行器生命周期管理。
 * 所有数据库读写均在独立 IO 线程执行，停服时先排空队列再关闭连接池。
 */
public final class DatabaseManager {
    private final Path dataFolder;
    private final GlanceConfig.StorageSettings settings;
    private final Logger logger;
    private final ExecutorService ioExecutor;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private HikariDataSource dataSource;

    public DatabaseManager(Path dataFolder, GlanceConfig.StorageSettings settings, Logger logger) {
        this.dataFolder = dataFolder;
        this.settings = settings;
        this.logger = logger;
        this.ioExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "Glance-DB-IO");
            t.setDaemon(true);
            return t;
        });
    }

    public boolean isSqlite() {
        return settings.type() == GlanceConfig.StorageType.SQLITE;
    }

    public String tablePrefix() {
        return isSqlite() ? "glance_" : settings.tablePrefix();
    }

    public String table(String name) {
        return tablePrefix() + name;
    }

    public void initialize() throws Exception {
        Files.createDirectories(dataFolder);
        HikariConfig hc = new HikariConfig();
        hc.setPoolName("Glance-Pool");

        if (isSqlite()) {
            Path dbPath = dataFolder.resolve(settings.sqliteFile()).toAbsolutePath();
            hc.setDriverClassName("org.sqlite.JDBC");
            hc.setJdbcUrl("jdbc:sqlite:" + dbPath);
            hc.setMaximumPoolSize(1);
            hc.setMinimumIdle(1);
            hc.setConnectionTestQuery("SELECT 1");
        } else {
            boolean maria = settings.type() == GlanceConfig.StorageType.MARIADB;
            String scheme = maria ? "mariadb" : "mysql";
            hc.setDriverClassName(maria ? "org.mariadb.jdbc.Driver" : "com.mysql.cj.jdbc.Driver");
            hc.setJdbcUrl("jdbc:" + scheme + "://" + settings.host() + ":" + settings.port() + "/" + settings.database()
                    + "?useUnicode=true&characterEncoding=utf8&useSSL=" + settings.useSsl());
            hc.setUsername(settings.username());
            hc.setPassword(settings.password());
            hc.setMaximumPoolSize(settings.maxPoolSize());
            hc.setMinimumIdle(Math.min(2, settings.maxPoolSize()));
            hc.setConnectionTimeout(10_000L);
            hc.setMaxLifetime(1_800_000L);
        }

        this.dataSource = new HikariDataSource(hc);
        if (isSqlite()) {
            try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA synchronous=NORMAL");
                st.execute("PRAGMA temp_store=MEMORY");
                st.execute("PRAGMA busy_timeout=5000");
            }
        }
        SchemaInitializer.initialize(this);
    }

    public Connection getConnection() throws SQLException {
        HikariDataSource ds = this.dataSource;
        if (ds == null || ds.isClosed()) {
            throw new SQLException("Database connection pool is closed");
        }
        return ds.getConnection();
    }

    public <T> CompletableFuture<T> supplyAsync(Supplier<T> task) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(new IllegalStateException("DatabaseManager is closing"));
        }
        return CompletableFuture.supplyAsync(task, ioExecutor);
    }

    public CompletableFuture<Void> runAsync(Runnable task) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(new IllegalStateException("DatabaseManager is closing"));
        }
        return CompletableFuture.runAsync(task, ioExecutor);
    }

    /**
     * 停服安全收尾：先拒绝外部新任务，再向原单线程 IO 执行器提交最终落盘回调并等待有序退出。
     */
    public void shutdownWithFinalFlush(Runnable finalFlushTask) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            ioExecutor.submit(() -> {
                if (finalFlushTask != null) {
                    try {
                        finalFlushTask.run();
                    } catch (Throwable ex) {
                        logger.log(Level.WARNING, "Glance 停服最终落盘失败", ex);
                    }
                }
                closePoolQuietly();
            });
            ioExecutor.shutdown();
            if (!ioExecutor.awaitTermination(8, TimeUnit.SECONDS)) {
                logger.warning("Glance IO 执行器在 8 秒内未完成排空，强制停止。");
                ioExecutor.shutdownNow();
                closePoolQuietly();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            ioExecutor.shutdownNow();
            closePoolQuietly();
        }
    }

    private void closePoolQuietly() {
        HikariDataSource ds = this.dataSource;
        if (ds != null && !ds.isClosed()) {
            try {
                ds.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
