package cn.foliagepeer.sharemanager.util;

import java.util.Collection;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import reactor.core.publisher.Mono;

/**
 * 明文提取码仅对具备管理权限的调用者可见。
 */
public final class PasswordAccessPolicy {

    public static final String MANAGE_ROLE = "sharemanager-role-manage";

    private static final String ROLE_PREFIX = "ROLE_";

    private static final String SUPER_ROLE = "super-role";

    private PasswordAccessPolicy() {
    }

    /** 是否具备分享管理权限（manage 角色或超级管理员）。 */
    public static Mono<Boolean> mayManage() {
        return ReactiveSecurityContextHolder.getContext()
            .map(SecurityContext::getAuthentication)
            .filter(Authentication::isAuthenticated)
            .map(Authentication::getAuthorities)
            .map(PasswordAccessPolicy::hasManageRole)
            .defaultIfEmpty(false)
            .onErrorReturn(false);
    }

    public static Mono<Boolean> mayReadPassword() {
        return mayManage();
    }

    private static boolean hasManageRole(Collection<? extends GrantedAuthority> authorities) {
        return authorities.stream()
            .map(GrantedAuthority::getAuthority)
            .filter(authority -> authority != null && authority.startsWith(ROLE_PREFIX))
            .map(authority -> authority.substring(ROLE_PREFIX.length()))
            .anyMatch(role -> SUPER_ROLE.equals(role) || MANAGE_ROLE.equals(role));
    }
}
