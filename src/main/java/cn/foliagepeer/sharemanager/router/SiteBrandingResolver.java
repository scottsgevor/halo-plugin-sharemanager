package cn.foliagepeer.sharemanager.router;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.infra.SystemInfo;
import run.halo.app.infra.SystemInfoGetter;

/**
 * 读取站点品牌信息用于分享页展示。
 *
 * <p>站点信息读取失败、转换失败或为空时一律降级为 {@link SiteBranding#empty()}，
 * 绝不让分享页因品牌信息缺失而空白或报错。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SiteBrandingResolver {

    private final SystemInfoGetter systemInfoGetter;

    /**
     * @return 站点品牌信息；失败或为空时返回 {@link SiteBranding#empty()}，永不返回空流
     */
    public Mono<SiteBranding> resolve() {
        return systemInfoGetter.get()
            // 先 map 把 Mono<SystemInfo> 收敛为 Mono<SiteBranding>，后续兜底类型才匹配；
            // 同时让 toBranding 内部异常也走 onErrorResume，不会穿透到调用方
            .map(SiteBrandingResolver::toBranding)
            .onErrorResume(e -> {
                log.warn("读取站点信息失败，分享页降级为无品牌信息", e);
                return Mono.empty();
            })
            .defaultIfEmpty(SiteBranding.empty());
    }

    private static SiteBranding toBranding(SystemInfo info) {
        if (info == null) {
            return SiteBranding.empty();
        }
        return new SiteBranding(
            normalize(info.getTitle()),
            normalize(info.getSubtitle()),
            normalize(info.getLogo()),
            normalize(info.getFavicon()));
    }

    /** 空白字符串归一化为 null，模板用 null 判断是否渲染。 */
    private static String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
