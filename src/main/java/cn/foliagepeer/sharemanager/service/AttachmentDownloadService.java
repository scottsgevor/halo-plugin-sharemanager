package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.model.ShareLink;
import jakarta.annotation.PostConstruct;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.PluginsRootGetter;

/**
 * 解析分享条目的下载目标：local 策略走受控流式输出，其余走短时预签名 URL。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AttachmentDownloadService {

    private static final Duration SHARE_URL_TTL = Duration.ofMinutes(5);

    private static final MediaType DEFAULT_MEDIA_TYPE = MediaType.APPLICATION_OCTET_STREAM;

    private final ReactiveExtensionClient client;

    private final AttachmentService attachmentService;

    private final ShareSettingsService shareSettingsService;

    private final PluginsRootGetter pluginsRootGetter;

    private volatile boolean localRootValid;

    /**
     * 启动期宽松校验：只确认 workDir 推导链成立，不要求 attachments/upload/ 已存在
     * （全新站点首次上传前可能尚未创建）。
     */
    @PostConstruct
    void initAttachmentsRoot() {
        localRootValid = checkAttachmentsRoot();
        if (!localRootValid) {
            var pluginsRoot = pluginsRootGetter.get();
            log.error("无法推导 attachments 根目录，local 受控下载不可用: {}", pluginsRoot);
        }
    }

    boolean checkAttachmentsRoot() {
        var pluginsRoot = pluginsRootGetter.get();
        var workDir = pluginsRoot == null ? null : pluginsRoot.getParent();
        return workDir != null && Files.isDirectory(workDir)
            && Files.isDirectory(workDir.resolve("plugins"));
    }

    public Mono<DownloadTarget> resolve(ShareLink.Item item) {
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

    Mono<DownloadTarget> resolveOnce(ShareLink.Item item) {
        var attachmentName = item == null ? null : item.getAttachmentName();
        if (!StringUtils.hasText(attachmentName)) {
            return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "文件已丢失"));
        }
        return client.fetch(Attachment.class, attachmentName)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "文件已丢失")))
            .flatMap(attachment -> isLocalPolicy(attachment)
                .flatMap(local -> local
                    ? localTarget(attachment, item)
                    : remoteTarget(attachment)));
    }

    Mono<Boolean> isLocalPolicy(Attachment attachment) {
        var policyName = attachment.getSpec() == null ? null
            : attachment.getSpec().getPolicyName();
        if (!StringUtils.hasText(policyName)) {
            return Mono.just(false);
        }
        return client.fetch(Policy.class, policyName)
            .map(policy -> policy.getSpec() != null
                && "local".equals(policy.getSpec().getTemplateName()))
            .defaultIfEmpty(false);
    }

    private Mono<DownloadTarget> localTarget(Attachment attachment, ShareLink.Item item) {
        var annotations = attachment.getMetadata() == null ? null
            : attachment.getMetadata().getAnnotations();
        var relativePath = annotations == null ? null
            : annotations.get(Constant.LOCAL_REL_PATH_ANNO_KEY);
        var pluginsRoot = pluginsRootGetter.get();
        if (!localRootValid || !StringUtils.hasText(relativePath) || pluginsRoot == null
            || pluginsRoot.getParent() == null) {
            return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "文件路径不可用"));
        }
        var root = pluginsRoot.getParent().resolve("attachments").normalize();
        Path path;
        try {
            path = root.resolve(relativePath).normalize();
        } catch (InvalidPathException e) {
            return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "文件路径不可用"));
        }
        if (!path.startsWith(root)) {
            return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "文件路径不可用"));
        }
        var spec = attachment.getSpec();
        var fileName = spec != null && StringUtils.hasText(spec.getDisplayName())
            ? spec.getDisplayName()
            : fileNameOf(item == null ? null : item.getPath());
        return Mono.just(new DownloadTarget.LocalFile(path, fileName,
            mediaTypeOf(attachment, item)));
    }

    private Mono<DownloadTarget> remoteTarget(Attachment attachment) {
        if (!shareSettingsService.shouldPreferCustomDomain()) {
            return sharedOrPermalink(attachment);
        }
        var shared = attachmentService.getSharedURL(attachment, SHARE_URL_TTL)
            .map(Optional::of)
            .defaultIfEmpty(Optional.<URI>empty());
        var permalink = attachmentService.getPermalink(attachment)
            .map(Optional::of)
            .defaultIfEmpty(Optional.<URI>empty())
            .onErrorResume(e -> {
                log.debug("读取附件直链失败，按预签名链接处理", e);
                return Mono.just(Optional.<URI>empty());
            });
        return shared.zipWith(permalink)
            .flatMap(tuple -> {
                var presigned = tuple.getT1().orElse(null);
                var direct = tuple.getT2().orElse(null);
                if (isCustomDomainPermalink(direct, presigned)) {
                    return Mono.just(new DownloadTarget.RemoteUri(direct));
                }
                var uri = presigned != null ? presigned : direct;
                if (uri == null) {
                    return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "文件已丢失"));
                }
                return Mono.just(new DownloadTarget.RemoteUri(uri));
            });
    }

    private Mono<DownloadTarget> sharedOrPermalink(Attachment attachment) {
        return attachmentService.getSharedURL(attachment, SHARE_URL_TTL)
            .switchIfEmpty(Mono.defer(() -> attachmentService.getPermalink(attachment)))
            .map(uri -> (DownloadTarget) new DownloadTarget.RemoteUri(uri))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "文件已丢失")));
    }

    /** 仅当直链为绝对 http(s) 且与预签名 URL 的主机/端口不同（即配置了自定义域名）时采用。 */
    private static boolean isCustomDomainPermalink(URI permalink, URI shared) {
        if (permalink == null || shared == null) {
            return false;
        }
        var scheme = permalink.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            return false;
        }
        if (!StringUtils.hasText(permalink.getHost())
            || !StringUtils.hasText(shared.getHost())) {
            return false;
        }
        if (!permalink.getHost().equalsIgnoreCase(shared.getHost())) {
            return true;
        }
        return effectivePort(permalink) != effectivePort(shared);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static MediaType mediaTypeOf(Attachment attachment, ShareLink.Item item) {
        var value = attachment.getSpec() == null ? null
            : attachment.getSpec().getMediaType();
        if (!StringUtils.hasText(value)) {
            value = item == null ? null : item.getMediaType();
        }
        if (!StringUtils.hasText(value)) {
            return DEFAULT_MEDIA_TYPE;
        }
        try {
            return MediaType.parseMediaType(value);
        } catch (InvalidMediaTypeException e) {
            return DEFAULT_MEDIA_TYPE;
        }
    }

    private static String fileNameOf(String path) {
        if (!StringUtils.hasText(path)) {
            return "file";
        }
        var normalized = path.replace('\\', '/');
        var slash = normalized.lastIndexOf('/');
        var name = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        return name.isBlank() ? "file" : name;
    }

    private static boolean isNotFound(Throwable throwable) {
        return throwable instanceof ResponseStatusException rse
            && Objects.equals(rse.getStatusCode(), HttpStatus.NOT_FOUND);
    }
}
