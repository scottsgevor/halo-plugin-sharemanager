package cn.foliagepeer.sharemanager.endpoint;

import static org.springframework.http.MediaType.APPLICATION_JSON;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.model.ShareStat;
import cn.foliagepeer.sharemanager.service.AttachmentUploadService;
import cn.foliagepeer.sharemanager.service.ProtectedAttachmentRegistry;
import cn.foliagepeer.sharemanager.service.ShareFileStorage;
import cn.foliagepeer.sharemanager.service.ShareLinkService;
import cn.foliagepeer.sharemanager.service.ShareSettingsService;
import cn.foliagepeer.sharemanager.service.ShareStatsService;
import cn.foliagepeer.sharemanager.service.ShareZipService;
import cn.foliagepeer.sharemanager.service.UploadBatchGuard;
import cn.foliagepeer.sharemanager.util.FileNames;
import cn.foliagepeer.sharemanager.util.Ids;
import cn.foliagepeer.sharemanager.util.PasswordAccessPolicy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.index.query.Condition;
import run.halo.app.extension.index.query.Queries;

@Slf4j
@Component
@RequiredArgsConstructor
public class ShareConsoleEndpoint implements CustomEndpoint {

    private final ShareLinkService shareLinkService;

    private final ShareStatsService shareStatsService;

    private final AttachmentUploadService attachmentUploadService;

    private final ShareZipService shareZipService;

    private final ShareSettingsService shareSettingsService;

    private final ReactiveExtensionClient client;

    private final ProtectedAttachmentRegistry protectedAttachmentRegistry;

    private final ShareLinkVoMapper voMapper;

    private final PasswordAccessPolicy passwordAccessPolicy;

