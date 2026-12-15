package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.MediaType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.endpoint.SimpleFilePart;
import run.halo.app.extension.Metadata;

class ShareZipServiceTest {

    @TempDir
    Path tempDir;

    private AttachmentUploadService uploadService;

    private final AtomicInteger counter = new AtomicInteger();

    @BeforeEach
    void setUp() {
        uploadService = mock(AttachmentUploadService.class);
    }

    @Test
    void uploadZipUploadsEntriesWithDedup() throws IOException {
        var zip = zip(StandardCharsets.UTF_8, new String[] {"文档/a.txt", "文档//a.txt", "b.md"});
        when(uploadService.upload(anyString(), anyString(), anyString(), any(Flux.class),
            any())).thenAnswer(invocation -> {
                Flux<DataBuffer> content = invocation.getArgument(3);
                return content.then(Mono.just(attachment("att-" + counter.getAndIncrement())));
            });

        var service = service();
        var items = service.uploadZip("share001", "标题", filePart(zip)).block();

        assertNotNull(items);
        assertEquals(3, items.size());
        assertEquals("文档/a.txt", items.get(0).getPath());
        assertTrue(items.get(1).getPath().matches("文档/a-[a-z2-9]{8}\\.txt"),
            items.get(1).getPath());
        assertEquals("b.md", items.get(2).getPath());
        assertEquals("att-0", items.get(0).getAttachmentName());
        assertEquals(1L, items.get(0).getSize());
    }

    @Test
    void uploadZipParsesGbkEntryNames() throws IOException {
        var zip = zip(Charset.forName("GBK"), new String[] {"中文 文件.txt"});
        when(uploadService.upload(anyString(), anyString(), anyString(), any(Flux.class),
            any())).thenReturn(Mono.just(attachment("att-gbk")));

        var service = service();
        var items = service.uploadZip("share001", "标题", filePart(zip)).block();

        assertNotNull(items);
        assertEquals(1, items.size());
        assertEquals("中文 文件.txt", items.get(0).getPath());
    }

    @Test
    void uploadZipCleansUpUploadedEntriesOnCancel() throws IOException {
        var zip = zip(StandardCharsets.UTF_8, new String[] {"a.txt", "b.txt"});
        var calls = new AtomicInteger();
        when(uploadService.upload(anyString(), anyString(), anyString(), any(Flux.class),
            any())).thenAnswer(invocation -> calls.getAndIncrement() == 0
                ? Mono.just(attachment("att-1")) : Mono.never());
        when(uploadService.cleanup(anyList())).thenReturn(Mono.empty());

        var service = service();
        var disposable = service.uploadZip("share001", "标题", filePart(zip)).subscribe();

        verify(uploadService, timeout(3000).times(2)).upload(anyString(), anyString(),
            anyString(), any(Flux.class), any());
        disposable.dispose();

        // 覆盖：取消后立即清理与 500ms 延迟清理各执行一次。
        // 未覆盖：延迟清理捕获到立即快照之后新增的附件——需要注入 Scheduler
        // 用虚拟时间控制，本次不为测试改生产代码。
        verify(uploadService, timeout(3000).times(2)).cleanup(anyList());
    }

    @Test
    void uploadZipRejectsWhenEntryExceedsLimit() throws IOException {
        var zip = zip(StandardCharsets.UTF_8, null, "big.bin", new byte[100]);
        when(uploadService.upload(anyString(), anyString(), anyString(), any(Flux.class),
            any())).thenAnswer(invocation -> {
                Flux<DataBuffer> content = invocation.getArgument(3);
                return content.then(Mono.just(attachment("att-big")));
            });
        when(uploadService.cleanup(any())).thenReturn(Mono.empty());

        var service = new ShareZipService(uploadService, tempDir, 10_000_000,
            10, 10_000, 100);

        var error = assertThrows(ResponseStatusException.class,
            () -> service.uploadZip("share001", "标题", filePart(zip)).block());
        assertEquals(400, error.getStatusCode().value());
        verify(uploadService).cleanup(any());
    }

    @Test
    void uploadZipRejectsTooManyEntries() throws IOException {
        var zip = zip(StandardCharsets.UTF_8, new String[] {"a", "b"});
        var service = new ShareZipService(uploadService, tempDir, 10_000_000,
            1_000, 10_000, 1);

        var error = assertThrows(ResponseStatusException.class,
            () -> service.uploadZip("share001", "标题", filePart(zip)).block());
        assertEquals(400, error.getStatusCode().value());
        verify(uploadService, never()).upload(anyString(), any(), anyString(),
            any(Flux.class), any());
    }

