package cn.foliagepeer.sharemanager.util;

import java.util.Collection;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import reactor.core.publisher.Mono;
import run.halo.app.security.authorization.AuthorityUtils;

/**
 * 明文提取码仅对具备管理权限的调用者可见。
 */
public final class PasswordAccessPolicy {

    public static final String MANAGE_ROLE = "sharemanager-role-manage";

    private PasswordAccessPolicy() {
    }

    public static Mono<Boolean> mayReadPassword() {
        return ReactiveSecurityContextHolder.getContext()
            .map(SecurityContext::getAuthentication)
            .filter(Authentication::isAuthenticated)
            .map(Authentication::getAuthorities)
            .map(PasswordAccessPolicy::hasManageRole)
            .defaultIfEmpty(false)
            .onErrorReturn(false);
    }

    private static boolean hasManageRole(Collection<? extends GrantedAuthority> authorities) {
        var roles = AuthorityUtils.authoritiesToRoles(authorities);
        return roles.contains(AuthorityUtils.SUPER_ROLE_NAME) || roles.contains(MANAGE_ROLE);
    }
}
