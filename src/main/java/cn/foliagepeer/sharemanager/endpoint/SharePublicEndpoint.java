package cn.foliagepeer.sharemanager.endpoint;

import static org.springframework.http.MediaType.APPLICATION_JSON;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.service.AttachmentDownloadService;
import cn.foliagepeer.sharemanager.service.DownloadTarget;
import cn.foliagepeer.sharemanager.service.RateLimiter;
import cn.foliagepeer.sharemanager.service.ShareLinkService;
import cn.foliagepeer.sharemanager.service.ShareSettingsService;
import cn.foliagepeer.sharemanager.service.ShareStatsService;
import cn.foliagepeer.sharemanager.service.ShareZipStreamService;
import cn.foliagepeer.sharemanager.util.ClientIpResolver;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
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

@Slf4j
@Component
@RequiredArgsConstructor
public class SharePublicEndpoint implements CustomEndpoint {

    private static final Duration VERIFY_WINDOW = Duration.ofMinutes(1);

    private static final int PER_IP_FAILURES = 5;

    private static final int GLOBAL_FAILURES = 120;

    private final ShareLinkService shareLinkService;

    private final ShareStatsService shareStatsService;

    private final AttachmentDownloadService attachmentDownloadService;

    private final ShareZipStreamService shareZipStreamService;

    private final RateLimiter rateLimiter;

    private final ShareSettingsService shareSettingsService;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verifications", this::verify)
            .GET("/sharelinks/{slug}/files", this::files)
            .GET("/sharelinks/{slug}/download", this::download)
            .HEAD("/sharelinks/{slug}/download", this::download)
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

