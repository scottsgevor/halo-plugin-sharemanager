package cn.foliagepeer.sharemanager.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Extension;
import run.halo.app.extension.Watcher;

/**
 * 监听本插件 ConfigMap 变更并直接刷新设置缓存。
 *
 * <p>相比 {@code PluginConfigUpdatedEvent}（需等待设置 Reconciler 失效 fetcher 缓存），
 * 这里直接解析事件携带的 ConfigMap 内容，后台保存设置后无需访问分享页即可即时生效。
 *
 * <p>Halo v2.27.3 未提供 unwatch API，{@link #dispose()} 是注销监听唯一手段；插件热重载时
 * Halo 的监听注册表可能累积 watcher 实例，但 dispose 后不会产生任何效果，不影响功能。
 */
@Slf4j
@RequiredArgsConstructor
public class PluginConfigChangeWatcher implements Watcher {

    private final ShareSettingsService shareSettingsService;

    private final String configMapName;

    private volatile boolean disposed;

    @Override
    public void onAdd(Extension extension) {
        applyIfMine(extension);
    }

    @Override
    public void onUpdate(Extension oldExtension, Extension newExtension) {
        applyIfMine(newExtension);
    }

    private void applyIfMine(Extension extension) {
        if (disposed || !(extension instanceof ConfigMap configMap)) {
            return;
        }
        if (!configMapName.equals(configMap.getMetadata().getName())) {
            return;
        }
        try {
            shareSettingsService.applyConfigMap(configMap);
        } catch (RuntimeException e) {
            log.warn("刷新插件设置缓存失败", e);
        }
    }

    @Override
    public void dispose() {
        disposed = true;
    }

    @Override
    public boolean isDisposed() {
        return disposed;
    }
}
