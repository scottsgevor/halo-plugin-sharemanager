package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import cn.foliagepeer.sharemanager.model.ShareLink;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class ShareLinkServiceTest {

    @TempDir
    Path tempDir;

    private ReactiveExtensionClient client;

    private ShareTokenService tokenService;

    private AttachmentUploadService attachmentUploadService;

    private ShareStatsService statsService;

    private ProtectedAttachmentRegistry protectedAttachmentRegistry;

    private ShareLinkService service;

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        tokenService = new ShareTokenService(() -> tempDir);
        attachmentUploadService = mock(AttachmentUploadService.class);
        statsService = mock(ShareStatsService.class);
        protectedAttachmentRegistry = mock(ProtectedAttachmentRegistry.class);
        service = new ShareLinkService(client, tokenService,
            statsService, attachmentUploadService, protectedAttachmentRegistry);
    }

    @Test
    void appendItemsFailureDeletesUploadedAttachment() {
        when(client.fetch(ShareLink.class, "missing2")).thenReturn(Mono.empty());
        when(attachmentUploadService.deleteAttachment("att-1")).thenReturn(Mono.just(true));
        var item = uploadedItem("item0004", "att-1");

        var error = assertThrows(ResponseStatusException.class,
            () -> service.appendItems("missing2", List.of(item)).block());

        assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
        verify(attachmentUploadService).deleteAttachment("att-1");
    }

    @Test
    void appendItemsKeepsAttachmentsAlreadyCommittedToSpec() {
        var item = uploadedItem("item0002", "att-2");
        var link = sampleLink("share0009");
        when(client.fetch(ShareLink.class, "share0009"))
            .thenAnswer(invocation -> Mono.just(link));
        when(client.update(any(ShareLink.class)))
            .thenThrow(new FakeOptimisticLockException("simulated conflict"));

        var error = assertThrows(RuntimeException.class,
            () -> service.appendItems("share0009", List.of(item)).block());
        assertTrue(error.getClass().getSimpleName().contains("RetryExhausted"));
        verify(attachmentUploadService, never()).deleteAttachment("att-2");
    }

    @Test
    void appendItemsDeletesUncommittedUploadedAttachment() {
        var item = uploadedItem("item0003", "att-3");
        when(client.fetch(ShareLink.class, "share0010"))
            .thenAnswer(invocation -> Mono.just(sampleLink("share0010")));
        when(client.update(any(ShareLink.class)))
            .thenThrow(new FakeOptimisticLockException("simulated conflict"));
        when(attachmentUploadService.deleteAttachment("att-3")).thenReturn(Mono.just(true));

        var error = assertThrows(RuntimeException.class,
            () -> service.appendItems("share0010", List.of(item)).block());
        assertTrue(error.getClass().getSimpleName().contains("RetryExhausted"));
        verify(attachmentUploadService).deleteAttachment("att-3");
    }

    @Test
    void appendItemsSkipsDuplicateImportedReference() {
        var existing = importedItem("item0010", "att-10");
        var duplicate = importedItem("item0011", "att-10");
        var link = sampleLink("share0028");
        link.getSpec().setItems(new java.util.ArrayList<>(List.of(existing)));
        when(client.fetch(ShareLink.class, "share0028"))
            .thenAnswer(invocation -> Mono.just(link));
        when(client.update(any(ShareLink.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.appendItems("share0028", List.of(duplicate)).block();

        assertEquals(1, link.getSpec().getItems().size());
        assertEquals("item0010", link.getSpec().getItems().get(0).getId());
    }

    @Test
    void removeItemKeepsCleanupWhenAnotherItemReferencesAttachment() {
        var first = importedItem("item0012", "att-12");
        var second = importedItem("item0013", "att-12");
        var link = sampleLink("share0029");
        link.getSpec().setItems(new java.util.ArrayList<>(List.of(first, second)));
        when(client.fetch(ShareLink.class, "share0029"))
            .thenAnswer(invocation -> Mono.just(link));
        when(client.update(any(ShareLink.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(statsService.deleteFileStat("share0029", "item0012"))
            .thenReturn(Mono.empty());

        service.removeItem("share0029", "item0012").block();

        verify(protectedAttachmentRegistry, never()).unprotect(anyString(), anyString());
        verify(attachmentUploadService, never()).deleteAttachment(anyString());
        verify(attachmentUploadService, never()).retainAttachment(anyString());
    }

    @Test
    void deleteRemovesAttachmentsWhenSettingEnabled() {
        var link = sampleLink("share0021");
        link.getSpec().setItems(new java.util.ArrayList<>(
            List.of(importedItem("itemi001", "att-imp"))));
        when(client.fetch(ShareLink.class, "share0021")).thenReturn(Mono.just(link));
        when(client.delete(link)).thenReturn(Mono.just(link));
        when(attachmentUploadService.shouldDelete()).thenReturn(true);
        when(attachmentUploadService.deleteShareAttachmentsAndGroup("share0021"))
            .thenReturn(Mono.empty());
        when(statsService.deleteStats("share0021")).thenReturn(Mono.empty());

        service.delete("share0021").block();

        verify(attachmentUploadService).deleteShareAttachmentsAndGroup("share0021");
        verify(attachmentUploadService, never())
            .retainShareAttachmentsAndDeleteGroup(anyString());
        // 导入引用随分享删除统一释放
        verify(protectedAttachmentRegistry).unprotect("att-imp", "share0021");
    }

    @Test
    void deleteRetainsAttachmentsWhenSettingDisabled() {
        var link = sampleLink("share0022");
        when(client.fetch(ShareLink.class, "share0022")).thenReturn(Mono.just(link));
        when(client.delete(link)).thenReturn(Mono.just(link));
        when(attachmentUploadService.shouldDelete()).thenReturn(false);
        when(attachmentUploadService.retainShareAttachmentsAndDeleteGroup("share0022"))
            .thenReturn(Mono.empty());
        when(statsService.deleteStats("share0022")).thenReturn(Mono.empty());

        service.delete("share0022").block();

        verify(attachmentUploadService)
            .retainShareAttachmentsAndDeleteGroup("share0022");
        verify(attachmentUploadService, never())
            .deleteShareAttachmentsAndGroup(anyString());
    }

    @Test
    void removeItemRetainsAttachmentWhenSettingDisabled() {
        var link = sampleLink("share0023");
        link.getSpec().setItems(new java.util.ArrayList<>(
            List.of(uploadedItem("item0005", "att-5"))));
        when(client.fetch(ShareLink.class, "share0023")).thenReturn(Mono.just(link));
        when(client.update(any(ShareLink.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(attachmentUploadService.shouldDelete()).thenReturn(false);
        when(attachmentUploadService.retainAttachment("att-5")).thenReturn(Mono.just(true));
        when(statsService.deleteFileStat("share0023", "item0005"))
            .thenReturn(Mono.empty());

        service.removeItem("share0023", "item0005").block();

        verify(attachmentUploadService).retainAttachment("att-5");
        verify(attachmentUploadService, never()).deleteAttachment("att-5");
        verify(protectedAttachmentRegistry).unprotect("att-5", "share0023");
    }

    @Test
    void removeItemKeepsProtectionWhenRetainFails() {
        var link = sampleLink("share0024");
        link.getSpec().setItems(new java.util.ArrayList<>(
            List.of(uploadedItem("item0006", "att-6"))));
        when(client.fetch(ShareLink.class, "share0024")).thenReturn(Mono.just(link));
        when(client.update(any(ShareLink.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(attachmentUploadService.shouldDelete()).thenReturn(false);
        when(attachmentUploadService.retainAttachment("att-6")).thenReturn(Mono.just(false));
        when(statsService.deleteFileStat("share0024", "item0006"))
            .thenReturn(Mono.empty());

        service.removeItem("share0024", "item0006").block();

        verify(protectedAttachmentRegistry, never()).unprotect(anyString(), anyString());
    }

    @Test
    void removeItemKeepsProtectionWhenDeleteFails() {
        var link = sampleLink("share0025");
        link.getSpec().setItems(new java.util.ArrayList<>(
            List.of(uploadedItem("item0007", "att-7"))));
        when(client.fetch(ShareLink.class, "share0025")).thenReturn(Mono.just(link));
        when(client.update(any(ShareLink.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(attachmentUploadService.shouldDelete()).thenReturn(true);
        when(attachmentUploadService.deleteAttachment("att-7")).thenReturn(Mono.just(false));
        when(statsService.deleteFileStat("share0025", "item0007"))
            .thenReturn(Mono.empty());

        service.removeItem("share0025", "item0007").block();

        verify(protectedAttachmentRegistry, never()).unprotect(anyString(), anyString());
    }

    @Test
    void removeItemUnprotectsAfterSuccessfulDelete() {
        var link = sampleLink("share0026");
        link.getSpec().setItems(new java.util.ArrayList<>(
            List.of(uploadedItem("item0008", "att-8"))));
        when(client.fetch(ShareLink.class, "share0026")).thenReturn(Mono.just(link));
        when(client.update(any(ShareLink.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(attachmentUploadService.shouldDelete()).thenReturn(true);
        when(attachmentUploadService.deleteAttachment("att-8")).thenReturn(Mono.just(true));
        when(statsService.deleteFileStat("share0026", "item0008"))
            .thenReturn(Mono.empty());

        service.removeItem("share0026", "item0008").block();

        verify(protectedAttachmentRegistry).unprotect("att-8", "share0026");
    }

    @Test
    void removeItemUnprotectsImportedReferenceImmediately() {
        var link = sampleLink("share0027");
        var item = importedItem("item0009", "att-9");
        link.getSpec().setItems(new java.util.ArrayList<>(List.of(item)));
        when(client.fetch(ShareLink.class, "share0027")).thenReturn(Mono.just(link));
        when(client.update(any(ShareLink.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(statsService.deleteFileStat("share0027", "item0009"))
            .thenReturn(Mono.empty());

        service.removeItem("share0027", "item0009").block();

        verify(protectedAttachmentRegistry).unprotect("att-9", "share0027");
        verify(attachmentUploadService, never()).deleteAttachment(anyString());
        verify(attachmentUploadService, never()).retainAttachment(anyString());
    }

    @Test
    void migrateLegacyFingerprintsCountsSuccessAndFailure() {
        var ok1 = passwordLink("migrate01", "Ab3k");
        var failing = passwordLink("migrate02", "Cd4m");
        var ok2 = passwordLink("migrate03", "Ef5n");
        var alreadyMigrated = passwordLink("migrate04", "Gh6p");
        alreadyMigrated.getMetadata().setLabels(new HashMap<>());
        alreadyMigrated.getMetadata().getLabels()
            .put(ShareManagerConstants.LABEL_FINGERPRINT_MIGRATED, "true");

        when(client.listAll(eq(ShareLink.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(ok1, failing, ok2, alreadyMigrated));
        when(client.fetch(ShareLink.class, "migrate01")).thenReturn(Mono.just(ok1));
        when(client.fetch(ShareLink.class, "migrate02"))
            .thenReturn(Mono.error(new RuntimeException("boom")));
        when(client.fetch(ShareLink.class, "migrate03")).thenReturn(Mono.just(ok2));
        when(client.update(any(ShareLink.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        var result = service.migrateLegacyFingerprints().block();

        assertNotNull(result);
        assertEquals(3, result.scanned());
        assertEquals(2, result.migrated());
        assertEquals(1, result.failed());
        verify(client, times(2)).update(any(ShareLink.class));
    }

    @Test
    void migrateLegacyFingerprintsNoopWhenAllLabeled() {
        var alreadyMigrated = passwordLink("migrate05", "Ab3k");
        alreadyMigrated.getMetadata().setLabels(new HashMap<>());
        alreadyMigrated.getMetadata().getLabels()
            .put(ShareManagerConstants.LABEL_FINGERPRINT_MIGRATED, "true");
        when(client.listAll(eq(ShareLink.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(alreadyMigrated));

        var result = service.migrateLegacyFingerprints().block();

        assertNotNull(result);
        assertEquals(0, result.scanned());
        assertEquals(0, result.migrated());
        assertEquals(0, result.failed());
        verify(client, never()).update(any(ShareLink.class));
    }

    @Test
    void authorizeRejectsTokenAfterPasswordChange() {
        var link = passwordLink("share0001", "Ab3k");
        var token = service.issueToken(link);
        link.getSpec().setPasswordFingerprint(tokenService.fingerprint("Cd4m"));
        var error = assertThrows(ResponseStatusException.class,
            () -> service.authorize(link, token));
        assertEquals(HttpStatus.UNAUTHORIZED, error.getStatusCode());
    }

    @Test
    void legacyPasswordShareWithoutFingerprintAcceptsIssuedToken() {
        var link = sampleLink("legacy01");
        link.getSpec().setPasswordEnabled(true);
        link.getSpec().setPasswordEnc(tokenService.encryptPassword("Ab3k"));
        // 旧版本记录没有 passwordFingerprint
        var token = service.issueToken(link);
        assertEquals("", tokenService.parseToken(token).orElseThrow().passwordFingerprint());

        service.authorize(link, token);

        // 指纹迁移后旧 token 应失效，保持改密/迁移后的失效语义
        link.getSpec().setPasswordFingerprint(tokenService.fingerprint("Ab3k"));
        var error = assertThrows(ResponseStatusException.class,
            () -> service.authorize(link, token));
        assertEquals(HttpStatus.UNAUTHORIZED, error.getStatusCode());
    }

    @Test
    void authorizeRejectsTokenForOtherShare() {
        var token = service.issueToken(passwordLink("share0001", "Ab3k"));
        var other = passwordLink("share0002", "Ab3k");
        var error = assertThrows(ResponseStatusException.class,
            () -> service.authorize(other, token));
        assertEquals(HttpStatus.UNAUTHORIZED, error.getStatusCode());
    }

    @Test
    void assertAvailableRejectsDisabledAndExpired() {
        var disabled = sampleLink("share0001");
        disabled.getSpec().setEnabled(false);
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
            () -> ShareLinkService.assertAvailable(disabled)).getStatusCode());

        var expired = sampleLink("share0002");
        expired.getSpec().setExpiresAt(Instant.now().minusSeconds(60));
        assertEquals(HttpStatus.GONE, assertThrows(ResponseStatusException.class,
            () -> ShareLinkService.assertAvailable(expired)).getStatusCode());
    }

    @Test
    void verifyPasswordChecksPlaintext() {
        var link = passwordLink("share0001", "Ab3k");
        assertTrue(service.verifyPassword(link, "Ab3k"));
        assertFalse(service.verifyPassword(link, "Ab3K"));
        assertFalse(service.verifyPassword(link, null));
    }

    @Test
    void createAcceptsNullAndBlankDescription() {
        stubCreate();
        var withNull = service.create(createRequest(null)).block();
        var withBlank = service.create(createRequest("   ")).block();

        assertNotNull(withNull);
        assertNull(withNull.getSpec().getDescription());
        assertNotNull(withBlank);
        assertNull(withBlank.getSpec().getDescription());
    }

    @Test
    void createTrimsDescription() {
        stubCreate();

        var created = service.create(createRequest("  abc  ")).block();

        assertNotNull(created);
        assertEquals("abc", created.getSpec().getDescription());
    }

    @Test
    void createAcceptsDescriptionAtLimit() {
        stubCreate();
        var description = "x".repeat(1000);

        var created = service.create(createRequest(description)).block();

        assertNotNull(created);
        assertEquals(description, created.getSpec().getDescription());
    }

    @Test
    void createRejectsOverlongDescription() {
        stubCreate();

        var error = assertThrows(ResponseStatusException.class,
            () -> service.create(createRequest("x".repeat(1001))).block());

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        assertTrue(error.getReason().contains("描述不能超过 1000 字符"));
    }

    @Test
    void createAcceptsNewlineAndTabInDescription() {
        stubCreate();

        var created = service.create(createRequest("line1\nline2\tend")).block();

        assertNotNull(created);
        assertEquals("line1\nline2\tend", created.getSpec().getDescription());
    }

    @Test
    void createRejectsControlCharsInDescription() {
        stubCreate();

        var error = assertThrows(ResponseStatusException.class,
            () -> service.create(createRequest("bad\u0000desc")).block());

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        assertTrue(error.getReason().contains("控制字符"));
    }

    @Test
    void updateAttributesRejectsOverlongDescription() {
        var link = sampleLink("share0001");
        when(client.fetch(ShareLink.class, "share0001")).thenReturn(Mono.just(link));

        var error = assertThrows(ResponseStatusException.class,
            () -> service.updateAttributes("share0001",
                new ShareLinkService.UpdateRequest("demo", "x".repeat(1001), null, null,
                    null, null, null)).block());

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        assertTrue(error.getReason().contains("描述不能超过 1000 字符"));
    }

    @Test
    void updateAttributesKeepsExistingPasswordWhenBlank() {
        var link = passwordLink("share0001", "Ab3k");
        var originalEnc = link.getSpec().getPasswordEnc();
        when(client.fetch(ShareLink.class, "share0001")).thenReturn(Mono.just(link));
        when(client.update(any(ShareLink.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        var updated = service.updateAttributes("share0001",
            new ShareLinkService.UpdateRequest("demo", null, true, null, null, true, null))
            .block();

        assertNotNull(updated);
        assertEquals(originalEnc, updated.getSpec().getPasswordEnc());
    }

    @Test
    void updateAttributesGeneratesPasswordWhenEnabling() {
        var link = sampleLink("share0001");
        when(client.fetch(ShareLink.class, "share0001")).thenReturn(Mono.just(link));
        when(client.update(any(ShareLink.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        var updated = service.updateAttributes("share0001",
            new ShareLinkService.UpdateRequest("demo", null, true, null, null, true, null))
            .block();

        assertNotNull(updated);
        assertTrue(updated.getSpec().isPasswordEnabled());
        assertNotNull(updated.getSpec().getPasswordEnc());
        var plain = tokenService.decryptPassword(updated.getSpec().getPasswordEnc());
        assertEquals(tokenService.fingerprint(plain),
            updated.getSpec().getPasswordFingerprint());
    }

    private ShareLink.Item importedItem(String id, String attachmentName) {
        var item = uploadedItem(id, attachmentName);
        item.setSourceType(ShareLink.SourceType.ATTACHMENT);
        item.setSourceName(attachmentName);
        return item;
    }

    private ShareLink.Item uploadedItem(String id, String attachmentName) {
        var item = new ShareLink.Item();
        item.setId(id);
        item.setPath("a.txt");
        item.setSourceType(ShareLink.SourceType.UPLOADED);
        item.setAttachmentName(attachmentName);
        return item;
    }

    private ShareLinkService.CreateRequest createRequest(String description) {
        return new ShareLinkService.CreateRequest("demo", description, false, null, null,
            true, "descr001");
    }

    private void stubCreate() {
        when(client.listAll(eq(ShareLink.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.empty());
        when(client.create(any(ShareLink.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(statsService.ensureStat(anyString())).thenReturn(Mono.empty());
    }

    private ShareLink sampleLink(String name) {
        var link = new ShareLink();
        var metadata = new Metadata();
        metadata.setName(name);
        link.setMetadata(metadata);
        var spec = link.getSpec();
        spec.setTitle("demo");
        spec.setSlug("demo-" + name);
        spec.setEnabled(true);
        spec.setPasswordEnabled(false);
        return link;
    }

    private ShareLink passwordLink(String name, String plain) {
        var link = sampleLink(name);
        link.getSpec().setPasswordEnabled(true);
        link.getSpec().setPasswordEnc(tokenService.encryptPassword(plain));
        link.getSpec().setPasswordFingerprint(tokenService.fingerprint(plain));
        return link;
    }

    static class FakeOptimisticLockException extends OptimisticLockingFailureException {

        FakeOptimisticLockException(String message) {
            super(message);
        }
    }
}
