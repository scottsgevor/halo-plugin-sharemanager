package cn.foliagepeer.sharemanager.router;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cn.foliagepeer.sharemanager.service.ShareLinkService;
import cn.foliagepeer.sharemanager.service.ShareSettingsService;
import cn.foliagepeer.sharemanager.service.ShareStatsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.util.pattern.PathPatternParser;
import run.halo.app.theme.TemplateNameResolver;

class SharePageRouterTest {

    private SharePageRouter router;

    @BeforeEach
    void setUp() {
        var settingsService = mock(ShareSettingsService.class);
        when(settingsService.current()).thenReturn(new ShareSettingsService.PrefixState(
            "share", PathPatternParser.defaultInstance.parse("/share/{slug}"),
            "share", true));
        router = new SharePageRouter(
            settingsService,
            mock(ShareLinkService.class),
            mock(ShareStatsService.class),
            mock(TemplateNameResolver.class),
            mock(SiteBrandingResolver.class));
    }

    @Test
    void nonGetRequestReturnsEmpty() {
        assertNull(router.route(request(HttpMethod.POST, "/share/abc")).block());
    }

    @Test
    void nonMatchingPathReturnsEmpty() {
        assertNull(router.route(request(HttpMethod.GET, "/console/x")).block());
    }

    @Test
    void matchingPathReturnsHandler() {
        assertNotNull(router.route(request(HttpMethod.GET, "/share/abc")).block());
    }

    private static ServerRequest request(HttpMethod method, String path) {
        var request = mock(ServerRequest.class);
        when(request.method()).thenReturn(method);
        when(request.exchange()).thenReturn(MockServerWebExchange.from(
            MockServerHttpRequest.method(method, path).build()));
        return request;
    }
}
