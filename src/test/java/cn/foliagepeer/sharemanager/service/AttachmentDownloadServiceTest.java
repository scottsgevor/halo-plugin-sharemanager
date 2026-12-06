package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cn.foliagepeer.sharemanager.model.ShareLink;
import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class AttachmentDownloadServiceTest {

    private ReactiveExtensionClient client;

    private AttachmentService attachmentService;

    private AttachmentDownloadService service;

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        attachmentService = mock(AttachmentService.class);
        service = new AttachmentDownloadService(client, attachmentService);
    }

    @Test
    void resolvePrefersSharedUrl() {
        var attachment = attachment("att-1");
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));
        when(attachmentService.getSharedURL(eq(attachment), any(Duration.class)))
            .thenReturn(Mono.just(URI.create("https://s3.example/presigned")));

        var uri = service.resolve(item("att-1")).block();

        assertEquals(URI.create("https://s3.example/presigned"), uri);
    }

    @Test
    void resolveFallsBackToPermalink() {
        var attachment = attachment("att-2");
        when(client.fetch(Attachment.class, "att-2")).thenReturn(Mono.just(attachment));
        when(attachmentService.getSharedURL(eq(attachment), any(Duration.class)))
            .thenReturn(Mono.empty());
        when(attachmentService.getPermalink(attachment))
            .thenReturn(Mono.just(URI.create("/upload/share-1/att-2")));

        var uri = service.resolve(item("att-2")).block();

        assertEquals(URI.create("/upload/share-1/att-2"), uri);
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

    private static ShareLink.Item item(String attachmentName) {
        var item = new ShareLink.Item();
        item.setId("item1");
        item.setPath("a.txt");
        item.setAttachmentName(attachmentName);
        return item;
    }

    private static Attachment attachment(String name) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName(name);
        attachment.setMetadata(metadata);
        attachment.setSpec(new Attachment.AttachmentSpec());
        attachment.getSpec().setPolicyName("default-policy");
        attachment.getSpec().setGroupName("share-1");
        return attachment;
    }
}
