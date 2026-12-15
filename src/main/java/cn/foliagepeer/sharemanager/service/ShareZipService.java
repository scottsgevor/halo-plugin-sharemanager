package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.util.FileNames;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.plugin.PluginsRootGetter;

/**
 * ZIP 上传：先落临时文件，再逐 entry 流式上传到附件库；保留 zip bomb 防护与 GBK 回退。
 */
@Slf4j
@Service
public class ShareZipService {

    private static final long DEFAULT_MAX_ZIP_SIZE = 2L * 1024 * 1024 * 1024;

    private static final long DEFAULT_MAX_ENTRY_SIZE = 2L * 1024 * 1024 * 1024;

    private static final long DEFAULT_MAX_TOTAL_UNCOMPRESSED = 4L * 1024 * 1024 * 1024;

    private static final int DEFAULT_MAX_ENTRIES = 10_000;

    private static final int BUFFER_SIZE = 64 * 1024;

    private static final Charset GBK = Charset.forName("GBK");

    private final AttachmentUploadService uploadService;

    private final Path tempDir;

    private final long maxZipSize;

    private final long maxEntrySize;

    private final long maxTotalUncompressed;

    private final int maxEntries;

    private volatile Disposable cleanupTask;

    @Autowired
    public ShareZipService(AttachmentUploadService uploadService,
                           PluginsRootGetter pluginsRootGetter) {
        this(uploadService,
            pluginsRootGetter.get().resolve("sharemanager").resolve("tmp"),
            DEFAULT_MAX_ZIP_SIZE, DEFAULT_MAX_ENTRY_SIZE, DEFAULT_MAX_TOTAL_UNCOMPRESSED,
            DEFAULT_MAX_ENTRIES);
    }

    ShareZipService(AttachmentUploadService uploadService, Path tempDir, long maxZipSize,
                    long maxEntrySize, long maxTotalUncompressed, int maxEntries) {
        this.uploadService = uploadService;
        this.tempDir = tempDir;
        this.maxZipSize = maxZipSize;
        this.maxEntrySize = maxEntrySize;
        this.maxTotalUncompressed = maxTotalUncompressed;
        this.maxEntries = maxEntries;
    }

    /**
     * 周期清理 ZIP 临时文件：启动时立即执行一次，此后每 6 小时一次，
     * 防止长时间运行的实例因崩溃遗留文件。
     */
    public void startCleanup() {
        if (cleanupTask != null && !cleanupTask.isDisposed()) {
            return;
        }
        // 磁盘 IO 不使用 parallel 调度器，避免阻塞 CPU 密集任务（如限速器清理）
        cleanupTask = Schedulers.boundedElastic().schedulePeriodically(
            () -> cleanupStaleTempFiles()
                .subscribe(null, e -> log.warn("清理 ZIP 临时文件失败", e)),
            0, 6, TimeUnit.HOURS);
    }

    public void stopCleanup() {
        var task = cleanupTask;
        if (task != null) {
            task.dispose();
            cleanupTask = null;
        }
    }

    public Mono<Void> cleanupStaleTempFiles() {
        return Mono.fromRunnable(() -> {
                if (Files.notExists(tempDir)) {
                    return;
                }
                // zip-* 与 entry-* 在上传/解压期间都在被写入，长时任务（客户端暂停、
                // 后台化、大文件慢速网络）可能跨越数小时；统一 24h，避免清理掉仍在
                // 写入的文件（Linux 下 unlink 后 openZip 按路径打开会 ENOENT，导致 500）。
                var threshold = Instant.now().minus(Duration.ofHours(24));
                try (var stream = Files.list(tempDir)) {
                    stream.filter(path -> {
                            try {
                                return Files.getLastModifiedTime(path).toInstant()
                                    .isBefore(threshold);
                            } catch (IOException e) {
                                return false;
                            }
                        })
                        .forEach(ShareZipService::deleteQuietly);
                } catch (IOException e) {
                    log.warn("清理 ZIP 临时目录失败: {}", tempDir, e);
                }
            })
            .subscribeOn(Schedulers.boundedElastic())
            .then();
    }

