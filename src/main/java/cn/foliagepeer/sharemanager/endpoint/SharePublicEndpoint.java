package cn.foliagepeer.sharemanager.endpoint;

import static org.springframework.http.MediaType.APPLICATION_JSON;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.service.RateLimiter;
import cn.foliagepeer.sharemanager.service.ShareFileStorage;
import cn.foliagepeer.sharemanager.service.ShareLinkService;
import cn.foliagepeer.sharemanager.service.ShareStatsService;
import cn.foliagepeer.sharemanager.util.ClientIpResolver;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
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
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Slf4j
@Component
@RequiredArgsConstructor
public class SharePublicEndpoint implements CustomEndpoint {

    private final ShareLinkService shareLinkService;

    private final ShareStatsService shareStatsService;

    private final ShareFileStorage fileStorage;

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
        var path = fileStorage.itemFile(shareName, item.getId());
        return Mono.fromCallable(() -> {
                if (!Files.isRegularFile(path)) {
                    throw new ResponseStatusException(HttpStatus.NOT_FOUND, "文件已丢失");
                }
                return Files.size(path);
            })
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(size -> {
                shareStatsService.recordDownload(shareName);
                shareStatsService.recordFileDownload(shareName, item.getId());
                var fileName = fileNameOf(item.getPath());
                return ServerResponse.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(fileName))
                    .header(HttpHeaders.CONTENT_LENGTH, String.valueOf(size))
                    .contentType(mediaTypeOf(item.getMediaType()))
                    .bodyValue(new FileSystemResource(path));
            });
    }

    private Mono<ServerResponse> downloadZip(String shareName, ShareLink link,
                                             List<ShareLink.Item> items,
                                             ServerRequest request) {
        var zipName = sanitizeZipBaseName(link.getSpec().getTitle(), shareName) + ".zip";
        return fileStorage.createZip(shareName, items, zipName)
            .flatMap(zipPath -> {
                shareStatsService.recordDownload(shareName);
                return Mono.fromCallable(() -> Files.size(zipPath))
                    .subscribeOn(Schedulers.boundedElastic())
                    .flatMap(size -> {
                        var resource = new FileSystemResource(zipPath);
                        var bufferFactory = request.exchange().getResponse()
                            .bufferFactory();
                        var flux = DataBufferUtils.read(resource, bufferFactory, 64 * 1024)
                            .doFinally(signal -> {
                                try {
                                    Files.deleteIfExists(zipPath);
                                } catch (IOException e) {
                                    log.warn("清理临时 ZIP 失败: {}", zipPath, e);
                                }
                            });
                        return ServerResponse.ok()
                            .header(HttpHeaders.CONTENT_DISPOSITION,
                                contentDisposition(zipName))
                            .header(HttpHeaders.CONTENT_LENGTH, String.valueOf(size))
                            .contentType(MediaType.APPLICATION_OCTET_STREAM)
                            .body(flux, DataBuffer.class);
                    });
            });
    }

    private static String contentDisposition(String fileName) {
        return ContentDisposition.attachment()
            .filename(fileName, StandardCharsets.UTF_8)
            .build()
            .toString();
    }

    private static MediaType mediaTypeOf(String mediaType) {
        if (mediaType == null || mediaType.isBlank()) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
        try {
            return MediaType.parseMediaType(mediaType);
        } catch (Exception e) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }

    private static String fileNameOf(String path) {
        if (path == null || path.isBlank()) {
            return "download";
        }
        try {
            return Objects.requireNonNull(Paths.get(path).getFileName()).toString();
        } catch (Exception e) {
            return path;
        }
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
