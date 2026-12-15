package cn.foliagepeer.sharemanager.service;

import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Extension;
import run.halo.app.extension.Watcher;

/**
 * 监听本插件 ConfigMap 变更并直接刷新设置缓存。
 *
 * <p>本 watcher 是插件设置页保存后的唯一实时刷新入口：直接解析事件携带的 ConfigMap
 * 内容，无需等待设置 Reconciler 失效 fetcher 缓存，后台保存设置后无需访问分享页即可即时生效。
 *
 * <p>Halo 的 {@code WatcherComposite} 通过 {@link #registerDisposeHook(Runnable)} 注册移除回调；
 * 插件停止调用 {@link #dispose()} 时触发钩子将本 watcher 从全局 composite 移除，避免热重载累积。
 */
@Slf4j
@RequiredArgsConstructor
public class PluginConfigChangeWatcher implements Watcher {

    private final ShareSettingsService shareSettingsService;

    private final String configMapName;

    private final AtomicBoolean disposed = new AtomicBoolean(false);

    private volatile Runnable disposeHook;

    @Override
    public void onAdd(Extension extension) {
        applyIfMine(extension);
    }

    @Override
    public void onUpdate(Extension oldExtension, Extension newExtension) {
        applyIfMine(newExtension);
    }

    /**
     * ConfigMap 被删除时保持最后已知设置，不重置为默认；同时重置版本门控，
     * 使 PluginReconciler 重建的低版本 ConfigMap 能被 {@link #onAdd} 正常应用。
     *
     * <p>重置设置会把 sharePrefix 回退到默认值、attachmentPolicyName 置空，导致自定义前缀的
     * 现存分享链接全部 404、上传全部 400，所以这里只重置版本号、不触碰当前值。
     */
    @Override
    public void onDelete(Extension extension) {
        if (disposed.get() || !(extension instanceof ConfigMap configMap)) {
            return;
        }
        if (!configMapName.equals(configMap.getMetadata().getName())) {
            return;
        }
        shareSettingsService.resetAppliedVersion();
    }

    private void applyIfMine(Extension extension) {
        if (disposed.get() || !(extension instanceof ConfigMap configMap)) {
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
    public void registerDisposeHook(Runnable dispose) {
        this.disposeHook = dispose;
        if (disposed.get()) {
            runDisposeHook();
        }
    }

    @Override
    public void dispose() {
        if (disposed.compareAndSet(false, true)) {
            runDisposeHook();
        }
    }

    private synchronized void runDisposeHook() {
        var hook = disposeHook;
        if (hook != null) {
            disposeHook = null;
            hook.run();
        }
    }

    @Override
    public boolean isDisposed() {
        return disposed.get();
    }
}