    private final UploadBatchGuard uploadBatchGuard;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/config", this::getConfig)
            .PUT("/config", this::updateConfig)
            .GET("/sharelinks", this::listShareLinks)
            .POST("/sharelinks", this::createShareLink)
            .GET("/sharelinks/{name}", this::getShareLink)
            .PUT("/sharelinks/{name}", this::updateShareLink)
            .DELETE("/sharelinks/{name}", this::deleteShareLink)
            .POST("/sharelinks/{name}/upload", this::uploadItems)
            .POST("/sharelinks/{name}/unzip", this::unzipItems)
            .POST("/sharelinks/{name}/import", this::importAttachments)
            .DELETE("/sharelinks/{name}/items/{itemId}", this::removeItem)
            .GET("/sharelinks/{name}/stats", this::getStats)
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion(ShareManagerConstants.CONSOLE_API_GROUP,
            ShareManagerConstants.VERSION);
    }

    Mono<ServerResponse> getConfig(ServerRequest request) {
        // 存储策略属于内部基础设施信息，仅 manage 角色可见
        return passwordAccessPolicy.mayManage()
            .flatMap(canManage -> configBody(canManage)
                .flatMap(body -> ServerResponse.ok().contentType(APPLICATION_JSON)
                    .bodyValue(body)));
    }

    Mono<Map<String, Object>> configBody(boolean canManage) {
        var current = shareSettingsService.current();
        var body = new HashMap<String, Object>();
        body.put("sharePrefix", current.prefix());
        body.put("configuredPrefix", current.configuredPrefix());
        body.put("valid", current.valid());
        // 行为开关而非基础设施信息，view 角色同样返回
        body.put("deleteShareAttachments",
            shareSettingsService.shouldDeleteShareAttachments());
        if (!canManage) {
            body.put("attachmentPolicy", "");
            body.put("availablePolicies", List.of());
            return Mono.just(body);
        }
        var policy = shareSettingsService.currentAttachmentPolicyName();
        body.put("attachmentPolicy", policy == null ? "" : policy);
        body.put("protectImportedAttachments",
            shareSettingsService.shouldProtectImportedAttachments());
        body.put("autoCleanOrphanAttachments",
            shareSettingsService.shouldAutoCleanOrphanAttachments());
        body.put("zipDownloadEnabled", shareSettingsService.isZipDownloadEnabled());
        body.put("preferCustomDomain", shareSettingsService.shouldPreferCustomDomain());
        body.put("trustedProxyCidrs", shareSettingsService.configuredTrustedProxyCidrs());
        return client.listAll(Policy.class, new ListOptions(), Sort.unsorted())
            .map(item -> {
                var displayName = item.getSpec() == null
                    ? null : item.getSpec().getDisplayName();
                return Map.of(
                    "name", item.getMetadata().getName(),
                    "displayName", displayName == null
                        ? item.getMetadata().getName() : displayName);
            })
            .collectList()
            .map(available -> {
                body.put("availablePolicies", available);
                return body;
            });
    }

    public record ConfigUpdateRequest(String sharePrefix,
                                      String attachmentPolicyName,
                                      Boolean deleteShareAttachments,
                                      String trustedProxyCidrs,
                                      Boolean protectImportedAttachments,
                                      Boolean autoCleanOrphanAttachments,
                                      Boolean zipDownloadEnabled,
                                      Boolean preferCustomDomain) {
    }

    /**
     * 由插件自身 Console API 写入配置，授权依据 sharemanager 角色而非 Halo 核心的
     * 插件管理角色（json-config 端点仅 role-template-manage-plugins 可写）。
     * 字段为 null 表示不修改。
     */
    Mono<ServerResponse> updateConfig(ServerRequest request) {
        return passwordAccessPolicy.mayManage()
            .flatMap(canManage -> {
                if (!canManage) {
                    return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "无权修改配置"));
                }
                return request.bodyToMono(ConfigUpdateRequest.class)
                    .switchIfEmpty(Mono.error(new ResponseStatusException(
                        HttpStatus.BAD_REQUEST, "请求体不能为空")))
                    .flatMap(this::validateThenWrite)
                    .then(ServerResponse.noContent().build());
            });
    }

    private Mono<Void> validateThenWrite(ConfigUpdateRequest body) {
        var fields = new LinkedHashMap<String, Object>();
        if (body.sharePrefix() != null) {
            var normalized = ShareSettingsService.normalize(body.sharePrefix());
            if (normalized.isEmpty()) {
                return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "分享前缀无效：仅允许字母、数字、-、_ 和 /，且不能使用系统保留前缀"));
            }
            fields.put("sharePrefix", normalized.get());
        }
        if (body.attachmentPolicyName() != null) {
            fields.put("attachmentPolicyName", body.attachmentPolicyName().trim());
        }
        if (body.deleteShareAttachments() != null) {
            fields.put("deleteShareAttachments", body.deleteShareAttachments());
        }
        if (body.trustedProxyCidrs() != null) {
            fields.put("trustedProxyCidrs", body.trustedProxyCidrs().trim());
        }
        if (body.protectImportedAttachments() != null) {
            fields.put("protectImportedAttachments", body.protectImportedAttachments());
        }
        if (body.autoCleanOrphanAttachments() != null) {
            fields.put("autoCleanOrphanAttachments", body.autoCleanOrphanAttachments());
        }
        if (body.zipDownloadEnabled() != null) {
            fields.put("zipDownloadEnabled", body.zipDownloadEnabled());
        }
        if (body.preferCustomDomain() != null) {
            fields.put("preferCustomDomain", body.preferCustomDomain());
        }
        if (fields.isEmpty()) {
            return Mono.empty();
        }
        var policyName = body.attachmentPolicyName();
        Mono<Void> validate = policyName == null || policyName.isBlank()
            ? Mono.empty()
            : client.fetch(Policy.class, policyName.trim())
                .switchIfEmpty(Mono.error(new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "存储策略不存在: " + policyName.trim())))
                .then();
        return validate.then(Mono.defer(() ->
            shareSettingsService.updateBasicSettings(fields)));
    }

    private static final String FIELD_CREATED_AT = "metadata.creationTimestamp";

    private static final String FIELD_TITLE = "spec.title";

    private static final String FIELD_EXPIRES_AT = "spec.expiresAt";

    private static final String FIELD_EXPIRES_AT_SORT = "spec.expiresAtSort";

    private static final String FIELD_ENABLED = "spec.enabled";

    private static final String FIELD_PASSWORD_ENABLED = "spec.passwordEnabled";

    enum ShareListState {
        ACTIVE, DISABLED, EXPIRED
    }

    record ShareListQuery(int page, int size, String keyword, ShareListState state,
                          Boolean passwordEnabled, String sort) {
        boolean hasFilter() {
            return !keyword.isEmpty() || state != null || passwordEnabled != null;
        }
    }

    Mono<ServerResponse> listShareLinks(ServerRequest request) {
        return Mono.defer(() -> {
            var query = parseListQuery(request);
            var options = buildListOptions(query.keyword(), query.state(),
                query.passwordEnabled(), Instant.now());
            var pageRequest = PageRequestImpl.of(query.page(), query.size(),
                resolveListSort(query.sort()));
            return passwordAccessPolicy.mayReadPassword().flatMap(mayRead ->
                client.listBy(ShareLink.class, options, pageRequest)
                    .flatMap(result -> Flux.fromIterable(result.getItems())
                        .concatMap(link -> client.fetch(ShareStat.class,
                                link.getMetadata().getName())
                            .defaultIfEmpty(ShareLinkVoMapper.emptyStat())
                            .map(stat -> voMapper.toVo(link, stat,
                                mayRead ? shareLinkService.decryptPasswordForAdmin(link)
                                    : null)))
                        .collectList()
                        .flatMap(items -> {
                            Mono<Long> totalAllMono = query.hasFilter()
                                ? client.countBy(ShareLink.class, new ListOptions())
                                    .defaultIfEmpty(0L)
                                : Mono.just(result.getTotal());
                            return totalAllMono.map(totalAll -> {
                                var body = new LinkedHashMap<String, Object>();
                                body.put("items", items);
                                body.put("total", result.getTotal());
                                body.put("page", result.getPage());
                                body.put("size", result.getSize());
                                body.put("totalAll", totalAll);
                                return body;
                            });
                        }))
                    .flatMap(body -> ServerResponse.ok().contentType(APPLICATION_JSON)
                        .bodyValue(body)));
        });
    }

    static ShareListQuery parseListQuery(ServerRequest request) {
        int page = Math.max(parseInt(request.queryParam("page").orElse("1"), 1), 1);
        int size = parseInt(request.queryParam("size").orElse("20"), 20);
        size = Math.min(Math.max(size, 1), 100);
        var keyword = request.queryParam("keyword").orElse("").trim();
        var state = parseStateFilter(trimmedQueryParam(request, "state"));
        var passwordEnabled = parseBooleanFilter(
            trimmedQueryParam(request, "passwordEnabled"), "passwordEnabled");
        var sort = trimmedQueryParam(request, "sort");
        if (sort != null) {
            resolveListSort(sort);
        }
        return new ShareListQuery(page, size, keyword, state, passwordEnabled, sort);
    }

    private static String trimmedQueryParam(ServerRequest request, String name) {
        var value = request.queryParam(name);
        if (value == null) {
            return null;
        }
        return value.map(String::trim)
            .filter(item -> !item.isEmpty())
            .orElse(null);
    }

    private static ShareListState parseStateFilter(String raw) {
        if (raw == null) {
            return null;
        }
        return switch (raw) {
            case "active" -> ShareListState.ACTIVE;
            case "disabled" -> ShareListState.DISABLED;
            case "expired" -> ShareListState.EXPIRED;
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "状态筛选无效: " + raw);
        };
    }

    private static Boolean parseBooleanFilter(String raw, String name) {
        if (raw == null) {
            return null;
        }
        return switch (raw) {
            case "true" -> Boolean.TRUE;
            case "false" -> Boolean.FALSE;
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                name + " 筛选无效: " + raw);
        };
    }

    static Sort resolveListSort(String raw) {
        if (raw == null) {
            return defaultListSort();
        }
        return switch (raw) {
            case "createdAt,asc" -> Sort.by(Sort.Order.asc(FIELD_CREATED_AT));
            case "createdAt,desc" -> defaultListSort();
            case "title,asc" -> Sort.by(Sort.Order.asc(FIELD_TITLE));
            case "title,desc" -> Sort.by(Sort.Order.desc(FIELD_TITLE));
            case "expiresAt,asc" -> Sort.by(
                Sort.Order.asc(FIELD_EXPIRES_AT_SORT),
                Sort.Order.desc(FIELD_CREATED_AT));
            case "expiresAt,desc" -> Sort.by(
                Sort.Order.desc(FIELD_EXPIRES_AT_SORT),
                Sort.Order.desc(FIELD_CREATED_AT));
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "排序参数无效: " + raw);
        };
    }

    private static Sort defaultListSort() {
        return Sort.by(Sort.Order.desc(FIELD_CREATED_AT));
    }

    static ListOptions buildListOptions(String keyword, ShareListState state,
                                        Boolean passwordEnabled, Instant now) {
        var conditions = new ArrayList<Condition>();
        if (keyword != null && !keyword.isEmpty()) {
            conditions.add(Queries.startsWith(FIELD_TITLE, keyword));
        }
        if (state != null) {
            conditions.add(stateCondition(state, now));
        }
        if (passwordEnabled != null) {
            conditions.add(Queries.equal(FIELD_PASSWORD_ENABLED, passwordEnabled));
        }
        if (conditions.isEmpty()) {
            return new ListOptions();
        }
        var condition = conditions.get(0);
        for (int i = 1; i < conditions.size(); i++) {
            condition = Queries.and(condition, conditions.get(i));
        }
        return ListOptions.builder().fieldQuery(condition).build();
    }

    static Condition stateCondition(ShareListState state, Instant now) {
        var notExpired = Queries.or(
            Queries.isNull(FIELD_EXPIRES_AT),
            Queries.greaterThan(FIELD_EXPIRES_AT, now, false));
        return switch (state) {
            case ACTIVE -> Queries.and(Queries.equal(FIELD_ENABLED, true), notExpired);
            case DISABLED -> Queries.and(Queries.equal(FIELD_ENABLED, false), notExpired);
            case EXPIRED -> Queries.lessThan(FIELD_EXPIRES_AT, now, true);
        };
    }

    private Mono<ServerResponse> createShareLink(ServerRequest request) {
        return request.bodyToMono(ShareLinkService.CreateRequest.class)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "请求体不能为空")))
            .flatMap(shareLinkService::create)
            .flatMap(this::respond);
    }

    private Mono<ServerResponse> getShareLink(ServerRequest request) {
        var name = request.pathVariable("name");
        return shareLinkService.findByName(name)
            .flatMap(link -> passwordAccessPolicy.mayReadPassword()
                .flatMap(mayRead -> client.fetch(ShareStat.class,
                        link.getMetadata().getName())
                    .defaultIfEmpty(ShareLinkVoMapper.emptyStat())
                    .map(stat -> voMapper.toDetailVo(link, stat,
                        mayRead ? shareLinkService.decryptPasswordForAdmin(link)
                            : null))))
            .flatMap(vo -> ServerResponse.ok().contentType(APPLICATION_JSON).bodyValue(vo));
    }

    private Mono<ServerResponse> updateShareLink(ServerRequest request) {
        var name = request.pathVariable("name");
        return request.bodyToMono(ShareLinkService.UpdateRequest.class)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "请求体不能为空")))
            .flatMap(body -> shareLinkService.updateAttributes(name, body))
            .flatMap(this::respond);
    }

    private Mono<ServerResponse> deleteShareLink(ServerRequest request) {
        return shareLinkService.delete(request.pathVariable("name"))
            .then(ServerResponse.noContent().build());
    }

    /** 单个上传结果：附件对象 + 待写入的条目。 */
    private record UploadedEntry(Attachment attachment, ShareLink.Item item) {
    }

    Mono<ServerResponse> uploadItems(ServerRequest request) {
        var name = request.pathVariable("name");
        uploadBatchGuard.begin(name);
        return shareLinkService.findByName(name)
            .flatMap(link -> request.multipartData()
                .flatMap(parts -> {
                    var files = parts.getOrDefault("files", List.of()).stream()
                        .filter(org.springframework.http.codec.multipart.FilePart.class::isInstance)
                        .map(org.springframework.http.codec.multipart.FilePart.class::cast)
                        .toList();
                    var paths = parts.getOrDefault("paths", List.of()).stream()
                        .map(part -> part instanceof org.springframework.http.codec.multipart.FormFieldPart f
                            ? f.value() : null)
                        .filter(Objects::nonNull)
                        .toList();
                    if (files.isEmpty()) {
                        return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "未选择文件"));
                    }
                    var saves = new ArrayList<Mono<UploadedEntry>>();
                    for (int i = 0; i < files.size(); i++) {
                        var file = files.get(i);
                        var rawPath = i < paths.size() ? paths.get(i) : file.filename();
                        var sanitized = ShareFileStorage.sanitizeRelPath(rawPath);
                        var itemPath = sanitized == null
                            ? FileNames.randomPathWithExtension(file.filename(), rawPath)
                            : sanitized;
                        saves.add(attachmentUploadService.upload(name,
                                link.getSpec().getTitle(), itemPath, file.content(),
                                file.headers().getContentType())
                            .map(attachment -> {
                                var size = attachment.getSpec() == null
                                    || attachment.getSpec().getSize() == null
                                    ? 0L : attachment.getSpec().getSize();
                                return new UploadedEntry(attachment,
                                    AttachmentUploadService.toItem(attachment,
                                        itemPath, size));
                            }));
                    }
                    var uploaded = new CopyOnWriteArrayList<Attachment>();
                    var appendStarted = new AtomicBoolean(false);
                    return Flux.concat(saves)
                        .doOnNext(entry -> uploaded.add(entry.attachment()))
                        .map(UploadedEntry::item)
                        .collectList()
                        .flatMap(items -> {
                            appendStarted.set(true);
                            return shareLinkService.appendItems(name, items);
                        })
                        .onErrorResume(e -> {
                            if (appendStarted.get()) {
                                // appendItems 内部已按「重读 spec、只删未提交项」清理，此处不得重复删除
                                return Mono.error(e);
                            }
                            return attachmentUploadService.cleanup(new ArrayList<>(uploaded))
                                .then(Mono.error(e));
                        })
                        .doOnCancel(() -> {
                            if (appendStarted.get()) {
                                // appendItems 已在落库，不介入，避免与正在写入的 spec 竞争
                                log.info("上传已取消，但条目已在落库，不回滚: share={}", name);
                                return;
                            }
                            // 取消与「刚完成打标签」存在竞态：立即清理后延迟再取一次快照清理
                            var snapshot = new ArrayList<>(uploaded);
                            log.info("上传已取消，执行回滚: share={} attachments={}",
                                name, snapshot.size());
                            attachmentUploadService.cleanup(snapshot)
                                .subscribe(null, e -> log.warn(
                                    "客户端断开后回滚已上传附件失败: {}", name, e));
                            Schedulers.parallel().schedule(() ->
                                attachmentUploadService.cleanup(new ArrayList<>(uploaded))
                                    .subscribe(null, e -> log.warn(
                                        "客户端断开后延迟回滚已上传附件失败: {}", name, e)),
                                500, TimeUnit.MILLISECONDS);
                        });
                }))
            .flatMap(this::respond)
            .doFinally(signal -> uploadBatchGuard.end(name));
    }

    Mono<ServerResponse> unzipItems(ServerRequest request) {
        var name = request.pathVariable("name");
        uploadBatchGuard.begin(name);
        return shareLinkService.findByName(name)
            .flatMap(link -> request.multipartData()
                .flatMap(parts -> {
                    var zipPart = parts.getOrDefault("file", List.of()).stream()
                        .filter(org.springframework.http.codec.multipart.FilePart.class::isInstance)
                        .map(org.springframework.http.codec.multipart.FilePart.class::cast)
                        .findFirst();
                    if (zipPart.isEmpty()) {
                        return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "未上传 ZIP 文件"));
                    }
                    return shareZipService.uploadZip(name, link.getSpec().getTitle(),
                        zipPart.get());
                })
                .flatMap(items -> items.isEmpty()
                    ? Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "ZIP 中没有有效文件"))
                    : Mono.just(items))
                .flatMap(items -> shareLinkService.appendItems(name, items)))
            .flatMap(this::respond)
            .doFinally(signal -> uploadBatchGuard.end(name));
    }

    public record ImportRequest(List<String> attachmentNames) {
    }

    /**
     * 附件是否归属某个分享：带分享归属 label，或位于 share-* 隐藏分组内。
     *
     * <p>保留（retained）的附件已由 releaseFromGroup 解除分组并移除归属 label，
     * 不命中本判定，仍可作为普通附件导入。
     */
    private static boolean belongsToShare(Attachment attachment) {
        var metadata = attachment.getMetadata();
        var labels = metadata == null ? null : metadata.getLabels();
        if (labels != null && labels.containsKey(ShareManagerConstants.LABEL_SHARE_ATTACHMENT)) {
            return true;
        }
        var spec = attachment.getSpec();
        var groupName = spec == null ? null : spec.getGroupName();
        return groupName != null && groupName.startsWith(AttachmentUploadService.GROUP_PREFIX);
    }

    /** 校验通过的导入条目：附件名 + 附件对象，供持久化成功后登记保护索引。 */
    private record ImportedEntry(String attachmentName, Attachment attachment) {
    }

    Mono<ServerResponse> importAttachments(ServerRequest request) {
        var name = request.pathVariable("name");
        return request.bodyToMono(ImportRequest.class)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "请选择要导入的附件")))
            .flatMap(body -> {
                var names = body.attachmentNames() == null ? List.<String>of()
                    : body.attachmentNames().stream()
                        .filter(Objects::nonNull)
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .distinct()
                        .toList();
                if (names.isEmpty()) {
                    return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "请选择要导入的附件"));
                }
                if (names.size() > 100) {
                    return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "一次最多导入 100 个附件"));
                }
                // 全批校验：此处不登记保护索引；任一条目不通过即整体 400
                return Flux.fromIterable(names)
                    .concatMap(attachmentName -> client.fetch(Attachment.class, attachmentName)
                        .switchIfEmpty(Mono.error(new ResponseStatusException(
                            HttpStatus.BAD_REQUEST, "附件不存在: " + attachmentName)))
                        .flatMap(attachment -> belongsToShare(attachment)
                            ? Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                                "附件 " + attachmentName + " 属于其他分享，不能作为引用导入"))
                            : Mono.just(new ImportedEntry(attachmentName, attachment))))
                    .collectList();
            })
            .flatMap(entries -> shareLinkService.appendItems(name, entries.stream()
                    .map(entry -> toImportedItem(entry.attachmentName(), entry.attachment()))
                    .toList())
                // 仅在持久化成功后登记保护索引，避免批次中途失败时前序条目残留在索引
                .doOnNext(link -> entries.forEach(entry -> protectedAttachmentRegistry.protect(
                    entry.attachment(), ShareLink.SourceType.ATTACHMENT, name))))
            .flatMap(this::respond);
    }

    /** 附件库导入 = 引用已有附件（Attachment），不复制内容。 */
    private static ShareLink.Item toImportedItem(String attachmentName,
                                                 Attachment attachment) {
        var spec = attachment.getSpec();
        var displayName = spec == null || spec.getDisplayName() == null
            || spec.getDisplayName().isBlank()
            ? attachmentName : spec.getDisplayName();
        var path = ShareFileStorage.sanitizeRelPath(displayName);
        if (path == null) {
            path = FileNames.randomPathWithExtension(displayName);
        }
        var item = new ShareLink.Item();
        item.setId(Ids.randomId(8));
        item.setPath(path);
        item.setSize(spec == null || spec.getSize() == null ? 0L : spec.getSize());
        item.setMediaType(spec == null ? null : spec.getMediaType());
        item.setSourceType(ShareLink.SourceType.ATTACHMENT);
        item.setSourceName(attachmentName);
        item.setAttachmentName(attachmentName);
        item.setPolicyName(spec == null ? null : spec.getPolicyName());
        return item;
    }

    private Mono<ServerResponse> removeItem(ServerRequest request) {
        var name = request.pathVariable("name");
        var itemId = request.pathVariable("itemId");
        return shareLinkService.removeItem(name, itemId)
            .flatMap(this::respond);
    }

    private Mono<ServerResponse> getStats(ServerRequest request) {
        var name = request.pathVariable("name");
        return shareLinkService.findByName(name)
            .flatMap(link -> shareStatsService.getStats(name))
            .flatMap(stats -> ServerResponse.ok().contentType(APPLICATION_JSON)
                .bodyValue(stats));
    }

    private Mono<ServerResponse> respond(ShareLink link) {
        return passwordAccessPolicy.mayReadPassword()
            .flatMap(mayRead -> client.fetch(ShareStat.class,
                    link.getMetadata().getName())
                .defaultIfEmpty(ShareLinkVoMapper.emptyStat())
                .map(stat -> voMapper.toVo(link, stat,
                    mayRead ? shareLinkService.decryptPasswordForAdmin(link) : null)))
            .flatMap(vo -> ServerResponse.ok().contentType(APPLICATION_JSON).bodyValue(vo));
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