    Mono<ServerResponse> verify(ServerRequest request) {
        return request.bodyToMono(VerifyRequest.class)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "请求体不能为空")))
            .flatMap(body -> {
                if (body.slug() == null || body.slug().isBlank()) {
                    return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "分享标识不能为空"));
                }
                return shareLinkService.findBySlug(body.slug())
                    .switchIfEmpty(Mono.error(new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "分享不存在")))
                    .flatMap(link -> verifyPassword(link, body, request));
            });
    }

    private Mono<ServerResponse> verifyPassword(ShareLink link, VerifyRequest body,
                                                ServerRequest request) {
        ShareLinkService.assertAvailable(link);
        if (!link.getSpec().isPasswordEnabled()) {
            return noStore(ServerResponse.ok().contentType(APPLICATION_JSON))
                .bodyValue(new VerifyResponse(""));
        }
        var ip = ClientIpResolver.bucket(ClientIpResolver.resolve(
            request.exchange(), shareSettingsService.trustedProxies()));
        var ipKey = "ip|" + ip + "|" + body.slug();
        var failKey = "fail|" + body.slug();
        if (rateLimiter.isBlocked(ipKey, PER_IP_FAILURES, VERIFY_WINDOW)
            || rateLimiter.isBlocked(failKey, GLOBAL_FAILURES, VERIFY_WINDOW)) {
            return ServerResponse.status(HttpStatus.TOO_MANY_REQUESTS)
                .contentType(APPLICATION_JSON)
                .bodyValue(Map.of("message", "尝试次数过多，请稍后再试"));
        }
        if (!shareLinkService.verifyPassword(link, body.password())) {
            rateLimiter.recordFailure(ipKey);
            rateLimiter.recordFailure(failKey);
            return ServerResponse.status(HttpStatus.FORBIDDEN)
                .contentType(APPLICATION_JSON)
                .bodyValue(Map.of("message", "提取码错误"));
        }
        return noStore(ServerResponse.ok().contentType(APPLICATION_JSON))
            .bodyValue(new VerifyResponse(shareLinkService.issueToken(link)));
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
                return noStore(ServerResponse.ok().contentType(APPLICATION_JSON))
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
        var head = HttpMethod.HEAD.equals(request.method());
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
                    return downloadSingle(request, shareName, link, items, itemId);
                }
                if (!shareSettingsService.isZipDownloadEnabled()) {
                    return noStore(ServerResponse.status(HttpStatus.FORBIDDEN)
                        .contentType(APPLICATION_JSON))
                        .bodyValue(Map.of("message", "打包下载已关闭"));
                }
                if (head) {
                    // ZIP 体积需实际打包才可知，HEAD 直接 405，绝不触发打包
                    return ServerResponse.status(HttpStatus.METHOD_NOT_ALLOWED)
                        .header(HttpHeaders.ALLOW, "GET")
                        .build();
                }
                return downloadZip(shareName, link, items);
            });
    }

    Mono<ServerResponse> downloadSingle(ServerRequest request, String shareName,
                                        ShareLink link, List<ShareLink.Item> items,
                                        String itemId) {
        var item = items.stream()
            .filter(it -> itemId.equals(it.getId()))
            .findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                "文件不存在"));
        var head = HttpMethod.HEAD.equals(request.method());
        var plan = parseRange(request);
        var countDownload = shouldCountDownload(plan, head);
        return attachmentDownloadService.resolve(item)
            .flatMap(target -> switch (target) {
                case DownloadTarget.LocalFile local ->
                    downloadLocal(shareName, item, local, plan, countDownload, head);
                case DownloadTarget.RemoteUri remote ->
                    downloadRemote(shareName, item, remote, countDownload);
            });
    }

    /** 解析后的 Range 请求：present 表示存在 Range 头，malformed 表示语法非法。 */
    private record RangePlan(List<HttpRange> ranges, boolean present, boolean malformed) {
        static final RangePlan ABSENT = new RangePlan(List.of(), false, false);
    }

    private static RangePlan parseRange(ServerRequest request) {
        var rangeHeader = request.headers().firstHeader(HttpHeaders.RANGE);
        if (!StringUtils.hasText(rangeHeader)) {
            return RangePlan.ABSENT;
        }
        try {
            return new RangePlan(HttpRange.parseRanges(rangeHeader), true, false);
        } catch (IllegalArgumentException e) {
            return new RangePlan(List.of(), true, true);
        }
    }

    /** HEAD 探测与续传/后缀 Range 不计入下载次数；非法 Range 视为探测，不计。 */
    private static boolean shouldCountDownload(RangePlan plan, boolean head) {
        if (head) {
            return false;
        }
        if (!plan.present()) {
            return true;
        }
        if (plan.malformed()) {
            return false;
        }
        return plan.ranges().stream()
            .anyMatch(range -> range.getRangeStart(Long.MAX_VALUE) == 0);
    }

    private static boolean isSatisfiable(HttpRange range, long size) {
        return size > 0 && range.getRangeStart(size) < size;
    }

    private Mono<ServerResponse> downloadLocal(String shareName, ShareLink.Item item,
                                               DownloadTarget.LocalFile target,
                                               RangePlan plan, boolean countDownload,
                                               boolean head) {
        return Mono.fromCallable(() -> {
                // fromCallable 返回 null 会变成空 Mono，用 -1 表示文件不存在
                if (!Files.isRegularFile(target.path())) {
                    return -1L;
                }
                return Files.size(target.path());
            })
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(size -> {
                if (size < 0) {
                    return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "文件已丢失"));
                }
                if (!head && plan.present() && (plan.malformed()
                    || plan.ranges().stream().anyMatch(range -> !isSatisfiable(range, size)))) {
                    // 与 WebFlux 写出层一致：任一段越界即整体 416；
                    // 显式给出资源大小（RFC 9110 建议项），且在计数前返回
                    return ServerResponse.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */" + size)
                        .header(HttpHeaders.CACHE_CONTROL, "no-store")
                        .header("X-Content-Type-Options", "nosniff")
                        .build();
                }
                if (countDownload) {
                    shareStatsService.recordDownload(shareName);
                    shareStatsService.recordFileDownload(shareName, item.getId());
                }
                var builder = ServerResponse.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                        contentDisposition(target.fileName()))
                    .contentType(target.mediaType())
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header("X-Content-Type-Options", "nosniff");
                if (head) {
                    // 仅返回响应头，不打开文件体；Content-Length 供探测方判断大小
                    return builder.contentLength(size).build();
                }
                return builder.bodyValue(new FileSystemResource(target.path()));
            });
    }

    private Mono<ServerResponse> downloadRemote(String shareName, ShareLink.Item item,
                                                DownloadTarget.RemoteUri target,
                                                boolean countDownload) {
        if (countDownload) {
            shareStatsService.recordDownload(shareName);
            shareStatsService.recordFileDownload(shareName, item.getId());
        }
        return noStore(ServerResponse.status(HttpStatus.FOUND))
            .location(target.uri())
            .build();
    }

    private Mono<ServerResponse> downloadZip(String shareName, ShareLink link,
                                             List<ShareLink.Item> items) {
        var zipName = sanitizeZipBaseName(link.getSpec().getTitle(), shareName) + ".zip";
        return Flux.fromIterable(items)
            .concatMap(item -> attachmentDownloadService.resolve(item)
                .map(target -> new ShareZipStreamService.ResolvedItem(
                    item.getPath(), target)))
            .collectList()
            .flatMap(resolved -> {
                // 槽位在 zipFlux 创建时获取、流结束/取消时释放
                var flux = shareZipStreamService.zipFlux(resolved);
                shareStatsService.recordDownload(shareName);
                return noStore(ServerResponse.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(zipName))
                    .contentType(MediaType.APPLICATION_OCTET_STREAM))
                    .body(flux, DataBuffer.class);
            })
            .onErrorResume(ShareZipStreamService.SlotUnavailableException.class, e ->
                noStore(ServerResponse.status(HttpStatus.TOO_MANY_REQUESTS)
                    .contentType(APPLICATION_JSON))
                    .bodyValue(Map.of("message", "打包任务繁忙，请稍后重试")));
    }

    private static ServerResponse.BodyBuilder noStore(ServerResponse.BodyBuilder builder) {
        return builder.header(HttpHeaders.CACHE_CONTROL, "no-store")
            .header("X-Content-Type-Options", "nosniff");
    }

    private static String contentDisposition(String fileName) {
        return ContentDisposition.attachment()
            .filename(fileName, StandardCharsets.UTF_8)
            .build()
            .toString();
    }

    static String sanitizeZipBaseName(String title, String fallback) {
        var base = title == null || title.isBlank() ? fallback : title;
        base = base.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (base.isEmpty() || base.length() > 80) {
            base = fallback;
        }
        return base;
    }
}
