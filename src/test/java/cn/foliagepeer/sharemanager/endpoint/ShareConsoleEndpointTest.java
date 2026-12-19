package cn.foliagepeer.sharemanager.endpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.model.ShareStat;
import cn.foliagepeer.sharemanager.service.AttachmentUploadService;
import cn.foliagepeer.sharemanager.service.ProtectedAttachmentRegistry;
import cn.foliagepeer.sharemanager.service.ShareLinkService;
import cn.foliagepeer.sharemanager.service.ShareSettingsService;
import cn.foliagepeer.sharemanager.service.ShareStatsService;
import cn.foliagepeer.sharemanager.service.ShareZipService;
import cn.foliagepeer.sharemanager.service.UploadBatchGuard;
import cn.foliagepeer.sharemanager.util.PasswordAccessPolicy;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.http.codec.multipart.FormFieldPart;
import org.springframework.http.codec.multipart.Part;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.core.user.service.RoleService;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;

class ShareConsoleEndpointTest {

    private ShareLinkService shareLinkService;

    private AttachmentUploadService attachmentUploadService;

    private ShareSettingsService shareSettingsService;

    private ReactiveExtensionClient client;

    private ProtectedAttachmentRegistry protectedAttachmentRegistry;

    private ShareZipService shareZipService;

    private UploadBatchGuard uploadBatchGuard;

    private ShareConsoleEndpoint endpoint;

    @BeforeEach
    void setUp() {
        shareLinkService = mock(ShareLinkService.class);
        attachmentUploadService = mock(AttachmentUploadService.class);
        shareSettingsService = mock(ShareSettingsService.class);
        client = mock(ReactiveExtensionClient.class);
        protectedAttachmentRegistry = mock(ProtectedAttachmentRegistry.class);
        shareZipService = mock(ShareZipService.class);
        uploadBatchGuard = mock(UploadBatchGuard.class);
        RoleService roleService = mock(RoleService.class);
        when(roleService.listDependenciesFlux(any())).thenReturn(Flux.empty());
        endpoint = new ShareConsoleEndpoint(
            shareLinkService,
            mock(ShareStatsService.class),
            attachmentUploadService,
            shareZipService,
            shareSettingsService,
            client,
            protectedAttachmentRegistry,
            new ShareLinkVoMapper(),
            new PasswordAccessPolicy(roleService),
            uploadBatchGuard);
        when(shareSettingsService.current()).thenReturn(
            new ShareSettingsService.PrefixState("share", null, "share", true));
    }

    @Test
    void configForViewRoleHidesStoragePolicies() {
        var request = mock(ServerRequest.class);
        var response = endpoint.getConfig(request);

        evaluate(response, "ROLE_sharemanager-role-view");

        verify(client, never()).listAll(eq(Policy.class), any(), any());
    }

    @Test
    void configForManageRoleListsStoragePolicies() {
        when(client.listAll(eq(Policy.class), any(), any())).thenReturn(Flux.empty());
        var request = mock(ServerRequest.class);
        var response = endpoint.getConfig(request);

        evaluate(response, "ROLE_sharemanager-role-manage");

        verify(client).listAll(eq(Policy.class), any(), any());
    }

    @Test
    void configBodyIncludesDeleteShareAttachmentsForBothRoles() {
        when(shareSettingsService.shouldDeleteShareAttachments()).thenReturn(false);
        when(client.listAll(eq(Policy.class), any(), any())).thenReturn(Flux.empty());

        var viewBody = endpoint.configBody(false).block();
        var manageBody = endpoint.configBody(true).block();

        assertEquals(Boolean.FALSE, viewBody.get("deleteShareAttachments"));
        assertEquals(Boolean.FALSE, manageBody.get("deleteShareAttachments"));
    }

    @Test
    void configBodyIncludesAllSettingsForManageRole() {
        when(shareSettingsService.shouldDeleteShareAttachments()).thenReturn(true);
        when(shareSettingsService.shouldProtectImportedAttachments()).thenReturn(true);
        when(shareSettingsService.shouldAutoCleanOrphanAttachments()).thenReturn(false);
        when(shareSettingsService.isZipDownloadEnabled()).thenReturn(false);
        when(shareSettingsService.shouldPreferCustomDomain()).thenReturn(true);
        when(shareSettingsService.configuredTrustedProxyCidrs())
            .thenReturn("172.17.0.0/16");
        when(shareSettingsService.currentAttachmentPolicyName()).thenReturn("default-policy");
        when(client.listAll(eq(Policy.class), any(), any())).thenReturn(Flux.empty());

        var body = endpoint.configBody(true).block();

        assertEquals(true, body.get("deleteShareAttachments"));
        assertEquals("default-policy", body.get("attachmentPolicy"));
        assertEquals(true, body.get("protectImportedAttachments"));
        assertEquals(false, body.get("autoCleanOrphanAttachments"));
        assertEquals(false, body.get("zipDownloadEnabled"));
        assertEquals(true, body.get("preferCustomDomain"));
        assertEquals("172.17.0.0/16", body.get("trustedProxyCidrs"));
    }

    @Test
    void updateConfigRejectsViewRole() {
        var request = mock(ServerRequest.class);
        var response = endpoint.updateConfig(request);

        var error = assertThrows(ResponseStatusException.class,
            () -> evaluate(response, "ROLE_sharemanager-role-view"));

        assertEquals(403, error.getStatusCode().value());
        verify(shareSettingsService, never()).updateBasicSettings(anyMap());
    }

