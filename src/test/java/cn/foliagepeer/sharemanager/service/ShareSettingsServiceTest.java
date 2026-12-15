package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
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
import tools.jackson.databind.json.JsonMapper;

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
        stubFetcher(fetcher, "public/share", "new-policy");

        service.updateAttachmentPolicy("new-policy").block();

        var captor = ArgumentCaptor.forClass(ConfigMap.class);
        verify(client, times(1)).update(captor.capture());
        var saved = jsonMapper().readTree(captor.getValue().getData().get("basic"));
        assertEquals("public/share", saved.get("sharePrefix").asString());
        assertEquals("new-policy", saved.get("attachmentPolicyName").asString());
        // 写入路径直接应用 client.update 返回的 ConfigMap，不经过 fetcher
        verify(fetcher, never()).fetch(anyString(), any());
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
        stubFetcher(fetcher, "share", null);

        service.updateAttachmentPolicy(" ").block();

        verify(client, never()).fetch(eq(Policy.class), anyString());
        var captor = ArgumentCaptor.forClass(ConfigMap.class);
        verify(client).update(captor.capture());
        var saved = jsonMapper().readTree(captor.getValue().getData().get("basic"));
        assertEquals("share", saved.get("sharePrefix").asString());
        assertEquals("", saved.get("attachmentPolicyName").asString());
        verify(fetcher, never()).fetch(anyString(), any());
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

    private static void stubFetcher(ReactiveSettingFetcher fetcher, String sharePrefix,
                                    String attachmentPolicyName) {
        stubFetcher(fetcher, sharePrefix, attachmentPolicyName, null);
    }

    private static void stubFetcher(ReactiveSettingFetcher fetcher, String sharePrefix,
                                    String attachmentPolicyName,
                                    Boolean deleteShareAttachments) {
        stubFetcher(fetcher, sharePrefix, attachmentPolicyName, deleteShareAttachments, null);
    }

    private static void stubFetcher(ReactiveSettingFetcher fetcher, String sharePrefix,
                                    String attachmentPolicyName,
                                    Boolean deleteShareAttachments,
                                    String trustedProxyCidrs) {
        stubFetcher(fetcher, sharePrefix, attachmentPolicyName, deleteShareAttachments,
            trustedProxyCidrs, null);
    }

    private static void stubFetcher(ReactiveSettingFetcher fetcher, String sharePrefix,
                                    String attachmentPolicyName,
                                    Boolean deleteShareAttachments,
                                    String trustedProxyCidrs,
                                    Boolean protectImportedAttachments) {
        when(fetcher.fetch("basic", ShareSettingsService.BasicSettings.class))
            .thenReturn(Mono.just(new ShareSettingsService.BasicSettings(
                sharePrefix, attachmentPolicyName, deleteShareAttachments,
                trustedProxyCidrs, protectImportedAttachments, null, null, null)));
    }

    @Test
    void updateBasicSettingsCreatesConfigMapWhenMissing() throws Exception {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var client = mock(ReactiveExtensionClient.class);
        var service = new ShareSettingsService(fetcher, client);
        var plugin = new Plugin();
        var pluginMetadata = new Metadata();
        pluginMetadata.setName("sharemanager");
        plugin.setMetadata(pluginMetadata);
        plugin.setSpec(new Plugin.PluginSpec());
        plugin.getSpec().setConfigMapName("plugin-sharemanager-config");
        when(client.fetch(Plugin.class, "sharemanager")).thenReturn(Mono.just(plugin));
        when(client.fetch(ConfigMap.class, "plugin-sharemanager-config"))
            .thenReturn(Mono.empty());
        when(client.create(any(ConfigMap.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(client.update(any(ConfigMap.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        stubFetcher(fetcher, "share", null, false);

        service.updateBasicSettings(Map.of("deleteShareAttachments", false)).block();

        verify(client, times(1)).create(any(ConfigMap.class));
        var captor = ArgumentCaptor.forClass(ConfigMap.class);
        verify(client, times(1)).update(captor.capture());
        var saved = jsonMapper().readTree(captor.getValue().getData().get("basic"));
        assertFalse(saved.get("deleteShareAttachments").asBoolean());
        verify(fetcher, never()).fetch(anyString(), any());
    }

    @Test
    void updateBasicSettingsWritesAllFieldsInSingleUpdate() throws Exception {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var client = mock(ReactiveExtensionClient.class);
        var service = new ShareSettingsService(fetcher, client);
        stubPluginConfig(client,
            "{\"sharePrefix\":\"share\",\"attachmentPolicyName\":\"old\"}");
        when(client.update(any(ConfigMap.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        stubFetcher(fetcher, "share", "default-policy", false);

        service.updateBasicSettings(Map.of(
            "attachmentPolicyName", "default-policy",
            "deleteShareAttachments", false)).block();

        var captor = ArgumentCaptor.forClass(ConfigMap.class);
        verify(client, times(1)).update(captor.capture());
        var saved = jsonMapper().readTree(captor.getValue().getData().get("basic"));
        assertEquals("default-policy", saved.get("attachmentPolicyName").asString());
        assertFalse(saved.get("deleteShareAttachments").asBoolean());
        verify(fetcher, never()).fetch(anyString(), any());
    }

    @Test
    void updateBasicSettingsEmptyOrNullFieldsDoesNothing() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var client = mock(ReactiveExtensionClient.class);
        var service = new ShareSettingsService(fetcher, client);
        var nullOnly = new HashMap<String, Object>();
        nullOnly.put("deleteShareAttachments", null);

        service.updateBasicSettings(Map.of()).block();
        service.updateBasicSettings(nullOnly).block();
        service.updateBasicSettings(null).block();

        verify(client, never()).fetch(eq(Plugin.class), anyString());
        verify(client, never()).update(any(ConfigMap.class));
        verify(client, never()).create(any(ConfigMap.class));
        verify(fetcher, never()).fetch(anyString(), any());
    }

    @Test
    void updateBasicSettingsFiltersNullEntries() throws Exception {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var client = mock(ReactiveExtensionClient.class);
        var service = new ShareSettingsService(fetcher, client);
        stubPluginConfig(client, "{\"sharePrefix\":\"share\"}");
        when(client.update(any(ConfigMap.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        stubFetcher(fetcher, "share", null, false);
        var fields = new HashMap<String, Object>();
        fields.put("deleteShareAttachments", false);
        fields.put("attachmentPolicyName", null);

        service.updateBasicSettings(fields).block();

        var captor = ArgumentCaptor.forClass(ConfigMap.class);
        verify(client, times(1)).update(captor.capture());
        var saved = jsonMapper().readTree(captor.getValue().getData().get("basic"));
        assertFalse(saved.get("deleteShareAttachments").asBoolean());
        assertFalse(saved.has("attachmentPolicyName"));
    }

    @Test
    void updateBasicSettingsAppliesWrittenConfigMapWithoutFetcher() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var client = mock(ReactiveExtensionClient.class);
        var service = new ShareSettingsService(fetcher, client);
        stubPluginConfig(client, "{\"sharePrefix\":\"share\"}");
        when(client.update(any(ConfigMap.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.updateBasicSettings(Map.of("deleteShareAttachments", false)).block();

        assertFalse(service.shouldDeleteShareAttachments());
        verify(fetcher, never()).fetch(anyString(), any());
    }

    @Test
    void updateDeleteShareAttachmentsMergesBasicGroupAndKeepsOtherFields() throws Exception {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var client = mock(ReactiveExtensionClient.class);
        var service = new ShareSettingsService(fetcher, client);
        stubPluginConfig(client,
            "{\"sharePrefix\":\"public/share\",\"attachmentPolicyName\":\"default-policy\"}");
        when(client.update(any(ConfigMap.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        stubFetcher(fetcher, "public/share", "default-policy", false);

        service.updateDeleteShareAttachments(false).block();

        var captor = ArgumentCaptor.forClass(ConfigMap.class);
        verify(client, times(1)).update(captor.capture());
        var saved = jsonMapper().readTree(captor.getValue().getData().get("basic"));
        assertEquals("public/share", saved.get("sharePrefix").asString());
        assertEquals("default-policy", saved.get("attachmentPolicyName").asString());
        assertFalse(saved.get("deleteShareAttachments").asBoolean());
        verify(fetcher, never()).fetch(anyString(), any());
        assertFalse(service.shouldDeleteShareAttachments());
    }

    @Test
    void updateDeleteShareAttachmentsRefreshesToTrueState() throws Exception {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var client = mock(ReactiveExtensionClient.class);
        var service = new ShareSettingsService(fetcher, client);
        stubPluginConfig(client, "{\"sharePrefix\":\"share\"}");
        when(client.update(any(ConfigMap.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        stubFetcher(fetcher, "share", null, true);

        service.updateDeleteShareAttachments(true).block();

        var captor = ArgumentCaptor.forClass(ConfigMap.class);
        verify(client, times(1)).update(captor.capture());
        var saved = jsonMapper().readTree(captor.getValue().getData().get("basic"));
        assertTrue(saved.get("deleteShareAttachments").asBoolean());
        verify(fetcher, never()).fetch(anyString(), any());
        assertTrue(service.shouldDeleteShareAttachments());
    }

    @Test
    void deleteShareAttachmentsDefaultsToTrueWhenUnset() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var service = new ShareSettingsService(fetcher,
            mock(ReactiveExtensionClient.class));
        when(fetcher.fetch("basic", ShareSettingsService.BasicSettings.class))
            .thenReturn(Mono.just(new ShareSettingsService.BasicSettings(
                "share", null, null, null, null, null, null, null)));

        service.refresh().block();

        assertTrue(service.shouldDeleteShareAttachments());
    }

    @Test
    void deleteShareAttachmentsCanBeDisabled() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var service = new ShareSettingsService(fetcher,
            mock(ReactiveExtensionClient.class));
        when(fetcher.fetch("basic", ShareSettingsService.BasicSettings.class))
            .thenReturn(Mono.just(new ShareSettingsService.BasicSettings(
                "share", null, false, null, null, null, null, null)));

        service.refresh().block();

        assertFalse(service.shouldDeleteShareAttachments());
    }

    @Test
    void autoCleanOrphanAttachmentsDefaultsToTrueWhenUnset() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var service = new ShareSettingsService(fetcher,
            mock(ReactiveExtensionClient.class));
        when(fetcher.fetch("basic", ShareSettingsService.BasicSettings.class))
            .thenReturn(Mono.just(new ShareSettingsService.BasicSettings(
                "share", null, null, null, null, null, null, null)));

        service.refresh().block();

        assertTrue(service.shouldAutoCleanOrphanAttachments());
    }

    @Test
    void autoCleanOrphanAttachmentsCanBeDisabled() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var service = new ShareSettingsService(fetcher,
            mock(ReactiveExtensionClient.class));
        when(fetcher.fetch("basic", ShareSettingsService.BasicSettings.class))
            .thenReturn(Mono.just(new ShareSettingsService.BasicSettings(
                "share", null, null, null, null, false, null, null)));

        service.refresh().block();

        assertFalse(service.shouldAutoCleanOrphanAttachments());
    }

    @Test
    void zipDownloadEnabledDefaultsToTrueWhenUnset() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var service = new ShareSettingsService(fetcher,
            mock(ReactiveExtensionClient.class));
        when(fetcher.fetch("basic", ShareSettingsService.BasicSettings.class))
            .thenReturn(Mono.just(new ShareSettingsService.BasicSettings(
                "share", null, null, null, null, null, null, null)));

        service.refresh().block();

        assertTrue(service.isZipDownloadEnabled());
    }

    @Test
    void zipDownloadEnabledCanBeDisabled() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var service = new ShareSettingsService(fetcher,
            mock(ReactiveExtensionClient.class));
        when(fetcher.fetch("basic", ShareSettingsService.BasicSettings.class))
            .thenReturn(Mono.just(new ShareSettingsService.BasicSettings(
                "share", null, null, null, null, null, false, null)));

        service.refresh().block();

        assertFalse(service.isZipDownloadEnabled());
    }

    @Test
    void preferCustomDomainDefaultsToFalseAndReadsSetting() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var service = new ShareSettingsService(fetcher,
            mock(ReactiveExtensionClient.class));
        when(fetcher.fetch("basic", ShareSettingsService.BasicSettings.class))
            .thenReturn(Mono.just(new ShareSettingsService.BasicSettings(
                "share", null, null, null, null, null, null, null)));

        service.refresh().block();
        assertFalse(service.shouldPreferCustomDomain());

        when(fetcher.fetch("basic", ShareSettingsService.BasicSettings.class))
            .thenReturn(Mono.just(new ShareSettingsService.BasicSettings(
                "share", null, null, null, null, null, null, true)));

        service.refresh().block();
        assertTrue(service.shouldPreferCustomDomain());
    }

    @Test
    void applyConfigMapUpdatesProtectionImmediatelyWithoutFetcher() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var service = new ShareSettingsService(fetcher,
            mock(ReactiveExtensionClient.class));
        assertFalse(service.shouldProtectImportedAttachments());

        var configMap = new ConfigMap();
        var metadata = new Metadata();
        metadata.setName("sharemanager-config");
        configMap.setMetadata(metadata);
        configMap.setData(new HashMap<>(Map.of("basic",
            "{\"sharePrefix\":\"share\",\"protectImportedAttachments\":true}")));

        service.applyConfigMap(configMap);

        assertTrue(service.shouldProtectImportedAttachments());
        verify(fetcher, never()).fetch(anyString(), any());
    }

    @Test
    void applyConfigMapIgnoresStaleVersion() {
        var service = new ShareSettingsService(mock(ReactiveSettingFetcher.class),
            mock(ReactiveExtensionClient.class));

        service.applyConfigMap(configMapWithVersion(5L, "{\"sharePrefix\":\"pub\"}"));
        service.applyConfigMap(configMapWithVersion(3L, "{\"sharePrefix\":\"old\"}"));

        assertEquals("pub", service.currentPrefix());
    }

    @Test
    void applyConfigMapAcceptsNewerVersion() {
        var service = new ShareSettingsService(mock(ReactiveSettingFetcher.class),
            mock(ReactiveExtensionClient.class));

        service.applyConfigMap(configMapWithVersion(3L, "{\"sharePrefix\":\"old\"}"));
        service.applyConfigMap(configMapWithVersion(5L, "{\"sharePrefix\":\"pub\"}"));

        assertEquals("pub", service.currentPrefix());
    }

    @Test
    void applyConfigMapAfterResetAppliesLowerVersion() {
        var service = new ShareSettingsService(mock(ReactiveSettingFetcher.class),
            mock(ReactiveExtensionClient.class));

        service.applyConfigMap(configMapWithVersion(19L, "{\"sharePrefix\":\"pub\"}"));
        service.resetAppliedVersion();
        service.applyConfigMap(configMapWithVersion(2L, "{\"sharePrefix\":\"latest\"}"));

        assertEquals("latest", service.currentPrefix());
    }

    @Test
    void applyConfigMapResetsGateWhenConfigMapRecreated() {
        var service = new ShareSettingsService(mock(ReactiveSettingFetcher.class),
            mock(ReactiveExtensionClient.class));
        var created = Instant.parse("2026-12-12T00:00:00Z");
        var recreated = created.plusSeconds(60);

        service.applyConfigMap(configMapWithVersionAndCreation(
            19L, "{\"sharePrefix\":\"pub\"}", created));
        // 删除重建：新对象创建时间更新、版本从低值开始，应重置门控并生效
        service.applyConfigMap(configMapWithVersionAndCreation(
            2L, "{\"sharePrefix\":\"latest\"}", recreated));
        assertEquals("latest", service.currentPrefix());

        // 旧对象的延迟事件（创建时间更早、版本更低）仍被丢弃
        service.applyConfigMap(configMapWithVersionAndCreation(
            1L, "{\"sharePrefix\":\"stale\"}", created));
        assertEquals("latest", service.currentPrefix());
    }

    @Test
    void applyConfigMapIgnoresOlderGenerationWithHigherVersion() {
        var service = new ShareSettingsService(mock(ReactiveSettingFetcher.class),
            mock(ReactiveExtensionClient.class));
        var created = Instant.parse("2026-12-12T00:00:00Z");
        var recreated = created.plusSeconds(60);

        service.applyConfigMap(configMapWithVersionAndCreation(
            19L, "{\"sharePrefix\":\"old\"}", created));
        service.applyConfigMap(configMapWithVersionAndCreation(
            1L, "{\"sharePrefix\":\"new\"}", recreated));
        assertEquals("new", service.currentPrefix());

        // 旧世代的延迟事件即使 version 更高也不能覆盖新世代
        service.applyConfigMap(configMapWithVersionAndCreation(
            19L, "{\"sharePrefix\":\"stale\"}", created));
        assertEquals("new", service.currentPrefix());

        // 新世代后续更新不被旧世代的 version 卡住
        service.applyConfigMap(configMapWithVersionAndCreation(
            2L, "{\"sharePrefix\":\"newer\"}", recreated));
        assertEquals("newer", service.currentPrefix());
    }

    @Test
    void applyConfigMapInvalidNewGenerationDoesNotAdvanceCursor() {
        var service = new ShareSettingsService(mock(ReactiveSettingFetcher.class),
            mock(ReactiveExtensionClient.class));
        var created = Instant.parse("2026-12-12T00:00:00Z");
        var recreated = created.plusSeconds(60);

        service.applyConfigMap(configMapWithVersionAndCreation(
            19L, "{\"sharePrefix\":\"old\"}", created));
        service.applyConfigMap(configMapWithVersionAndCreation(
            1L, "{broken", recreated));
        assertEquals("old", service.currentPrefix());

        service.applyConfigMap(configMapWithVersionAndCreation(
            2L, "{\"sharePrefix\":\"new\"}", recreated));
        assertEquals("new", service.currentPrefix());

        service.applyConfigMap(configMapWithVersionAndCreation(
            99L, "{\"sharePrefix\":\"stale\"}", created));
        assertEquals("new", service.currentPrefix());
    }

    @Test
    void applyConfigMapMissingOrBlankBasicKeepsCurrentSettings() {
        var service = new ShareSettingsService(mock(ReactiveSettingFetcher.class),
            mock(ReactiveExtensionClient.class));
        service.applyConfigMap(configMapWithVersion(3L,
            "{\"sharePrefix\":\"files\",\"attachmentPolicyName\":\"s3-policy\","
                + "\"deleteShareAttachments\":false,\"trustedProxyCidrs\":\"10.0.0.0/8\","
                + "\"protectImportedAttachments\":true,\"autoCleanOrphanAttachments\":false,"
                + "\"zipDownloadEnabled\":false,\"preferCustomDomain\":true}"));

        for (var data : List.of(
            Map.<String, String>of(),
            Map.of("basic", "   "),
            Map.of("basic", "{}"))) {
            service.applyConfigMap(configMapWithData(4L, data));
            assertEquals("files", service.currentPrefix());
            assertEquals("s3-policy", service.currentAttachmentPolicyName());
            assertFalse(service.shouldDeleteShareAttachments());
            assertEquals(1, service.trustedProxies().size());
            assertTrue(service.shouldProtectImportedAttachments());
            assertFalse(service.shouldAutoCleanOrphanAttachments());
            assertFalse(service.isZipDownloadEnabled());
            assertTrue(service.shouldPreferCustomDomain());
            assertEquals("10.0.0.0/8", service.configuredTrustedProxyCidrs());
        }
    }

    @Test
    void applyConfigMapWithNullVersionAlwaysApplies() {
        var service = new ShareSettingsService(mock(ReactiveSettingFetcher.class),
            mock(ReactiveExtensionClient.class));

        service.applyConfigMap(configMapWithVersion(5L, "{\"sharePrefix\":\"pub\"}"));
        service.applyConfigMap(configMapWithVersion(null, "{\"sharePrefix\":\"latest\"}"));

        assertEquals("latest", service.currentPrefix());
    }

    @Test
    void applyConfigMapKeepsCurrentSettingsWhenBasicJsonInvalid() {
        var service = new ShareSettingsService(mock(ReactiveSettingFetcher.class),
            mock(ReactiveExtensionClient.class));
        service.applyConfigMap(configMapWithVersion(3L,
            "{\"sharePrefix\":\"files\",\"attachmentPolicyName\":\"s3-policy\","
                + "\"deleteShareAttachments\":false,\"trustedProxyCidrs\":\"10.0.0.0/8\","
                + "\"protectImportedAttachments\":true,\"autoCleanOrphanAttachments\":false,"
                + "\"zipDownloadEnabled\":false,\"preferCustomDomain\":true}"));

        service.applyConfigMap(configMapWithVersion(4L, "{not-valid-json"));

        assertEquals("files", service.currentPrefix());
        assertEquals("s3-policy", service.currentAttachmentPolicyName());
        assertFalse(service.shouldDeleteShareAttachments());
        assertEquals(1, service.trustedProxies().size());
        assertTrue(service.shouldProtectImportedAttachments());
        assertFalse(service.shouldAutoCleanOrphanAttachments());
        assertFalse(service.isZipDownloadEnabled());
        assertTrue(service.shouldPreferCustomDomain());
        assertEquals("10.0.0.0/8", service.configuredTrustedProxyCidrs());
    }

    @Test
    void applyConfigMapDoesNotAdvanceVersionWhenBasicJsonInvalid() {
        var service = new ShareSettingsService(mock(ReactiveSettingFetcher.class),
            mock(ReactiveExtensionClient.class));
        service.applyConfigMap(configMapWithVersion(3L, "{\"sharePrefix\":\"initial\"}"));
        service.applyConfigMap(configMapWithVersion(10L, "{broken"));

        service.applyConfigMap(configMapWithVersion(4L, "{\"sharePrefix\":\"recovered\"}"));

        assertEquals("recovered", service.currentPrefix());
    }

    @Test
    void protectImportedAttachmentsDefaultsToFalseAndReadsSetting() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var service = new ShareSettingsService(fetcher,
            mock(ReactiveExtensionClient.class));
        stubFetcher(fetcher, "share", null, null, null, null);

        service.refresh().block();

        assertFalse(service.shouldProtectImportedAttachments());

        stubFetcher(fetcher, "share", null, null, null, true);
        service.refresh().block();

        assertTrue(service.shouldProtectImportedAttachments());
    }

    @Test
    void trustedProxiesParsedAndInvalidEntriesIgnored() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var service = new ShareSettingsService(fetcher,
            mock(ReactiveExtensionClient.class));
        stubFetcher(fetcher, "share", null, null,
            "172.17.0.0/16, bogus, 10.0.0.0/8");

        service.refresh().block();

        assertEquals(2, service.trustedProxies().size());
        assertEquals("172.17.0.0/16, bogus, 10.0.0.0/8",
            service.configuredTrustedProxyCidrs());
    }

    @Test
    void trustedProxiesEmptyByDefault() {
        var fetcher = mock(ReactiveSettingFetcher.class);
        var service = new ShareSettingsService(fetcher,
            mock(ReactiveExtensionClient.class));
        stubFetcher(fetcher, "share", null, null);

        service.refresh().block();

        assertTrue(service.trustedProxies().isEmpty());
        assertEquals("", service.configuredTrustedProxyCidrs());
    }

    private static ConfigMap configMapWithVersionAndCreation(Long version, String basic,
                                                           Instant creation) {
        var configMap = configMapWithVersion(version, basic);
        configMap.getMetadata().setCreationTimestamp(creation);
        return configMap;
    }

    private static ConfigMap configMapWithVersion(Long version, String basic) {
        return configMapWithData(version, Map.of("basic", basic));
    }

    private static ConfigMap configMapWithData(Long version, Map<String, String> data) {
        var configMap = new ConfigMap();
        var metadata = new Metadata();
        metadata.setName("sharemanager-config");
        metadata.setVersion(version);
        configMap.setMetadata(metadata);
        configMap.setData(new HashMap<>(data));
        return configMap;
    }

    private static JsonMapper jsonMapper() {
        return JsonMapper.builder().build();
    }

    private static Policy policy(String name) {
        var policy = new Policy();
        var metadata = new Metadata();
        metadata.setName(name);
        policy.setMetadata(metadata);
        return policy;
    }
}
