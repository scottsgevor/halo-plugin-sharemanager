package cn.foliagepeer.sharemanager.util;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import reactor.core.publisher.Mono;

class PasswordAccessPolicyTest {

    @Test
    void anonymousCannotReadPassword() {
        assertFalse(PasswordAccessPolicy.mayReadPassword().block());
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
    void viewRoleCannotManage() {
        assertFalse(canManageWith("ROLE_sharemanager-role-view"));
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

    private static boolean canReadWith(String... authorities) {
        return evaluate(PasswordAccessPolicy.mayReadPassword(), authorities);
    }

    private static boolean canManageWith(String... authorities) {
        return evaluate(PasswordAccessPolicy.mayManage(), authorities);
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
}