    @Test
    @SuppressWarnings("unchecked")
    void updateConfigWritesPolicyForManageRole() {
        when(client.fetch(Policy.class, "s3-policy"))
            .thenReturn(Mono.just(policy("s3-policy")));
        when(shareSettingsService.updateBasicSettings(anyMap())).thenReturn(Mono.empty());
        var request = updateRequest("s3-policy", null);
        var response = endpoint.updateConfig(request);

        evaluate(response, "ROLE_sharemanager-role-manage");

        var captor = ArgumentCaptor.forClass(Map.class);
        verify(shareSettingsService).updateBasicSettings(captor.capture());
        assertEquals(Map.of("attachmentPolicyName", "s3-policy"), captor.getValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void updateConfigWritesDeleteSetting() {
        when(shareSettingsService.updateBasicSettings(anyMap())).thenReturn(Mono.empty());
        var request = updateRequest(null, false);
        var response = endpoint.updateConfig(request);

        evaluate(response, "ROLE_sharemanager-role-manage");

        var captor = ArgumentCaptor.forClass(Map.class);
        verify(shareSettingsService).updateBasicSettings(captor.capture());
        assertEquals(Map.of("deleteShareAttachments", false), captor.getValue());
        verify(client, never()).fetch(eq(Policy.class), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void updateConfigWritesBothFieldsAtomically() {
        when(client.fetch(Policy.class, "default-policy"))
            .thenReturn(Mono.just(policy("default-policy")));
        when(shareSettingsService.updateBasicSettings(anyMap())).thenReturn(Mono.empty());
        var request = updateRequest("default-policy", false);
        var response = endpoint.updateConfig(request);

        evaluate(response, "ROLE_sharemanager-role-manage");

        var captor = ArgumentCaptor.forClass(Map.class);
        verify(shareSettingsService).updateBasicSettings(captor.capture());
        assertEquals(Map.of("attachmentPolicyName", "default-policy",
            "deleteShareAttachments", false), captor.getValue());
    }

    @Test
    void updateConfigRejectsInvalidPolicyAtomically() {
        when(client.fetch(Policy.class, "missing")).thenReturn(Mono.empty());
        var request = updateRequest("missing", false);
        var response = endpoint.updateConfig(request);

        var error = assertThrows(ResponseStatusException.class,
            () -> evaluate(response, "ROLE_sharemanager-role-manage"));

        assertEquals(400, error.getStatusCode().value());
        verify(shareSettingsService, never()).updateBasicSettings(anyMap());
    }

    @Test
    void updateConfigIgnoresNullFields() {
        var request = updateRequest(null, null);
        var response = endpoint.updateConfig(request);

        evaluate(response, "ROLE_sharemanager-role-manage");

        verify(shareSettingsService, never()).updateBasicSettings(anyMap());
    }

    @Test
    @SuppressWarnings("unchecked")
    void updateConfigWritesAllSettingFields() {
        when(client.fetch(Policy.class, "default-policy"))
            .thenReturn(Mono.just(policy("default-policy")));
        when(shareSettingsService.updateBasicSettings(anyMap())).thenReturn(Mono.empty());
        var request = updateRequest(new ShareConsoleEndpoint.ConfigUpdateRequest(
            " /public/share/ ", "default-policy", false, " 172.17.0.0/16 ",
            true, false, false, true));
        var response = endpoint.updateConfig(request);

        evaluate(response, "ROLE_sharemanager-role-manage");

        var captor = ArgumentCaptor.forClass(Map.class);
        verify(shareSettingsService).updateBasicSettings(captor.capture());
        assertEquals(Map.of(
            "sharePrefix", "public/share",
            "attachmentPolicyName", "default-policy",
            "deleteShareAttachments", false,
            "trustedProxyCidrs", "172.17.0.0/16",
            "protectImportedAttachments", true,
            "autoCleanOrphanAttachments", false,
            "zipDownloadEnabled", false,
            "preferCustomDomain", true), captor.getValue());
    }

    @Test
    void updateConfigRejectsInvalidSharePrefix() {
        for (var invalid : List.of("", "   ", "console", "api/v2", "../x")) {
            var request = updateRequest(new ShareConsoleEndpoint.ConfigUpdateRequest(
                invalid, null, null, null, null, null, null, null));
            var response = endpoint.updateConfig(request);

            var error = assertThrows(ResponseStatusException.class,
                () -> evaluate(response, "ROLE_sharemanager-role-manage"));

            assertEquals(400, error.getStatusCode().value(), invalid);
        }
        verify(shareSettingsService, never()).updateBasicSettings(anyMap());
        verify(client, never()).fetch(eq(Policy.class), anyString());
    }

    @Test
    void listDefaultsToCreationDescWithoutFilterQueriesOrCountBy() {
        when(client.listBy(eq(ShareLink.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<ShareLink>(1, 20, 0, List.of())));
        var optionsCaptor = ArgumentCaptor.forClass(ListOptions.class);
        var pageCaptor = ArgumentCaptor.forClass(PageRequest.class);

        var response = evaluate(endpoint.listShareLinks(listRequest(Map.of())),
            "ROLE_sharemanager-role-view");

        assertNotNull(response);
        verify(client).listBy(eq(ShareLink.class), optionsCaptor.capture(), pageCaptor.capture());
        assertNull(optionsCaptor.getValue().getFieldSelector());
        assertEquals(1, pageCaptor.getValue().getPageNumber());
        assertEquals(20, pageCaptor.getValue().getPageSize());
        var order = pageCaptor.getValue().getSort().getOrderFor("metadata.creationTimestamp");
        assertNotNull(order);
        assertEquals(Sort.Direction.DESC, order.getDirection());
        verify(client, never()).countBy(eq(ShareLink.class), any(ListOptions.class));
    }

    @Test
    void listConditionsCoverKeywordEnabledExpiredPasswordAndTotalAll() {
        var now = Instant.parse("2026-06-01T00:00:00Z");
        var notExpired =
            "(spec.expiresAt IS NULL OR spec.expiresAt > 2026-06-01T00:00:00Z)";

        assertNull(ShareConsoleEndpoint.buildListOptions("", null, null, null, now)
            .getFieldSelector());
        assertEquals("spec.expiresAt <= 2026-06-01T00:00:00Z",
            ShareConsoleEndpoint.expiredCondition(true, now).toString());
        assertEquals(notExpired,
            ShareConsoleEndpoint.expiredCondition(false, now).toString());

        assertEquals("(spec.enabled = true AND " + notExpired + ")",
            ShareConsoleEndpoint.buildListOptions("", true, false, null, now)
                .toCondition().toString());
        assertEquals("(spec.enabled = true AND spec.expiresAt <= 2026-06-01T00:00:00Z)",
            ShareConsoleEndpoint.buildListOptions("", true, true, null, now)
                .toCondition().toString());
        assertEquals("(spec.enabled = false AND " + notExpired + ")",
            ShareConsoleEndpoint.buildListOptions("", false, false, null, now)
                .toCondition().toString());
        assertEquals("(spec.enabled = false AND spec.expiresAt <= 2026-06-01T00:00:00Z)",
            ShareConsoleEndpoint.buildListOptions("", false, true, null, now)
                .toCondition().toString());

        var options = ShareConsoleEndpoint.buildListOptions("测试", true, false, true, now);
        var condition = options.toCondition().toString();
        assertTrue(condition.contains("spec.title STARTS WITH 测试"));
        assertTrue(condition.contains("spec.enabled = true"));
        assertTrue(condition.contains("spec.expiresAt IS NULL"));
        assertTrue(condition.contains("spec.expiresAt > 2026-06-01T00:00:00Z"));
        assertFalse(condition.contains("spec.expiresAt <= "));
        assertTrue(condition.contains("spec.passwordEnabled = true"));

        when(client.listBy(eq(ShareLink.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<ShareLink>(1, 20, 0, List.of())));
        when(client.countBy(eq(ShareLink.class), any(ListOptions.class)))
            .thenReturn(Mono.just(5L));
        var optionsCaptor = ArgumentCaptor.forClass(ListOptions.class);
        var request = listRequest(Map.of(
            "keyword", " 测试 ",
            "enabled", "true",
            "expired", "false",
            "passwordEnabled", "true"));
        var response = evaluate(endpoint.listShareLinks(request),
            "ROLE_sharemanager-role-manage");

        assertNotNull(response);
        verify(client).listBy(eq(ShareLink.class), optionsCaptor.capture(), any(PageRequest.class));
        var captured = optionsCaptor.getValue().toCondition().toString();
        assertTrue(captured.contains("spec.enabled = true"));
        assertTrue(captured.contains("spec.expiresAt IS NULL"));
        assertTrue(captured.contains("spec.passwordEnabled = true"));
        verify(client).countBy(eq(ShareLink.class), any(ListOptions.class));
    }

    @Test
    void listCountByEmptyFallsBackToZeroWithoutDroppingResponse() {
        when(client.listBy(eq(ShareLink.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<ShareLink>(1, 20, 0, List.of())));
        when(client.countBy(eq(ShareLink.class), any(ListOptions.class)))
            .thenReturn(Mono.empty());

        var response = evaluate(endpoint.listShareLinks(listRequest(Map.of("keyword", "x"))),
            "ROLE_sharemanager-role-manage");

        assertNotNull(response);
    }

    @Test
    void listOnlySortDoesNotRunUnfilteredCount() {
        when(client.listBy(eq(ShareLink.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<ShareLink>(1, 20, 0, List.of())));
        var pageCaptor = ArgumentCaptor.forClass(PageRequest.class);

        evaluate(endpoint.listShareLinks(listRequest(Map.of("sort", "createdAt,asc"))),
            "ROLE_sharemanager-role-manage");

        verify(client, never()).countBy(eq(ShareLink.class), any(ListOptions.class));
        verify(client).listBy(eq(ShareLink.class), any(ListOptions.class), pageCaptor.capture());
        var order = pageCaptor.getValue().getSort().getOrderFor("metadata.creationTimestamp");
        assertNotNull(order);
        assertEquals(Sort.Direction.ASC, order.getDirection());
    }

    @Test
    void parseListQueryNormalizesBlankParamsAndDefaults() {
        var query = ShareConsoleEndpoint.parseListQuery(listRequest(Map.of(
            "page", "0",
            "size", "1000",
            "keyword", "  标题  ",
            "enabled", "  ",
            "expired", "",
            "passwordEnabled", " ",
            "sort", " ")));

        assertEquals(1, query.page());
        assertEquals(100, query.size());
        assertEquals("标题", query.keyword());
        assertNull(query.enabled());
        assertNull(query.expired());
        assertNull(query.passwordEnabled());
        assertNull(query.sort());
        assertTrue(query.hasFilter());

        var sortOnly = ShareConsoleEndpoint.parseListQuery(listRequest(Map.of(
            "sort", "title,asc")));
        assertNull(sortOnly.enabled());
        assertNull(sortOnly.expired());
        assertNull(sortOnly.passwordEnabled());
        assertEquals("title,asc", sortOnly.sort());
        assertFalse(sortOnly.hasFilter());

        var filtered = ShareConsoleEndpoint.parseListQuery(listRequest(Map.of(
            "enabled", "false",
            "expired", "true",
            "passwordEnabled", "false",
            "sort", "expiresAt,desc")));
        assertEquals(Boolean.FALSE, filtered.enabled());
        assertEquals(Boolean.TRUE, filtered.expired());
        assertEquals(Boolean.FALSE, filtered.passwordEnabled());
        assertEquals("expiresAt,desc", filtered.sort());
        assertTrue(filtered.hasFilter());

        var singleDimension = ShareConsoleEndpoint.parseListQuery(listRequest(Map.of(
            "enabled", "false")));
        assertEquals(Boolean.FALSE, singleDimension.enabled());
        assertTrue(singleDimension.hasFilter());
    }

    @Test
    void resolveListSortSupportsWhitelistedOrdersAndSecondarySort() {
        var defaultSort = ShareConsoleEndpoint.resolveListSort(null);
        var defaultOrder = defaultSort.getOrderFor("metadata.creationTimestamp");
        assertNotNull(defaultOrder);
        assertEquals(Sort.Direction.DESC, defaultOrder.getDirection());

        var title = ShareConsoleEndpoint.resolveListSort("title,asc");
        var titleOrder = title.getOrderFor("spec.title");
        assertNotNull(titleOrder);
        assertEquals(Sort.Direction.ASC, titleOrder.getDirection());

        for (var direction : List.of(Sort.Direction.ASC, Sort.Direction.DESC)) {
            var suffix = direction == Sort.Direction.ASC ? "asc" : "desc";
            var sort = ShareConsoleEndpoint.resolveListSort("expiresAt," + suffix);
            var primary = sort.getOrderFor("spec.expiresAtSort");
            var secondary = sort.getOrderFor("metadata.creationTimestamp");
            assertNotNull(primary);
            assertNotNull(secondary);
            assertEquals(direction, primary.getDirection());
            assertEquals(Sort.Direction.DESC, secondary.getDirection());
        }

        for (var invalid : List.of("bad,asc", "createdAt", "spec.title,asc",
            "createdAt,sideways")) {
            var error = assertThrows(ResponseStatusException.class,
                () -> ShareConsoleEndpoint.resolveListSort(invalid));
            assertEquals(400, error.getStatusCode().value(), invalid);
        }
    }

    @Test
    void listRejectsNonEmptyInvalidParamsWith400() {
        for (var params : List.of(
            Map.of("enabled", "maybe"),
            Map.of("expired", "maybe"),
            Map.of("passwordEnabled", "maybe"),
            Map.of("sort", "bad,asc"),
            Map.of("sort", "createdAt"))) {
            var request = listRequest(params);
            var error = assertThrows(ResponseStatusException.class,
                () -> evaluate(endpoint.listShareLinks(request),
                    "ROLE_sharemanager-role-manage"));
            assertEquals(400, error.getStatusCode().value(), params.toString());
        }
    }

    @Test
    void listDecryptsPasswordForManageRoleOnly() {
        var link = shareLink("share01", "标题");
        link.getSpec().setPasswordEnabled(true);
        when(client.listBy(eq(ShareLink.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<ShareLink>(1, 20, 1, List.of(link))));
        when(client.fetch(eq(ShareStat.class), anyString())).thenReturn(Mono.empty());
        when(shareLinkService.decryptPasswordForAdmin(link)).thenReturn("Ab3k");

        evaluate(endpoint.listShareLinks(listRequest(Map.of())),
            "ROLE_sharemanager-role-manage");

        verify(shareLinkService).decryptPasswordForAdmin(link);
    }

    @Test
    void listDoesNotDecryptPasswordForViewRole() {
        var link = shareLink("share01", "标题");
        link.getSpec().setPasswordEnabled(true);
        when(client.listBy(eq(ShareLink.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<ShareLink>(1, 20, 1, List.of(link))));
        when(client.fetch(eq(ShareStat.class), anyString())).thenReturn(Mono.empty());

        evaluate(endpoint.listShareLinks(listRequest(Map.of())),
            "ROLE_sharemanager-role-view");

        verify(shareLinkService, never()).decryptPasswordForAdmin(any(ShareLink.class));
    }

    private static ServerRequest listRequest(Map<String, String> params) {
        var request = mock(ServerRequest.class);
        when(request.queryParam(anyString())).thenAnswer(invocation -> {
            var name = invocation.getArgument(0, String.class);
            return Optional.ofNullable(params.get(name));
        });
        return request;
    }

    private static ServerRequest updateRequest(String policyName, Boolean delete) {
        return updateRequest(new ShareConsoleEndpoint.ConfigUpdateRequest(
            null, policyName, delete, null, null, null, null, null));
    }

    private static ServerRequest updateRequest(ShareConsoleEndpoint.ConfigUpdateRequest body) {
        var request = mock(ServerRequest.class);
        when(request.bodyToMono(ShareConsoleEndpoint.ConfigUpdateRequest.class))
            .thenReturn(Mono.just(body));
        return request;
    }

    private static Policy policy(String name) {
        var policy = new Policy();
        var metadata = new Metadata();
        metadata.setName(name);
        policy.setMetadata(metadata);
        return policy;
    }

    private static <T> T evaluate(Mono<T> mono, String... authorities) {
        var granted = java.util.Arrays.stream(authorities)
            .map(SimpleGrantedAuthority::new)
            .toList();
        var authentication = new UsernamePasswordAuthenticationToken("tester", "n/a", granted);
        var context = new SecurityContextImpl(authentication);
        return mono.contextWrite(ReactiveSecurityContextHolder.withSecurityContext(Mono.just(context)))
            .block();
    }

    @Test
    @SuppressWarnings("unchecked")
    void uploadItemsDoesNotRunExtraCleanupWhenAppendFails() {
        var link = new ShareLink();
        var metadata = new Metadata();
        metadata.setName("share01");
        link.setMetadata(metadata);
        link.getSpec().setTitle("标题");
        when(shareLinkService.findByName("share01")).thenReturn(Mono.just(link));

        var file = mock(FilePart.class);
        when(file.filename()).thenReturn("a.png");
        when(file.headers()).thenReturn(new HttpHeaders());
        when(file.content()).thenReturn(Flux.empty());
        MultiValueMap<String, Part> parts = new LinkedMultiValueMap<>();
        parts.add("files", file);

        var request = mock(ServerRequest.class);
        when(request.pathVariable("name")).thenReturn("share01");
        when(request.multipartData()).thenReturn(Mono.just(parts));

        var attachment = new Attachment();
        var attMetadata = new Metadata();
        attMetadata.setName("att-1");
        attachment.setMetadata(attMetadata);
        attachment.setSpec(new Attachment.AttachmentSpec());
        attachment.getSpec().setSize(3L);
        attachment.getSpec().setPolicyName("default-policy");
        when(attachmentUploadService.upload(eq("share01"), anyString(), eq("a.png"),
            any(Flux.class), any())).thenReturn(Mono.just(attachment));

        when(shareLinkService.appendItems(eq("share01"), anyList()))
            .thenReturn(Mono.error(new RuntimeException("recorded-but-error")));

        var response = endpoint.uploadItems(request);

        assertThrows(RuntimeException.class, response::block);
        // appendItems 内部负责精确清理；endpoint 不得再无条件删除已上传附件
        verify(attachmentUploadService, never()).cleanup(anyList());
        verify(attachmentUploadService, never()).deleteAttachment(anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void uploadItemsRollsBackUploadedBatchWhenLaterUploadFails() {
        var link = new ShareLink();
        var metadata = new Metadata();
        metadata.setName("share01");
        link.setMetadata(metadata);
        link.getSpec().setTitle("标题");
        when(shareLinkService.findByName("share01")).thenReturn(Mono.just(link));

        var okFile = mock(FilePart.class);
        when(okFile.filename()).thenReturn("a.png");
        when(okFile.headers()).thenReturn(new HttpHeaders());
        when(okFile.content()).thenReturn(Flux.empty());
        var badFile = mock(FilePart.class);
        when(badFile.filename()).thenReturn("b.png");
        when(badFile.headers()).thenReturn(new HttpHeaders());
        when(badFile.content()).thenReturn(Flux.empty());
        MultiValueMap<String, Part> parts = new LinkedMultiValueMap<>();
        parts.add("files", okFile);
        parts.add("files", badFile);

        var request = mock(ServerRequest.class);
        when(request.pathVariable("name")).thenReturn("share01");
        when(request.multipartData()).thenReturn(Mono.just(parts));

        var attachment = new Attachment();
        var attMetadata = new Metadata();
        attMetadata.setName("att-1");
        attachment.setMetadata(attMetadata);
        attachment.setSpec(new Attachment.AttachmentSpec());
        attachment.getSpec().setSize(3L);
        when(attachmentUploadService.upload(eq("share01"), anyString(), eq("a.png"),
            any(Flux.class), any())).thenReturn(Mono.just(attachment));
        when(attachmentUploadService.upload(eq("share01"), anyString(), eq("b.png"),
            any(Flux.class), any())).thenReturn(Mono.error(
                new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "类型不匹配")));
        when(attachmentUploadService.cleanup(anyList())).thenReturn(Mono.empty());

        var response = endpoint.uploadItems(request);

        assertThrows(ResponseStatusException.class, response::block);
        // 上传阶段失败：只回滚本批次已上传附件，appendItems 从未执行
        verify(attachmentUploadService).cleanup(argThat(list -> list.size() == 1
            && "att-1".equals(list.get(0).getMetadata().getName())));
        verify(shareLinkService, never()).appendItems(anyString(), anyList());
    }

    @Test
    @SuppressWarnings("unchecked")
    void uploadItemsRollsBackOnCancel() {
        when(shareLinkService.findByName("share01"))
            .thenReturn(Mono.just(shareLink("share01", "标题")));

        var first = filePart("a.png");
        var second = filePart("b.png");
        var request = uploadRequest(first, second);

        var att = attachment("att-1");
        when(attachmentUploadService.upload(eq("share01"), anyString(), eq("a.png"),
            any(Flux.class), any())).thenReturn(Mono.just(att));
        when(attachmentUploadService.upload(eq("share01"), anyString(), eq("b.png"),
            any(Flux.class), any())).thenReturn(Mono.never());
        when(attachmentUploadService.cleanup(anyList())).thenReturn(Mono.empty());

        var disposable = endpoint.uploadItems(request).subscribe();
        disposable.dispose();

        // 覆盖：取消后立即清理与 500ms 延迟清理各执行一次。
        // 未覆盖：延迟清理捕获到立即快照之后新增的附件——需要注入 Scheduler
        // 用虚拟时间控制，本次不为测试改生产代码。
        verify(attachmentUploadService, timeout(3000).times(2)).cleanup(argThat(list ->
            list.size() == 1 && "att-1".equals(list.get(0).getMetadata().getName())));
        verify(shareLinkService, never()).appendItems(anyString(), anyList());
        verify(uploadBatchGuard).begin("share01");
        verify(uploadBatchGuard, timeout(1000)).end("share01");
    }

    @Test
    @SuppressWarnings("unchecked")
    void uploadItemsDoesNotRollBackOnCancelDuringAppend() {
        when(shareLinkService.findByName("share01"))
            .thenReturn(Mono.just(shareLink("share01", "标题")));
        var request = uploadRequest(filePart("a.png"));

        var att = attachment("att-1");
        when(attachmentUploadService.upload(eq("share01"), anyString(), eq("a.png"),
            any(Flux.class), any())).thenReturn(Mono.just(att));
        when(shareLinkService.appendItems(eq("share01"), anyList())).thenReturn(Mono.never());

        var disposable = endpoint.uploadItems(request).subscribe();
        disposable.dispose();

        verify(attachmentUploadService, never()).cleanup(anyList());
    }

    @Test
    @SuppressWarnings("unchecked")
    void uploadItemsRollsBackOnCancelWithEmptyBatch() {
        when(shareLinkService.findByName("share01"))
            .thenReturn(Mono.just(shareLink("share01", "标题")));
        var request = uploadRequest(filePart("a.png"));

        when(attachmentUploadService.upload(eq("share01"), anyString(), eq("a.png"),
            any(Flux.class), any())).thenReturn(Mono.never());
        when(attachmentUploadService.cleanup(anyList())).thenReturn(Mono.empty());

        var disposable = endpoint.uploadItems(request).subscribe();
        disposable.dispose();

        // 取消发生在首个上传完成前：回滚收到空列表（立即 + 500ms 延迟各一次）
        verify(attachmentUploadService, timeout(3000).times(2))
            .cleanup(argThat(list -> list.isEmpty()));
    }

    @Test
    void importRejectsAttachmentOwnedByAnotherShare() {
        var attachment = attachment("att-1");
        attachment.getMetadata().setLabels(Map.of(
            ShareManagerConstants.LABEL_SHARE_ATTACHMENT, "otherShare"));
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));

        var error = assertThrows(ResponseStatusException.class,
            () -> endpoint.importAttachments(importRequest(List.of("att-1"))).block());

        assertEquals(400, error.getStatusCode().value());
        verify(shareLinkService, never()).appendItems(anyString(), anyList());
        verify(protectedAttachmentRegistry, never()).protect(any(), any(), anyString());
    }

    @Test
    void importRejectsAttachmentInShareGroup() {
        var attachment = attachment("att-1");
        attachment.getSpec().setGroupName("share-abc");
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));

        var error = assertThrows(ResponseStatusException.class,
            () -> endpoint.importAttachments(importRequest(List.of("att-1"))).block());

        assertEquals(400, error.getStatusCode().value());
        verify(shareLinkService, never()).appendItems(anyString(), anyList());
        verify(protectedAttachmentRegistry, never()).protect(any(), any(), anyString());
    }

    @Test
    void importRejectsSelfReference() {
        var attachment = attachment("att-1");
        attachment.getMetadata().setLabels(Map.of(
            ShareManagerConstants.LABEL_SHARE_ATTACHMENT, "share01"));
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));

        var error = assertThrows(ResponseStatusException.class,
            () -> endpoint.importAttachments(importRequest(List.of("att-1"))).block());

        assertEquals(400, error.getStatusCode().value());
        verify(protectedAttachmentRegistry, never()).protect(any(), any(), anyString());
    }

    @Test
    void importValidatesWholeBatchBeforeProtecting() {
        var ok = attachment("att-ok");
        var blocked = attachment("att-blocked");
        blocked.getMetadata().setLabels(Map.of(
            ShareManagerConstants.LABEL_SHARE_ATTACHMENT, "otherShare"));
        when(client.fetch(Attachment.class, "att-ok")).thenReturn(Mono.just(ok));
        when(client.fetch(Attachment.class, "att-blocked")).thenReturn(Mono.just(blocked));

        var error = assertThrows(ResponseStatusException.class,
            () -> endpoint.importAttachments(
                importRequest(List.of("att-ok", "att-blocked"))).block());

        assertEquals(400, error.getStatusCode().value());
        verify(shareLinkService, never()).appendItems(anyString(), anyList());
        verify(protectedAttachmentRegistry, never()).protect(any(), any(), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void uploadItemsMarksBatchInFlightAndClears() {
        when(shareLinkService.findByName("share01"))
            .thenReturn(Mono.just(shareLink("share01", "标题")));
        var request = uploadRequest(filePart("a.png"));
        when(attachmentUploadService.upload(eq("share01"), anyString(), eq("a.png"),
            any(Flux.class), any())).thenReturn(Mono.just(attachment("att-1")));
        when(shareLinkService.appendItems(eq("share01"), anyList()))
            .thenReturn(Mono.just(shareLink("share01", "标题")));
        when(client.fetch(ShareStat.class, "share01")).thenReturn(Mono.empty());

        evaluate(endpoint.uploadItems(request), "ROLE_sharemanager-role-manage");

        verify(uploadBatchGuard).begin("share01");
        verify(uploadBatchGuard).end("share01");
    }

    @Test
    void uploadItemsFallsBackToRandomPathPreservingExtension() {
        assertUploadFallbackPath("evil.png", "../evil.png",
            "[a-z2-9]{12}\\.png");
    }

    @Test
    void uploadItemsFallsBackToRandomPathWhenPathBlank() {
        assertUploadFallbackPath("a.jpg", "",
            "[a-z2-9]{12}\\.jpg");
    }

    @SuppressWarnings("unchecked")
    private void assertUploadFallbackPath(String filename, String rawPath,
                                          String expectedPattern) {
        when(shareLinkService.findByName("share01"))
            .thenReturn(Mono.just(shareLink("share01", "标题")));
        var file = filePart(filename);
        var pathPart = mock(FormFieldPart.class);
        when(pathPart.value()).thenReturn(rawPath);
        MultiValueMap<String, Part> parts = new LinkedMultiValueMap<>();
        parts.add("files", file);
        parts.add("paths", pathPart);
        var request = mock(ServerRequest.class);
        when(request.pathVariable("name")).thenReturn("share01");
        when(request.multipartData()).thenReturn(Mono.just(parts));

        when(attachmentUploadService.upload(eq("share01"), anyString(), anyString(),
            any(Flux.class), any())).thenReturn(Mono.just(attachment("att-path")));
        when(shareLinkService.appendItems(eq("share01"), anyList()))
            .thenReturn(Mono.just(shareLink("share01", "标题")));
        when(client.fetch(ShareStat.class, "share01")).thenReturn(Mono.empty());

        evaluate(endpoint.uploadItems(request), "ROLE_sharemanager-role-manage");

        var pathCaptor = ArgumentCaptor.forClass(String.class);
        verify(attachmentUploadService).upload(eq("share01"), anyString(),
            pathCaptor.capture(), any(Flux.class), any());
        assertTrue(pathCaptor.getValue().matches(expectedPattern),
            pathCaptor.getValue());
        var itemsCaptor = ArgumentCaptor.forClass(List.class);
        verify(shareLinkService).appendItems(eq("share01"), itemsCaptor.capture());
        var items = (List<ShareLink.Item>) itemsCaptor.getValue();
        assertEquals(1, items.size());
        assertEquals(pathCaptor.getValue(), items.get(0).getPath());
    }

    @Test
    @SuppressWarnings("unchecked")
    void unzipItemsMarksBatchInFlightAndClears() {
        when(shareLinkService.findByName("share01"))
            .thenReturn(Mono.just(shareLink("share01", "标题")));
        var request = mock(ServerRequest.class);
        when(request.pathVariable("name")).thenReturn("share01");
        var zipPart = filePart("upload.zip");
        MultiValueMap<String, Part> parts = new LinkedMultiValueMap<>();
        parts.add("file", zipPart);
        when(request.multipartData()).thenReturn(Mono.just(parts));
        var item = new ShareLink.Item();
        item.setId("zipitem1");
        item.setPath("a.png");
        when(shareZipService.uploadZip(eq("share01"), eq("标题"), any(FilePart.class)))
            .thenReturn(Mono.just(List.of(item)));
        when(shareLinkService.appendItems(eq("share01"), anyList()))
            .thenReturn(Mono.just(shareLink("share01", "标题")));
        when(client.fetch(ShareStat.class, "share01")).thenReturn(Mono.empty());

        evaluate(endpoint.unzipItems(request), "ROLE_sharemanager-role-manage");

        verify(uploadBatchGuard).begin("share01");
        verify(uploadBatchGuard).end("share01");
    }

    @Test
    void importDeduplicatesRepeatedNames() {
        var attachment = attachment("att-1");
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));
        when(shareLinkService.appendItems(eq("share01"), anyList()))
            .thenReturn(Mono.just(shareLink("share01", "标题")));
        when(client.fetch(ShareStat.class, "share01")).thenReturn(Mono.empty());

        var response = endpoint.importAttachments(
            importRequest(List.of("att-1", "att-1")));
        evaluate(response, "ROLE_sharemanager-role-manage");

        verify(shareLinkService).appendItems(eq("share01"),
            argThat(items -> items.size() == 1));
        verify(protectedAttachmentRegistry).protect(attachment,
            ShareLink.SourceType.ATTACHMENT, "share01");
    }

    @Test
    void importRejectsMoreThanHundredNames() {
        var names = java.util.stream.IntStream.rangeClosed(1, 101)
            .mapToObj(i -> "att-" + i)
            .toList();

        var error = assertThrows(ResponseStatusException.class,
            () -> endpoint.importAttachments(importRequest(names)).block());

        assertEquals(400, error.getStatusCode().value());
        assertTrue(error.getReason() != null && error.getReason().contains("100"));
        verify(client, never()).fetch(eq(Attachment.class), anyString());
        verify(shareLinkService, never()).appendItems(anyString(), anyList());
    }

    @Test
    void importProtectsOnlyAfterAppendSucceeds() {
        var a1 = attachment("att-1");
        var a2 = attachment("att-2");
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(a1));
        when(client.fetch(Attachment.class, "att-2")).thenReturn(Mono.just(a2));
        when(shareLinkService.appendItems(eq("share01"), anyList()))
            .thenReturn(Mono.just(shareLink("share01", "标题")));
        when(client.fetch(ShareStat.class, "share01")).thenReturn(Mono.empty());

        var response = endpoint.importAttachments(importRequest(List.of("att-1", "att-2")));
        evaluate(response, "ROLE_sharemanager-role-manage");

        verify(protectedAttachmentRegistry).protect(a1, ShareLink.SourceType.ATTACHMENT,
            "share01");
        verify(protectedAttachmentRegistry).protect(a2, ShareLink.SourceType.ATTACHMENT,
            "share01");
    }

    @Test
    void importDoesNotProtectWhenAppendFails() {
        var attachment = attachment("att-1");
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));
        when(shareLinkService.appendItems(eq("share01"), anyList()))
            .thenReturn(Mono.error(new RuntimeException("boom")));

        var response = endpoint.importAttachments(importRequest(List.of("att-1")));

        assertThrows(RuntimeException.class, response::block);
        verify(protectedAttachmentRegistry, never()).protect(any(), any(), anyString());
    }

    @Test
    void importAllowsRetainedAttachment() {
        var attachment = attachment("att-1");
        attachment.getMetadata().setLabels(Map.of(
            ShareManagerConstants.LABEL_SHARE_RETAINED, "true"));
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));
        when(shareLinkService.appendItems(eq("share01"), anyList()))
            .thenReturn(Mono.just(shareLink("share01", "标题")));
        when(client.fetch(ShareStat.class, "share01")).thenReturn(Mono.empty());

        var response = endpoint.importAttachments(importRequest(List.of("att-1")));
        evaluate(response, "ROLE_sharemanager-role-manage");

        verify(protectedAttachmentRegistry).protect(attachment,
            ShareLink.SourceType.ATTACHMENT, "share01");
    }

