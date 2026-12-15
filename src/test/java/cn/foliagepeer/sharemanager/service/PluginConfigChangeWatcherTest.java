package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Extension;
import run.halo.app.extension.Metadata;

class PluginConfigChangeWatcherTest {

    @Test
    void appliesOnlyOwnConfigMapAndStopsAfterDispose() {
        var settings = mock(ShareSettingsService.class);
        var watcher = new PluginConfigChangeWatcher(settings, "sharemanager-config");
        var other = configMap("other-config", "{}");
        var mine = configMap("sharemanager-config", "{\"sharePrefix\":\"share\"}");

        watcher.onUpdate(other, other);
        verify(settings, never()).applyConfigMap(any());

        watcher.onUpdate(mine, mine);
        verify(settings).applyConfigMap(mine);

        watcher.dispose();
        watcher.onUpdate(mine, mine);
        verify(settings, times(1)).applyConfigMap(any());
    }

    @Test
    void ignoresNonConfigMapExtensions() {
        var settings = mock(ShareSettingsService.class);
        var watcher = new PluginConfigChangeWatcher(settings, "sharemanager-config");

        watcher.onUpdate(mock(Extension.class), mock(Extension.class));

        verify(settings, never()).applyConfigMap(any());
    }

    @Test
    void onAddAppliesOwnConfigMap() {
        var settings = mock(ShareSettingsService.class);
        var watcher = new PluginConfigChangeWatcher(settings, "sharemanager-config");
        var mine = configMap("sharemanager-config", "{\"sharePrefix\":\"share\"}");

        watcher.onAdd(mine);

        verify(settings).applyConfigMap(mine);
    }

    @Test
    void onAddIgnoresOtherConfigMapAndNonConfigMap() {
        var settings = mock(ShareSettingsService.class);
        var watcher = new PluginConfigChangeWatcher(settings, "sharemanager-config");

        watcher.onAdd(configMap("other-config", "{}"));
        watcher.onAdd(mock(Extension.class));

        verify(settings, never()).applyConfigMap(any());
    }

    @Test
    void onDeleteResetsVersionForOwnConfigMapButKeepsSettings() {
        var settings = mock(ShareSettingsService.class);
        var watcher = new PluginConfigChangeWatcher(settings, "sharemanager-config");

        watcher.onDelete(configMap("sharemanager-config", "{\"sharePrefix\":\"share\"}"));

        verify(settings).resetAppliedVersion();
        verify(settings, never()).applyConfigMap(any());
    }

    @Test
    void onDeleteIgnoresOtherConfigMapAndNonConfigMap() {
        var settings = mock(ShareSettingsService.class);
        var watcher = new PluginConfigChangeWatcher(settings, "sharemanager-config");

        watcher.onDelete(configMap("other-config", "{}"));
        watcher.onDelete(mock(Extension.class));

        verifyNoInteractions(settings);
    }

    @Test
    void disposeInvokesRegisteredHookOnce() {
        var watcher = new PluginConfigChangeWatcher(
            mock(ShareSettingsService.class), "sharemanager-config");
        var hook = mock(Runnable.class);

        watcher.registerDisposeHook(hook);
        verify(hook, never()).run();

        watcher.dispose();
        watcher.dispose();

        verify(hook, times(1)).run();
        assertTrue(watcher.isDisposed());
    }

    @Test
    void registerHookAfterDisposeRunsImmediately() {
        var watcher = new PluginConfigChangeWatcher(
            mock(ShareSettingsService.class), "sharemanager-config");
        watcher.dispose();

        var hook = mock(Runnable.class);
        watcher.registerDisposeHook(hook);

        verify(hook, times(1)).run();
    }

    private static ConfigMap configMap(String name, String basic) {
        var configMap = new ConfigMap();
        var metadata = new Metadata();
        metadata.setName(name);
        configMap.setMetadata(metadata);
        configMap.setData(new HashMap<>(Map.of("basic", basic)));
        return configMap;
    }
}
