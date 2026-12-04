package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.util.FileNames;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.plugin.PluginsRootGetter;

/**
 * 分享文件存储：按 itemId 落盘，ZIP 解压（编码回退/zip bomb 防护）与打包（entry 去重）。
 */
@Slf4j
@Component
public class ShareFileStorage {

    private static final long MAX_ENTRY_SIZE = 2L * 1024 * 1024 * 1024;

    private static final long MAX_TOTAL_UNCOMPRESSED = 4L * 1024 * 1024 * 1024;

    private static final int MAX_ENTRIES = 10_000;

    private static final Charset GBK = Charset.forName("GBK");

    private final Path baseDir;

    public ShareFileStorage(PluginsRootGetter pluginsRootGetter) {
        this.baseDir = pluginsRootGetter.get().resolve(ShareManagerConstants.PLUGIN_NAME);
    }

    public Path shareDir(String shareName) {
        return baseDir.resolve("files").resolve(shareName);
    }

    public Path itemFile(String shareName, String itemId) {
        return shareDir(shareName).resolve(itemId);
    }

    public Path tempDir() {
        return baseDir.resolve("tmp");
    }

    public Mono<Path> saveItem(String shareName, String itemId, FilePart part) {
        var dest = itemFile(shareName, itemId);
        return Mono.fromCallable(() -> Files.createDirectories(dest.getParent()))
            .subscribeOn(Schedulers.boundedElastic())
            .then(org.springframework.core.io.buffer.DataBufferUtils.write(part.content(), dest))
            .onErrorResume(e -> deleteItemFile(shareName, itemId)
                .then(Mono.error(e)))
            .thenReturn(dest);
    }

    public Mono<List<ShareLink.Item>> extractZip(String shareName, FilePart zipPart) {
        var temp = tempDir().resolve("upload-" + UUID.randomUUID() + ".zip");
        return Mono.fromCallable(() -> Files.createDirectories(tempDir()))
            .subscribeOn(Schedulers.boundedElastic())
            .then(org.springframework.core.io.buffer.DataBufferUtils.write(zipPart.content(),
                temp))
            .then(Mono.fromCallable(() -> unzipBlocking(shareName, temp))
                .subscribeOn(Schedulers.boundedElastic()))
            .doFinally(signal -> deleteQuietly(temp));
    }

