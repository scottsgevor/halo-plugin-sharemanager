package cn.foliagepeer.sharemanager.endpoint;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.service.AttachmentUploadService;
import cn.foliagepeer.sharemanager.service.ShareLinkService;
import cn.foliagepeer.sharemanager.service.ShareSettingsService;
import cn.foliagepeer.sharemanager.service.ShareStatsService;
import cn.foliagepeer.sharemanager.service.ShareZipService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.http.codec.multipart.Part;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class ShareConsoleEndpointTest {

    private ShareLinkService shareLinkService;

    private AttachmentUploadService attachmentUploadService;

    private ShareConsoleEndpoint endpoint;

    @BeforeEach
    void setUp() {
        shareLinkService = mock(ShareLinkService.class);
        attachmentUploadService = mock(AttachmentUploadService.class);
        endpoint = new ShareConsoleEndpoint(
            shareLinkService,
            mock(ShareStatsService.class),
            attachmentUploadService,
            mock(ShareZipService.class),
            mock(ShareSettingsService.class),
            mock(ReactiveExtensionClient.class));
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

        var response = (Mono<ServerResponse>) ReflectionTestUtils.invokeMethod(
            endpoint, "uploadItems", request);

        assertThrows(RuntimeException.class, response::block);
        // appendItems 内部负责精确清理；endpoint 不得再无条件删除已上传附件
        verify(attachmentUploadService, never()).cleanup(anyList());
        verify(attachmentUploadService, never()).deleteAttachment(anyString());
    }
}
