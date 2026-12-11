package cn.foliagepeer.sharemanager.security;

import cn.foliagepeer.sharemanager.service.ProtectedAttachmentRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.PathContainer;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import run.halo.app.security.AfterSecurityWebFilter;

/**
 * 拦截受保护分享附件在 /upload/** 下的静态直链访问。
 *
 * <p>实现 {@link AfterSecurityWebFilter}（认证后执行）：管理员按角色放行，
 * 访客一律 403；ShareToken 不参与判定，保证提取码/过期/停用的即时可撤销性。
 * 非 /upload/** 请求按路由同口径（解码后的首个路径段）判定，零 I/O 放行。
 */
@Component
@RequiredArgsConstructor
public class ProtectedUploadWebFilter implements AfterSecurityWebFilter {

    private static final String ROLE_SUPER = "super-role";
    private static final String ROLE_VIEW_ATTACHMENTS = "role-template-view-attachments";
    private static final String ROLE_MANAGE_ATTACHMENTS = "role-template-manage-attachments";

    private final ProtectedAttachmentRegistry registry;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (!isUploadRequest(exchange)) {
            return chain.filter(exchange);
        }
        var rawPath = exchange.getRequest().getURI().getRawPath();
        var key = ProtectedAttachmentRegistry.normalizeUploadPath(rawPath);
        if (key == null) {
            return reject(exchange);
        }
        if (!registry.isProtected(key)) {
            return chain.filter(exchange);
        }
        return isAttachmentAdmin()
            .flatMap(allowed -> allowed ? chain.filter(exchange) : reject(exchange));
    }

    /**
     * 与路由同口径判定请求是否落在 /upload/** 下：取首个路径段的解码值。
     *
     * <p>PathContainer 跳过空段，因此 {@code //upload/x} 的首段同样是 upload；
     * 大小写敏感与 PathPattern 一致（{@code /Upload/x} 不会被路由命中，必须放行）。
     */
    private static boolean isUploadRequest(ServerWebExchange exchange) {
        var path = exchange.getRequest().getPath().pathWithinApplication();
        for (var element : path.elements()) {
            if (element instanceof PathContainer.PathSegment segment) {
                return "upload".equals(segment.valueToMatch());
            }
        }
        return false;
    }

    private static Mono<Boolean> isAttachmentAdmin() {
        return ReactiveSecurityContextHolder.getContext()
            .map(SecurityContext::getAuthentication)
            .filter(Authentication::isAuthenticated)
            .map(auth -> auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(ProtectedUploadWebFilter::isAttachmentAdminRole))
            .defaultIfEmpty(false);
    }

    static boolean isAttachmentAdminRole(String authority) {
        if (authority == null) {
            return false;
        }
        var role = authority.startsWith("ROLE_") ? authority.substring("ROLE_".length())
            : authority;
        return ROLE_SUPER.equals(role) || ROLE_VIEW_ATTACHMENTS.equals(role)
            || ROLE_MANAGE_ATTACHMENTS.equals(role);
    }

    private static Mono<Void> reject(ServerWebExchange exchange) {
        var response = exchange.getResponse();
        response.setStatusCode(HttpStatus.FORBIDDEN);
        response.getHeaders().setCacheControl("no-store");
        return response.setComplete();
    }
}