    public Mono<Path> createZip(String shareName, List<ShareLink.Item> items,
                                String zipFileName) {
        return Mono.fromCallable(() -> zipBlocking(shareName, items))
            .subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<Void> deleteItemFile(String shareName, String itemId) {
        return Mono.fromRunnable(() -> deleteQuietly(itemFile(shareName, itemId)))
            .subscribeOn(Schedulers.boundedElastic())
            .then();
    }

    public Mono<Void> deleteShareDir(String shareName) {
        return Mono.fromRunnable(() -> deleteRecursively(shareDir(shareName)))
            .subscribeOn(Schedulers.boundedElastic())
            .then();
    }

    public static String sanitizeRelPath(String raw) {
        if (raw == null) {
            return null;
        }
        var value = raw.replace('\\', '/');
        var segments = value.split("/");
        var normalized = new ArrayList<String>();
        for (var segment : segments) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment) || segment.length() > 255) {
                return null;
            }
            normalized.add(segment);
        }
        if (normalized.isEmpty()) {
            return null;
        }
        var result = String.join("/", normalized);
        return result.length() > 1000 ? null : result;
    }

    public static String mediaTypeFor(String fileName) {
        if (fileName == null) {
            return "application/octet-stream";
        }
        var dot = fileName.lastIndexOf('.');
        if (dot < 0) {
            return "application/octet-stream";
        }
        var ext = fileName.substring(dot + 1).toLowerCase();
        return switch (ext) {
            case "txt", "md", "log" -> "text/plain";
            case "html", "htm" -> "text/html";
            case "css" -> "text/css";
            case "js" -> "application/javascript";
            case "json" -> "application/json";
            case "xml" -> "application/xml";
            case "pdf" -> "application/pdf";
            case "zip" -> "application/zip";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "svg" -> "image/svg+xml";
            case "webp" -> "image/webp";
            case "mp3" -> "audio/mpeg";
            case "mp4" -> "video/mp4";
            case "doc" -> "application/msword";
            case "docx" ->
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xls" -> "application/vnd.ms-excel";
            case "xlsx" ->
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "ppt" -> "application/vnd.ms-powerpoint";
            case "pptx" ->
                "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            default -> "application/octet-stream";
        };
    }

    private List<ShareLink.Item> unzipBlocking(String shareName, Path zipPath) throws IOException {
        var items = new ArrayList<ShareLink.Item>();
        long totalBytes = 0;
        var createdFiles = new ArrayList<Path>();
        try (var zip = openZip(zipPath)) {
            if (zip.size() > MAX_ENTRIES) {
                throw new IOException("ZIP 条目数超过限制（最大 " + MAX_ENTRIES + "）");
            }
            var paths = new HashSet<String>();
            var enumeration = zip.entries();
            while (enumeration.hasMoreElements()) {
                var entry = enumeration.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                var path = sanitizeRelPath(entry.getName());
                if (path == null) {
                    log.warn("跳过非法 ZIP 条目: {}", entry.getName());
                    continue;
                }
                path = FileNames.uniquePath(path, paths);
                paths.add(path);
                var itemId = cn.foliagepeer.sharemanager.util.Ids.randomId(8);
                var dest = itemFile(shareName, itemId);
                Files.createDirectories(dest.getParent());
                createdFiles.add(dest);
                long copied = 0;
                try (var in = zip.getInputStream(entry);
                     var out = Files.newOutputStream(dest)) {
                    var buffer = new byte[64 * 1024];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        copied += read;
                        totalBytes += read;
                        if (copied > MAX_ENTRY_SIZE) {
                            throw new IOException("ZIP 内单文件超过大小限制: " + path);
                        }
                        if (totalBytes > MAX_TOTAL_UNCOMPRESSED) {
                            throw new IOException("ZIP 解压总大小超过限制");
                        }
                        out.write(buffer, 0, read);
                    }
                }
                var item = new ShareLink.Item();
                item.setId(itemId);
                item.setPath(path);
                item.setSize(copied);
                item.setMediaType(mediaTypeFor(path));
                item.setSourceType(ShareLink.SourceType.UPLOADED);
                items.add(item);
            }
        } catch (Exception e) {
            for (var file : createdFiles) {
                deleteQuietly(file);
            }
            throw e;
        }
        return items;
    }

    private Path zipBlocking(String shareName, List<ShareLink.Item> items) throws IOException {
        Files.createDirectories(tempDir());
        var zipPath = Files.createTempFile(tempDir(), "share-", ".zip");
        var names = new HashSet<String>();
        try (var zos = new ZipOutputStream(Files.newOutputStream(zipPath),
            StandardCharsets.UTF_8)) {
            for (var item : items) {
                var file = itemFile(shareName, item.getId());
                if (!Files.isRegularFile(file)) {
                    continue;
                }
                var entryName = FileNames.uniquePath(
                    item.getPath() == null ? item.getId() : item.getPath(), names);
                names.add(entryName);
                zos.putNextEntry(new ZipEntry(entryName));
                Files.copy(file, zos);
                zos.closeEntry();
            }
        } catch (Exception e) {
            deleteQuietly(zipPath);
            throw e;
        }
        return zipPath;
    }

    private static ZipFile openZip(Path path) throws IOException {
        try {
            return new ZipFile(path.toFile(), ZipFile.OPEN_READ, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException | ZipException e) {
            log.info("ZIP 文件名按 UTF-8 解析失败，回退 GBK: {}", path.getFileName());
            return new ZipFile(path.toFile(), ZipFile.OPEN_READ, GBK);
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

    private static void deleteRecursively(Path dir) {
        if (dir == null || Files.notExists(dir)) {
            return;
        }
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(ShareFileStorage::deleteQuietly);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
