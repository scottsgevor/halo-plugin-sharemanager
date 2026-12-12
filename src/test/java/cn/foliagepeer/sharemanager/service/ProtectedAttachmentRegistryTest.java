package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cn.foliagepeer.sharemanager.model.ShareLink;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.extension.Metadata;

class ProtectedAttachmentRegistryTest {

    private ShareSettingsService settings;

    private ProtectedAttachmentRegistry registry;

    @BeforeEach
    void setUp() {
        settings = mock(ShareSettingsService.class);
        registry = new ProtectedAttachmentRegistry(settings);
        // 快照就绪后 isProtected 才按索引判定（就绪前 fail-closed）
        registry.commitSnapshot(registry.beginRebuild());
    }

    @Test
    void isReadyReflectsCommitState() {
        var fresh = new ProtectedAttachmentRegistry(settings);
        assertFalse(fresh.isReady());

        fresh.commitSnapshot(fresh.beginRebuild());
        assertTrue(fresh.isReady());

        fresh.clear();
        assertTrue(fresh.isReady());
    }

    @Test
    void notReadyFailsClosed() {
        var fresh = new ProtectedAttachmentRegistry(settings);

        assertTrue(fresh.isProtected("upload/anything.png"));

        fresh.commitSnapshot(fresh.beginRebuild());
        assertFalse(fresh.isProtected("upload/anything.png"));
    }

    @Test
    void notReadyBeyondWindowFailsOpen() {
        var fresh = new ProtectedAttachmentRegistry(settings);
        fresh.markStarted(Instant.now().minusSeconds(31));

        assertFalse(fresh.isProtected("upload/anything.png"));
    }

    @Test
    void failOpenWarnsOnlyOnce() {
        var fresh = new ProtectedAttachmentRegistry(settings);
        fresh.markStarted(Instant.now().minusSeconds(31));

        assertFalse(fresh.isProtected("upload/a.png"));
        assertFalse(fresh.isProtected("upload/b.png"));

        var warned = (AtomicBoolean) ReflectionTestUtils.getField(fresh, "failOpenWarned");
        assertEquals(Boolean.TRUE, warned.get());
    }

    @Test
    void commitSnapshotResetsWarnFlag() {
        var fresh = new ProtectedAttachmentRegistry(settings);
        fresh.markStarted(Instant.now().minusSeconds(31));
        assertFalse(fresh.isProtected("upload/a.png"));

        fresh.commitSnapshot(fresh.beginRebuild());

        var warned = (AtomicBoolean) ReflectionTestUtils.getField(fresh, "failOpenWarned");
        assertEquals(Boolean.FALSE, warned.get());
        assertFalse(fresh.isProtected("upload/unknown.png"));
    }

    @Test
    void clearKeepsReadyState() {
        registry.protect("att-1", "upload/a.png", ShareLink.SourceType.UPLOADED, "s1");

        registry.clear();

        // ready 保持为 true：空快照应放行，而不是回到 fail-closed
        assertFalse(registry.isProtected("upload/a.png"));
        assertEquals(0, registry.size());
    }

    @Test
    void normalizesEncodedChinesePath() {
        assertEquals("upload/期末试卷.pdf", ProtectedAttachmentRegistry.normalizeUploadPath(
            "/upload/%E6%9C%9F%E6%9C%AB%E8%AF%95%E5%8D%B7.pdf"));
        assertEquals("upload/期末试卷.pdf", ProtectedAttachmentRegistry.normalizeUploadPath(
            "/upload/期末试卷.pdf"));
    }

    @Test
    void decodesPercentInFilenameOnce() {
        assertEquals("upload/50%off.pdf",
            ProtectedAttachmentRegistry.normalizeUploadPath("/upload/50%25off.pdf"));
    }

    @Test
    void normalizesEncodedUploadPrefix() {
        assertEquals("upload/a.png", ProtectedAttachmentRegistry.normalizeUploadPath(
            "/%75pload/a.png"));
        assertEquals("upload/a.png", ProtectedAttachmentRegistry.normalizeUploadPath(
            "/uploa%64/a.png"));
        assertEquals("upload/a.png", ProtectedAttachmentRegistry.normalizeUploadPath(
            "/%75%70%6c%6f%61%64/a.png"));
    }

