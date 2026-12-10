package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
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
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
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
    void rebuildDoesNotClearDuringScan() {
        var uploadSink = Sinks.many().unicast().<Attachment>onBackpressureBuffer();
        when(client.listAll(eq(Attachment.class), any(), any()))
            .thenReturn(uploadSink.asFlux());
        when(client.listAll(eq(ShareLink.class), any(), any()))
            .thenReturn(Flux.empty());
        registry.protect("old", "upload/old.png", ShareLink.SourceType.UPLOADED, "s1");

        indexer.rebuild().subscribeOn(Schedulers.boundedElastic()).subscribe();

        // 扫描未完成时旧索引仍生效
        assertTrue(registry.isProtected("upload/old.png"));

        var uploaded = attachment("att-new",
            Map.of(ShareManagerConstants.LABEL_SHARE_ATTACHMENT, "s2"),
            Map.of(Constant.LOCAL_REL_PATH_ANNO_KEY, "upload/new.png"));
        uploadSink.tryEmitNext(uploaded);
        uploadSink.tryEmitComplete();

        awaitTrue(() -> registry.isProtected("upload/new.png"));
        assertFalse(registry.isProtected("upload/old.png"));
    }

    @Test
    void rebuildFailureKeepsOldIndexAndAllowsRetry() {
        registry.protect("old", "upload/old.png", ShareLink.SourceType.UPLOADED, "s1");
        when(client.listAll(eq(Attachment.class), any(), any()))
            .thenReturn(Flux.error(new RuntimeException("boom")));

        assertThrows(RuntimeException.class, () -> indexer.rebuild().block());

        assertTrue(registry.isProtected("upload/old.png"));
        var retry = registry.beginRebuild();
        assertNotNull(retry);
        registry.abortRebuild();
    }

    @Test
    void concurrentRebuildIsSkipped() {
        registry.protect("att", "upload/x.png", ShareLink.SourceType.UPLOADED, "s1");
        var builder = registry.beginRebuild();
        assertNotNull(builder);

        assertNull(indexer.rebuild().block());
        verifyNoInteractions(client);

        registry.abortRebuild();
        assertTrue(registry.isProtected("upload/x.png"));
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

    private static void awaitTrue(java.util.function.BooleanSupplier condition) {
        var deadline = System.nanoTime() + java.time.Duration.ofSeconds(3).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("条件未在期限内成立");
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("等待被中断", e);
            }
        }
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
