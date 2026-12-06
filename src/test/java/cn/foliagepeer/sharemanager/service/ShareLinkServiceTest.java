package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import cn.foliagepeer.sharemanager.model.ShareLink;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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

    private ShareFileStorage fileStorage;

    private AttachmentUploadService attachmentUploadService;

    private ShareLinkService service;

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        tokenService = new ShareTokenService(() -> tempDir);
        fileStorage = new ShareFileStorage(() -> tempDir);
        attachmentUploadService = mock(AttachmentUploadService.class);
        service = new ShareLinkService(client, tokenService,
            mock(ShareStatsService.class), fileStorage, attachmentUploadService);
    }

    @Test
    void appendItemsFailureCleansOrphanFiles() throws Exception {
        when(client.fetch(ShareLink.class, "missing")).thenReturn(Mono.empty());
        var orphan = fileStorage.itemFile("missing", "item0001");
        Files.createDirectories(orphan.getParent());
        Files.writeString(orphan, "orphan");
        var item = new ShareLink.Item();
        item.setId("item0001");
        item.setPath("a.txt");

        var error = assertThrows(ResponseStatusException.class,
            () -> service.appendItems("missing", List.of(item)).block());

        assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
        assertFalse(Files.exists(orphan));
    }

    @Test
    void appendItemsFailureDeletesUploadedAttachment() {
        when(client.fetch(ShareLink.class, "missing2")).thenReturn(Mono.empty());
        when(attachmentUploadService.deleteAttachment("att-1")).thenReturn(Mono.empty());
        var item = new ShareLink.Item();
        item.setId("item0004");
        item.setPath("a.txt");
        item.setSourceType(ShareLink.SourceType.UPLOADED);
        item.setAttachmentName("att-1");

        assertThrows(ResponseStatusException.class,
            () -> service.appendItems("missing2", List.of(item)).block());

        verify(attachmentUploadService).deleteAttachment("att-1");
    }

    @Test
    void appendItemsKeepsFilesAlreadyCommittedToSpec() throws Exception {
        var item = new ShareLink.Item();
        item.setId("item0002");
        item.setPath("keep.txt");
        var file = fileStorage.itemFile("share0009", "item0002");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "committed");

        var link = sampleLink("share0009");
        when(client.fetch(ShareLink.class, "share0009"))
            .thenAnswer(invocation -> Mono.just(link));
        when(client.update(any(ShareLink.class)))
            .thenThrow(new FakeOptimisticLockException("simulated conflict"));

        var error = assertThrows(RuntimeException.class,
            () -> service.appendItems("share0009", List.of(item)).block());
        assertTrue(error.getClass().getSimpleName().contains("RetryExhausted"));
        assertTrue(Files.exists(file));
    }

    @Test
    void appendItemsDeletesFilesNeverCommittedToSpec() throws Exception {
        var item = new ShareLink.Item();
        item.setId("item0003");
        item.setPath("orphan.txt");
        var file = fileStorage.itemFile("share0010", "item0003");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "orphan");

        when(client.fetch(ShareLink.class, "share0010"))
            .thenAnswer(invocation -> Mono.just(sampleLink("share0010")));
        when(client.update(any(ShareLink.class)))
            .thenThrow(new FakeOptimisticLockException("simulated conflict"));

        var error = assertThrows(RuntimeException.class,
            () -> service.appendItems("share0010", List.of(item)).block());
        assertTrue(error.getClass().getSimpleName().contains("RetryExhausted"));
        assertFalse(Files.exists(file));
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

    static class FakeOptimisticLockException extends RuntimeException {

        FakeOptimisticLockException(String message) {
            super(message);
        }
    }
}
