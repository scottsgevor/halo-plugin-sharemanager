package cn.foliagepeer.sharemanager.router;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.infra.SystemInfo;
import run.halo.app.infra.SystemInfoGetter;

class SiteBrandingResolverTest {

    private final SystemInfoGetter getter = mock(SystemInfoGetter.class);

    private final SiteBrandingResolver resolver = new SiteBrandingResolver(getter);

    @Test
    void mapsAllFields() {
        var info = new SystemInfo()
            .setTitle("站点名")
            .setSubtitle("副标题")
            .setLogo("/upload/logo.png")
            .setFavicon("https://cdn.example.com/favicon.ico");
        when(getter.get()).thenReturn(Mono.just(info));

        var branding = resolver.resolve().block();

        assertNotNull(branding);
        assertEquals("站点名", branding.title());
        assertEquals("副标题", branding.subtitle());
        assertEquals("/upload/logo.png", branding.logo());
        assertEquals("https://cdn.example.com/favicon.ico", branding.favicon());
    }

    @Test
    void blankStringsNormalizedToNull() {
        var info = new SystemInfo()
            .setTitle("   ")
            .setSubtitle("")
            .setLogo(null)
            .setFavicon("  x  ");
        when(getter.get()).thenReturn(Mono.just(info));

        var branding = resolver.resolve().block();

        assertNotNull(branding);
        assertNull(branding.title());
        assertNull(branding.subtitle());
        assertNull(branding.logo());
        assertEquals("x", branding.favicon());
    }

    @Test
    void getterErrorDegradesToEmpty() {
        when(getter.get()).thenReturn(Mono.error(new RuntimeException("boom")));

        assertEquals(SiteBranding.empty(), resolver.resolve().block());
    }

    @Test
    void getterEmptyDegradesToEmpty() {
        when(getter.get()).thenReturn(Mono.empty());

        assertEquals(SiteBranding.empty(), resolver.resolve().block());
    }

    @Test
    void conversionErrorDegradesToEmpty() {
        var info = mock(SystemInfo.class);
        when(info.getTitle()).thenThrow(new IllegalStateException("bad"));
        when(getter.get()).thenReturn(Mono.just(info));

        assertEquals(SiteBranding.empty(), resolver.resolve().block());
    }
}
