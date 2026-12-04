package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class RateLimiterTest {

    @Test
    void sixthAttemptRejectedWithinWindow() {
        var limiter = new RateLimiter();
        for (int i = 0; i < 5; i++) {
            assertTrue(limiter.tryAcquire("1.2.3.4|slug", 5, Duration.ofMinutes(1)));
        }
        assertFalse(limiter.tryAcquire("1.2.3.4|slug", 5, Duration.ofMinutes(1)));
        assertTrue(limiter.tryAcquire("5.6.7.8|slug", 5, Duration.ofMinutes(1)));
    }

    @Test
    void windowSlidesAfterExpiry() throws Exception {
        var limiter = new RateLimiter();
        assertTrue(limiter.tryAcquire("key", 1, Duration.ofMillis(50)));
        assertFalse(limiter.tryAcquire("key", 1, Duration.ofMillis(50)));
        Thread.sleep(80);
        assertTrue(limiter.tryAcquire("key", 1, Duration.ofMillis(50)));
    }

    @Test
    void keySpaceBoundedByLruEviction() throws Exception {
        var limiter = new RateLimiter();
        for (int i = 0; i < 10_050; i++) {
            assertTrue(limiter.tryAcquire("key-" + i, 5, Duration.ofMinutes(1)));
        }
        assertEquals(10_000, windows(limiter).size());
    }

    @Test
    void cleanupRemovesStaleKeysOnly() throws Exception {
        var limiter = new RateLimiter();
        assertTrue(limiter.tryAcquire("stale", 5, Duration.ofMinutes(1)));
        assertTrue(limiter.tryAcquire("fresh", 5, Duration.ofMinutes(1)));
        var windows = windows(limiter);
        var stale = windows.get("stale");
        stale.clear();
        stale.add(System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(11));

        invokeCleanup(limiter);

        assertFalse(windows.containsKey("stale"));
        assertTrue(windows.containsKey("fresh"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Deque<Long>> windows(RateLimiter limiter) throws Exception {
        var field = RateLimiter.class.getDeclaredField("windows");
        field.setAccessible(true);
        return (Map<String, Deque<Long>>) field.get(limiter);
    }

    private static void invokeCleanup(RateLimiter limiter) throws Exception {
        var method = RateLimiter.class.getDeclaredMethod("cleanupExpired");
        method.setAccessible(true);
        method.invoke(limiter);
    }
}
