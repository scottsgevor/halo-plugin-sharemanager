package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.util.Ids;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.ExternalUrlSupplier;

/**
 * 从 Halo 附件库导入分享文件：一次性快照复制到插件存储。
 */
@Slf4j
@Service
public class AttachmentImportService {

    private final ReactiveExtensionClient client;

    private final AttachmentService attachmentService;

    private final ExternalUrlSupplier externalUrlSupplier;

    private final ShareFileStorage fileStorage;

    private final WebClient webClient;

    @Value("${server.port:8090}")
    private int serverPort;

    public AttachmentImportService(ReactiveExtensionClient client,
        AttachmentService attachmentService,
        ExternalUrlSupplier externalUrlSupplier,
        ShareFileStorage fileStorage) {
        this.client = client;
        this.attachmentService = attachmentService;
        this.externalUrlSupplier = externalUrlSupplier;
        this.fileStorage = fileStorage;
        this.webClient = WebClient.builder()
            .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(256 * 1024))
            .build();
    }

    public Mono<ShareLink.Item> importAttachment(String shareName, String attachmentName) {
        return client.fetch(Attachment.class, attachmentName)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "附件不存在: " + attachmentName)))
            .flatMap(attachment -> {
                var displayName = attachment.getSpec().getDisplayName();
                var path = ShareFileStorage.sanitizeRelPath(
                    displayName == null || displayName.isBlank()
                        ? attachmentName : displayName);
                if (path == null) {
                    path = Ids.randomId(12);
                }
                var itemId = Ids.randomId(8);
                var finalPath = path;
                var dest = fileStorage.itemFile(shareName, itemId);
                return attachmentService.getPermalink(attachment)
                    .flatMap(permalink -> downloadWithFallback(permalink, dest))
                    .then(Mono.defer(() -> Mono.fromCallable(
                            () -> attachment.getSpec().getSize())
                        .subscribeOn(Schedulers.boundedElastic())
                        .map(size -> {
                            var item = new ShareLink.Item();
                            item.setId(itemId);
                            item.setPath(finalPath);
                            item.setSize(size != null ? size : sizeOf(dest));
                            item.setMediaType(attachment.getSpec().getMediaType());
                            item.setSourceType(ShareLink.SourceType.ATTACHMENT);
                            item.setSourceName(attachmentName);
                            return item;
                        })));
            });
    }

    private Mono<Void> downloadWithFallback(URI permalink, Path dest) {
        return Mono.fromCallable(() -> Files.createDirectories(dest.getParent()))
            .subscribeOn(Schedulers.boundedElastic())
            .then(Mono.defer(() -> tryCandidates(candidateUris(permalink), 0, dest)))
            .timeout(Duration.ofMinutes(10));
    }

    private Mono<Void> tryCandidates(java.util.List<URI> candidates, int index, Path dest) {
        if (index >= candidates.size()) {
            return Mono.error(new IllegalStateException("附件下载失败：所有地址均不可用"));
        }
        var uri = candidates.get(index);
        return doDownload(uri, dest)
            .onErrorResume(e -> {
                log.warn("下载附件失败 [{}]: {}", uri, e.getMessage());
                return tryCandidates(candidates, index + 1, dest);
            });
    }

    private Mono<Void> doDownload(URI uri, Path dest) {
        return webClient.get()
            .uri(uri)
            .retrieve()
            .onStatus(status -> status.value() >= 400,
                response -> Mono.error(new IllegalStateException(
                    "下载附件失败，状态码: " + response.statusCode())))
            .bodyToFlux(DataBuffer.class)
            .as(flux -> DataBufferUtils.write(flux, dest))
            .onErrorResume(e -> Mono.fromRunnable(() -> {
                try {
                    Files.deleteIfExists(dest);
                } catch (Exception ignored) {
                    // ignore
                }
            }).subscribeOn(Schedulers.boundedElastic()).then(Mono.error(e)));
    }

    /**
     * 生成候选下载地址：相对 permalink 优先走本机回环（避免外部地址回环失败），
     * 再回退到外部地址拼接。
     */
    private java.util.List<URI> candidateUris(URI permalink) {
        if (permalink.isAbsolute()) {
            return java.util.List.of(permalink);
        }
        var path = permalink.toString();
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        var candidates = new java.util.ArrayList<URI>();
        var serverUri = URI.create("http://127.0.0.1:" + serverPort + "/" + path);
        candidates.add(serverUri);
        var base = externalUrlSupplier.get().toString();
        if (!base.endsWith("/")) {
            base = base + "/";
        }
        var externalUri = URI.create(base + path);
        if (!externalUri.equals(serverUri)) {
            candidates.add(externalUri);
        }
        return candidates;
    }

    private static long sizeOf(Path path) {
        try {
            return Files.size(path);
        } catch (Exception e) {
            return 0;
        }
    }
}
