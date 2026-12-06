package cn.foliagepeer.sharemanager.endpoint;

import static org.springframework.http.MediaType.APPLICATION_JSON;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.service.AttachmentDownloadService;
import cn.foliagepeer.sharemanager.service.RateLimiter;
import cn.foliagepeer.sharemanager.service.ShareLinkService;
import cn.foliagepeer.sharemanager.service.ShareStatsService;
import cn.foliagepeer.sharemanager.service.ShareZipStreamService;
import cn.foliagepeer.sharemanager.util.ClientIpResolver;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Slf4j
@Component
@RequiredArgsConstructor
public class SharePublicEndpoint implements CustomEndpoint {

    private final ShareLinkService shareLinkService;

    private final ShareStatsService shareStatsService;

    private final AttachmentDownloadService attachmentDownloadService;

    private final ShareZipStreamService shareZipStreamService;

    private final RateLimiter rateLimiter;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verifications", this::verify)
            .GET("/sharelinks/{slug}/files", this::files)
            .GET("/sharelinks/{slug}/download", this::download)
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion(ShareManagerConstants.PUBLIC_API_GROUP,
            ShareManagerConstants.VERSION);
    }

    public record VerifyRequest(String slug, String password) {
    }

    public record VerifyResponse(String token) {
    }

    public record FileVo(String id, String path, Long size, String mediaType) {
    }

    public record FilesResponse(String title, String description, String slug,
                                boolean passwordEnabled, boolean unlocked,
                                List<FileVo> items) {
    }

    private Mono<ServerResponse> verify(ServerRequest request) {
        return request.bodyToMono(VerifyRequest.class)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "请求体不能为空")))
            .flatMap(body -> {
                if (body.slug() == null || body.slug().isBlank()) {
                    return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "分享标识不能为空"));
                }
                var ip = ClientIpResolver.resolve(request.exchange());
                if (!rateLimiter.tryAcquire(ip + "|" + body.slug(), 5,
                    Duration.ofMinutes(1))) {
                    return ServerResponse.status(HttpStatus.TOO_MANY_REQUESTS)
                        .contentType(APPLICATION_JSON)
                        .bodyValue(Map.of("message", "尝试次数过多，请稍后再试"));
                }
                return shareLinkService.findBySlug(body.slug())
                    .switchIfEmpty(Mono.error(new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "分享不存在")))
                    .flatMap(link -> {
                        ShareLinkService.assertAvailable(link);
                        if (!link.getSpec().isPasswordEnabled()) {
                            return ServerResponse.ok().contentType(APPLICATION_JSON)
                                .bodyValue(new VerifyResponse(""));
                        }
                        if (!shareLinkService.verifyPassword(link, body.password())) {
                            return ServerResponse.status(HttpStatus.FORBIDDEN)
                                .contentType(APPLICATION_JSON)
                                .bodyValue(Map.of("message", "提取码错误"));
                        }
                        return ServerResponse.ok().contentType(APPLICATION_JSON)
                            .bodyValue(new VerifyResponse(
                                shareLinkService.issueToken(link)));
                    });
            });
    }

    private Mono<ServerResponse> files(ServerRequest request) {
        var slug = request.pathVariable("slug");
        var token = request.queryParam("token").orElse(null);
        return shareLinkService.findBySlug(slug)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "分享不存在")))
            .flatMap(link -> {
                ShareLinkService.assertAvailable(link);
                shareLinkService.authorize(link, token);
                var items = link.getSpec().getItems() == null ? List.<ShareLink.Item>of()
                    : link.getSpec().getItems();
                var vos = items.stream()
                    .map(item -> new FileVo(item.getId(), item.getPath(), item.getSize(),
                        item.getMediaType()))
                    .toList();
                return ServerResponse.ok().contentType(APPLICATION_JSON)
                    .bodyValue(new FilesResponse(
                        link.getSpec().getTitle(),
                        link.getSpec().getDescription(),
                        link.getSpec().getSlug(),
                        link.getSpec().isPasswordEnabled(),
                        true,
                        vos));
            });
    }

    private Mono<ServerResponse> download(ServerRequest request) {
        var slug = request.pathVariable("slug");
        var token = request.queryParam("token").orElse(null);
        var itemId = request.queryParam("itemId").orElse("").trim();
        return shareLinkService.findBySlug(slug)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "分享不存在")))
            .flatMap(link -> {
                ShareLinkService.assertAvailable(link);
                shareLinkService.authorize(link, token);
                var shareName = link.getMetadata().getName();
                var items = link.getSpec().getItems() == null ? List.<ShareLink.Item>of()
                    : link.getSpec().getItems();
                if (!itemId.isEmpty()) {
                    return downloadSingle(shareName, link, items, itemId);
                }
                return downloadZip(shareName, link, items, request);
            });
    }

    private Mono<ServerResponse> downloadSingle(String shareName, ShareLink link,
                                                List<ShareLink.Item> items, String itemId) {
        var item = items.stream()
            .filter(it -> itemId.equals(it.getId()))
            .findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                "文件不存在"));
        return attachmentDownloadService.resolve(item)
            .flatMap(uri -> {
                shareStatsService.recordDownload(shareName);
                shareStatsService.recordFileDownload(shareName, item.getId());
                return ServerResponse.status(HttpStatus.FOUND).location(uri).build();
            });
    }

    private Mono<ServerResponse> downloadZip(String shareName, ShareLink link,
                                             List<ShareLink.Item> items,
                                             ServerRequest request) {
        var zipName = sanitizeZipBaseName(link.getSpec().getTitle(), shareName) + ".zip";
        if (!shareZipStreamService.tryAcquireSlot()) {
            return ServerResponse.status(HttpStatus.TOO_MANY_REQUESTS)
                .contentType(APPLICATION_JSON)
                .bodyValue(Map.of("message", "打包任务繁忙，请稍后重试"));
        }
        return Flux.fromIterable(items)
            .concatMap(item -> attachmentDownloadService.resolve(item)
                .map(uri -> new ShareZipStreamService.ResolvedItem(item.getPath(), uri)))
            .collectList()
            // 仅在预解析阶段失败时归还并发槽；流式阶段由 zipFlux 的 doFinally 归还
            .onErrorResume(e -> {
                shareZipStreamService.releaseSlot();
                return Mono.error(e);
            })
            .flatMap(resolved -> {
                var flux = shareZipStreamService.zipFlux(resolved);
                shareStatsService.recordDownload(shareName);
                return ServerResponse.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(zipName))
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(flux, DataBuffer.class);
            });
    }

    private static String contentDisposition(String fileName) {
        return ContentDisposition.attachment()
            .filename(fileName, StandardCharsets.UTF_8)
            .build()
            .toString();
    }

    private static String sanitizeZipBaseName(String title, String fallback) {
        var base = title == null || title.isBlank() ? fallback : title;
        base = base.replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_").trim();
        if (base.isEmpty() || base.length() > 80) {
            base = fallback;
        }
        return base;
    }
}
