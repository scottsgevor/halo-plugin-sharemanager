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
import cn.foliagepeer.sharemanager.util.Ids;
import cn.foliagepeer.sharemanager.util.PasswordAccessPolicy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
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
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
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
        return PasswordAccessPolicy.mayManage()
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

    public record ConfigUpdateRequest(String attachmentPolicyName,
                                      Boolean deleteShareAttachments) {
    }

    /**
     * 由插件自身 Console API 写入配置，授权依据 sharemanager 角色而非 Halo 核心的
     * 插件管理角色（json-config 端点仅 role-template-manage-plugins 可写）。
     * 字段为 null 表示不修改。
     */
    Mono<ServerResponse> updateConfig(ServerRequest request) {
        return PasswordAccessPolicy.mayManage()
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
        if (body.attachmentPolicyName() != null) {
            fields.put("attachmentPolicyName", body.attachmentPolicyName().trim());
        }
        if (body.deleteShareAttachments() != null) {
            fields.put("deleteShareAttachments", body.deleteShareAttachments());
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

    private Mono<ServerResponse> listShareLinks(ServerRequest request) {
        int page = Math.max(parseInt(request.queryParam("page").orElse("1"), 1), 1);
        int size = parseInt(request.queryParam("size").orElse("20"), 20);
        size = Math.min(Math.max(size, 1), 100);
        var keyword = request.queryParam("keyword").orElse("").trim();
        var builder = ListOptions.builder();
        if (!keyword.isEmpty()) {
            builder.fieldQuery(Queries.startsWith("spec.title", keyword));
        }
        var pageRequest = PageRequestImpl.of(page, size,
            Sort.by(Sort.Order.desc("metadata.creationTimestamp")));
        return PasswordAccessPolicy.mayReadPassword().flatMap(mayRead ->
            client.listBy(ShareLink.class, builder.build(), pageRequest)
                .flatMap(result -> Flux.fromIterable(result.getItems())
                    .concatMap(link -> client.fetch(ShareStat.class,
                            link.getMetadata().getName())
                        .defaultIfEmpty(emptyStat())
                        .map(stat -> toVo(link, stat, mayRead)))
                    .collectList()
                    .map(items -> Map.of(
                        "items", items,
                        "total", result.getTotal(),
                        "page", result.getPage(),
                        "size", result.getSize())))
                .flatMap(body -> ServerResponse.ok().contentType(APPLICATION_JSON)
                    .bodyValue(body)));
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
            .flatMap(link -> PasswordAccessPolicy.mayReadPassword()
                .flatMap(mayRead -> client.fetch(ShareStat.class,
                        link.getMetadata().getName())
                    .defaultIfEmpty(emptyStat())
                    .map(stat -> toDetailVo(link, stat, mayRead))))
            .flatMap(vo -> ServerResponse.ok().contentType(APPLICATION_JSON).bodyValue(vo));
    }

    public record ItemVo(String id, String path, Long size, String mediaType,
                         String sourceType, String sourceName, String attachmentName,
                         String policyName) {
    }

    public record ShareDetailVo(String name, String title, String description, String slug,
                                boolean passwordEnabled, String password, Instant expiresAt,
                                boolean enabled, int itemCount, long totalSize,
                                Instant createdAt, long accessCount, long downloadCount,
                                Instant lastAccessAt, List<ItemVo> items) {
    }

    private ShareDetailVo toDetailVo(ShareLink link, ShareStat stat, boolean includePassword) {
        var base = toVo(link, stat, includePassword);
        var itemVos = link.getSpec().getItems() == null ? List.<ItemVo>of()
            : link.getSpec().getItems().stream()
                .map(item -> new ItemVo(item.getId(), item.getPath(), item.getSize(),
                    item.getMediaType(),
                    item.getSourceType() == null ? null : item.getSourceType().name(),
                    item.getSourceName(), item.getAttachmentName(), item.getPolicyName()))
                .toList();
        return new ShareDetailVo(base.name(), base.title(), base.description(), base.slug(),
            base.passwordEnabled(), base.password(), base.expiresAt(), base.enabled(),
            base.itemCount(), base.totalSize(), base.createdAt(), base.accessCount(),
            base.downloadCount(), base.lastAccessAt(), itemVos);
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

    Mono<ServerResponse> uploadItems(ServerRequest request) {
        var name = request.pathVariable("name");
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
                    var saves = new ArrayList<Mono<ShareLink.Item>>();
                    for (int i = 0; i < files.size(); i++) {
                        var file = files.get(i);
                        var rawPath = i < paths.size() ? paths.get(i) : file.filename();
                        var sanitized = ShareFileStorage.sanitizeRelPath(rawPath);
                        var itemPath = sanitized == null ? Ids.randomId(12) : sanitized;
                        saves.add(attachmentUploadService.upload(name,
                                link.getSpec().getTitle(), itemPath, file.content(),
                                file.headers().getContentType())
                            .map(attachment -> {
                                var size = attachment.getSpec() == null
                                    || attachment.getSpec().getSize() == null
                                    ? 0L : attachment.getSpec().getSize();
                                return AttachmentUploadService.toItem(attachment,
                                    itemPath, size);
                            }));
                    }
                    var uploadedNames = new CopyOnWriteArrayList<String>();
                    var appendStarted = new AtomicBoolean(false);
                    return Flux.concat(saves)
                        .doOnNext(item -> uploadedNames.add(item.getAttachmentName()))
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
                            return rollbackUploaded(name, uploadedNames).then(Mono.error(e));
                        })
                        .doOnCancel(() -> {
                            if (appendStarted.get()) {
                                // appendItems 已在落库，不介入，避免与正在写入的 spec 竞争
                                return;
                            }
                            // 取消后原订阅已终止，回滚必须独立订阅；快照规避最后一次写入竞争
                            rollbackUploaded(name, new ArrayList<>(uploadedNames))
                                .subscribe(null, e -> log.warn(
                                    "客户端断开后回滚已上传附件失败: {}", name, e));
                        });
                }))
            .flatMap(this::respond);
    }

    /**
     * 回滚本批次已上传但从未提交到 ShareLink 的附件。
     *
     * <p>appendItems 未被调用，本批次条目必然未写入 spec；仍重读一次以防御并发写入。
     */
    private Mono<Void> rollbackUploaded(String shareName, List<String> attachmentNames) {
        if (attachmentNames.isEmpty()) {
            return Mono.empty();
        }
        return shareLinkService.findByName(shareName)
            .map(link -> {
                var items = link.getSpec().getItems();
                var referenced = items == null ? Set.<String>of()
                    : items.stream()
                        .map(ShareLink.Item::getAttachmentName)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toSet());
                return attachmentNames.stream()
                    .filter(name -> !referenced.contains(name))
                    .toList();
            })
            .defaultIfEmpty(attachmentNames)
            // 分享不存在或读取失败：本批次必然未提交，全部回滚
            .onErrorResume(e -> Mono.just(attachmentNames))
            .flatMap(orphans -> Flux.fromIterable(orphans)
                .concatMap(name -> attachmentUploadService.deleteAttachment(name)
                    .doOnNext(deleted -> {
                        if (Boolean.TRUE.equals(deleted)) {
                            protectedAttachmentRegistry.unprotect(name, shareName);
                        }
                    })
                    .then())
                .then());
    }

    private Mono<ServerResponse> unzipItems(ServerRequest request) {
        var name = request.pathVariable("name");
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
            .flatMap(this::respond);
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
                        .limit(100)
                        .toList();
                if (names.isEmpty()) {
                    return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "请选择要导入的附件"));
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
            path = Ids.randomId(12);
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

    private static ShareStat emptyStat() {
        var stat = new ShareStat();
        stat.getSpec().setAccessCount(0);
        stat.getSpec().setDownloadCount(0);
        return stat;
    }

    public record ShareLinkVo(String name, String title, String description, String slug,
                              boolean passwordEnabled, String password, Instant expiresAt,
                              boolean enabled, int itemCount, long totalSize,
                              Instant createdAt, long accessCount, long downloadCount,
                              Instant lastAccessAt) {
    }

    private Mono<ServerResponse> respond(ShareLink link) {
        return PasswordAccessPolicy.mayReadPassword()
            .flatMap(mayRead -> client.fetch(ShareStat.class,
                    link.getMetadata().getName())
                .defaultIfEmpty(emptyStat())
                .map(stat -> toVo(link, stat, mayRead)))
            .flatMap(vo -> ServerResponse.ok().contentType(APPLICATION_JSON).bodyValue(vo));
    }

    private ShareLinkVo toVo(ShareLink link, ShareStat stat, boolean includePassword) {
        var spec = link.getSpec();
        long totalSize = spec.getItems() == null ? 0
            : spec.getItems().stream()
                .map(ShareLink.Item::getSize)
                .filter(Objects::nonNull)
                .mapToLong(Long::longValue)
                .sum();
        return new ShareLinkVo(
            link.getMetadata().getName(),
            spec.getTitle(),
            spec.getDescription(),
            spec.getSlug(),
            spec.isPasswordEnabled(),
            includePassword ? shareLinkService.decryptPasswordForAdmin(link) : null,
            spec.getExpiresAt(),
            spec.isEnabled(),
            spec.getItems() == null ? 0 : spec.getItems().size(),
            totalSize,
            link.getMetadata().getCreationTimestamp(),
            stat.getSpec().getAccessCount(),
            stat.getSpec().getDownloadCount(),
            stat.getSpec().getLastAccessAt()
        );
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
