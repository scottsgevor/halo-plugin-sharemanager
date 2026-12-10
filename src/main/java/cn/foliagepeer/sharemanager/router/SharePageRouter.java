package cn.foliagepeer.sharemanager.router;

import cn.foliagepeer.sharemanager.service.ShareLinkService;
import cn.foliagepeer.sharemanager.service.ShareSettingsService;
import cn.foliagepeer.sharemanager.service.ShareStatsService;
import java.util.HashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.HandlerFunction;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.theme.TemplateNameResolver;
import run.halo.app.theme.router.ModelConst;

/**
 * 访客分享页：/{sharePrefix}/{slug}，前缀支持设置热生效。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SharePageRouter implements RouterFunction<ServerResponse> {

    private static final String TEMPLATE_ID = "plugin:sharemanager:share";

    private final ShareSettingsService shareSettingsService;

    private final ShareLinkService shareLinkService;

    private final ShareStatsService shareStatsService;

    private final TemplateNameResolver templateNameResolver;

    private final SiteBrandingResolver brandingResolver;

    @Override
    public Mono<HandlerFunction<ServerResponse>> route(ServerRequest request) {
        if (!HttpMethod.GET.equals(request.method())) {
            return Mono.empty();
        }
        var path = request.exchange().getRequest().getPath().pathWithinApplication();
        var match = shareSettingsService.current().pattern().matchAndExtract(path);
        if (match == null) {
            return Mono.empty();
        }
        var slug = match.getUriVariables().get("slug");
        if (slug == null || slug.isBlank()) {
            return Mono.empty();
        }
        return Mono.just(serverRequest -> render(serverRequest, slug));
    }

    private Mono<ServerResponse> render(ServerRequest request, String slug) {
        var token = request.queryParam("token").orElse(null);
        return shareLinkService.findBySlug(slug)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "分享不存在或已被删除")))
            .flatMap(link -> {
                ShareLinkService.assertAvailable(link);
                shareStatsService.recordAccess(link.getMetadata().getName());
                boolean hasPassword = link.getSpec().isPasswordEnabled();
                boolean unlocked = !hasPassword;
                String validToken = null;
                if (hasPassword) {
                    try {
                        shareLinkService.authorize(link, token);
                        unlocked = true;
                        validToken = token;
                    } catch (ResponseStatusException e) {
                        unlocked = false;
                    }
                }
                var model = baseModel();
                model.put("shareTitle", link.getSpec().getTitle());
                model.put("shareDescription", link.getSpec().getDescription());
                model.put("slug", link.getSpec().getSlug());
                model.put("internalName", link.getMetadata().getName());
                model.put("hasPassword", hasPassword);
                model.put("unlocked", unlocked);
                model.put("token", validToken);
                model.put("error", false);
                var expiresAt = link.getSpec().getExpiresAt();
                model.put("expiresAt", expiresAt == null ? null : expiresAt.toString());
                // 仅解锁态嵌入提取码明文，供分享页「复制分享链接」带出完整信息
                model.put("password", unlocked && hasPassword
                    ? shareLinkService.decryptPasswordForAdmin(link) : null);
                return brandingResolver.resolve()
                    .map(branding -> withBranding(model, branding,
                        link.getSpec().getTitle()))
                    .flatMap(m -> renderTemplate(request, HttpStatus.OK, m));
            })
            .onErrorResume(ResponseStatusException.class, e ->
                renderError(request, e));
    }

    private Mono<ServerResponse> renderError(ServerRequest request,
                                             ResponseStatusException exception) {
        var status = exception.getStatusCode();
        var model = baseModel();
        model.put("error", true);
        model.put("status", status.value());
        model.put("message", exception.getReason() == null
            ? "分享不可用" : exception.getReason());
        model.put("shareTitle", "分享不可用");
        model.put("slug", "");
        model.put("hasPassword", false);
        model.put("unlocked", false);
        return brandingResolver.resolve()
            .map(branding -> withBranding(model, branding, "分享不可用"))
            .flatMap(m -> renderTemplate(request, status, m));
    }

    /**
     * 写入品牌信息与页面标题。站点名为空时标题后缀回退「文件分享」。
     */
    private static Map<String, Object> withBranding(Map<String, Object> model,
                                                    SiteBranding branding,
                                                    String pageTitle) {
        model.put("siteTitle", branding.title());
        model.put("siteSubtitle", branding.subtitle());
        model.put("siteLogo", branding.logo());
        model.put("siteFavicon", branding.favicon());
        var suffix = branding.hasTitle() ? branding.title() : "文件分享";
        model.put("pageTitle", pageTitle + " - " + suffix);
        return model;
    }

    /** 统一渲染入口：三个安全响应头集中在此，避免两处重复。 */
    private Mono<ServerResponse> renderTemplate(ServerRequest request, HttpStatusCode status,
                                                Map<String, Object> model) {
        return templateNameResolver
            .resolveTemplateNameOrDefault(request.exchange(), "share")
            .flatMap(templateName -> ServerResponse.status(status)
                .contentType(MediaType.TEXT_HTML)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header("Referrer-Policy", "no-referrer")
                .header("X-Robots-Tag", "noindex")
                .render(templateName, model));
    }

    private HashMap<String, Object> baseModel() {
        var model = new HashMap<String, Object>();
        model.put(ModelConst.TEMPLATE_ID, TEMPLATE_ID);
        model.put("apiBase", "/apis/api.sharemanager.foliagepeer.cn/v1alpha1");
        return model;
    }
}
