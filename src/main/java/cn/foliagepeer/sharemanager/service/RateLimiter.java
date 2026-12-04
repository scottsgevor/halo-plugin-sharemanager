package cn.foliagepeer.sharemanager.service;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.scheduler.Schedulers;

/**
 * 有界内存滑动窗口限速器，带定期清理。
 */
@Component
public class RateLimiter {

    private static final int MAX_KEYS = 10_000;

    private final Map<String, Deque<Long>> windows =
        new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Deque<Long>> eldest) {
                return size() > MAX_KEYS;
            }
        };

    private volatile Disposable cleanupTask;

    public boolean tryAcquire(String key, int limit, Duration window) {
        long now = System.currentTimeMillis();
        long threshold = now - window.toMillis();
        synchronized (windows) {
            var timestamps = windows.computeIfAbsent(key, k -> new ArrayDeque<>());
            while (!timestamps.isEmpty() && timestamps.peekFirst() < threshold) {
                timestamps.pollFirst();
            }
            if (timestamps.size() >= limit) {
                return false;
            }
            timestamps.addLast(now);
            return true;
        }
    }

    public void startCleanup() {
        if (cleanupTask != null && !cleanupTask.isDisposed()) {
            return;
        }
        cleanupTask = Schedulers.parallel().schedulePeriodically(this::cleanupExpired,
            5, 5, TimeUnit.MINUTES);
    }

    public void stopCleanup() {
        var task = cleanupTask;
        if (task != null) {
            task.dispose();
            cleanupTask = null;
        }
    }

    private void cleanupExpired() {
        long threshold = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(10);
        synchronized (windows) {
            windows.entrySet().removeIf(entry -> {
                var timestamps = entry.getValue();
                return timestamps.isEmpty() || timestamps.peekLast() < threshold;
            });
        }
    }
}
