package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import cn.foliagepeer.sharemanager.model.FileStat;
import cn.foliagepeer.sharemanager.model.ShareStat;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

@Slf4j
@Service
public class ShareStatsService {

    private static final long FLUSH_INTERVAL_SECONDS = 2;

    private static final Duration STOP_FLUSH_TIMEOUT = Duration.ofSeconds(2);

    private final ReactiveExtensionClient client;

    private final Object pendingLock = new Object();

    private final Map<String, PendingShareStat> pendingShares = new HashMap<>();

    private final Map<String, PendingFileStat> pendingFiles = new HashMap<>();

    private final AtomicBoolean flushing = new AtomicBoolean(false);

    private final Semaphore persistLock = new Semaphore(1);

    private volatile Disposable flushTask;

    public ShareStatsService(ReactiveExtensionClient client) {
        this.client = client;
    }

    public record FileStatVo(String itemId, long downloadCount, Instant lastDownloadAt) {
    }

    public record ShareStatsVo(String name, long accessCount, long downloadCount,
                               Instant lastAccessAt, List<FileStatVo> files) {
    }

    public Mono<Void> ensureStat(String shareName) {
        return client.fetch(ShareStat.class, shareName)
            .hasElement()
            .flatMap(exists -> exists ? Mono.<Void>empty() : Mono.defer(() -> {
                var stat = new ShareStat();
                var metadata = new Metadata();
                metadata.setName(shareName);
                stat.setMetadata(metadata);
                return client.create(stat)
                    .onErrorResume(e -> Mono.empty())
                    .then();
            }))
            .onErrorResume(e -> {
                log.warn("初始化分享统计失败: {}", shareName, e);
                return Mono.empty();
            });
    }

    public void recordAccess(String shareName) {
        if (shareName == null) {
            return;
        }
        var now = Instant.now();
        synchronized (pendingLock) {
            var pending = pendingShares.computeIfAbsent(shareName,
                key -> new PendingShareStat());
            pending.accessDelta++;
            pending.lastAccessAt = now;
        }
    }

    public void recordDownload(String shareName) {
        if (shareName == null) {
            return;
        }
        synchronized (pendingLock) {
            var pending = pendingShares.computeIfAbsent(shareName,
                key -> new PendingShareStat());
            pending.downloadDelta++;
        }
    }

    public void recordFileDownload(String shareName, String itemId) {
        if (shareName == null || itemId == null) {
            return;
        }
        var now = Instant.now();
        var name = fileStatName(shareName, itemId);
        synchronized (pendingLock) {
            var pending = pendingFiles.computeIfAbsent(name,
                key -> new PendingFileStat(shareName, itemId));
            pending.downloadDelta++;
            pending.lastDownloadAt = now;
        }
    }

