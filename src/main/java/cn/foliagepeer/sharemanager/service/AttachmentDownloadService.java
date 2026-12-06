package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.model.ShareLink;
import java.net.URI;
import java.time.Duration;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 解析分享条目的下载地址：对象存储优先预签名 URL，回退 permalink。
 * 刚上传的附件 permalink 由 reconciler 异步回填，404 时做短暂重试。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AttachmentDownloadService {

    private static final Duration SHARE_URL_TTL = Duration.ofHours(2);

    private final ReactiveExtensionClient client;

    private final AttachmentService attachmentService;

    public Mono<URI> resolve(ShareLink.Item item) {
        if (item == null || !StringUtils.hasText(item.getAttachmentName())) {
            return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "文件已丢失，请重新上传"));
        }
        return resolveOnce(item)
            .retryWhen(Retry.backoff(3, Duration.ofMillis(200))
                .filter(AttachmentDownloadService::isNotFound)
                // 重试耗尽后保留原始 404，避免退化为 500
                .onRetryExhaustedThrow((spec, signal) -> signal.failure()));
    }

    public Mono<URI> resolveOnce(ShareLink.Item item) {
        var attachmentName = item == null ? null : item.getAttachmentName();
        if (!StringUtils.hasText(attachmentName)) {
            return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "文件已丢失，请重新上传"));
        }
        return client.fetch(Attachment.class, attachmentName)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "文件已丢失")))
            .flatMap(attachment -> attachmentService
                .getSharedURL(attachment, SHARE_URL_TTL)
                .switchIfEmpty(Mono.defer(
                    () -> attachmentService.getPermalink(attachment))))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "文件已丢失")));
    }

    private static boolean isNotFound(Throwable throwable) {
        return throwable instanceof ResponseStatusException rse
            && Objects.equals(rse.getStatusCode(), HttpStatus.NOT_FOUND);
    }
}
