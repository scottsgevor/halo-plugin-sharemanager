package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.Plugin;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.ReactiveSettingFetcher;

class ShareSettingsServiceTest {

    @Test
    void validPrefixes() {
        assertEquals("share", ShareSettingsService.normalize("share").orElseThrow());
        assertEquals("s", ShareSettingsService.normalize(" s ").orElseThrow());
        assertEquals("public/share",
            ShareSettingsService.normalize("/public/share/").orElseThrow());
        assertEquals("a-b_c", ShareSettingsService.normalize("a-b_c").orElseThrow());
    }

    @Test
    void updateAttachmentPolicyMergesBasicGroupAndKeepsPrefix() throws Exception {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var client = mock(ReactiveExtensionClient.class);
        var service = new ShareSettingsService(fetcher, client);

        when(client.fetch(Policy.class, "new-policy"))
            .thenReturn(Mono.just(policy("new-policy")));
        stubPluginConfig(client,
            "{\"sharePrefix\":\"public/share\",\"attachmentPolicyName\":\"old\"}");
        when(client.update(any(ConfigMap.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.updateAttachmentPolicy("new-policy").block();

        var captor = ArgumentCaptor.forClass(ConfigMap.class);
        verify(client).update(captor.capture());
        var saved = new ObjectMapper().readTree(
            captor.getValue().getData().get("basic"));
        assertEquals("public/share", saved.get("sharePrefix").asText());
        assertEquals("new-policy", saved.get("attachmentPolicyName").asText());
        assertEquals("new-policy", service.currentAttachmentPolicyName());
    }

    @Test
    void updateAttachmentPolicyClearsWithoutPolicyLookup() throws Exception {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var client = mock(ReactiveExtensionClient.class);
        var service = new ShareSettingsService(fetcher, client);

        stubPluginConfig(client, "{\"sharePrefix\":\"share\"}");
        when(client.update(any(ConfigMap.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.updateAttachmentPolicy(" ").block();

        verify(client, never()).fetch(eq(Policy.class), anyString());
        var captor = ArgumentCaptor.forClass(ConfigMap.class);
        verify(client).update(captor.capture());
        var saved = new ObjectMapper().readTree(
            captor.getValue().getData().get("basic"));
        assertEquals("share", saved.get("sharePrefix").asText());
        assertEquals("", saved.get("attachmentPolicyName").asText());
        assertNull(service.currentAttachmentPolicyName());
    }

    @Test
    void updateAttachmentPolicyRejectsMissingPolicy() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var client = mock(ReactiveExtensionClient.class);
        var service = new ShareSettingsService(fetcher, client);
        when(client.fetch(Policy.class, "missing")).thenReturn(Mono.empty());

        var error = assertThrows(ResponseStatusException.class,
            () -> service.updateAttachmentPolicy("missing").block());

        assertEquals(400, error.getStatusCode().value());
        verify(client, never()).fetch(eq(Plugin.class), anyString());
        verify(client, never()).update(any(ConfigMap.class));
    }

    @Test
    void invalidPrefixes() {
        assertTrue(ShareSettingsService.normalize(null).isEmpty());
        assertTrue(ShareSettingsService.normalize("").isEmpty());
        assertTrue(ShareSettingsService.normalize("   ").isEmpty());
        assertTrue(ShareSettingsService.normalize("/").isEmpty());
        assertTrue(ShareSettingsService.normalize("../x").isEmpty());
        assertTrue(ShareSettingsService.normalize("a//b").isEmpty());
        assertTrue(ShareSettingsService.normalize("a b").isEmpty());
        assertTrue(ShareSettingsService.normalize("console").isEmpty());
        assertTrue(ShareSettingsService.normalize("API").isEmpty());
        assertTrue(ShareSettingsService.normalize("api/v2").isEmpty());
        assertTrue(ShareSettingsService.normalize("x/../../y").isEmpty());
        assertTrue(ShareSettingsService.normalize("share manager").isEmpty());
    }

    private static void stubPluginConfig(ReactiveExtensionClient client, String basicJson) {
        var plugin = new Plugin();
        var pluginMetadata = new Metadata();
        pluginMetadata.setName("sharemanager");
        plugin.setMetadata(pluginMetadata);
        plugin.setSpec(new Plugin.PluginSpec());
        plugin.getSpec().setConfigMapName("plugin-sharemanager-config");
        when(client.fetch(Plugin.class, "sharemanager")).thenReturn(Mono.just(plugin));

        var configMap = new ConfigMap();
        var metadata = new Metadata();
        metadata.setName("plugin-sharemanager-config");
        configMap.setMetadata(metadata);
        configMap.setData(new HashMap<>(Map.of("basic", basicJson)));
        when(client.fetch(ConfigMap.class, "plugin-sharemanager-config"))
            .thenReturn(Mono.just(configMap));
    }

    private static Policy policy(String name) {
        var policy = new Policy();
        var metadata = new Metadata();
        metadata.setName(name);
        policy.setMetadata(metadata);
        return policy;
    }
}
