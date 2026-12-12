package cn.foliagepeer.sharemanager.util;

import java.util.Collection;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.core.user.service.RoleService;

/**
 * 明文提取码仅对具备管理权限的调用者可见。
 *
 * <p>直接持有 manage 或超级管理员角色时走快速路径；自定义角色通过依赖继承权限时，
 * 经 RoleService 展开角色依赖（与 ProtectedUploadWebFilter 同口径）。
 */
@Component
@RequiredArgsConstructor
public class PasswordAccessPolicy {

    public static final String MANAGE_ROLE = "sharemanager-role-manage";

    private static final String ROLE_PREFIX = "ROLE_";

    private static final String SUPER_ROLE = "super-role";

    private final RoleService roleService;

    public Mono<Boolean> mayManage() {
        return ReactiveSecurityContextHolder.getContext()
            .map(SecurityContext::getAuthentication)
            .filter(Authentication::isAuthenticated)
            // 匿名令牌同样 isAuthenticated，显式排除以免匿名请求触发角色展开查询
            .filter(auth -> !(auth instanceof AnonymousAuthenticationToken))
            .flatMap(auth -> {
                var roleNames = roleNames(auth.getAuthorities());
                if (roleNames.isEmpty()) {
                    return Mono.just(false);
                }
                if (roleNames.stream().anyMatch(PasswordAccessPolicy::isManageRole)) {
                    return Mono.just(true);
                }
                return roleService.listDependenciesFlux(roleNames)
                    .map(role -> role.getMetadata().getName())
                    .any(PasswordAccessPolicy::isManageRole)
                    .defaultIfEmpty(false);
            })
            .defaultIfEmpty(false)
            .onErrorReturn(false);
    }

    public Mono<Boolean> mayReadPassword() {
        return mayManage();
    }

    private static Set<String> roleNames(Collection<? extends GrantedAuthority> authorities) {
        return authorities.stream()
            .map(GrantedAuthority::getAuthority)
            .filter(authority -> authority != null && authority.startsWith(ROLE_PREFIX))
            .map(authority -> authority.substring(ROLE_PREFIX.length()))
            .collect(Collectors.toSet());
    }

    private static boolean isManageRole(String role) {
        return SUPER_ROLE.equals(role) || MANAGE_ROLE.equals(role);
    }
}
