package cn.foliagepeer.sharemanager.endpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.service.AttachmentDownloadService;
import cn.foliagepeer.sharemanager.service.RateLimiter;
import cn.foliagepeer.sharemanager.service.ShareLinkService;
import cn.foliagepeer.sharemanager.service.ShareSettingsService;
import cn.foliagepeer.sharemanager.service.ShareStatsService;
import cn.foliagepeer.sharemanager.service.ShareZipStreamService;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;

class SharePublicEndpointTest {

    private ShareLinkService shareLinkService;

    private ShareSettingsService shareSettingsService;

    private RateLimiter rateLimiter;

    private SharePublicEndpoint endpoint;

    @BeforeEach
    void setUp() {
        shareLinkService = mock(ShareLinkService.class);
        shareSettingsService = mock(ShareSettingsService.class);
        rateLimiter = new RateLimiter();
        when(shareSettingsService.trustedProxies()).thenReturn(List.of());
        endpoint = new SharePublicEndpoint(
            shareLinkService,
            mock(ShareStatsService.class),
            mock(AttachmentDownloadService.class),
            mock(ShareZipStreamService.class),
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
