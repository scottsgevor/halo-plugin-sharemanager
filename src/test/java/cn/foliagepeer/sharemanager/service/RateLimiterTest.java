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
    void isBlockedDoesNotCreateKey() throws Exception {
        var limiter = new RateLimiter();

        assertFalse(limiter.isBlocked("ip|1.2.3.4|slug", 5, Duration.ofMinutes(1)));

        assertTrue(windows(limiter).isEmpty());
    }

    @Test
    void failuresBlockAtLimit() {
        var limiter = new RateLimiter();
        for (int i = 0; i < 5; i++) {
            limiter.recordFailure("ip|1.2.3.4|slug");
        }

        assertTrue(limiter.isBlocked("ip|1.2.3.4|slug", 5, Duration.ofMinutes(1)));
        assertFalse(limiter.isBlocked("ip|5.6.7.8|slug", 5, Duration.ofMinutes(1)));
    }

    @Test
    void windowSlidesAfterExpiry() throws Exception {
        var limiter = new RateLimiter();
        limiter.recordFailure("key");
        assertTrue(limiter.isBlocked("key", 1, Duration.ofMillis(50)));
        Thread.sleep(80);
        assertFalse(limiter.isBlocked("key", 1, Duration.ofMillis(50)));
    }

    @Test
    void keySpaceBoundedByLruEviction() throws Exception {
        var limiter = new RateLimiter();
        for (int i = 0; i < 10_050; i++) {
            limiter.recordFailure("key-" + i);
        }
        assertEquals(10_000, windows(limiter).size());
    }

    @Test
    void cleanupRemovesStaleKeysOnly() throws Exception {
        var limiter = new RateLimiter();
        limiter.recordFailure("stale");
        limiter.recordFailure("fresh");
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