    @Test
    void uploadZipRejectsWhenTotalUncompressedExceedsLimit() throws IOException {
        var out = new ByteArrayOutputStream();
        try (var zipOut = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
            zipOut.putNextEntry(new ZipEntry("a.bin"));
            zipOut.write(new byte[60]);
            zipOut.closeEntry();
            zipOut.putNextEntry(new ZipEntry("b.bin"));
            zipOut.write(new byte[60]);
            zipOut.closeEntry();
        }
        when(uploadService.upload(anyString(), anyString(), anyString(), any(Flux.class),
            any())).thenAnswer(invocation -> {
                Flux<DataBuffer> content = invocation.getArgument(3);
                return content.then(Mono.just(attachment("att-a")));
            });
        when(uploadService.cleanup(anyList())).thenReturn(Mono.empty());

        var service = new ShareZipService(uploadService, tempDir, 10_000_000,
            1_000, 100, 100);

        var error = assertThrows(ResponseStatusException.class,
            () -> service.uploadZip("share001", "标题", filePart(out.toByteArray()))
                .block());
        assertEquals(400, error.getStatusCode().value());
        verify(uploadService).upload(anyString(), anyString(), eq("a.bin"),
            any(Flux.class), any());
        verify(uploadService).cleanup(anyList());
    }

    private ShareZipService service() {
        return new ShareZipService(uploadService, tempDir, 10_000_000,
            1_000_000, 10_000_000, 100);
    }

    @Test
    void uploadZipRejectsCorruptArchive() {
        var service = service();
        var error = assertThrows(ResponseStatusException.class,
            () -> service.uploadZip("share001", "标题",
                filePart("not a zip".getBytes(StandardCharsets.UTF_8))).block());

        assertEquals(400, error.getStatusCode().value());
        verify(uploadService, never()).upload(anyString(), anyString(), anyString(),
            any(Flux.class), any());
    }

    @Test
    void cleanupKeepsRecentTempsAndDeletesStale() throws IOException {
        Files.createDirectories(tempDir);
        var recentZip = Files.createFile(tempDir.resolve("zip-recent.zip"));
        var staleZip = Files.createFile(tempDir.resolve("zip-stale.zip"));
        var recentEntry = Files.createFile(tempDir.resolve("entry-recent.tmp"));
        var staleEntry = Files.createFile(tempDir.resolve("entry-stale.tmp"));
        var now = Instant.now();
        Files.setLastModifiedTime(recentZip,
            FileTime.from(now.minus(Duration.ofHours(2))));
        Files.setLastModifiedTime(staleZip,
            FileTime.from(now.minus(Duration.ofHours(25))));
        Files.setLastModifiedTime(recentEntry,
            FileTime.from(now.minus(Duration.ofHours(2))));
        Files.setLastModifiedTime(staleEntry,
            FileTime.from(now.minus(Duration.ofHours(25))));

        service().cleanupStaleTempFiles().block();

        assertTrue(Files.exists(recentZip));
        assertFalse(Files.exists(staleZip));
        assertTrue(Files.exists(recentEntry));
        assertFalse(Files.exists(staleEntry));
    }

    @Test
    void uploadZipRejectsOversizedArchive() throws IOException {
        var zip = zip(StandardCharsets.UTF_8, new String[] {"a.txt"});
        var service = new ShareZipService(uploadService, tempDir, 10,
            1_000_000, 10_000_000, 100);

        assertThrows(ResponseStatusException.class,
            () -> service.uploadZip("share001", "标题", filePart(zip)).block());
        verify(uploadService, never()).upload(anyString(), any(), anyString(),
            any(Flux.class), any());
    }

    private static byte[] zip(Charset charset, String[] names) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out, charset)) {
            for (var name : names) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write('x');
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static byte[] zip(Charset charset, String[] ignored, String name, byte[] data)
        throws IOException {
        var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out, charset)) {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(data);
            zip.closeEntry();
        }
        return out.toByteArray();
    }

    private static org.springframework.http.codec.multipart.FilePart filePart(byte[] bytes) {
        var buffer = DefaultDataBufferFactory.sharedInstance.wrap(bytes);
        return new SimpleFilePart("upload.zip", Flux.just(buffer),
            MediaType.APPLICATION_OCTET_STREAM);
    }

    private static Attachment attachment(String name) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName(name);
        attachment.setMetadata(metadata);
        attachment.setSpec(new Attachment.AttachmentSpec());
        attachment.getSpec().setPolicyName("default-policy");
        attachment.getSpec().setMediaType("text/plain");
        return attachment;
    }
}
