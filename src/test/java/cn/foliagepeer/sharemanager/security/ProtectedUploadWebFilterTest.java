package cn.foliagepeer.sharemanager.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.foliagepeer.sharemanager.service.ProtectedAttachmentRegistry;
import java.net.URI;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.Role;
import run.halo.app.core.user.service.RoleService;
import run.halo.app.extension.Metadata;

class ProtectedUploadWebFilterTest {

    private ProtectedAttachmentRegistry registry;

    private RoleService roleService;

    private ProtectedUploadWebFilter filter;

    private WebFilterChain chain;

    @BeforeEach
    void setUp() {
        registry = mock(ProtectedAttachmentRegistry.class);
        roleService = mock(RoleService.class);
        filter = new ProtectedUploadWebFilter(registry, roleService);
        chain = mock(WebFilterChain.class);
        when(chain.filter(any())).thenReturn(Mono.empty());
    }

    @Test
    void passesNonUploadPathWithoutLookup() {
        filter.filter(exchange("/apis/api.sharemanager/x"), chain).block();

        verify(chain).filter(any());
        verify(registry, never()).isProtected(any());
    }

    @Test
    void passesUnprotectedUploadPath() {
        when(registry.isProtected("upload/a.png")).thenReturn(false);

        filter.filter(exchange("/upload/a.png"), chain).block();

        verify(chain).filter(any());
    }

    @Test
    void blocksProtectedPathForAnonymousAndSetsNoStore() {
        var exchange = exchange("/upload/a.png");
        when(registry.isProtected("upload/a.png")).thenReturn(true);

        filter.filter(exchange, chain).block();

        assertEquals(HttpStatus.FORBIDDEN, exchange.getResponse().getStatusCode());
        assertEquals("no-store",
            exchange.getResponse().getHeaders().getCacheControl());
        verify(chain, never()).filter(any());
    }

    @Test
    void allowsProtectedPathForAttachmentViewRole() {
        var exchange = exchange("/upload/a.png");
        when(registry.isProtected("upload/a.png")).thenReturn(true);

        filter.filter(exchange, chain)
            .contextWrite(ReactiveSecurityContextHolder.withSecurityContext(
                Mono.just(context("ROLE_role-template-view-attachments"))))
            .block();

        verify(chain).filter(any());
    }

    @Test
    void allowsProtectedPathForManageRoleAndSuperRole() {
        var exchange = exchange("/upload/a.png");
        when(registry.isProtected("upload/a.png")).thenReturn(true);

        filter.filter(exchange, chain)
            .contextWrite(ReactiveSecurityContextHolder.withSecurityContext(
                Mono.just(context("ROLE_role-template-manage-attachments"))))
            .block();
        filter.filter(exchange, chain)
            .contextWrite(ReactiveSecurityContextHolder.withSecurityContext(
                Mono.just(context("ROLE_super-role"))))
            .block();

        verify(chain, org.mockito.Mockito.times(2)).filter(any());
    }

    @Test
    void blocksPercentEncodedUploadPrefixes() {
        when(registry.isProtected("upload/a.png")).thenReturn(true);

        for (var path : List.of("/%75pload/a.png", "/uploa%64/a.png",
            "/%75%70%6c%6f%61%64/a.png")) {
            var exchange = exchange(path);

            filter.filter(exchange, chain).block();

            assertEquals(HttpStatus.FORBIDDEN, exchange.getResponse().getStatusCode(), path);
        }
        verify(registry, org.mockito.Mockito.times(3)).isProtected("upload/a.png");
        verify(chain, never()).filter(any());
    }

    @Test
    void rejectsMatrixParameterAndDoubleSlashBeforeLookup() {
        var matrix = exchange("/upload;x=1/a.png");
        filter.filter(matrix, chain).block();
        assertEquals(HttpStatus.FORBIDDEN, matrix.getResponse().getStatusCode());

        // 相对 URI 会把 // 解析成 authority，必须用绝对 URI 保留双斜杠路径
        var doubleSlash = MockServerWebExchange.from(MockServerHttpRequest
            .method(HttpMethod.GET, URI.create("http://localhost//upload/a.png")).build());
        filter.filter(doubleSlash, chain).block();
        assertEquals(HttpStatus.FORBIDDEN, doubleSlash.getResponse().getStatusCode());

        verify(registry, never()).isProtected(any());
        verify(chain, never()).filter(any());
    }

    @Test
    void passesNonUploadFirstSegmentWithoutLookup() {
        for (var path : List.of("/uploads/a.png", "/Upload/a.png", "/x/upload/a.png")) {
            filter.filter(exchange(path), chain).block();
        }

        verify(chain, org.mockito.Mockito.times(3)).filter(any());
        verify(registry, never()).isProtected(any());
    }