    public void startFlush() {
        if (flushTask != null && !flushTask.isDisposed()) {
            return;
        }
        flushTask = Schedulers.boundedElastic().schedulePeriodically(
            this::runScheduledFlush,
            FLUSH_INTERVAL_SECONDS, FLUSH_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    public void stopFlush() {
        var task = flushTask;
        if (task != null) {
            task.dispose();
            flushTask = null;
        }
        try {
            flush().block(STOP_FLUSH_TIMEOUT);
        } catch (Exception e) {
            log.warn("停止时刷新分享统计失败", e);
        }
    }

    private void runScheduledFlush() {
        if (!flushing.compareAndSet(false, true)) {
            return;
        }
        flush().doFinally(signal -> flushing.set(false))
            .subscribe(null, e -> log.warn("刷新分享统计失败", e));
    }

    Mono<Void> flush() {
        return withPersistLock(this::doFlush);
    }

    private Mono<Void> doFlush() {
        List<ShareSnapshot> shares;
        List<FileSnapshot> files;
        synchronized (pendingLock) {
            if (pendingShares.isEmpty() && pendingFiles.isEmpty()) {
                return Mono.empty();
            }
            shares = pendingShares.entrySet().stream()
                .map(entry -> entry.getValue().snapshot(entry.getKey()))
                .toList();
            files = pendingFiles.entrySet().stream()
                .map(entry -> entry.getValue().snapshot(entry.getKey()))
                .toList();
            pendingShares.clear();
            pendingFiles.clear();
        }
        var shareFlush = Flux.fromIterable(shares)
            .concatMap(delta -> applyShareDelta(delta)
                .onErrorResume(e -> {
                    requeueShare(delta);
                    log.warn("写入分享访问统计失败: {}", delta.shareName(), e);
                    return Mono.empty();
                }))
            .then();
        var fileFlush = Flux.fromIterable(files)
            .concatMap(delta -> applyFileDelta(delta)
                .onErrorResume(e -> {
                    requeueFile(delta);
                    log.warn("写入文件下载统计失败: {}", delta.fileStatName(), e);
                    return Mono.empty();
                }))
            .then();
        return shareFlush.then(fileFlush);
    }

    private Mono<Void> applyShareDelta(ShareSnapshot delta) {
        return Mono.defer(() -> client.fetch(ShareStat.class, delta.shareName())
                .flatMap(stat -> {
                    var spec = stat.getSpec();
                    if (spec == null) {
                        spec = new ShareStat.Spec();
                        stat.setSpec(spec);
                    }
                    spec.setAccessCount(spec.getAccessCount() + delta.accessDelta());
                    spec.setDownloadCount(spec.getDownloadCount() + delta.downloadDelta());
                    if (delta.lastAccessAt() != null
                        && (spec.getLastAccessAt() == null
                            || delta.lastAccessAt().isAfter(spec.getLastAccessAt()))) {
                        spec.setLastAccessAt(delta.lastAccessAt());
                    }
                    return client.update(stat);
                })
                .switchIfEmpty(Mono.defer(() -> {
                    var stat = new ShareStat();
                    var metadata = new Metadata();
                    metadata.setName(delta.shareName());
                    stat.setMetadata(metadata);
                    var spec = stat.getSpec();
                    spec.setAccessCount(delta.accessDelta());
                    spec.setDownloadCount(delta.downloadDelta());
                    spec.setLastAccessAt(delta.lastAccessAt());
                    return client.create(stat);
                })))
            .retryWhen(Retry.backoff(3, Duration.ofMillis(100))
                .filter(ShareStatsService::isRetryableConflict))
            .then();
    }

    private Mono<Void> applyFileDelta(FileSnapshot delta) {
        return Mono.defer(() -> client.fetch(FileStat.class, delta.fileStatName())
                .flatMap(stat -> {
                    var spec = stat.getSpec();
                    if (spec == null) {
                        spec = new FileStat.Spec();
                        stat.setSpec(spec);
                    }
                    spec.setDownloadCount(spec.getDownloadCount() + delta.downloadDelta());
                    if (delta.lastDownloadAt() != null
                        && (spec.getLastDownloadAt() == null
                            || delta.lastDownloadAt().isAfter(spec.getLastDownloadAt()))) {
                        spec.setLastDownloadAt(delta.lastDownloadAt());
                    }
                    return client.update(stat);
                })
                .switchIfEmpty(Mono.defer(() -> {
                    var stat = new FileStat();
                    var metadata = new Metadata();
                    metadata.setName(delta.fileStatName());
                    metadata.setLabels(Map.of(ShareManagerConstants.LABEL_SHARE,
                        delta.shareName()));
                    stat.setMetadata(metadata);
                    var spec = new FileStat.Spec();
                    spec.setDownloadCount(delta.downloadDelta());
                    spec.setLastDownloadAt(delta.lastDownloadAt());
                    stat.setSpec(spec);
                    return client.create(stat);
                })))
            .retryWhen(Retry.backoff(3, Duration.ofMillis(100))
                .filter(ShareStatsService::isRetryableConflict))
            .then();
    }

    private void requeueShare(ShareSnapshot delta) {
        synchronized (pendingLock) {
            var pending = pendingShares.computeIfAbsent(delta.shareName(),
                key -> new PendingShareStat());
            pending.accessDelta += delta.accessDelta();
            pending.downloadDelta += delta.downloadDelta();
            if (delta.lastAccessAt() != null
                && (pending.lastAccessAt == null
                    || delta.lastAccessAt().isAfter(pending.lastAccessAt))) {
                pending.lastAccessAt = delta.lastAccessAt();
            }
        }
    }

    private void requeueFile(FileSnapshot delta) {
        synchronized (pendingLock) {
            var pending = pendingFiles.computeIfAbsent(delta.fileStatName(),
                key -> new PendingFileStat(delta.shareName(), delta.itemId()));
            pending.downloadDelta += delta.downloadDelta();
            if (delta.lastDownloadAt() != null
                && (pending.lastDownloadAt == null
                    || delta.lastDownloadAt().isAfter(pending.lastDownloadAt))) {
                pending.lastDownloadAt = delta.lastDownloadAt();
            }
        }
    }

    public Mono<ShareStatsVo> getStats(String shareName) {
        var shareStat = client.fetch(ShareStat.class, shareName)
            .map(stat -> new ShareStatsVo(shareName, stat.getSpec().getAccessCount(),
                stat.getSpec().getDownloadCount(), stat.getSpec().getLastAccessAt(), List.of()))
            .defaultIfEmpty(new ShareStatsVo(shareName, 0, 0, null, List.of()));
        var options = ListOptions.builder()
            .labelSelector()
            .eq(ShareManagerConstants.LABEL_SHARE, shareName)
            .end()
            .build();
        var fileStats = client.listAll(FileStat.class, options, Sort.unsorted())
            .map(stat -> new FileStatVo(
                itemIdOf(shareName, stat.getMetadata().getName()),
                stat.getSpec().getDownloadCount(),
                stat.getSpec().getLastDownloadAt()))
            .sort(Comparator.comparingLong(FileStatVo::downloadCount).reversed())
            .collectList();
        return Mono.zip(shareStat, fileStats)
            .map(tuple -> new ShareStatsVo(shareName, tuple.getT1().accessCount(),
                tuple.getT1().downloadCount(), tuple.getT1().lastAccessAt(), tuple.getT2()));
    }

    public Mono<Void> deleteFileStat(String shareName, String itemId) {
        var name = fileStatName(shareName, itemId);
        return withPersistLock(() -> {
            clearPendingFile(name);
            return client.fetch(FileStat.class, name)
                .flatMap(client::delete)
                .then()
                .doFinally(signal -> clearPendingFile(name));
        });
    }

    public Mono<Void> deleteStats(String shareName) {
        return withPersistLock(() -> {
            clearPendingShare(shareName);
            var options = ListOptions.builder()
                .labelSelector()
                .eq(ShareManagerConstants.LABEL_SHARE, shareName)
                .end()
                .build();
            return client.listAll(FileStat.class, options, Sort.unsorted())
                .flatMap(client::delete)
                .then(client.fetch(ShareStat.class, shareName).flatMap(client::delete).then())
                .onErrorResume(e -> {
                    log.warn("清理分享统计失败: {}", shareName, e);
                    return Mono.empty();
                })
                .doFinally(signal -> clearPendingShare(shareName));
        });
    }

    private <T> Mono<T> withPersistLock(Supplier<Mono<T>> action) {
        return Mono.usingWhen(
            Mono.fromCallable(() -> {
                persistLock.acquire();
                return Boolean.TRUE;
            }).subscribeOn(Schedulers.boundedElastic()),
            ignored -> action.get(),
            ignored -> Mono.fromRunnable(persistLock::release));
    }

    private void clearPendingShare(String shareName) {
        synchronized (pendingLock) {
            pendingShares.remove(shareName);
            pendingFiles.entrySet().removeIf(entry ->
                shareName.equals(entry.getValue().shareName));
        }
    }

    private void clearPendingFile(String fileStatName) {
        synchronized (pendingLock) {
            pendingFiles.remove(fileStatName);
        }
    }

    private static boolean isRetryableConflict(Throwable e) {
        if (e instanceof OptimisticLockingFailureException) {
            return true;
        }
        var simpleName = e.getClass().getSimpleName();
        return simpleName.contains("Conflict") || simpleName.contains("AlreadyExists");
    }

    private static String fileStatName(String shareName, String itemId) {
        return shareName + "-" + itemId;
    }

    private static String itemIdOf(String shareName, String fileStatName) {
        var prefix = shareName + "-";
        return fileStatName.startsWith(prefix)
            ? fileStatName.substring(prefix.length()) : fileStatName;
    }

    private record ShareSnapshot(String shareName, long accessDelta, long downloadDelta,
                                 Instant lastAccessAt) {
    }

    private record FileSnapshot(String fileStatName, String shareName, String itemId,
                                long downloadDelta, Instant lastDownloadAt) {
    }

    private static final class PendingShareStat {
        long accessDelta;
        long downloadDelta;
        Instant lastAccessAt;

        ShareSnapshot snapshot(String shareName) {
            return new ShareSnapshot(shareName, accessDelta, downloadDelta, lastAccessAt);
        }
    }

    private static final class PendingFileStat {
        final String shareName;
        final String itemId;
        long downloadDelta;
        Instant lastDownloadAt;

        PendingFileStat(String shareName, String itemId) {
            this.shareName = shareName;
            this.itemId = itemId;
        }

        FileSnapshot snapshot(String fileStatName) {
            return new FileSnapshot(fileStatName, shareName, itemId,
                downloadDelta, lastDownloadAt);
        }
    }
}
