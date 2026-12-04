package cn.foliagepeer.sharemanager.endpoint;

import static org.springframework.http.MediaType.APPLICATION_JSON;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.model.ShareStat;
import cn.foliagepeer.sharemanager.service.AttachmentImportService;
import cn.foliagepeer.sharemanager.service.ShareFileStorage;
import cn.foliagepeer.sharemanager.service.ShareLinkService;
import cn.foliagepeer.sharemanager.service.ShareSettingsService;
import cn.foliagepeer.sharemanager.service.ShareStatsService;
import cn.foliagepeer.sharemanager.util.Ids;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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

    private final ShareFileStorage fileStorage;

    private final AttachmentImportService attachmentImportService;

    private final ShareSettingsService shareSettingsService;

    private final ReactiveExtensionClient client;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/config", this::getConfig)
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

    private Mono<ServerResponse> getConfig(ServerRequest request) {
        return ServerResponse.ok().contentType(APPLICATION_JSON)
            .bodyValue(Map.of("sharePrefix", shareSettingsService.currentPrefix()));
    }

    private Mono<ServerResponse> listShareLinks(ServerRequest request) {
        int page = parseInt(request.queryParam("page").orElse("1"), 1);
        int size = parseInt(request.queryParam("size").orElse("20"), 20);
        size = Math.min(Math.max(size, 1), 100);
        var keyword = request.queryParam("keyword").orElse("").trim();
        var builder = ListOptions.builder();
        if (!keyword.isEmpty()) {
            builder.fieldQuery(Queries.startsWith("spec.title", keyword));
        }
        var pageRequest = PageRequestImpl.of(page, size,
            Sort.by(Sort.Order.desc("metadata.creationTimestamp")));
        return client.listBy(ShareLink.class, builder.build(), pageRequest)
            .flatMap(result -> Flux.fromIterable(result.getItems())
                .concatMap(link -> client.fetch(ShareStat.class,
                        link.getMetadata().getName())
                    .defaultIfEmpty(emptyStat())
                    .map(stat -> toVo(link, stat)))
                .collectList()
                .map(items -> Map.of(
                    "items", items,
                    "total", result.getTotal(),
                    "page", result.getPage(),
                    "size", result.getSize())))
            .flatMap(body -> ServerResponse.ok().contentType(APPLICATION_JSON)
                .bodyValue(body));
    }

    private Mono<ServerResponse> createShareLink(ServerRequest request) {
        return request.bodyToMono(ShareLinkService.CreateRequest.class)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "请求体不能为空")))
            .flatMap(shareLinkService::create)
            .flatMap(link -> client.fetch(ShareStat.class, link.getMetadata().getName())
                .defaultIfEmpty(emptyStat())
                .map(stat -> toVo(link, stat)))
            .flatMap(vo -> ServerResponse.ok().contentType(APPLICATION_JSON).bodyValue(vo));
    }

    private Mono<ServerResponse> getShareLink(ServerRequest request) {
        var name = request.pathVariable("name");
        return shareLinkService.findByName(name)
            .flatMap(link -> client.fetch(ShareStat.class, link.getMetadata().getName())
                .defaultIfEmpty(emptyStat())
                .map(stat -> toDetailVo(link, stat)))
            .flatMap(vo -> ServerResponse.ok().contentType(APPLICATION_JSON).bodyValue(vo));
    }

    public record ItemVo(String id, String path, Long size, String mediaType,
                         String sourceType, String sourceName) {
    }

    public record ShareDetailVo(String name, String title, String description, String slug,
                                boolean passwordEnabled, String password, Instant expiresAt,
                                boolean enabled, int itemCount, long totalSize,
                                Instant createdAt, long accessCount, long downloadCount,
                                Instant lastAccessAt, List<ItemVo> items) {
    }

    private ShareDetailVo toDetailVo(ShareLink link, ShareStat stat) {
        var base = toVo(link, stat);
        var itemVos = link.getSpec().getItems() == null ? List.<ItemVo>of()
            : link.getSpec().getItems().stream()
                .map(item -> new ItemVo(item.getId(), item.getPath(), item.getSize(),
                    item.getMediaType(),
                    item.getSourceType() == null ? null : item.getSourceType().name(),
                    item.getSourceName()))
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
            .flatMap(link -> client.fetch(ShareStat.class, link.getMetadata().getName())
                .defaultIfEmpty(emptyStat())
                .map(stat -> toVo(link, stat)))
            .flatMap(vo -> ServerResponse.ok().contentType(APPLICATION_JSON).bodyValue(vo));
    }

    private Mono<ServerResponse> deleteShareLink(ServerRequest request) {
        return shareLinkService.delete(request.pathVariable("name"))
            .then(ServerResponse.noContent().build());
    }

    private Mono<ServerResponse> uploadItems(ServerRequest request) {
        var name = request.pathVariable("name");
        return request.multipartData()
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
                    var itemId = Ids.randomId(8);
                    saves.add(fileStorage.saveItem(name, itemId, file)
                        .flatMap(saved -> Mono.fromCallable(() -> Files.size(saved))
                            .subscribeOn(Schedulers.boundedElastic())
                            .map(size -> {
                                var item = new ShareLink.Item();
                                item.setId(itemId);
                                item.setPath(itemPath);
                                item.setSize(size);
                                item.setMediaType(ShareFileStorage.mediaTypeFor(itemPath));
                                item.setSourceType(ShareLink.SourceType.UPLOADED);
                                return item;
                            })));
                }
                return Flux.concat(saves).collectList()
                    .flatMap(items -> shareLinkService.appendItems(name, items));
            })
            .flatMap(link -> client.fetch(ShareStat.class, link.getMetadata().getName())
                .defaultIfEmpty(emptyStat())
                .map(stat -> toVo(link, stat)))
            .flatMap(vo -> ServerResponse.ok().contentType(APPLICATION_JSON).bodyValue(vo));
    }

    private Mono<ServerResponse> unzipItems(ServerRequest request) {
        var name = request.pathVariable("name");
        return request.multipartData()
            .flatMap(parts -> {
                var zipPart = parts.getOrDefault("file", List.of()).stream()
                    .filter(org.springframework.http.codec.multipart.FilePart.class::isInstance)
                    .map(org.springframework.http.codec.multipart.FilePart.class::cast)
                    .findFirst();
                if (zipPart.isEmpty()) {
                    return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "未上传 ZIP 文件"));
                }
                return fileStorage.extractZip(name, zipPart.get())
                    .flatMap(items -> items.isEmpty()
                        ? Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "ZIP 中没有有效文件"))
                        : Mono.just(items));
            })
            .flatMap(items -> shareLinkService.appendItems(name, items))
            .flatMap(link -> client.fetch(ShareStat.class, link.getMetadata().getName())
                .defaultIfEmpty(emptyStat())
                .map(stat -> toVo(link, stat)))
            .flatMap(vo -> ServerResponse.ok().contentType(APPLICATION_JSON).bodyValue(vo));
    }

    public record ImportRequest(List<String> attachmentNames) {
    }

    private Mono<ServerResponse> importAttachments(ServerRequest request) {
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
                return Flux.fromIterable(names)
                    .concatMap(attachmentName ->
                        attachmentImportService.importAttachment(name, attachmentName))
                    .collectList();
            })
            .flatMap(items -> shareLinkService.appendItems(name, items))
            .flatMap(link -> client.fetch(ShareStat.class, link.getMetadata().getName())
                .defaultIfEmpty(emptyStat())
                .map(stat -> toVo(link, stat)))
            .flatMap(vo -> ServerResponse.ok().contentType(APPLICATION_JSON).bodyValue(vo));
    }

    private Mono<ServerResponse> removeItem(ServerRequest request) {
        var name = request.pathVariable("name");
        var itemId = request.pathVariable("itemId");
        return shareLinkService.removeItem(name, itemId)
            .flatMap(link -> client.fetch(ShareStat.class, link.getMetadata().getName())
                .defaultIfEmpty(emptyStat())
                .map(stat -> toVo(link, stat)))
            .flatMap(vo -> ServerResponse.ok().contentType(APPLICATION_JSON).bodyValue(vo));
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

    private ShareLinkVo toVo(ShareLink link, ShareStat stat) {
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
            shareLinkService.decryptPasswordForAdmin(link),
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