    public Mono<List<ShareLink.Item>> uploadZip(String shareName, String shareTitle,
                                                FilePart zipPart) {
        return Mono.defer(() -> {
            Path temp;
            try {
                Files.createDirectories(tempDir);
                temp = Files.createTempFile(tempDir, "zip-", ".zip");
            } catch (IOException e) {
                return Mono.error(e);
            }
            var received = new AtomicLong();
            var content = zipPart.content().doOnNext(buffer -> {
                if (received.addAndGet(buffer.readableByteCount()) > maxZipSize) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "ZIP 超过大小限制（最大 " + maxZipSize / 1024 / 1024 + "MB）");
                }
            });
            return DataBufferUtils.write(content, temp)
                .then(Mono.fromCallable(() -> openZip(temp))
                    .subscribeOn(Schedulers.boundedElastic()))
                .flatMap(zip -> uploadEntries(zip, shareName, shareTitle)
                    .doFinally(signal -> closeQuietly(zip)))
                // ZIP 损坏/超限属于用户输入错误，转为 400；其它 I/O 错误保持 500
                .onErrorMap(e -> e instanceof ZipException
                    ? new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "ZIP 解析失败或文件不是有效 ZIP")
                    : e instanceof ZipLimitException
                        ? new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage())
                        : e)
                .doFinally(signal -> deleteQuietly(temp));
        });
    }

    private Mono<List<ShareLink.Item>> uploadEntries(ZipFile zip, String shareName,
                                                     String shareTitle) {
        if (zip.size() > maxEntries) {
            return Mono.error(new ZipLimitException(
                "ZIP 条目数超过限制（最大 " + maxEntries + "）"));
        }
        var paths = new HashSet<String>();
        var totalBytes = new AtomicLong();
        var uploaded = new CopyOnWriteArrayList<Attachment>();
        var items = new ArrayList<ShareLink.Item>();
        return Mono.fromCallable(() -> Collections.list(zip.entries()))
            .subscribeOn(Schedulers.boundedElastic())
            .flatMapMany(Flux::fromIterable)
            .filter(entry -> !entry.isDirectory())
            .concatMap(entry -> {
                var sanitized = ShareFileStorage.sanitizeRelPath(entry.getName());
                if (sanitized == null) {
                    log.warn("跳过非法 ZIP 条目: {}", entry.getName());
                    return Mono.empty();
                }
                var path = FileNames.uniquePath(sanitized, paths);
                paths.add(path);
                return uploadEntry(zip, entry, shareName, shareTitle, path, totalBytes)
                    .doOnNext(attachment -> {
                        uploaded.add(attachment.attachment());
                        items.add(attachment.item());
                    })
                    .then();
            })
            .collectList()
            .onErrorResume(e -> uploadService.cleanup(new ArrayList<>(uploaded))
                .then(Mono.error(e)))
            .doOnCancel(() -> {
                // 取消与「刚完成上传」存在竞态：立即清理后延迟再取一次快照清理
                var snapshot = new ArrayList<>(uploaded);
                log.info("ZIP 解压已取消，执行清理: share={} attachments={}",
                    shareName, snapshot.size());
                uploadService.cleanup(snapshot)
                    .subscribe(null, e -> log.warn(
                        "ZIP 解压中断后清理已上传附件失败: {}", shareName, e));
                Schedulers.parallel().schedule(() ->
                    uploadService.cleanup(new ArrayList<>(uploaded))
                        .subscribe(null, e -> log.warn(
                            "ZIP 解压中断后延迟清理已上传附件失败: {}", shareName, e)),
                    500, TimeUnit.MILLISECONDS);
            })
            .thenReturn(items);
    }

    private Mono<UploadedEntry> uploadEntry(ZipFile zip, ZipEntry entry, String shareName,
                                            String shareTitle, String path,
                                            AtomicLong totalBytes) {
        // 先解到临时文件：附件策略校验可能二次订阅内容流，流式 ZipInputStream 不可重读
        return Mono.fromCallable(() -> extractEntry(zip, entry, totalBytes))
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(temp -> {
                var mediaType = MediaType.parseMediaType(
                    ShareFileStorage.mediaTypeFor(path));
                var content = DataBufferUtils.read(
                    new FileSystemResource(temp.path()),
                    DefaultDataBufferFactory.sharedInstance, BUFFER_SIZE);
                return uploadService.upload(shareName, shareTitle, path, content, mediaType)
                    .map(attachment -> new UploadedEntry(attachment,
                        AttachmentUploadService.toItem(attachment, path, temp.size())))
                    .doFinally(signal -> deleteQuietly(temp.path()));
            });
    }

    private TempEntry extractEntry(ZipFile zip, ZipEntry entry, AtomicLong totalBytes)
        throws IOException {
        var temp = Files.createTempFile(tempDir, "entry-", ".tmp");
        try (var in = new BoundedEntryInputStream(zip.getInputStream(entry),
                entry.getName(), totalBytes, maxEntrySize, maxTotalUncompressed);
             var out = Files.newOutputStream(temp)) {
            in.transferTo(out);
        } catch (Exception e) {
            deleteQuietly(temp);
            throw e;
        }
        return new TempEntry(temp, Files.size(temp));
    }

    private static ZipFile openZip(Path path) throws IOException {
        try {
            return new ZipFile(path.toFile(), ZipFile.OPEN_READ, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException | ZipException e) {
            log.info("ZIP 文件名按 UTF-8 解析失败，回退 GBK: {}", path.getFileName());
            return new ZipFile(path.toFile(), ZipFile.OPEN_READ, GBK);
        }
    }

    private static void closeQuietly(ZipFile zip) {
        try {
            zip.close();
        } catch (IOException ignored) {
            // ignore
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            if (path != null) {
                Files.deleteIfExists(path);
            }
        } catch (IOException ignored) {
            // ignore
        }
    }

    private record UploadedEntry(Attachment attachment, ShareLink.Item item) {
    }

    private record TempEntry(Path path, long size) {
    }

    /** ZIP 条目数/单文件/累计解压大小超过限制的用户输入错误，由 uploadZip 统一映射为 400。 */
    private static final class ZipLimitException extends IOException {

        ZipLimitException(String message) {
            super(message);
        }
    }

    /**
     * 单 entry 与累计解压大小上限。
     */
    private static final class BoundedEntryInputStream extends FilterInputStream {

        private final String entryName;

        private final AtomicLong totalBytes;

        private final long maxEntrySize;

        private final long maxTotalUncompressed;

        private long entryBytes;

        private BoundedEntryInputStream(InputStream in, String entryName,
                                        AtomicLong totalBytes, long maxEntrySize,
                                        long maxTotalUncompressed) {
            super(in);
            this.entryName = entryName;
            this.totalBytes = totalBytes;
            this.maxEntrySize = maxEntrySize;
            this.maxTotalUncompressed = maxTotalUncompressed;
        }

        @Override
        public int read() throws IOException {
            var value = super.read();
            if (value != -1) {
                account(1);
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            var read = super.read(buffer, offset, length);
            if (read > 0) {
                account(read);
            }
            return read;
        }

        private void account(long bytes) throws IOException {
            entryBytes += bytes;
            if (entryBytes > maxEntrySize) {
                throw new ZipLimitException("ZIP 内单文件超过大小限制: " + entryName);
            }
            if (totalBytes.addAndGet(bytes) > maxTotalUncompressed) {
                throw new ZipLimitException("ZIP 解压总大小超过限制");
            }
        }
    }
}
