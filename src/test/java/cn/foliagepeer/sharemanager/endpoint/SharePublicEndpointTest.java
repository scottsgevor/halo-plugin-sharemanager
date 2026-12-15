package cn.foliagepeer.sharemanager.endpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.service.AttachmentDownloadService;
import cn.foliagepeer.sharemanager.service.DownloadTarget;
import cn.foliagepeer.sharemanager.service.RateLimiter;
import cn.foliagepeer.sharemanager.service.ShareLinkService;
import cn.foliagepeer.sharemanager.service.ShareSettingsService;
import cn.foliagepeer.sharemanager.service.ShareStatsService;
import cn.foliagepeer.sharemanager.service.ShareZipStreamService;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;

class SharePublicEndpointTest {

    private ShareLinkService shareLinkService;

    private ShareSettingsService shareSettingsService;

    private ShareStatsService shareStatsService;

    private AttachmentDownloadService attachmentDownloadService;

    private ShareZipStreamService shareZipStreamService;

    private RateLimiter rateLimiter;

    private SharePublicEndpoint endpoint;

    @BeforeEach
    void setUp() {
        shareLinkService = mock(ShareLinkService.class);
        shareSettingsService = mock(ShareSettingsService.class);
        shareStatsService = mock(ShareStatsService.class);
        attachmentDownloadService = mock(AttachmentDownloadService.class);
        shareZipStreamService = mock(ShareZipStreamService.class);
        rateLimiter = new RateLimiter();
        when(shareSettingsService.trustedProxies()).thenReturn(List.of());
        when(shareSettingsService.isZipDownloadEnabled()).thenReturn(true);
        endpoint = new SharePublicEndpoint(
            shareLinkService,
            shareStatsService,
            attachmentDownloadService,
            shareZipStreamService,
            rateLimiter,
            shareSettingsService);
    }

    @Test
    void unknownSlugReturns404WithoutTouchingLimiter() {
        var limiter = mock(RateLimiter.class);
        var isolated = new SharePublicEndpoint(
            shareLinkService,
            mock(ShareStatsService.class),
            mock(AttachmentDownloadService.class),
            mock(ShareZipStreamService.class),
            limiter,
            shareSettingsService);
        when(shareLinkService.findBySlug("nope")).thenReturn(Mono.empty());

        var error = assertThrows(ResponseStatusException.class,
            () -> isolated.verify(request("nope", "x", "203.0.113.9")).block());

        assertEquals(404, error.getStatusCode().value());
        verifyNoInteractions(limiter);
    }

    @Test
    void passwordlessShareBypassesBlockedLimiter() {
        var link = share("demo", false);
        for (int i = 0; i < 5; i++) {
            rateLimiter.recordFailure("ip|203.0.113.9|demo");
        }
        for (int i = 0; i < 120; i++) {
            rateLimiter.recordFailure("fail|demo");
        }
        when(shareLinkService.findBySlug("demo")).thenReturn(Mono.just(link));

        var response = endpoint.verify(request("demo", null, "203.0.113.9")).block();

        assertEquals(HttpStatus.OK, response.statusCode());
        verify(shareLinkService, never()).verifyPassword(any(), any());
    }

    @Test
    void sixthFailureFromSameIpReturnsTooManyRequests() {
        var link = share("demo", true);
        when(shareLinkService.findBySlug("demo")).thenReturn(Mono.just(link));
        when(shareLinkService.verifyPassword(eq(link), any())).thenReturn(false);

        for (int i = 0; i < 5; i++) {
            assertEquals(HttpStatus.FORBIDDEN,
                endpoint.verify(request("demo", "bad", "203.0.113.9")).block().statusCode());
        }

        assertEquals(HttpStatus.TOO_MANY_REQUESTS,
            endpoint.verify(request("demo", "bad", "203.0.113.9")).block().statusCode());
    }