    @Test
    void rejectsDoubleSlashUploadPath() {
        assertNull(ProtectedAttachmentRegistry.normalizeUploadPath("//upload/x"));
    }

    @Test
    void doubleEncodedDotDotDecodesOnlyOnce() {
        assertEquals("upload/%2e%2e/x",
            ProtectedAttachmentRegistry.normalizeUploadPath("/upload/%252e%252e/x"));
    }

    @Test
    void rejectsAbnormalPathsButKeepsNormalDots() {
        for (var path : List.of(
            "/upload/a%2fb.png",
            "/upload/a%5Cb.png",
            "/upload/a%00b.png",
            "/upload/a;b.png",
            "/upload/..%2fetc/passwd",
            "/upload/%2e%2e/secret",
            "/upload/%zz.png",
            "/upload//a.png",
            "/upload/./a.png",
            "/upload/../a.png")) {
            assertNull(ProtectedAttachmentRegistry.normalizeUploadPath(path), path);
        }
        assertEquals("upload/a..b.png",
            ProtectedAttachmentRegistry.normalizeUploadPath("/upload/a..b.png"));
    }

    @Test
    void normalizeRejectsMatrixParameter() {
        assertNull(ProtectedAttachmentRegistry.normalizeUploadPath("/upload/a;b.png"));
    }

    @Test
    void normalizeRejectsDoubleSlash() {
        assertNull(ProtectedAttachmentRegistry.normalizeUploadPath("/upload//a.png"));
    }

    @Test
    void normalizeRejectsEncodedDotDot() {
        assertNull(ProtectedAttachmentRegistry.normalizeUploadPath("/upload/%2e%2e/x"));
    }

    @Test
    void uploadedAttachmentsAreAlwaysProtected() {
        registry.protect("att-1", "upload/u.png", ShareLink.SourceType.UPLOADED, "share1");

        assertTrue(registry.isProtected("upload/u.png"));
    }

    @Test
    void importedAttachmentsFollowLiveSwitch() {
        registry.protect("att-1", "upload/a.png", ShareLink.SourceType.ATTACHMENT, "share1");

        when(settings.shouldProtectImportedAttachments()).thenReturn(false);
        assertFalse(registry.isProtected("upload/a.png"));

        when(settings.shouldProtectImportedAttachments()).thenReturn(true);
        assertTrue(registry.isProtected("upload/a.png"));
    }

    @Test
    void refcountsSharedAttachmentUntilLastReferenceRemoved() {
        when(settings.shouldProtectImportedAttachments()).thenReturn(true);
        registry.protect("att-1", "upload/a.png", ShareLink.SourceType.ATTACHMENT, "share1");
        registry.protect("att-1", "upload/a.png", ShareLink.SourceType.ATTACHMENT, "share2");

        registry.unprotect("att-1", "share1");
        assertTrue(registry.isProtected("upload/a.png"));

        registry.unprotect("att-1", "share2");
        assertFalse(registry.isProtected("upload/a.png"));
        assertEquals(0, registry.size());
    }

    @Test
    void unprotectShareRemovesOnlyThatShare() {
        when(settings.shouldProtectImportedAttachments()).thenReturn(true);
        registry.protect("att-1", "upload/a.png", ShareLink.SourceType.ATTACHMENT, "share1");
        registry.protect("att-1", "upload/a.png", ShareLink.SourceType.ATTACHMENT, "share2");
        registry.protect("att-2", "upload/b.png", ShareLink.SourceType.UPLOADED, "share1");

        registry.unprotectShare("share1");

        assertTrue(registry.isProtected("upload/a.png"));
        assertFalse(registry.isProtected("upload/b.png"));
    }

