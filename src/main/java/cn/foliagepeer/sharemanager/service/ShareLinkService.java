package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.util.FileNames;
import cn.foliagepeer.sharemanager.util.Ids;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.index.query.Queries;

@Slf4j
@Service
public class ShareLinkService {

    private static final Pattern SLUG_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{2,64}$");

    private static final Pattern PASSWORD_PATTERN = Pattern.compile("^[a-zA-Z0-9]{4,8}$");

    /** 描述长度上限；标题为 200，描述放宽到 1000。 */
    private static final int MAX_DESCRIPTION_LENGTH = 1000;

    private final ReactiveExtensionClient client;

    private final ShareTokenService tokenService;

    private final ShareStatsService statsService;

    private final AttachmentUploadService attachmentUploadService;

    private final ProtectedAttachmentRegistry protectedAttachmentRegistry;

    private final Semaphore slugLock = new Semaphore(1);

    public ShareLinkService(ReactiveExtensionClient client,
        ShareTokenService tokenService,
        ShareStatsService statsService,
        AttachmentUploadService attachmentUploadService,
        ProtectedAttachmentRegistry protectedAttachmentRegistry) {
        this.client = client;
        this.tokenService = tokenService;
        this.statsService = statsService;
        this.attachmentUploadService = attachmentUploadService;
        this.protectedAttachmentRegistry = protectedAttachmentRegistry;
    }

    public record CreateRequest(String title, String description, Boolean passwordEnabled,
                                String password, Instant expiresAt, Boolean enabled,
                                String slug) {
    }

    public record UpdateRequest(String title, String description, Boolean passwordEnabled,
                                String password, Instant expiresAt, Boolean enabled,
                                String slug) {
    }

