package cn.foliagepeer.sharemanager.util;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.Role;
import run.halo.app.core.user.service.RoleService;
import run.halo.app.extension.Metadata;

class PasswordAccessPolicyTest {

    private RoleService roleService;

    private PasswordAccessPolicy policy;

    @BeforeEach
    void setUp() {
        roleService = mock(RoleService.class);
        when(roleService.listDependenciesFlux(any())).thenReturn(Flux.empty());
        policy = new PasswordAccessPolicy(roleService);
    }

    @Test
    void anonymousCannotReadPassword() {
        assertFalse(policy.mayReadPassword().block());
    }

    @Test
    void viewRoleCannotReadPassword() {
        assertFalse(canReadWith("ROLE_sharemanager-role-view"));
    }

    @Test
    void manageRoleCanReadPassword() {
        assertTrue(canReadWith("ROLE_sharemanager-role-manage"));
    }

    @Test
    void superRoleCanReadPassword() {
        assertTrue(canReadWith("ROLE_super-role"));
    }

    @Test
    void manageRoleCanManage() {
        assertTrue(canManageWith("ROLE_sharemanager-role-manage"));
    }

    @Test
    void directManageRoleSkipsRoleLookup() {
        assertTrue(canManageWith("ROLE_sharemanager-role-manage"));

        verify(roleService, never()).listDependenciesFlux(any());
    }

    @Test
    void viewRoleCannotManage() {
        assertFalse(canManageWith("ROLE_sharemanager-role-view"));
    }

    @Test
    void inheritedManageRoleCanManage() {
        when(roleService.listDependenciesFlux(any()))
            .thenReturn(Flux.just(role("sharemanager-role-manage")));

        assertTrue(canManageWith("ROLE_custom-share-role"));

        verify(roleService).listDependenciesFlux(any());
    }

    @Test
    void inheritedViewRoleCannotManage() {
        when(roleService.listDependenciesFlux(any()))
            .thenReturn(Flux.just(role("sharemanager-role-view")));

        assertFalse(canManageWith("ROLE_custom-share-role"));
    }

    @Test
    void manageRoleMatchesRoleTemplateName() throws Exception {
        try (var in = getClass().getResourceAsStream("/extensions/role-template.yaml")) {
            assertTrue(in != null);
            var yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(yaml.contains("name: " + PasswordAccessPolicy.MANAGE_ROLE),
                "MANAGE_ROLE 必须与 role-template.yaml 的 metadata.name 一致");
        }
    }

    private boolean canReadWith(String... authorities) {
        return evaluate(policy.mayReadPassword(), authorities);
    }

    private boolean canManageWith(String... authorities) {
        return evaluate(policy.mayManage(), authorities);
    }

    private static boolean evaluate(Mono<Boolean> decision, String... authorities) {
        var granted = Arrays.stream(authorities)
            .map(SimpleGrantedAuthority::new)
            .toList();
        var authentication = new UsernamePasswordAuthenticationToken("tester", "n/a", granted);
        var context = new SecurityContextImpl(authentication);
        return Boolean.TRUE.equals(decision
            .contextWrite(ReactiveSecurityContextHolder.withSecurityContext(Mono.just(context)))
            .block());
    }

    private static Role role(String name) {
        var role = new Role();
        var metadata = new Metadata();
        metadata.setName(name);
        role.setMetadata(metadata);
        return role;
    }
}
