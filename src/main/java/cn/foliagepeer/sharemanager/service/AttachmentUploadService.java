package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.util.Ids;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.core.extension.attachment.Group;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.index.query.Queries;

/**
 * 分享文件上传：统一落入 Halo 附件库（按分享隔离的隐藏 Group + 全局存储策略）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AttachmentUploadService {

    public static final String GROUP_PREFIX = "share-";

    /** 分享已不存在时的宽限期（沿用既有保守阈值）。 */
    private static final Duration ORPHAN_MIN_AGE = Duration.ofHours(24);

    /**
     * 分享仍在但条目未引用时的宽限期。
     * 必须显著大于单个上传批次的正常耗时，否则会误删进行中的批次文件。
     */
    private static final Duration UNREFERENCED_MIN_AGE = Duration.ofMinutes(15);

    /** 仅对创建时间在该窗口内的附件等待 finalizer：更早的附件 reconciler 早已处理完。 */
    private static final Duration RECENT_WINDOW = Duration.ofSeconds(60);

    /** finalizer 轮询的超时与间隔；非 final 便于测试注入缩短等待。 */
    private Duration finalizerWaitTimeout = Duration.ofSeconds(3);

    private Duration finalizerPollInterval = Duration.ofMillis(150);

    /** 存储文件名随机前缀长度：字符集 34 个，16 位约 81 bit 熵，无法枚举。 */
    private static final int STORAGE_PREFIX_LENGTH = 16;

    /** 存储文件名的 UTF-8 字节上限（Halo 为 255，留余量防长中文名触发文件系统限制）。 */
    private static final int MAX_FILENAME_BYTES = 240;

    private static final int MAX_EXTENSION_BYTES = 32;

    private final AttachmentService attachmentService;

    private final ReactiveExtensionClient client;

    private final ShareSettingsService shareSettingsService;

    private final ProtectedAttachmentRegistry protectedAttachmentRegistry;

    private final UploadBatchGuard uploadBatchGuard;

    public Mono<Attachment> upload(String shareName, String shareTitle, String displayPath,
                                   Flux<DataBuffer> content, MediaType mediaType) {
        return ensureGroup(shareName, shareTitle)
            .flatMap(groupName -> shareSettingsService.attachmentPolicyName()
                .flatMap(policyName -> attachmentService.upload(policyName, groupName,
                    storageFileNameOf(displayPath), content, mediaType))
                .flatMap(attachment -> tagAttachment(attachment, shareName,
                    fileNameOf(displayPath))
                    .doOnNext(att -> protectedAttachmentRegistry.protect(att,
                        ShareLink.SourceType.UPLOADED, shareName))
                    .onErrorResume(e -> deleteAttachment(
                        attachment.getMetadata().getName()).then(Mono.error(e)))
                    // 客户端在打 label 前断开：存储侧可能已创建附件记录，需独立清理
                    .doOnCancel(() -> deleteAttachment(attachment.getMetadata().getName())
                        .subscribe(null, e -> log.warn(
                            "上传取消后清理附件失败: {}",
                            attachment.getMetadata().getName(), e)))));
    }

    /**
     * 给上传附件打分享 label，供按分享精确查询（替代全表扫描）；
     * 同时把显示名恢复为原文件名（存储文件名带随机前缀）。
     */
    private Mono<Attachment> tagAttachment(Attachment attachment, String shareName,
                                           String displayName) {
        var name = attachment.getMetadata().getName();
        return Mono.defer(() -> client.fetch(Attachment.class, name).flatMap(fresh -> {
                var metadata = fresh.getMetadata();
                var labels = metadata.getLabels() == null
                    ? new HashMap<String, String>() : new HashMap<>(metadata.getLabels());
                labels.put(ShareManagerConstants.LABEL_SHARE_ATTACHMENT, shareName);
                metadata.setLabels(labels);
                if (fresh.getSpec() != null) {
                    fresh.getSpec().setDisplayName(displayName);
                }
                return client.update(fresh);
            }))
            .retryWhen(Retry.backoff(3, Duration.ofMillis(100))
                .filter(e -> e instanceof OptimisticLockingFailureException));
    }

    public Mono<String> ensureGroup(String shareName, String shareTitle) {
        var groupName = groupName(shareName);
        return client.fetch(Group.class, groupName)
            .map(group -> groupName)
            .switchIfEmpty(Mono.defer(() -> createGroup(groupName, shareTitle)));
    }

    private Mono<String> createGroup(String groupName, String shareTitle) {
        var group = new Group();
        var metadata = new Metadata();
        metadata.setName(groupName);
        var labels = new HashMap<String, String>();
        labels.put(Group.HIDDEN_LABEL, "true");
        metadata.setLabels(labels);
        group.setMetadata(metadata);
        group.setSpec(new Group.GroupSpec());
        group.getSpec().setDisplayName(StringUtils.hasText(shareTitle)
            ? "分享：" + shareTitle : "分享：" + groupName);
        return client.create(group)
            .map(created -> groupName)
            // 并发创建冲突时容忍并复用已存在的 Group
            .onErrorResume(e -> client.fetch(Group.class, groupName).map(existing -> groupName));
    }

    public static String groupName(String shareName) {
        return GROUP_PREFIX + shareName;
    }

    /**
     * Halo 附件文件名不允许包含路径分隔符：仅取展示路径的最后一段作为 filename。
     */
    static String fileNameOf(String displayPath) {
        if (!StringUtils.hasText(displayPath)) {
            return "file";
        }
        var normalized = displayPath.replace('\\', '/');
        var slash = normalized.lastIndexOf('/');
        var name = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        return name.isBlank() ? "file" : name;
    }

    /**
     * 交给存储策略的文件名：原文件名前加随机前缀，避免按原名猜出直链。
     *
     * <p>拼接后超过 UTF-8 字节上限时退化为「前缀+扩展名」，扩展名供存储策略校验 MIME。
     */
    static String storageFileNameOf(String displayPath) {
        var name = fileNameOf(displayPath);
        var prefix = Ids.randomId(STORAGE_PREFIX_LENGTH);
        var candidate = prefix + "-" + name;
        if (utf8Length(candidate) <= MAX_FILENAME_BYTES) {
            return candidate;
        }
        var dot = name.lastIndexOf('.');
        var extension = dot > 0 ? name.substring(dot) : "";
        if (utf8Length(extension) > MAX_EXTENSION_BYTES) {
            extension = "";
        }
        return prefix + extension;
    }

    private static int utf8Length(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    public static ShareLink.Item toItem(Attachment attachment, String path, long size) {
        var spec = attachment.getSpec();
        var item = new ShareLink.Item();
        item.setId(Ids.randomId(8));
        item.setPath(path);
        item.setSize(size);
        item.setMediaType(spec == null ? null : spec.getMediaType());
        item.setSourceType(ShareLink.SourceType.UPLOADED);
        item.setAttachmentName(attachment.getMetadata().getName());
        item.setPolicyName(spec == null ? null : spec.getPolicyName());
        return item;
    }

    /**
     * 删除单个 UPLOADED 附件。刚上传的附件 reconciler 可能尚未落库 finalizer，
     * 需等待 finalizer 出现后再删，否则记录先消失而物理文件残留。
     *
     * @return true 表示删除成功或附件本就不存在；false 表示删除失败
     */
    public Mono<Boolean> deleteAttachment(String attachmentName) {
        if (!StringUtils.hasText(attachmentName)) {
            return Mono.just(false);
        }
        return Mono.defer(() -> awaitFinalizer(attachmentName)
                .flatMap(ready -> ready
                    ? client.fetch(Attachment.class, attachmentName).flatMap(client::delete)
                    : deleteWithResourceCleanup(attachmentName))
                .map(deleted -> true)
                .defaultIfEmpty(true))
            .onErrorResume(e -> {
                log.warn("删除附件失败: {}", attachmentName, e);
                return Mono.just(false);
            });
    }

    /**
     * finalizer 未就绪时轮询等待；超时返回 false 走降级删除。
     * 附件已消失视为就绪（后续删除链以空完成收尾）。
     */
    private Mono<Boolean> awaitFinalizer(String attachmentName) {
        return client.fetch(Attachment.class, attachmentName)
            .map(AttachmentUploadService::needsFinalizerWait)
            .defaultIfEmpty(false)
            .flatMap(needWait -> {
                if (!needWait) {
                    return Mono.just(true);
                }
                return Flux.interval(Duration.ZERO, finalizerPollInterval)
                    .flatMap(tick -> client.fetch(Attachment.class, attachmentName)
                        .map(AttachmentUploadService::hasFinalizer)
                        .defaultIfEmpty(true))
                    .filter(Boolean::booleanValue)
                    .next()
                    .timeout(finalizerWaitTimeout, Mono.just(false))
                    .defaultIfEmpty(false);
            });
    }

    private static boolean needsFinalizerWait(Attachment attachment) {
        var metadata = attachment.getMetadata();
        if (metadata == null || metadata.getCreationTimestamp() == null) {
            // 仅 mock 场景缺少创建时间，跳过等待
            return false;
        }
        if (hasFinalizer(attachment)) {
            return false;
        }
        return metadata.getCreationTimestamp().isAfter(Instant.now().minus(RECENT_WINDOW));
    }

    private static boolean hasFinalizer(Attachment attachment) {
        var metadata = attachment.getMetadata();
        if (metadata == null || metadata.getFinalizers() == null) {
            return false;
        }
        return metadata.getFinalizers().contains(Constant.FINALIZER_NAME);
    }

    /**
     * finalizer 超时未就绪时的降级：先让存储策略 handler 删除底层文件（local 与对象存储一致），
     * 再删记录。行为对齐 AttachmentReconciler#cleanUpResources。
     */
    private Mono<Attachment> deleteWithResourceCleanup(String attachmentName) {
        return client.fetch(Attachment.class, attachmentName)
            .flatMap(attachment -> attachmentService.delete(attachment)
                .onErrorResume(AttachmentUploadService::isExtensionNotFound, e -> {
                    log.warn("跳过清理附件资源 {}: {}，仍删除记录",
                        attachmentName, e.getMessage());
                    return Mono.empty();
                })
                // 删记录前重新 fetch：清理期间 reconciler 可能已写入新 version 或补上 finalizer；
                // 只重试「重取 + 删除」，attachmentService.delete 不参与重试
                .then(client.fetch(Attachment.class, attachmentName)
                    .flatMap(client::delete)
                    .retryWhen(Retry.backoff(3, Duration.ofMillis(100))
                        .filter(e -> e instanceof OptimisticLockingFailureException))))
            .doOnNext(deleted -> log.error(
                "附件 {} 的 finalizer 超时未就绪，已降级为清理存储资源后删除记录",
                attachmentName));
    }

    /** ExtensionNotFoundException 位于 Halo application 模块，不在插件编译期 classpath，按类型名判定。 */
    private static boolean isExtensionNotFound(Throwable e) {
        return "ExtensionNotFoundException".equals(Exceptions.unwrap(e).getClass().getSimpleName());
    }

    /**
     * 清理本批次已上传但未写入分享的附件（失败回滚）。
     * 删除成功才移出保护索引；label 缺失时不 unprotect，保持 fail-closed。
     */
    public Mono<Void> cleanup(List<Attachment> attachments) {
        return Flux.fromIterable(attachments)
            .concatMap(attachment -> {
                var attachmentName = attachment.getMetadata().getName();
                var shareName = shareNameOf(attachment);
                return deleteAttachment(attachmentName)
                    .doOnNext(deleted -> {
                        if (Boolean.TRUE.equals(deleted) && shareName != null) {
                            protectedAttachmentRegistry.unprotect(attachmentName, shareName);
                        }
                    });
            })
            .collectList()
            .doOnNext(results -> logCleanupResult("清理回滚附件", results))
            .then();
    }

    private static void logCleanupResult(String action, List<Boolean> results) {
        long failed = results.stream().filter(ok -> !ok).count();
        if (failed > 0) {
            log.warn("{}：成功 {} 个，失败 {} 个", action,
                results.size() - failed, failed);
        }
    }

    /**
     * 删除分享下的全部上传附件（按 label 查询，并二次校验 Group 隔离）与 Group 本身。
     * 仅本插件上传（UPLOADED）的附件会被打 label 并进入分享 Group；ATTACHMENT 引用不受影响。
     *
     * <p>label 查询为空时，按 {@code spec.groupName} 字段索引做一次精确查询兜底
     * label 机制上线前或 label 写入失败的存量附件；仅当字段查询失败（例如索引
     * 未注册）时才回退全表扫描，避免删除空分享时为每次删除扫描整个附件库。
     */
    public Mono<Void> deleteShareAttachmentsAndGroup(String shareName) {
        var groupName = groupName(shareName);
        return attachmentsOfShare(shareName)
            .concatMap(attachment -> {
                var attachmentName = attachment.getMetadata().getName();
                return deleteAttachment(attachmentName)
                    .doOnNext(deleted -> {
                        // 仅删除成功才释放直链保护；失败保持保护，等待孤儿扫描重试
                        if (Boolean.TRUE.equals(deleted)) {
                            protectedAttachmentRegistry.unprotect(attachmentName, shareName);
                        }
                    });
            })
            .collectList()
            .doOnNext(results -> logCleanupResult("清理分享附件", results))
            .onErrorResume(e -> {
                log.warn("清理分享附件失败: {}", groupName, e);
                return Mono.just(List.<Boolean>of());
            })
            .then(deleteGroup(groupName));
    }

    /**
     * 保留分享附件：解除 Group 归属并打保留标记，随后删除 Group。
     * 对齐官方「删除分组」行为，附件变为未分组、可在附件库中管理。
     */
    public Mono<Void> retainShareAttachmentsAndDeleteGroup(String shareName) {
        var groupName = groupName(shareName);
        var failed = new AtomicInteger();
        return attachmentsOfShare(shareName)
            .concatMap(attachment -> releaseFromGroup(attachment)
                .doOnNext(released -> protectedAttachmentRegistry.unprotect(
                    released.getMetadata().getName(), shareName))
                .doOnError(e -> failed.incrementAndGet())
                .onErrorResume(e -> {
                    log.warn("保留附件失败: {}", attachment.getMetadata().getName(), e);
                    return Mono.empty();
                }))
            .collectList()
            .flatMap(released -> {
                if (failed.get() > 0) {
                    // 仍有附件指向该 Group：保留 Group，避免附件成为孤儿后被扫描删除
                    log.warn("{} 个附件保留失败，保留附件组 {} 以免附件成为孤儿",
                        failed.get(), groupName);
                    return Mono.empty();
                }
                if (!released.isEmpty()) {
                    log.info("保留 {} 个分享附件并解除分组: {}", released.size(), groupName);
                }
                return deleteGroup(groupName);
            });
    }

    /**
     * 保留单个附件：解除分组、移除分享 label 并打保留标记。
     *
     * @return true 表示成功解除分组或附件已不存在；false 表示失败（调用方据此决定是否移出保护索引）
     */
    public Mono<Boolean> retainAttachment(String attachmentName) {
        if (!StringUtils.hasText(attachmentName)) {
            return Mono.just(false);
        }
        return client.fetch(Attachment.class, attachmentName)
            .flatMap(this::releaseFromGroup)
            .map(released -> true)
            .defaultIfEmpty(true)
            .onErrorResume(e -> {
                log.warn("保留附件失败: {}", attachmentName, e);
                return Mono.just(false);
            });
    }

    private Mono<Attachment> releaseFromGroup(Attachment attachment) {
        var name = attachment.getMetadata().getName();
        return Mono.defer(() -> client.fetch(Attachment.class, name).flatMap(fresh -> {
                var spec = fresh.getSpec();
                if (spec != null) {
                    spec.setGroupName(null);
                }
                var metadata = fresh.getMetadata();
                var labels = metadata.getLabels() == null
                    ? new HashMap<String, String>() : new HashMap<>(metadata.getLabels());
                labels.remove(ShareManagerConstants.LABEL_SHARE_ATTACHMENT);
                labels.put(ShareManagerConstants.LABEL_SHARE_RETAINED, "true");
                metadata.setLabels(labels);
                return client.update(fresh);
            }))
            .retryWhen(Retry.backoff(3, Duration.ofMillis(100))
                .filter(e -> e instanceof OptimisticLockingFailureException
                    || e.getClass().getSimpleName().contains("Conflict")));
    }

    private Mono<Void> deleteGroup(String groupName) {
        return client.fetch(Group.class, groupName)
            .flatMap(client::delete)
            .onErrorResume(e -> {
                log.warn("删除分享附件组失败: {}", groupName, e);
                return Mono.empty();
            })
            .then();
    }

    public boolean shouldDelete() {
        return shareSettingsService.shouldDeleteShareAttachments();
    }

    /** 分享状态快照：是否存在 + 该分享条目引用的附件名集合。 */
    private record ShareState(boolean exists, Set<String> referenced) {
    }

    /** 扫描并清理孤儿附件：带分享 label、无保留标记、且未被分享条目引用的附件。 */
    public Mono<Long> cleanupOrphanAttachments() {
        var options = ListOptions.builder()
            .labelSelector()
            .exists(ShareManagerConstants.LABEL_SHARE_ATTACHMENT)
            .end()
            .build();
        return client.listAll(Attachment.class, options, Sort.unsorted())
            .filter(attachment -> !isRetained(attachment))
            .concatMap(this::deleteIfOrphan)
            .filter(Boolean::booleanValue)
            .count()
            .doOnNext(count -> {
                if (count > 0) {
                    log.info("清理孤儿附件 {} 个", count);
                }
            });
    }

    private Mono<Boolean> deleteIfOrphan(Attachment attachment) {
        var attachmentName = attachment.getMetadata().getName();
        var shareName = shareNameOf(attachment);
        if (!StringUtils.hasText(shareName)) {
            return Mono.just(false);
        }
        if (uploadBatchGuard.isActive(shareName)) {
            // 批量上传/解压进行中：仅打 label 尚未写入分享条目，跳过本轮扫描
            return Mono.just(false);
        }
        return client.fetch(ShareLink.class, shareName)
            .map(link -> new ShareState(true, referencedNames(link)))
            .defaultIfEmpty(new ShareState(false, Set.of()))
            // 读取失败时按「存在且已引用」处理，避免误删正常附件
            .onErrorResume(e -> {
                log.warn("读取分享失败，跳过孤儿清理: {}", shareName, e);
                return Mono.just(new ShareState(true, Set.of(attachmentName)));
            })
            .flatMap(state -> {
                if (state.referenced().contains(attachmentName)) {
                    return Mono.just(false);
                }
                var grace = state.exists() ? UNREFERENCED_MIN_AGE : ORPHAN_MIN_AGE;
                if (!isOldEnough(attachment, grace)) {
                    return Mono.just(false);
                }
                return deleteAttachment(attachmentName)
                    .doOnNext(deleted -> {
                        if (Boolean.TRUE.equals(deleted)) {
                            protectedAttachmentRegistry.unprotect(attachmentName, shareName);
                        }
                    });
            });
    }

    private static Set<String> referencedNames(ShareLink link) {
        var items = link.getSpec() == null ? null : link.getSpec().getItems();
        if (items == null) {
            return Set.of();
        }
        return items.stream()
            .map(ShareLink.Item::getAttachmentName)
            .filter(StringUtils::hasText)
            .collect(Collectors.toSet());
    }

    private Flux<Attachment> attachmentsOfShare(String shareName) {
        var groupName = groupName(shareName);
        var options = ListOptions.builder()
            .labelSelector()
            .eq(ShareManagerConstants.LABEL_SHARE_ATTACHMENT, shareName)
            .end()
            .build();
        return client.listAll(Attachment.class, options, Sort.unsorted())
            .filter(attachment -> belongsToGroup(attachment, groupName))
            .collectList()
            .flatMapMany(labeled -> {
                if (!labeled.isEmpty()) {
                    return Flux.fromIterable(labeled);
                }
                return attachmentsByGroup(groupName);
            });
    }

    private static boolean isOldEnough(Attachment attachment, Duration minAge) {
        var created = attachment.getMetadata().getCreationTimestamp();
        // creationTimestamp 缺失时保守跳过，避免误删在途附件
        return created != null && created.isBefore(Instant.now().minus(minAge));
    }

    private static boolean isRetained(Attachment attachment) {
        var labels = attachment.getMetadata().getLabels();
        return labels != null
            && "true".equals(labels.get(ShareManagerConstants.LABEL_SHARE_RETAINED));
    }

    private static String shareNameOf(Attachment attachment) {
        var labels = attachment.getMetadata().getLabels();
        return labels == null ? null
            : labels.get(ShareManagerConstants.LABEL_SHARE_ATTACHMENT);
    }

    private Flux<Attachment> attachmentsByGroup(String groupName) {
        return Flux.defer(() -> {
                var groupOptions = ListOptions.builder()
                    .fieldQuery(Queries.equal("spec.groupName", groupName))
                    .build();
                return client.listAll(Attachment.class, groupOptions, Sort.unsorted())
                    .filter(attachment -> belongsToGroup(attachment, groupName));
            })
            .onErrorResume(e -> {
                log.warn("按 Group 字段查询附件失败，回退全表扫描: {}", groupName, e);
                return Flux.defer(() -> client.listAll(Attachment.class, new ListOptions(),
                        Sort.unsorted()))
                    .filter(attachment -> belongsToGroup(attachment, groupName));
            });
    }

    private static boolean belongsToGroup(Attachment attachment, String groupName) {
        return attachment.getSpec() != null
            && groupName.equals(attachment.getSpec().getGroupName());
    }
}
