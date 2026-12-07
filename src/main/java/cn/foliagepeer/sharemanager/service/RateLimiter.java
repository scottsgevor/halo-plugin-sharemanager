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
 * 有界内存失败窗口：只记录失败时间戳，检查不创建键。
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

    /** 只读检查：键不存在时不创建，避免随机输入污染键空间。 */
    public boolean isBlocked(String key, int limit, Duration window) {
        long threshold = System.currentTimeMillis() - window.toMillis();
        synchronized (windows) {
            var timestamps = windows.get(key);
            if (timestamps == null) {
                return false;
            }
            while (!timestamps.isEmpty() && timestamps.peekFirst() < threshold) {
                timestamps.pollFirst();
            }
            return timestamps.size() >= limit;
        }
    }

    public void recordFailure(String key) {
        long now = System.currentTimeMillis();
        synchronized (windows) {
            windows.computeIfAbsent(key, k -> new ArrayDeque<>()).addLast(now);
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