    @Test
    void commitSnapshotReplacesAtomically() {
        registry.protect("old", "upload/old.png", ShareLink.SourceType.UPLOADED, "s1");
        var builder = registry.beginRebuild();
        builder.protect("new", "upload/new.png", ShareLink.SourceType.UPLOADED, "s2");

        registry.commitSnapshot(builder);

        assertFalse(registry.isProtected("upload/old.png"));
        assertTrue(registry.isProtected("upload/new.png"));
        assertEquals(1, registry.size());
    }

    @Test
    void commitSnapshotReplaysMutationsDuringRebuild() {
        var builder = registry.beginRebuild();
        registry.protect("live", "upload/live.png", ShareLink.SourceType.UPLOADED, "s1");

        registry.commitSnapshot(builder);

        assertTrue(registry.isProtected("upload/live.png"));
    }

    @Test
    void commitSnapshotReplaysUnprotectDuringRebuild() {
        registry.protect("att-1", "upload/a.png", ShareLink.SourceType.UPLOADED, "s1");
        var builder = registry.beginRebuild();
        builder.protect("att-1", "upload/a.png", ShareLink.SourceType.UPLOADED, "s1");

        registry.unprotect("att-1", "s1");
        registry.commitSnapshot(builder);

        assertFalse(registry.isProtected("upload/a.png"));
    }

    @Test
    void abortRebuildKeepsOldIndex() {
        registry.protect("att-1", "upload/a.png", ShareLink.SourceType.UPLOADED, "s1");
        registry.beginRebuild();

        registry.abortRebuild();

        assertTrue(registry.isProtected("upload/a.png"));
    }

    @Test
    void protectDuringRebuildAppliedTwiceIsIdempotent() {
        when(settings.shouldProtectImportedAttachments()).thenReturn(true);
        var builder = registry.beginRebuild();
        registry.protect("att-1", "upload/a.png", ShareLink.SourceType.ATTACHMENT, "s1");
        registry.protect("att-1", "upload/a.png", ShareLink.SourceType.ATTACHMENT, "s1");

        registry.commitSnapshot(builder);

        assertTrue(registry.isProtected("upload/a.png"));
        registry.unprotect("att-1", "s1");
        assertFalse(registry.isProtected("upload/a.png"));
    }

    @Test
    void protectsFromAttachmentAnnotationAndClearsAll() {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName("att-1");
        metadata.setAnnotations(Map.of(Constant.LOCAL_REL_PATH_ANNO_KEY,
            "upload/期末试卷.pdf"));
        attachment.setMetadata(metadata);

        registry.protect(attachment, ShareLink.SourceType.UPLOADED, "share1");
        assertTrue(registry.isProtected("upload/期末试卷.pdf"));

        registry.unprotect("att-1", "share1");
        assertFalse(registry.isProtected("upload/期末试卷.pdf"));

        registry.protect(attachment, ShareLink.SourceType.UPLOADED, "share1");
        registry.clear();
        assertEquals(0, registry.size());
    }

    @Test
    void protectKeepsFirstAttachmentNameOnPathConflict() {
        registry.protect("att-A", "upload/a.png", ShareLink.SourceType.UPLOADED, "s1");
        registry.protect("att-B", "upload/a.png", ShareLink.SourceType.UPLOADED, "s2");

        var entry = registry.entry("upload/a.png");

        assertNotNull(entry);
        assertEquals("att-A", entry.attachmentName());
        assertEquals(Set.of("s1", "s2"), entry.shareNames());
    }

    @Test
    void unprotectSecondAttachmentOnSharedPathIsSafe() {
        registry.protect("att-A", "upload/a.png", ShareLink.SourceType.UPLOADED, "s1");
        registry.protect("att-B", "upload/a.png", ShareLink.SourceType.UPLOADED, "s2");

        registry.unprotect("att-B", "s2");

        var entry = registry.entry("upload/a.png");
        assertNotNull(entry);
        assertEquals("att-A", entry.attachmentName());
        assertTrue(registry.isProtected("upload/a.png"));

        registry.unprotect("att-A", "s1");
        assertFalse(registry.isProtected("upload/a.png"));
    }
}
