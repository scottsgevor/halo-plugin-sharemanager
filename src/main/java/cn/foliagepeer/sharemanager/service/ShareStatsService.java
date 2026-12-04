package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import cn.foliagepeer.sharemanager.model.FileStat;
import cn.foliagepeer.sharemanager.model.ShareStat;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

@Slf4j
@Service
public class ShareStatsService {

    private final ReactiveExtensionClient client;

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
        mutateStat(shareName, spec -> {
            spec.setAccessCount(spec.getAccessCount() + 1);
            spec.setLastAccessAt(Instant.now());
        }).subscribeOn(Schedulers.boundedElastic())
            .subscribe(ignored -> {
            }, e -> log.warn("记录访问统计失败: {}", shareName, e));
    }

    public void recordDownload(String shareName) {
        mutateStat(shareName, spec ->
            spec.setDownloadCount(spec.getDownloadCount() + 1))
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe(ignored -> {
            }, e -> log.warn("记录下载统计失败: {}", shareName, e));
    }

    public void recordFileDownload(String shareName, String itemId) {
        mutateFileStat(shareName, itemId)
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe(ignored -> {
            }, e -> log.warn("记录文件下载统计失败: {}-{}", shareName, itemId, e));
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
        return client.fetch(FileStat.class, fileStatName(shareName, itemId))
            .flatMap(client::delete)
            .then();
    }

    public Mono<Void> deleteStats(String shareName) {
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
            });
    }

    private Mono<ShareStat> mutateStat(String shareName, Consumer<ShareStat.Spec> mutator) {
        return Mono.defer(() -> client.fetch(ShareStat.class, shareName)
                .flatMap(stat -> {
                    mutator.accept(stat.getSpec());
                    return client.update(stat);
                })
                .switchIfEmpty(Mono.defer(() -> {
                    var stat = new ShareStat();
                    var metadata = new Metadata();
                    metadata.setName(shareName);
                    stat.setMetadata(metadata);
                    mutator.accept(stat.getSpec());
                    return client.create(stat);
                })))
            .retryWhen(Retry.backoff(3, Duration.ofMillis(100))
                .filter(e -> {
                    var name = e.getClass().getSimpleName();
                    return name.contains("Optimistic") || name.contains("Conflict")
                        || name.contains("AlreadyExists");
                }));
    }

    private Mono<FileStat> mutateFileStat(String shareName, String itemId) {
        var name = fileStatName(shareName, itemId);
        return Mono.defer(() -> client.fetch(FileStat.class, name)
                .flatMap(stat -> {
                    stat.getSpec().setDownloadCount(stat.getSpec().getDownloadCount() + 1);
                    stat.getSpec().setLastDownloadAt(Instant.now());
                    return client.update(stat);
                })
                .switchIfEmpty(Mono.defer(() -> {
                    var stat = new FileStat();
                    var metadata = new Metadata();
                    metadata.setName(name);
                    metadata.setLabels(Map.of(ShareManagerConstants.LABEL_SHARE, shareName));
                    stat.setMetadata(metadata);
                    stat.getSpec().setDownloadCount(1);
                    stat.getSpec().setLastDownloadAt(Instant.now());
                    return client.create(stat);
                })))
            .retryWhen(Retry.backoff(3, Duration.ofMillis(100))
                .filter(e -> {
                    var simpleName = e.getClass().getSimpleName();
                    return simpleName.contains("Optimistic") || simpleName.contains("Conflict")
                        || simpleName.contains("AlreadyExists");
                }));
    }

    private static String fileStatName(String shareName, String itemId) {
        return shareName + "-" + itemId;
    }

    private static String itemIdOf(String shareName, String fileStatName) {
        var prefix = shareName + "-";
        return fileStatName.startsWith(prefix)
            ? fileStatName.substring(prefix.length()) : fileStatName;
    }
}