    @Test
    void importAllowsPlainAttachment() {
        var attachment = attachment("att-1");
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));
        when(shareLinkService.appendItems(eq("share01"), anyList()))
            .thenReturn(Mono.just(shareLink("share01", "标题")));
        when(client.fetch(ShareStat.class, "share01")).thenReturn(Mono.empty());

        var response = endpoint.importAttachments(importRequest(List.of("att-1")));
        evaluate(response, "ROLE_sharemanager-role-manage");

        verify(protectedAttachmentRegistry).protect(attachment,
            ShareLink.SourceType.ATTACHMENT, "share01");
    }

    @Test
    void importRejectsMissingAttachment() {
        when(client.fetch(Attachment.class, "att-missing")).thenReturn(Mono.empty());

        var error = assertThrows(ResponseStatusException.class,
            () -> endpoint.importAttachments(
                importRequest(List.of("att-missing"))).block());

        assertEquals(400, error.getStatusCode().value());
        assertTrue(error.getReason() != null && error.getReason().contains("附件不存在"));
        verify(protectedAttachmentRegistry, never()).protect(any(), any(), anyString());
    }

    private static ServerRequest importRequest(List<String> names) {
        var request = mock(ServerRequest.class);
        when(request.pathVariable("name")).thenReturn("share01");
        when(request.bodyToMono(ShareConsoleEndpoint.ImportRequest.class))
            .thenReturn(Mono.just(new ShareConsoleEndpoint.ImportRequest(names)));
        return request;
    }

    private static Attachment attachment(String name) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName(name);
        attachment.setMetadata(metadata);
        attachment.setSpec(new Attachment.AttachmentSpec());
        attachment.getSpec().setDisplayName(name);
        attachment.getSpec().setSize(1L);
        return attachment;
    }

    private static ShareLink shareLink(String name, String title) {
        var link = new ShareLink();
        var metadata = new Metadata();
        metadata.setName(name);
        link.setMetadata(metadata);
        link.getSpec().setTitle(title);
        link.getSpec().setSlug("s");
        return link;
    }

    private static ServerRequest uploadRequest(FilePart... files) {
        MultiValueMap<String, Part> parts = new LinkedMultiValueMap<>();
        for (var file : files) {
            parts.add("files", file);
        }
        var request = mock(ServerRequest.class);
        when(request.pathVariable("name")).thenReturn("share01");
        when(request.multipartData()).thenReturn(Mono.just(parts));
        return request;
    }

    private static FilePart filePart(String filename) {
        var file = mock(FilePart.class);
        when(file.filename()).thenReturn(filename);
        when(file.headers()).thenReturn(new HttpHeaders());
        when(file.content()).thenReturn(Flux.empty());
        return file;
    }
}
