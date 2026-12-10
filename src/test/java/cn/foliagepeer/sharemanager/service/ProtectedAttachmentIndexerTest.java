package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import cn.foliagepeer.sharemanager.model.ShareLink;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class ProtectedAttachmentIndexerTest {

    private ReactiveExtensionClient client;

    private ShareSettingsService settings;

    private ProtectedAttachmentRegistry registry;

    private ProtectedAttachmentIndexer indexer;

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        settings = mock(ShareSettingsService.class);
        registry = new ProtectedAttachmentRegistry(settings);
        indexer = new ProtectedAttachmentIndexer(client, registry);
    }

    @Test
    void rebuildIndexesUploadedAndImportedAttachments() {
        var uploaded = attachment("att-up",
            Map.of(ShareManagerConstants.LABEL_SHARE_ATTACHMENT, "shareA"),
            Map.of(Constant.LOCAL_REL_PATH_ANNO_KEY, "upload/up.png"));
        var imported = attachment("att-imported", null,
            Map.of(Constant.LOCAL_REL_PATH_ANNO_KEY, "upload/imported.png"));
        var link = share("shareB", List.of(importedItem("att-imported")));
        when(client.listAll(eq(Attachment.class), any(), any()))
            .thenReturn(Flux.just(uploaded));
        when(client.listAll(eq(ShareLink.class), any(), any()))
            .thenReturn(Flux.just(link));
        when(client.fetch(Attachment.class, "att-imported"))
            .thenReturn(Mono.just(imported));

        var count = indexer.rebuild().block();

        assertNotNull(count);
        assertEquals(2L, count);
        assertTrue(registry.isProtected("upload/up.png"));
        when(settings.shouldProtectImportedAttachments()).thenReturn(true);
        assertTrue(registry.isProtected("upload/imported.png"));
    }

    @Test
    void rebuildClearsStaleEntries() {
        registry.protect("stale", "upload/stale.png",
            ShareLink.SourceType.UPLOADED, "shareA");
        when(client.listAll(eq(Attachment.class), any(), any()))
            .thenReturn(Flux.empty());
        when(client.listAll(eq(ShareLink.class), any(), any()))
            .thenReturn(Flux.empty());

        indexer.rebuild().block();

        assertEquals(0, registry.size());
        assertFalse(registry.isProtected("upload/stale.png"));
    }

    @Test
    void rebuildSkipsImportedAttachmentWithoutLocalAnnotation() {
        var remote = attachment("att-remote", null, null);
        var link = share("shareB", List.of(importedItem("att-remote")));
        when(client.listAll(eq(Attachment.class), any(), any()))
            .thenReturn(Flux.empty());
        when(client.listAll(eq(ShareLink.class), any(), any()))
            .thenReturn(Flux.just(link));
        when(client.fetch(Attachment.class, "att-remote")).thenReturn(Mono.just(remote));

        indexer.rebuild().block();

        assertEquals(0, registry.size());
    }

    private static ShareLink.Item importedItem(String attachmentName) {
        var item = new ShareLink.Item();
        item.setId("item-" + attachmentName);
        item.setPath("a.png");
        item.setAttachmentName(attachmentName);
        item.setSourceType(ShareLink.SourceType.ATTACHMENT);
        return item;
    }

    private static ShareLink share(String name, List<ShareLink.Item> items) {
        var link = new ShareLink();
        var metadata = new Metadata();
        metadata.setName(name);
        link.setMetadata(metadata);
        link.getSpec().setItems(new ArrayList<>(items));
        return link;
    }

    private static Attachment attachment(String name, Map<String, String> labels,
                                        Map<String, String> annotations) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName(name);
        if (labels != null) {
            metadata.setLabels(new HashMap<>(labels));
        }
        if (annotations != null) {
            metadata.setAnnotations(new HashMap<>(annotations));
        }
        attachment.setMetadata(metadata);
        attachment.setSpec(new Attachment.AttachmentSpec());
        return attachment;
    }
}