    @Test
    void allowsUnprotectedEncodedUploadPath() {
        when(registry.isProtected("upload/a.png")).thenReturn(false);

        filter.filter(exchange("/%75pload/a.png"), chain).block();

        verify(chain).filter(any());
    }

    @Test
    void rejectsAbnormalPathWithoutRegistryLookup() {
        var exchange = exchange("/upload/..%2fsecret");

        filter.filter(exchange, chain).block();

        assertEquals(HttpStatus.FORBIDDEN, exchange.getResponse().getStatusCode());
        verify(registry, never()).isProtected(any());
        verify(chain, never()).filter(any());
    }

    @Test
    void filterRejectsMalformedPathRegardlessOfProtection() {
        var exchange = exchange("/upload/%2e%2e/secret.png");

        filter.filter(exchange, chain).block();

        assertEquals(HttpStatus.FORBIDDEN, exchange.getResponse().getStatusCode());
        verify(registry, never()).isProtected(any());
        verify(chain, never()).filter(any());
    }

    @Test
    void allowsProtectedPathForCustomRoleDependency() {
        var exchange = exchange("/upload/a.png");
        when(registry.isProtected("upload/a.png")).thenReturn(true);
        when(roleService.listDependenciesFlux(Set.of("custom-share-admin")))
            .thenReturn(Flux.just(role("role-template-view-attachments")));

        filter.filter(exchange, chain)
            .contextWrite(ReactiveSecurityContextHolder.withSecurityContext(
                Mono.just(context("ROLE_custom-share-admin"))))
            .block();

        verify(chain).filter(any());
    }

    @Test
    void rejectsCustomRoleWithoutAttachmentDependency() {
        var exchange = exchange("/upload/a.png");
        when(registry.isProtected("upload/a.png")).thenReturn(true);
        when(roleService.listDependenciesFlux(Set.of("custom-other")))
            .thenReturn(Flux.empty());

        filter.filter(exchange, chain)
            .contextWrite(ReactiveSecurityContextHolder.withSecurityContext(
                Mono.just(context("ROLE_custom-other"))))
            .block();

        assertEquals(HttpStatus.FORBIDDEN, exchange.getResponse().getStatusCode());
        verify(chain, never()).filter(any());
    }

    @Test
    void fastPathDoesNotQueryRoleService() {
        var exchange = exchange("/upload/a.png");
        when(registry.isProtected("upload/a.png")).thenReturn(true);

        filter.filter(exchange, chain)
            .contextWrite(ReactiveSecurityContextHolder.withSecurityContext(
                Mono.just(context("ROLE_role-template-view-attachments"))))
            .block();

        verify(chain).filter(any());
        verify(roleService, never()).listDependenciesFlux(any());
    }

    @Test
    void anonymousDoesNotQueryRoleService() {
        var exchange = exchange("/upload/a.png");
        when(registry.isProtected("upload/a.png")).thenReturn(true);
        var anonymous = new AnonymousAuthenticationToken("key", "anonymous",
            List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority(
                "ROLE_anonymous")));

        filter.filter(exchange, chain)
            .contextWrite(ReactiveSecurityContextHolder.withSecurityContext(
                Mono.just(new SecurityContextImpl(anonymous))))
            .block();

        assertEquals(HttpStatus.FORBIDDEN, exchange.getResponse().getStatusCode());
        verify(roleService, never()).listDependenciesFlux(any());
    }

    @Test
    void roleCheckHandlesPrefixVariants() {
        assertTrue(ProtectedUploadWebFilter.isAttachmentAdminRole(
            "ROLE_role-template-view-attachments"));
        assertTrue(ProtectedUploadWebFilter.isAttachmentAdminRole("super-role"));
        assertFalse(ProtectedUploadWebFilter.isAttachmentAdminRole("ROLE_editor"));
        assertFalse(ProtectedUploadWebFilter.isAttachmentAdminRole(null));
    }

    private static MockServerWebExchange exchange(String path) {
        return MockServerWebExchange.from(
            MockServerHttpRequest.method(HttpMethod.GET, URI.create(path)).build());
    }

    private static Role role(String name) {
        var role = new Role();
        var metadata = new Metadata();
        metadata.setName(name);
        role.setMetadata(metadata);
        return role;
    }

    private static SecurityContextImpl context(String authority) {
        return new SecurityContextImpl(new UsernamePasswordAuthenticationToken(
            "tester", "n/a",
            List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority(
                authority))));
    }
}