    @Test
    void ipv6FailuresBucketedBy64Prefix() {
        var link = share("demo", true);
        when(shareLinkService.findBySlug("demo")).thenReturn(Mono.just(link));
        when(shareLinkService.verifyPassword(eq(link), any())).thenReturn(false);

        for (int i = 0; i < 5; i++) {
            assertEquals(HttpStatus.FORBIDDEN,
                endpoint.verify(request("demo", "bad", "2001:db8:1::1")).block().statusCode());
        }

        assertEquals(HttpStatus.TOO_MANY_REQUESTS,
            endpoint.verify(request("demo", "bad", "2001:db8:1::2")).block().statusCode());
        assertEquals(HttpStatus.FORBIDDEN,
            endpoint.verify(request("demo", "bad", "2001:db8:2::1")).block().statusCode());
    }

    @Test
    void globalFailureCapBlocksNewAttempts() {
        var link = share("demo", true);
        when(shareLinkService.findBySlug("demo")).thenReturn(Mono.just(link));
        for (int i = 0; i < 120; i++) {
            rateLimiter.recordFailure("fail|demo");
        }

        var response = endpoint.verify(request("demo", "bad", "198.51.100.7")).block();

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, response.statusCode());
        verify(shareLinkService, never()).verifyPassword(any(), any());
    }

    @Test
    void wrongPasswordRecordsBothFailureKeys() {
        var link = share("demo", true);
        when(shareLinkService.findBySlug("demo")).thenReturn(Mono.just(link));
        when(shareLinkService.verifyPassword(eq(link), any())).thenReturn(false);

        var response = endpoint.verify(request("demo", "bad", "203.0.113.9")).block();

        assertEquals(HttpStatus.FORBIDDEN, response.statusCode());
        assertTrue(rateLimiter.isBlocked("ip|203.0.113.9|demo", 1, Duration.ofMinutes(1)));
        assertTrue(rateLimiter.isBlocked("fail|demo", 1, Duration.ofMinutes(1)));
    }

    @Test
    void correctPasswordIssuesTokenWithoutRecordingFailure() {
        var link = share("demo", true);
        when(shareLinkService.findBySlug("demo")).thenReturn(Mono.just(link));
        when(shareLinkService.verifyPassword(eq(link), any())).thenReturn(true);
        when(shareLinkService.issueToken(link)).thenReturn("tok");

        var response = endpoint.verify(request("demo", "good", "203.0.113.9")).block();

        assertEquals(HttpStatus.OK, response.statusCode());
        assertFalse(rateLimiter.isBlocked("ip|203.0.113.9|demo", 1, Duration.ofMinutes(1)));
        assertFalse(rateLimiter.isBlocked("fail|demo", 1, Duration.ofMinutes(1)));
    }

    @Test
    void localFileResponseIncludesSecurityHeaders(@TempDir Path dir) throws Exception {
        var file = Files.createTempFile(dir, "share-", ".txt");
        var item = item("i1");
        when(attachmentDownloadService.resolve(item)).thenReturn(Mono.just(
            new DownloadTarget.LocalFile(file, "测试.txt", MediaType.TEXT_PLAIN)));

        var response = endpoint.downloadSingle(downloadRequest(HttpMethod.GET, null),
            "share01", share("demo", false), List.of(item), "i1").block();

        assertEquals(HttpStatus.OK, response.statusCode());
        assertEquals("nosniff",
            response.headers().getFirst("X-Content-Type-Options"));
        assertTrue(response.headers().getFirst(HttpHeaders.CONTENT_DISPOSITION)
            .contains("UTF-8"));
        assertEquals("no-store",
            response.headers().getFirst(HttpHeaders.CACHE_CONTROL));
        verify(shareStatsService).recordDownload("share01");
        verify(shareStatsService).recordFileDownload("share01", "i1");
    }

    @Test
    void missingLocalFileDoesNotRecordStats() {
        var item = item("i1");
        when(attachmentDownloadService.resolve(item)).thenReturn(Mono.just(
            new DownloadTarget.LocalFile(Path.of("/nonexistent/share-x"), "x.txt",
                MediaType.TEXT_PLAIN)));

        var error = assertThrows(ResponseStatusException.class,
            () -> endpoint.downloadSingle(downloadRequest(HttpMethod.GET, null),
                "share01", share("demo", false), List.of(item), "i1").block());

        assertEquals(404, error.getStatusCode().value());
        verify(shareStatsService, never()).recordDownload(any());
    }

    @Test
    void remoteUriReturnsRedirectWithNoStore() {
        var item = item("i1");
        when(attachmentDownloadService.resolve(item)).thenReturn(Mono.just(
            new DownloadTarget.RemoteUri(URI.create("https://s3.example/x"))));

        var response = endpoint.downloadSingle(downloadRequest(HttpMethod.GET, null),
            "share01", share("demo", false), List.of(item), "i1").block();

        assertEquals(HttpStatus.FOUND, response.statusCode());
        assertEquals(URI.create("https://s3.example/x"),
            response.headers().getLocation());
        assertEquals("no-store",
            response.headers().getFirst(HttpHeaders.CACHE_CONTROL));
        assertEquals("nosniff",
            response.headers().getFirst("X-Content-Type-Options"));
    }

    @Test
    void headRequestDoesNotCountDownload() {
        var item = item("i1");
        stubRemote(item);

        endpoint.downloadSingle(downloadRequest(HttpMethod.HEAD, null), "share01",
            share("demo", false), List.of(item), "i1").block();

        verify(shareStatsService, never()).recordDownload(any());
        verify(shareStatsService, never()).recordFileDownload(any(), any());
    }

    @Test
    void rangeStartingAtZeroCountsDownload() {
        var item = item("i1");
        stubRemote(item);

        endpoint.downloadSingle(downloadRequest(HttpMethod.GET, "bytes=0-9"), "share01",
            share("demo", false), List.of(item), "i1").block();

        verify(shareStatsService).recordDownload("share01");
        verify(shareStatsService).recordFileDownload("share01", "i1");
    }

    @Test
    void continuationRangeDoesNotCountDownload() {
        var item = item("i1");
        stubRemote(item);

        endpoint.downloadSingle(downloadRequest(HttpMethod.GET, "bytes=100-"), "share01",
            share("demo", false), List.of(item), "i1").block();

        verify(shareStatsService, never()).recordDownload(any());
    }

    @Test
    void suffixRangeDoesNotCountDownload() {
        var item = item("i1");
        stubRemote(item);

        endpoint.downloadSingle(downloadRequest(HttpMethod.GET, "bytes=-500"), "share01",
            share("demo", false), List.of(item), "i1").block();

        verify(shareStatsService, never()).recordDownload(any());
    }

    @Test
    void invalidRangeDoesNotCountDownload() {
        var item = item("i1");
        stubRemote(item);

        endpoint.downloadSingle(downloadRequest(HttpMethod.GET, "bytes=abc"), "share01",
            share("demo", false), List.of(item), "i1").block();

        verify(shareStatsService, never()).recordDownload(any());
    }

    @Test
    void unsatisfiableRangeReturns416WithContentRange(@TempDir Path dir) throws Exception {
        var file = Files.createTempFile(dir, "range-", ".bin");
        Files.write(file, new byte[1000]);
        var item = item("i1");
        when(attachmentDownloadService.resolve(item)).thenReturn(Mono.just(
            new DownloadTarget.LocalFile(file, "b.bin", MediaType.APPLICATION_OCTET_STREAM)));

        var response = endpoint.downloadSingle(downloadRequest(HttpMethod.GET, "bytes=1000-"),
            "share01", share("demo", false), List.of(item), "i1").block();

        assertEquals(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE, response.statusCode());
        assertEquals("bytes */1000", response.headers().getFirst(HttpHeaders.CONTENT_RANGE));
        verify(shareStatsService, never()).recordDownload(any());
        verify(shareStatsService, never()).recordFileDownload(any(), any());
    }

    @Test
    void malformedRangeReturns416WithContentRange(@TempDir Path dir) throws Exception {
        var file = Files.createTempFile(dir, "range-", ".bin");
        Files.write(file, new byte[1000]);
        var item = item("i1");
        when(attachmentDownloadService.resolve(item)).thenReturn(Mono.just(
            new DownloadTarget.LocalFile(file, "b.bin", MediaType.APPLICATION_OCTET_STREAM)));

        var response = endpoint.downloadSingle(downloadRequest(HttpMethod.GET, "bytes=abc"),
            "share01", share("demo", false), List.of(item), "i1").block();

        assertEquals(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE, response.statusCode());
        assertEquals("bytes */1000", response.headers().getFirst(HttpHeaders.CONTENT_RANGE));
        verify(shareStatsService, never()).recordDownload(any());
    }

    @Test
    void mixedRangeWithUnsatisfiableSegmentReturns416(@TempDir Path dir) throws Exception {
        var file = Files.createTempFile(dir, "range-", ".bin");
        Files.write(file, new byte[1000]);
        var item = item("i1");
        when(attachmentDownloadService.resolve(item)).thenReturn(Mono.just(
            new DownloadTarget.LocalFile(file, "b.bin", MediaType.APPLICATION_OCTET_STREAM)));

        for (var range : List.of("bytes=0-9,5000-", "bytes=5000-,0-9")) {
            var response = endpoint.downloadSingle(downloadRequest(HttpMethod.GET, range),
                "share01", share("demo", false), List.of(item), "i1").block();

            assertEquals(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE, response.statusCode(),
                range);
            assertEquals("bytes */1000",
                response.headers().getFirst(HttpHeaders.CONTENT_RANGE), range);
        }
        verify(shareStatsService, never()).recordDownload(any());
        verify(shareStatsService, never()).recordFileDownload(any(), any());
    }

    @Test
    void satisfiableMultiRangeStillCountsAsDownload(@TempDir Path dir) throws Exception {
        var file = Files.createTempFile(dir, "range-", ".bin");
        Files.write(file, new byte[1000]);
        var item = item("i1");
        when(attachmentDownloadService.resolve(item)).thenReturn(Mono.just(
            new DownloadTarget.LocalFile(file, "b.bin", MediaType.APPLICATION_OCTET_STREAM)));

        var response = endpoint.downloadSingle(
            downloadRequest(HttpMethod.GET, "bytes=0-1,4-5"),
            "share01", share("demo", false), List.of(item), "i1").block();

        assertEquals(HttpStatus.OK, response.statusCode());
        verify(shareStatsService).recordDownload("share01");
    }

    @Test
    void headOnSingleFileReturns200WithoutStats(@TempDir Path dir) throws Exception {
        var file = Files.createTempFile(dir, "share-", ".txt");
        Files.writeString(file, "hello");
        var item = item("i1");
        var link = enabledShare("demo");
        link.getSpec().setItems(List.of(item));
        when(shareLinkService.findBySlug("demo")).thenReturn(Mono.just(link));
        when(attachmentDownloadService.resolve(item)).thenReturn(Mono.just(
            new DownloadTarget.LocalFile(file, "测试.txt", MediaType.TEXT_PLAIN)));

        client().head().uri("/sharelinks/demo/download?itemId=i1")
            .exchange()
            .expectStatus().isOk()
            .expectHeader().exists(HttpHeaders.CONTENT_DISPOSITION)
            .expectHeader().exists(HttpHeaders.CONTENT_LENGTH)
            .expectBody().isEmpty();

        verify(shareStatsService, never()).recordDownload(any());
        verify(shareStatsService, never()).recordFileDownload(any(), any());
    }

    @Test
    void headOnZipReturns405WithoutPackaging() {
        var item = item("i1");
        var link = enabledShare("demo");
        link.getSpec().setItems(List.of(item));
        when(shareLinkService.findBySlug("demo")).thenReturn(Mono.just(link));

        client().head().uri("/sharelinks/demo/download")
            .exchange()
            .expectStatus().isEqualTo(HttpStatus.METHOD_NOT_ALLOWED)
            .expectHeader().valueEquals(HttpHeaders.ALLOW, "GET");

        verifyNoInteractions(shareZipStreamService);
    }

    @Test
    void zipDisabledReturns403WithoutPackaging() {
        var item = item("i1");
        var link = enabledShare("demo");
        link.getSpec().setItems(List.of(item));
        when(shareLinkService.findBySlug("demo")).thenReturn(Mono.just(link));
        when(shareSettingsService.isZipDownloadEnabled()).thenReturn(false);

        client().get().uri("/sharelinks/demo/download")
            .exchange()
            .expectStatus().isEqualTo(HttpStatus.FORBIDDEN)
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            .expectBody().jsonPath("$.message").isEqualTo("打包下载已关闭");

        verifyNoInteractions(shareZipStreamService);
        verify(shareStatsService, never()).recordDownload(any());
        verify(shareStatsService, never()).recordFileDownload(any(), any());
    }

    @Test
    void zipBusyReturns429WithNoStore() {
        var item = item("i1");
        var link = enabledShare("demo");
        link.getSpec().setItems(List.of(item));
        when(shareLinkService.findBySlug("demo")).thenReturn(Mono.just(link));
        when(attachmentDownloadService.resolve(item)).thenReturn(Mono.just(
            new DownloadTarget.LocalFile(Path.of("/x"), "x.txt", MediaType.TEXT_PLAIN)));
        when(shareZipStreamService.zipFlux(anyList()))
            .thenThrow(new ShareZipStreamService.SlotUnavailableException("busy"));

        client().get().uri("/sharelinks/demo/download")
            .exchange()
            .expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            .expectBody().jsonPath("$.message").isEqualTo("打包任务繁忙，请稍后重试");
    }

    @Test
    void filesResponseIncludesSecurityHeaders() {
        when(shareLinkService.findBySlug("demo")).thenReturn(Mono.just(enabledShare("demo")));

        client().get().uri("/sharelinks/demo/files")
            .exchange()
            .expectStatus().isOk()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            .expectBody().jsonPath("$.items").isArray();
    }

    @Test
    void verifyResponseIncludesSecurityHeaders() {
        when(shareLinkService.findBySlug("demo")).thenReturn(Mono.just(share("demo", false)));

        client().post().uri("/verifications")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(new SharePublicEndpoint.VerifyRequest("demo", "x"))
            .exchange()
            .expectStatus().isOk()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            .expectBody().jsonPath("$.token").isEqualTo("");
    }

    @Test
    void zipDisabledDoesNotAffectSingleFileDownload(@TempDir Path dir) throws Exception {
        var file = Files.createTempFile(dir, "share-", ".txt");
        Files.writeString(file, "hello");
        var item = item("i1");
        var link = enabledShare("demo");
        link.getSpec().setItems(List.of(item));
        when(shareLinkService.findBySlug("demo")).thenReturn(Mono.just(link));
        when(shareSettingsService.isZipDownloadEnabled()).thenReturn(false);
        when(attachmentDownloadService.resolve(item)).thenReturn(Mono.just(
            new DownloadTarget.LocalFile(file, "测试.txt", MediaType.TEXT_PLAIN)));

        client().get().uri("/sharelinks/demo/download?itemId=i1")
            .exchange()
            .expectStatus().isOk()
            .expectBody(String.class).isEqualTo("hello");
    }

    @Test
    void headOnMissingFileReturns404() {
        var item = item("i1");
        var link = enabledShare("demo");
        link.getSpec().setItems(List.of(item));
        when(shareLinkService.findBySlug("demo")).thenReturn(Mono.just(link));
        when(attachmentDownloadService.resolve(item)).thenReturn(Mono.just(
            new DownloadTarget.LocalFile(Path.of("/nonexistent/share-x"), "x.txt",
                MediaType.TEXT_PLAIN)));

        client().head().uri("/sharelinks/demo/download?itemId=i1")
            .exchange()
            .expectStatus().isNotFound();
    }

    @Test
    void getOnSingleFileStillWorks(@TempDir Path dir) throws Exception {
        var file = Files.createTempFile(dir, "share-", ".txt");
        Files.writeString(file, "hello");
        var item = item("i1");
        var link = enabledShare("demo");
        link.getSpec().setItems(List.of(item));
        when(shareLinkService.findBySlug("demo")).thenReturn(Mono.just(link));
        when(attachmentDownloadService.resolve(item)).thenReturn(Mono.just(
            new DownloadTarget.LocalFile(file, "测试.txt", MediaType.TEXT_PLAIN)));

        client().get().uri("/sharelinks/demo/download?itemId=i1")
            .exchange()
            .expectStatus().isOk()
            .expectBody(String.class).isEqualTo("hello");
    }

    @Test
    void sanitizeZipBaseNameStripsControlCharacters() {
        var name = SharePublicEndpoint.sanitizeZipBaseName("a\u0007b\u0001c", "fallback");

        assertEquals("a_b_c", name);
    }

    @Test
    void getOnZipStillWorks() {
        var item = item("i1");
        var link = enabledShare("demo");
        link.getSpec().setItems(List.of(item));
        when(shareLinkService.findBySlug("demo")).thenReturn(Mono.just(link));
        when(attachmentDownloadService.resolve(item)).thenReturn(Mono.just(
            new DownloadTarget.LocalFile(Path.of("/x"), "x.txt", MediaType.TEXT_PLAIN)));
        when(shareZipStreamService.zipFlux(anyList())).thenReturn(Flux.empty());

        client().get().uri("/sharelinks/demo/download")
            .exchange()
            .expectStatus().isOk()
            .expectHeader().exists(HttpHeaders.CONTENT_DISPOSITION)
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff");
    }

    private WebTestClient client() {
        return WebTestClient.bindToRouterFunction(endpoint.endpoint()).build();
    }

    private static ShareLink enabledShare(String slug) {
        var link = share(slug, false);
        link.getSpec().setEnabled(true);
        return link;
    }

    private void stubRemote(ShareLink.Item item) {
        when(attachmentDownloadService.resolve(item)).thenReturn(Mono.just(
            new DownloadTarget.RemoteUri(URI.create("https://s3.example/x"))));
    }

    private static ServerRequest downloadRequest(HttpMethod method, String range) {
        var request = mock(ServerRequest.class);
        when(request.method()).thenReturn(method);
        var headers = mock(ServerRequest.Headers.class);
        when(request.headers()).thenReturn(headers);
        when(headers.firstHeader(HttpHeaders.RANGE)).thenReturn(range);
        return request;
    }

    private static ShareLink.Item item(String id) {
        var item = new ShareLink.Item();
        item.setId(id);
        item.setPath("a.txt");
        return item;
    }

    private static ServerRequest request(String slug, String password, String remoteIp) {
        var request = mock(ServerRequest.class);
        when(request.bodyToMono(SharePublicEndpoint.VerifyRequest.class))
            .thenReturn(Mono.just(new SharePublicEndpoint.VerifyRequest(slug, password)));
        var builder = MockServerHttpRequest.post("/verifications")
            .remoteAddress(new InetSocketAddress(remoteIp, 45678));
        when(request.exchange()).thenReturn(MockServerWebExchange.from(builder.build()));
        return request;
    }

    private static ShareLink share(String slug, boolean passwordEnabled) {
        var link = new ShareLink();
        var metadata = new Metadata();
        metadata.setName("share01");
        link.setMetadata(metadata);
        link.getSpec().setSlug(slug);
        link.getSpec().setPasswordEnabled(passwordEnabled);
        return link;
    }
}