    public Mono<ShareLink> create(CreateRequest request) {
        return withSlugLock(() -> {
            var title = normalizeTitle(request.title());
            if (title == null) {
                return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "标题不能为空且不超过 200 字符"));
            }
            boolean passwordEnabled = Boolean.TRUE.equals(request.passwordEnabled());
            String plainPassword = null;
            if (passwordEnabled) {
                plainPassword = StringUtils.hasText(request.password())
                    ? request.password().trim() : tokenService.generatePassword();
                if (!PASSWORD_PATTERN.matcher(plainPassword).matches()) {
                    return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "提取码需为 4-8 位字母或数字"));
                }
            }
            var finalPlain = plainPassword;
            Mono<String> slugMono =
                StringUtils.hasText(request.slug()) && !request.slug().isBlank()
                    ? validateAndCheckSlug(request.slug().trim(), null)
                    : generateUniqueSlug();
            return slugMono.flatMap(slug -> {
                var link = new ShareLink();
                var metadata = new Metadata();
                metadata.setName(Ids.randomId(8));
                link.setMetadata(metadata);
                var spec = link.getSpec();
                spec.setTitle(title);
                spec.setDescription(normalizeDescription(request.description()));
                spec.setSlug(slug);
                spec.setPasswordEnabled(passwordEnabled);
                if (passwordEnabled) {
                    spec.setPasswordEnc(tokenService.encryptPassword(finalPlain));
                    spec.setPasswordFingerprint(tokenService.fingerprint(finalPlain));
                }
                spec.setExpiresAt(request.expiresAt());
                spec.setEnabled(request.enabled() == null || request.enabled());
                spec.setItems(new ArrayList<>());
                if (passwordEnabled) {
                    markFingerprintMigrated(link);
                }
                return client.create(link)
                    .flatMap(created -> statsService
                        .ensureStat(created.getMetadata().getName())
                        .thenReturn(created));
            });
        });
    }

    public Mono<ShareLink> updateAttributes(String name, UpdateRequest request) {
        return withSlugLock(() -> retryConflict(() -> findByName(name).flatMap(link -> {
            var spec = link.getSpec();
            if (request.title() != null) {
                var title = normalizeTitle(request.title());
                if (title == null) {
                    return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "标题不能为空且不超过 200 字符"));
                }
                spec.setTitle(title);
            }
            spec.setDescription(normalizeDescription(request.description()));
            spec.setExpiresAt(request.expiresAt());
            if (request.enabled() != null) {
                spec.setEnabled(request.enabled());
            }
            Mono<String> slugMono = Mono.just(spec.getSlug());
            if (StringUtils.hasText(request.slug())
                && !request.slug().trim().equals(spec.getSlug())) {
                slugMono = validateAndCheckSlug(request.slug().trim(), name);
            }
            return slugMono.flatMap(slug -> {
                spec.setSlug(slug);
                if (request.passwordEnabled() != null) {
                    if (!request.passwordEnabled()) {
                        spec.setPasswordEnabled(false);
                        spec.setPasswordEnc(null);
                        spec.setPasswordFingerprint(null);
                    } else {
                        String plain = null;
                        if (StringUtils.hasText(request.password())) {
                            plain = request.password().trim();
                            if (!PASSWORD_PATTERN.matcher(plain).matches()) {
                                return Mono.<ShareLink>error(
                                    new ResponseStatusException(HttpStatus.BAD_REQUEST,
                                        "提取码需为 4-8 位字母或数字"));
                            }
                        } else if (!spec.isPasswordEnabled()
                            || spec.getPasswordEnc() == null) {
                            plain = tokenService.generatePassword();
                        }
                        if (plain != null) {
                            spec.setPasswordEnc(tokenService.encryptPassword(plain));
                            spec.setPasswordFingerprint(tokenService.fingerprint(plain));
                            markFingerprintMigrated(link);
                        }
                        spec.setPasswordEnabled(true);
                    }
                }
                return client.update(link);
            });
        })));
    }

    public Mono<ShareLink> appendItems(String name, List<ShareLink.Item> newItems) {
        if (newItems == null || newItems.isEmpty()) {
            return findByName(name);
        }
        return retryConflict(() -> findByName(name).flatMap(link -> {
                var items = new ArrayList<>(link.getSpec().getItems() == null
                    ? List.<ShareLink.Item>of() : link.getSpec().getItems());
                var paths = new HashSet<String>();
                var referencedAttachments = new HashSet<String>();
                for (var item : items) {
                    paths.add(item.getPath());
                    if (item.getSourceType() == ShareLink.SourceType.ATTACHMENT
                        && StringUtils.hasText(item.getAttachmentName())) {
                        referencedAttachments.add(item.getAttachmentName());
                    }
                }
                for (var item : newItems) {
                    // 同一附件在同一分享内只保留一个引用，避免重复导入
                    if (item.getSourceType() == ShareLink.SourceType.ATTACHMENT
                        && StringUtils.hasText(item.getAttachmentName())
                        && !referencedAttachments.add(item.getAttachmentName())) {
                        continue;
                    }
                    item.setPath(FileNames.uniquePath(item.getPath(), paths));
                    paths.add(item.getPath());
                    items.add(item);
                }
                link.getSpec().setItems(items);
                return client.update(link);
            }))
            // 更新可能已落库但响应丢失：清理前重读 spec，只删除未被引用的文件
            .onErrorResume(e -> findByName(name)
                .map(link -> {
                    var committed = link.getSpec().getItems() == null ? Set.<String>of()
                        : link.getSpec().getItems().stream()
                            .map(ShareLink.Item::getId).collect(Collectors.toSet());
                    return newItems.stream()
                        .filter(item -> !committed.contains(item.getId()))
                        .toList();
                })
                .onErrorResume(lookupError -> {
                    if (lookupError instanceof ResponseStatusException rse
                        && rse.getStatusCode().value() == HttpStatus.NOT_FOUND.value()) {
                        return Mono.just(newItems);
                    }
                    log.warn("清理前读取分享失败，跳过清理: {}", name, lookupError);
                    return Mono.just(List.<ShareLink.Item>of());
                })
                .flatMap(orphans -> cleanupOrphanItems(name, orphans))
                .then(Mono.error(e)));
    }

    private Mono<Void> cleanupOrphanItems(String shareName, List<ShareLink.Item> items) {
        return Flux.fromIterable(items)
            .concatMap(item -> {
                if (item.getSourceType() == ShareLink.SourceType.UPLOADED
                    && item.getAttachmentName() != null) {
                    return attachmentUploadService
                        .deleteAttachment(item.getAttachmentName())
                        .doOnNext(deleted -> {
                            if (Boolean.TRUE.equals(deleted)) {
                                protectedAttachmentRegistry.unprotect(
                                    item.getAttachmentName(), shareName);
                            }
                        })
                        .then();
                }
                return Mono.empty();
            })
            .onErrorResume(e -> {
                log.warn("清理孤儿文件失败: {}", shareName, e);
                return Mono.empty();
            })
            .then();
    }

    public Mono<ShareLink> removeItem(String name, String itemId) {
        return retryConflict(() -> findByName(name).flatMap(link -> {
            var items = new ArrayList<>(link.getSpec().getItems() == null
                ? List.<ShareLink.Item>of() : link.getSpec().getItems());
            var target = items.stream()
                .filter(item -> itemId.equals(item.getId()))
                .findFirst()
                .orElse(null);
            if (target == null) {
                return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "文件不存在"));
            }
            items.remove(target);
            link.getSpec().setItems(items);
            return client.update(link)
                .flatMap(updated -> {
                    var stillReferenced = hasRemainingReference(updated.getSpec().getItems(),
                        target.getAttachmentName());
                    return cleanupRemovedItem(name, target, stillReferenced)
                        .thenReturn(updated);
                });
        })).flatMap(updated -> statsService.deleteFileStat(name, itemId)
            .onErrorResume(e -> {
                log.warn("清理文件统计失败: {}-{}", name, itemId, e);
                return Mono.empty();
            })
            .thenReturn(updated));
    }

    private static boolean hasRemainingReference(List<ShareLink.Item> remaining,
                                           String attachmentName) {
        if (!StringUtils.hasText(attachmentName) || remaining == null) {
            return false;
        }
        return remaining.stream()
            .anyMatch(item -> attachmentName.equals(item.getAttachmentName()));
    }

    private Mono<Void> cleanupRemovedItem(String shareName, ShareLink.Item item,
                                          boolean stillReferenced) {
        var attachmentName = item.getAttachmentName();
        if (attachmentName == null || stillReferenced) {
            // 仍有条目引用同一附件：保留附件与直链保护
            return Mono.empty();
        }
        // 引用（ATTACHMENT 来源）：附件本身不动，仅移除该分享的引用
        if (item.getSourceType() != ShareLink.SourceType.UPLOADED) {
            protectedAttachmentRegistry.unprotect(attachmentName, shareName);
            return Mono.empty();
        }
        // 本插件上传：先删/保留附件，成功后才移出保护索引（失败则保持保护，避免直链泄露）
        return attachmentUploadService.shouldDelete()
            ? attachmentUploadService.deleteAttachment(attachmentName)
                .doOnNext(deleted -> {
                    if (Boolean.TRUE.equals(deleted)) {
                        protectedAttachmentRegistry.unprotect(attachmentName, shareName);
                    }
                })
                .then()
            : attachmentUploadService.retainAttachment(attachmentName)
                .doOnNext(retained -> {
                    if (Boolean.TRUE.equals(retained)) {
                        protectedAttachmentRegistry.unprotect(attachmentName, shareName);
                    }
                })
                .then();
    }

    public Mono<Void> delete(String name) {
        return findByName(name)
            .flatMap(link -> {
                var importedAttachments = link.getSpec().getItems() == null
                    ? List.<String>of()
                    : link.getSpec().getItems().stream()
                        .filter(item -> item.getSourceType()
                            == ShareLink.SourceType.ATTACHMENT)
                        .map(ShareLink.Item::getAttachmentName)
                        .filter(StringUtils::hasText)
                        .distinct()
                        .toList();
                return client.delete(link)
                    .then(Mono.defer(() -> attachmentUploadService.shouldDelete()
                        ? attachmentUploadService.deleteShareAttachmentsAndGroup(name)
                        : attachmentUploadService.retainShareAttachmentsAndDeleteGroup(name)))
                    // 上传附件在清理成功时逐个释放；导入引用随分享删除统一释放
                    .then(Mono.fromRunnable(() -> importedAttachments.forEach(attachment ->
                        protectedAttachmentRegistry.unprotect(attachment, name))))
                    .then(statsService.deleteStats(name));
            });
    }

    public record FingerprintMigrationResult(long scanned, long migrated, long failed) {
    }

    /**
     * 将存量分享的无盐 SHA-256 指纹迁移为 HMAC 指纹（幂等，按 label 标记已迁移）。
     */
    public Mono<FingerprintMigrationResult> migrateLegacyFingerprints() {
        return client.listAll(ShareLink.class, new ListOptions(), Sort.unsorted())
            .filter(this::needsFingerprintMigration)
            .concatMap(this::migrateFingerprint)
            .collectList()
            .map(results -> new FingerprintMigrationResult(
                results.size(),
                results.stream().filter(Boolean.TRUE::equals).count(),
                results.stream().filter(Boolean.FALSE::equals).count()))
            .doOnNext(result -> {
                if (result.failed() > 0) {
                    log.warn("提取码指纹迁移完成：扫描 {} 条，迁移 {} 条，失败 {} 条",
                        result.scanned(), result.migrated(), result.failed());
                } else {
                    log.info("提取码指纹迁移完成：扫描 {} 条，迁移 {} 条，失败 {} 条",
                        result.scanned(), result.migrated(), result.failed());
                }
            });
    }

    private boolean needsFingerprintMigration(ShareLink link) {
        var labels = link.getMetadata().getLabels();
        return link.getSpec().isPasswordEnabled()
            && link.getSpec().getPasswordEnc() != null
            && (labels == null
            || !"true".equals(labels.get(ShareManagerConstants.LABEL_FINGERPRINT_MIGRATED)));
    }

    private Mono<Boolean> migrateFingerprint(ShareLink link) {
        var name = link.getMetadata().getName();
        return retryConflict(() -> client.fetch(ShareLink.class, name).flatMap(fresh -> {
                var plain = tokenService.decryptPassword(fresh.getSpec().getPasswordEnc());
                fresh.getSpec().setPasswordFingerprint(tokenService.fingerprint(plain));
                markFingerprintMigrated(fresh);
                return client.update(fresh);
            }))
            .doOnNext(updated -> log.info("已迁移提取码指纹: {}", name))
            .thenReturn(true)
            .onErrorResume(e -> {
                log.warn("迁移提取码指纹失败: {}", name, e);
                return Mono.just(false);
            });
    }

    private static void markFingerprintMigrated(ShareLink link) {
        var metadata = link.getMetadata();
        var labels = metadata.getLabels() == null
            ? new HashMap<String, String>() : metadata.getLabels();
        labels.put(ShareManagerConstants.LABEL_FINGERPRINT_MIGRATED, "true");
        metadata.setLabels(labels);
    }

    public Mono<ShareLink> findByName(String name) {
        return client.fetch(ShareLink.class, name)
            .switchIfEmpty(Mono.error(
                new ResponseStatusException(HttpStatus.NOT_FOUND, "分享不存在")));
    }

    public Mono<ShareLink> findBySlug(String slug) {
        if (slug == null || slug.isBlank()) {
            return Mono.empty();
        }
        var options = ListOptions.builder()
            .fieldQuery(Queries.equal("spec.slug", slug))
            .build();
        return client.listAll(ShareLink.class, options, Sort.unsorted()).next();
    }

    public static void assertAvailable(ShareLink link) {
        if (link == null || !link.getSpec().isEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "分享不存在");
        }
        var expiresAt = link.getSpec().getExpiresAt();
        if (expiresAt != null && !Instant.now().isBefore(expiresAt)) {
            throw new ResponseStatusException(HttpStatus.GONE, "分享已过期");
        }
    }

    public void authorize(ShareLink link, String token) {
        if (!link.getSpec().isPasswordEnabled()) {
            return;
        }
        var payload = tokenService.parseToken(token)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                "访问令牌无效，请先输入提取码"));
        if (!Objects.equals(link.getMetadata().getName(), payload.shareName())
            || !Objects.equals(normalizeFingerprint(link.getSpec().getPasswordFingerprint()),
            normalizeFingerprint(payload.passwordFingerprint()))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                "访问令牌无效，请重新输入提取码");
        }
    }

    private static String normalizeFingerprint(String fingerprint) {
        return fingerprint == null ? "" : fingerprint;
    }

    public String issueToken(ShareLink link) {
        return tokenService.issueToken(link.getMetadata().getName(),
            link.getSpec().getPasswordFingerprint());
    }

    public boolean verifyPassword(ShareLink link, String plainPassword) {
        if (!link.getSpec().isPasswordEnabled()) {
            return true;
        }
        var enc = link.getSpec().getPasswordEnc();
        if (enc == null || plainPassword == null) {
            return false;
        }
        try {
            return java.security.MessageDigest.isEqual(
                tokenService.decryptPassword(enc).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                plainPassword.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.warn("校验提取码失败", e);
            return false;
        }
    }

    public String decryptPasswordForAdmin(ShareLink link) {
        if (!link.getSpec().isPasswordEnabled() || link.getSpec().getPasswordEnc() == null) {
            return null;
        }
        try {
            return tokenService.decryptPassword(link.getSpec().getPasswordEnc());
        } catch (Exception e) {
            log.warn("解密提取码失败: {}", link.getMetadata().getName(), e);
            return null;
        }
    }

    private Mono<String> validateAndCheckSlug(String slug, String excludeName) {
        if (!SLUG_PATTERN.matcher(slug).matches()) {
            return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "链接标识需为 2-64 位字母、数字、- 或 _"));
        }
        return findBySlug(slug)
            .filter(existing -> excludeName == null
                || !excludeName.equals(existing.getMetadata().getName()))
            .hasElement()
            .flatMap(conflict -> conflict
                ? Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                    "链接标识已被使用"))
                : Mono.just(slug));
    }

    private Mono<String> generateUniqueSlug() {
        return generateUniqueSlug(0);
    }

    private Mono<String> generateUniqueSlug(int attempt) {
        if (attempt >= 10) {
            return Mono.error(new IllegalStateException("无法生成唯一链接标识"));
        }
        var candidate = Ids.randomId(8);
        return findBySlug(candidate).hasElement()
            .flatMap(exists -> exists ? generateUniqueSlug(attempt + 1)
                : Mono.just(candidate));
    }

    private <T> Mono<T> withSlugLock(Supplier<Mono<T>> action) {
        return Mono.usingWhen(
            Mono.fromCallable(() -> {
                slugLock.acquire();
                return Boolean.TRUE;
            }).subscribeOn(Schedulers.boundedElastic()),
            ignored -> action.get(),
            ignored -> Mono.fromRunnable(slugLock::release));
    }

    private <T> Mono<T> retryConflict(Supplier<Mono<T>> action) {
        return Mono.defer(action)
            .retryWhen(Retry.backoff(3, Duration.ofMillis(100))
                .filter(this::isConflict)
                .doBeforeRetry(signal ->
                    log.warn("乐观锁冲突，准备重试: {}", signal.failure().getMessage())));
    }

    private boolean isConflict(Throwable throwable) {
        if (throwable instanceof OptimisticLockingFailureException) {
            return true;
        }
        return throwable.getClass().getSimpleName().contains("Conflict");
    }

    /** 描述可为空（表示清空）；超长或含控制字符（除 \n\r\t）时抛 400。 */
    private static String normalizeDescription(String description) {
        if (description == null) {
            return null;
        }
        var trimmed = description.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > MAX_DESCRIPTION_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "描述不能超过 " + MAX_DESCRIPTION_LENGTH + " 字符");
        }
        if (trimmed.chars().anyMatch(ShareLinkService::isRejectedControlChar)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "描述不能包含控制字符");
        }
        return trimmed;
    }

    private static boolean isRejectedControlChar(int c) {
        return Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t';
    }

    private static String normalizeTitle(String title) {
        if (title == null) {
            return null;
        }
        var trimmed = title.trim();
        if (trimmed.isEmpty() || trimmed.length() > 200) {
            return null;
        }
        return trimmed;
    }
}
