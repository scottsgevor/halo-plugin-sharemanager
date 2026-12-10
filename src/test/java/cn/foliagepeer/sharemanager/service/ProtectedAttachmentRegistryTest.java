package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cn.foliagepeer.sharemanager.model.ShareLink;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
    void protectsFromAttachmentAnnotationAndClearsAll() {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName("att-1");
        metadata.setAnnotations(Map.of(Constant.LOCAL_REL_PATH_ANNO_KEY,
            "upload/期末试卷.pdf"));
        attachment.setMetadata(metadata);

        registry.protect(attachment, ShareLink.SourceType.UPLOADED, "share1");
        assertTrue(registry.isProtected("upload/期末试卷.pdf"));

        registry.unprotectAll("att-1");
        assertFalse(registry.isProtected("upload/期末试卷.pdf"));

        registry.protect(attachment, ShareLink.SourceType.UPLOADED, "share1");
        registry.clear();
        assertEquals(0, registry.size());
    }
}
