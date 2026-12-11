package cn.foliagepeer.sharemanager.endpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.service.AttachmentUploadService;
import cn.foliagepeer.sharemanager.service.ProtectedAttachmentRegistry;
import cn.foliagepeer.sharemanager.service.ShareLinkService;
import cn.foliagepeer.sharemanager.service.ShareSettingsService;
import cn.foliagepeer.sharemanager.service.ShareStatsService;
import cn.foliagepeer.sharemanager.service.ShareZipService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.http.codec.multipart.Part;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class ShareConsoleEndpointTest {

    private ShareLinkService shareLinkService;

    private AttachmentUploadService attachmentUploadService;

    private ShareSettingsService shareSettingsService;

    private ReactiveExtensionClient client;

    private ProtectedAttachmentRegistry protectedAttachmentRegistry;

    private ShareConsoleEndpoint endpoint;

    @BeforeEach
    void setUp() {
        shareLinkService = mock(ShareLinkService.class);
        attachmentUploadService = mock(AttachmentUploadService.class);
        shareSettingsService = mock(ShareSettingsService.class);
        client = mock(ReactiveExtensionClient.class);
        protectedAttachmentRegistry = mock(ProtectedAttachmentRegistry.class);
        endpoint = new ShareConsoleEndpoint(
            shareLinkService,
            mock(ShareStatsService.class),
            attachmentUploadService,
            mock(ShareZipService.class),
            shareSettingsService,
            client,
            protectedAttachmentRegistry);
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

    private static ServerRequest updateRequest(String policyName, Boolean delete) {
        var request = mock(ServerRequest.class);
        when(request.bodyToMono(ShareConsoleEndpoint.ConfigUpdateRequest.class))
            .thenReturn(Mono.just(new ShareConsoleEndpoint.ConfigUpdateRequest(
                policyName, delete)));
        return request;
    }

    private static Policy policy(String name) {
        var policy = new Policy();
        var metadata = new Metadata();
        metadata.setName(name);
        policy.setMetadata(metadata);
        return policy;
    }

    private static void evaluate(Mono<?> mono, String... authorities) {
        var granted = java.util.Arrays.stream(authorities)
            .map(SimpleGrantedAuthority::new)
            .toList();
        var authentication = new UsernamePasswordAuthenticationToken("tester", "n/a", granted);
        var context = new SecurityContextImpl(authentication);
        mono.contextWrite(ReactiveSecurityContextHolder.withSecurityContext(Mono.just(context)))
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
        when(attachmentUploadService.deleteAttachment("att-1")).thenReturn(Mono.just(true));

        var response = endpoint.uploadItems(request);

        assertThrows(ResponseStatusException.class, response::block);
        // 上传阶段失败：只回滚本批次已上传附件，appendItems 从未执行
        verify(attachmentUploadService).deleteAttachment("att-1");
        verify(protectedAttachmentRegistry).unprotect("att-1", "share01");
        verify(shareLinkService, never()).appendItems(anyString(), anyList());
    }

    @Test
    @SuppressWarnings("unchecked")
    void uploadItemsKeepsProtectionWhenRollbackDeleteFails() {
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
        when(attachmentUploadService.deleteAttachment("att-1")).thenReturn(Mono.just(false));

        var response = endpoint.uploadItems(request);

        assertThrows(ResponseStatusException.class, response::block);
        verify(attachmentUploadService).deleteAttachment("att-1");
        // 删除失败时保持保护，避免直链泄露
        verify(protectedAttachmentRegistry, never()).unprotect(anyString(), anyString());
    }
}
