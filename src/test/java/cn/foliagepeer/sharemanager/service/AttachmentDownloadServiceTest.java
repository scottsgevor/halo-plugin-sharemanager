package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.foliagepeer.sharemanager.model.ShareLink;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.PluginsRootGetter;

class AttachmentDownloadServiceTest {

    @TempDir
    Path workDir;

    private ReactiveExtensionClient client;

    private AttachmentService attachmentService;

    private ShareSettingsService shareSettingsService;

    private PluginsRootGetter pluginsRootGetter;

    private AttachmentDownloadService service;

    @BeforeEach
    void setUp() throws Exception {
        client = mock(ReactiveExtensionClient.class);
        attachmentService = mock(AttachmentService.class);
        shareSettingsService = mock(ShareSettingsService.class);
        pluginsRootGetter = mock(PluginsRootGetter.class);
        Files.createDirectories(workDir.resolve("plugins"));
        when(pluginsRootGetter.get()).thenReturn(workDir.resolve("plugins"));
        service = new AttachmentDownloadService(client, attachmentService,
            shareSettingsService, pluginsRootGetter);
        service.initAttachmentsRoot();
    }

    @Test
    void resolvePrefersSharedUrl() {
        var attachment = attachment("att-1", "s3");
        stubPolicy("s3", "s3");
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));
        when(attachmentService.getSharedURL(eq(attachment), any(Duration.class)))
            .thenReturn(Mono.just(URI.create("https://s3.example/presigned")));

        var target = service.resolve(item("att-1")).block();

        assertEquals(new DownloadTarget.RemoteUri(
            URI.create("https://s3.example/presigned")), target);
        verify(attachmentService, never()).getPermalink(attachment);
    }

    @Test
    void presignedTtlIsFiveMinutes() {
        var attachment = attachment("att-1", "s3");
        stubPolicy("s3", "s3");
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));
        when(attachmentService.getSharedURL(eq(attachment), any(Duration.class)))
            .thenReturn(Mono.just(URI.create("https://s3.example/presigned")));

        service.resolve(item("att-1")).block();

        var captor = ArgumentCaptor.forClass(Duration.class);
        verify(attachmentService).getSharedURL(eq(attachment), captor.capture());
        assertEquals(Duration.ofMinutes(5), captor.getValue());
    }

    @Test
    void resolveFallsBackToPermalink() {
        var attachment = attachment("att-2", "s3");
        stubPolicy("s3", "s3");
        when(client.fetch(Attachment.class, "att-2")).thenReturn(Mono.just(attachment));
        when(attachmentService.getSharedURL(eq(attachment), any(Duration.class)))
            .thenReturn(Mono.empty());
        when(attachmentService.getPermalink(attachment))
            .thenReturn(Mono.just(URI.create("/upload/share-1/att-2")));

        var target = service.resolve(item("att-2")).block();

        assertEquals(new DownloadTarget.RemoteUri(
            URI.create("/upload/share-1/att-2")), target);
    }

    @Test
    void resolvePrefersCustomDomainWhenEnabled() {
        var attachment = attachment("att-1", "s3");
        stubPolicy("s3", "s3");
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));
        when(shareSettingsService.shouldPreferCustomDomain()).thenReturn(true);
        when(attachmentService.getSharedURL(eq(attachment), any(Duration.class)))
            .thenReturn(Mono.just(URI.create(
                "https://bucket.s3.example/att-1?X-Amz-Signature=abc")));
        when(attachmentService.getPermalink(attachment))
            .thenReturn(Mono.just(URI.create("https://files.example.com/att-1")));

        var target = service.resolve(item("att-1")).block();

        assertEquals(new DownloadTarget.RemoteUri(
            URI.create("https://files.example.com/att-1")), target);
    }

    @Test
    void resolveKeepsSharedUrlWhenPermalinkSameHost() {
        var attachment = attachment("att-1", "s3");
        stubPolicy("s3", "s3");
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));
        when(shareSettingsService.shouldPreferCustomDomain()).thenReturn(true);
        var shared = URI.create("https://s3.example/att-1?X-Amz-Signature=abc");
        when(attachmentService.getSharedURL(eq(attachment), any(Duration.class)))
            .thenReturn(Mono.just(shared));
        when(attachmentService.getPermalink(attachment))
            .thenReturn(Mono.just(URI.create("https://s3.example/att-1")));

        var target = service.resolve(item("att-1")).block();

        assertEquals(new DownloadTarget.RemoteUri(shared), target);
    }

    @Test
    void resolvePrefersCustomDomainWhenOnlyPortDiffers() {
        var attachment = attachment("att-1", "s3");
        stubPolicy("s3", "s3");
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));
        when(shareSettingsService.shouldPreferCustomDomain()).thenReturn(true);
        when(attachmentService.getSharedURL(eq(attachment), any(Duration.class)))
            .thenReturn(Mono.just(URI.create(
                "https://s3.example:9000/att-1?X-Amz-Signature=abc")));
        when(attachmentService.getPermalink(attachment))
            .thenReturn(Mono.just(URI.create("https://s3.example/att-1")));

        var target = service.resolve(item("att-1")).block();

        assertEquals(new DownloadTarget.RemoteUri(
            URI.create("https://s3.example/att-1")), target);
    }

    @Test
    void resolveKeepsSharedUrlWhenPermalinkIsRelative() {
        var attachment = attachment("att-1", "s3");
        stubPolicy("s3", "s3");
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));
        when(shareSettingsService.shouldPreferCustomDomain()).thenReturn(true);
        var shared = URI.create("https://s3.example/att-1?X-Amz-Signature=abc");
        when(attachmentService.getSharedURL(eq(attachment), any(Duration.class)))
            .thenReturn(Mono.just(shared));
        when(attachmentService.getPermalink(attachment))
            .thenReturn(Mono.just(URI.create("/upload/share-1/att-1")));

        var target = service.resolve(item("att-1")).block();

        assertEquals(new DownloadTarget.RemoteUri(shared), target);
    }

    @Test
    void resolveKeepsSharedUrlWhenPermalinkMissing() {
        var attachment = attachment("att-1", "s3");
        stubPolicy("s3", "s3");
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));
        when(shareSettingsService.shouldPreferCustomDomain()).thenReturn(true);
        var shared = URI.create("https://s3.example/att-1?X-Amz-Signature=abc");
        when(attachmentService.getSharedURL(eq(attachment), any(Duration.class)))
            .thenReturn(Mono.just(shared));
        when(attachmentService.getPermalink(attachment)).thenReturn(Mono.empty());

        var target = service.resolve(item("att-1")).block();

        assertEquals(new DownloadTarget.RemoteUri(shared), target);
    }

    @Test
    void resolveFallsBackToPermalinkWhenEnabledAndSharedMissing() {
        var attachment = attachment("att-1", "s3");
        stubPolicy("s3", "s3");
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));
        when(shareSettingsService.shouldPreferCustomDomain()).thenReturn(true);
        when(attachmentService.getSharedURL(eq(attachment), any(Duration.class)))
            .thenReturn(Mono.empty());
        when(attachmentService.getPermalink(attachment))
            .thenReturn(Mono.just(URI.create("https://files.example.com/att-1")));

        var target = service.resolve(item("att-1")).block();

        assertEquals(new DownloadTarget.RemoteUri(
            URI.create("https://files.example.com/att-1")), target);
    }

    @Test
    void resolveKeepsSharedUrlWhenPermalinkFails() {
        var attachment = attachment("att-1", "s3");
        stubPolicy("s3", "s3");
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));
        when(shareSettingsService.shouldPreferCustomDomain()).thenReturn(true);
        var shared = URI.create("https://s3.example/att-1?X-Amz-Signature=abc");
        when(attachmentService.getSharedURL(eq(attachment), any(Duration.class)))
            .thenReturn(Mono.just(shared));
        when(attachmentService.getPermalink(attachment))
            .thenReturn(Mono.error(new IllegalStateException("boom")));

        var target = service.resolve(item("att-1")).block();

        assertEquals(new DownloadTarget.RemoteUri(shared), target);
    }

    @Test
    void resolveFailsWhenAttachmentMissing() {
        when(client.fetch(Attachment.class, "att-3")).thenReturn(Mono.empty());

        var error = assertThrows(ResponseStatusException.class,
            () -> service.resolveOnce(item("att-3")).block());

        assertEquals(404, error.getStatusCode().value());
    }

    @Test
    void resolveFailsWithoutAttachmentName() {
        var error = assertThrows(ResponseStatusException.class,
            () -> service.resolveOnce(item(null)).block());
        assertEquals(404, error.getStatusCode().value());
    }

    @Test
    void resolveReturnsLocalFileForLocalPolicy() {
        var attachment = attachment("att-local", "custom-local");
        attachment.getSpec().setDisplayName("期末试卷.pdf");
        attachment.getSpec().setMediaType("application/pdf");
        attachment.getMetadata().setAnnotations(new HashMap<>(Map.of(
            Constant.LOCAL_REL_PATH_ANNO_KEY, "upload/期末试卷.pdf")));
        stubPolicy("custom-local", "local");
        when(client.fetch(Attachment.class, "att-local")).thenReturn(Mono.just(attachment));

        var target = service.resolve(item("att-local")).block();

        assertTrue(target instanceof DownloadTarget.LocalFile);
        var local = (DownloadTarget.LocalFile) target;
        assertEquals(workDir.resolve("attachments/upload/期末试卷.pdf").normalize(),
            local.path());
        assertEquals("期末试卷.pdf", local.fileName());
        assertEquals(MediaType.APPLICATION_PDF, local.mediaType());
    }

    @Test
    void resolveRejectsPathTraversal() {
        var attachment = attachment("att-local", "custom-local");
        attachment.getMetadata().setAnnotations(new HashMap<>(Map.of(
            Constant.LOCAL_REL_PATH_ANNO_KEY, "../../etc/passwd")));
        stubPolicy("custom-local", "local");
        when(client.fetch(Attachment.class, "att-local")).thenReturn(Mono.just(attachment));

        var error = assertThrows(ResponseStatusException.class,
            () -> service.resolveOnce(item("att-local")).block());

        assertEquals(404, error.getStatusCode().value());
    }

    @Test
    void resolveRejectsLocalPolicyWithoutAnnotation() {
        var attachment = attachment("att-local", "custom-local");
        stubPolicy("custom-local", "local");
        when(client.fetch(Attachment.class, "att-local")).thenReturn(Mono.just(attachment));

        var error = assertThrows(ResponseStatusException.class,
            () -> service.resolveOnce(item("att-local")).block());

        assertEquals(404, error.getStatusCode().value());
    }

    @Test
    void isLocalPolicyDetectsByTemplateName() {
        stubPolicy("custom-local", "local");
        stubPolicy("custom-s3", "s3");

        assertTrue(service.isLocalPolicy(attachment("a", "custom-local")).block());
        assertFalse(service.isLocalPolicy(attachment("b", "custom-s3")).block());
    }

    @Test
    void startupValidationAcceptsMissingUploadDir() {
        assertTrue(service.checkAttachmentsRoot());
    }

    @Test
    void startupValidationRejectsMissingPluginsDir() {
        when(pluginsRootGetter.get()).thenReturn(workDir.resolve("missing/plugins"));
        assertFalse(service.checkAttachmentsRoot());
    }

    private void stubPolicy(String name, String templateName) {
        when(client.fetch(Policy.class, name))
            .thenReturn(Mono.just(policy(name, templateName)));
    }

    private static Policy policy(String name, String templateName) {
        var policy = new Policy();
        var metadata = new Metadata();
        metadata.setName(name);
        policy.setMetadata(metadata);
        policy.setSpec(new Policy.PolicySpec());
        policy.getSpec().setTemplateName(templateName);
        return policy;
    }

    private static ShareLink.Item item(String attachmentName) {
        var item = new ShareLink.Item();
        item.setId("item1");
        item.setPath("a.txt");
        item.setMediaType("text/plain");
        item.setAttachmentName(attachmentName);
        return item;
    }

    private static Attachment attachment(String name, String policyName) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName(name);
        attachment.setMetadata(metadata);
        attachment.setSpec(new Attachment.AttachmentSpec());
        attachment.getSpec().setPolicyName(policyName);
        attachment.getSpec().setGroupName("share-1");
        attachment.getSpec().setDisplayName("a.txt");
        attachment.getSpec().setMediaType("text/plain");
        return attachment;
    }
}
