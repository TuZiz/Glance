package ym.glance.platform;

import com.sun.management.OperatingSystemMXBean;

import java.lang.management.ManagementFactory;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Samples native CPU metrics off tick threads; readers never wait for a refresh. */
final class JvmCpuSampler implements AutoCloseable {
    private record Snapshot(double percent, long sampledAt, long maxAge) {
    }

    private final DoubleSupplier readLoad;
    private final Logger logger;
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, action -> {
        Thread thread = new Thread(action, "Glance-JvmCpuSampler");
        thread.setDaemon(true);
        return thread;
    });
    private volatile Snapshot latest;
    private ScheduledFuture<?> task;
    private long generation;

    JvmCpuSampler(Logger logger) {
        this(logger, JvmCpuSampler::readProcessLoad);
    }

    JvmCpuSampler(Logger logger, DoubleSupplier readLoad) {
        this.logger = logger;
        this.readLoad = readLoad;
        worker.setRemoveOnCancelPolicy(true);
    }

    synchronized void schedule(int intervalSeconds) {
        if (worker.isShutdown()) {
            return;
        }
        if (task != null) {
            task.cancel(false);
        }
        long token = ++generation;
        latest = null;
        long maxAge = TimeUnit.SECONDS.toNanos(2L * intervalSeconds);
        // Fixed delay and a single worker: a slow native call cannot enqueue catch-up reads.
        task = worker.scheduleWithFixedDelay(() -> refresh(token, maxAge), 0, intervalSeconds, TimeUnit.SECONDS);
    }

    double percent() {
        Snapshot snapshot = latest;
        // Preserve the existing numeric fallback for unavailable CPU metrics.
        return snapshot != null && System.nanoTime() - snapshot.sampledAt() < snapshot.maxAge()
                ? snapshot.percent() : 0.0;
    }

    private void refresh(long token, long maxAge) {
        long sampledAt = System.nanoTime();
        Snapshot next = null;
        try {
            double load = readLoad.getAsDouble();
            if (Double.isFinite(load) && load >= 0.0 && load <= 1.0) {
                next = new Snapshot(load * 100.0, sampledAt, maxAge);
            }
        } catch (RuntimeException | LinkageError ex) {
            logger.log(Level.WARNING, "Glance JVM 进程 CPU 采样失败，本次 CPU 指标不可用", ex);
        }
        synchronized (this) {
            if (generation == token) {
                latest = next;
            }
        }
    }

    @Override
    public synchronized void close() {
        generation++;
        latest = null;
        if (task != null) {
            task.cancel(true);
            task = null;
        }
        worker.shutdownNow();
    }

    private static double readProcessLoad() {
        return ManagementFactory.getOperatingSystemMXBean() instanceof OperatingSystemMXBean bean
                ? bean.getProcessCpuLoad() : -1.0;
    }
}
