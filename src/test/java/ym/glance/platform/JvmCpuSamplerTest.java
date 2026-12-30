package ym.glance.platform;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class JvmCpuSamplerTest {
    @Test
    void blockedNativeReadDoesNotBlockReadersOrOverlapAfterReload() throws Exception {
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch firstRelease = new CountDownLatch(1);
        CountDownLatch secondEntered = new CountDownLatch(1);
        CountDownLatch secondRelease = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        try (JvmCpuSampler sampler = new JvmCpuSampler(Logger.getAnonymousLogger(), () -> {
            boolean first = calls.incrementAndGet() == 1;
            (first ? firstEntered : secondEntered).countDown();
            try {
                (first ? firstRelease : secondRelease).await();
                return first ? 0.75 : 0.25;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return -1.0;
            }
        })) {
            sampler.schedule(1);
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertEquals(0.0, sampler.percent()));
            sampler.schedule(30);
            assertFalse(secondEntered.await(1100, TimeUnit.MILLISECONDS));
            assertEquals(1, calls.get());
            firstRelease.countDown();
            assertTrue(secondEntered.await(5, TimeUnit.SECONDS));
            assertEquals(0.0, sampler.percent(), "The old generation must not publish after reload");
            secondRelease.countDown();
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                while (sampler.percent() != 25.0) {
                    TimeUnit.MILLISECONDS.sleep(10);
                }
            });
            sampler.close();
            assertEquals(0.0, sampler.percent());
        }
    }
}
