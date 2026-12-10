package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.model.ShareLink;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.util.UriUtils;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;

/**
 * 受保护附件索引：归一化相对路径 → 引用计数条目。
 *
 * <p>热路径只做内存 Map 查找与设置缓存读取，零 I/O；索引覆盖 UPLOADED 与 ATTACHMENT
 * 两类来源，是否拦截在 {@link #isProtected(String)} 中按设置实时判定。
 */
@Component
@RequiredArgsConstructor
public class ProtectedAttachmentRegistry {

    private static final String UPLOAD_PREFIX = "/upload/";

    private final ShareSettingsService shareSettingsService;

    /** 归一化相对路径（如 upload/期末试卷.pdf）→ 受保护条目。 */
    private final Map<String, ProtectedEntry> byPath = new ConcurrentHashMap<>();

    /** attachmentName → 归一化相对路径（删除/保留时反查）。 */
    private final Map<String, String> pathByAttachmentName = new ConcurrentHashMap<>();

    public record ProtectedEntry(String attachmentName, ShareLink.SourceType sourceType,
                                 Set<String> shareNames) {
    }

    public void protect(String attachmentName, String relativePath,
                        ShareLink.SourceType sourceType, String shareName) {
        if (!StringUtils.hasText(attachmentName) || !StringUtils.hasText(shareName)
            || sourceType == null) {
            return;
        }
        var key = normalizeRelativePath(relativePath);
        if (key == null) {
            return;
        }
        byPath.compute(key, (path, existing) -> {
            var shares = existing == null
                ? new HashSet<String>() : new HashSet<>(existing.shareNames());
            shares.add(shareName);
            var type = existing == null ? sourceType : existing.sourceType();
            return new ProtectedEntry(attachmentName, type, Set.copyOf(shares));
        });
        pathByAttachmentName.put(attachmentName, key);
    }

    public void protect(Attachment attachment, ShareLink.SourceType sourceType,
                        String shareName) {
        if (attachment == null || attachment.getMetadata() == null) {
            return;
        }
        var annotations = attachment.getMetadata().getAnnotations();
        var relativePath = annotations == null ? null
            : annotations.get(Constant.LOCAL_REL_PATH_ANNO_KEY);
        protect(attachment.getMetadata().getName(), relativePath, sourceType, shareName);
    }

    public void unprotect(String attachmentName, String shareName) {
        var path = attachmentName == null ? null : pathByAttachmentName.get(attachmentName);
        if (path == null) {
            return;
        }
        byPath.computeIfPresent(path, (key, entry) -> {
            var shares = new HashSet<>(entry.shareNames());
            shares.remove(shareName);
            if (shares.isEmpty()) {
                pathByAttachmentName.remove(entry.attachmentName(), key);
                return null;
            }
            return new ProtectedEntry(entry.attachmentName(), entry.sourceType(),
                Set.copyOf(shares));
        });
    }

    public void unprotectShare(String shareName) {
        if (!StringUtils.hasText(shareName)) {
            return;
        }
        for (var path : new ArrayList<>(byPath.keySet())) {
            byPath.computeIfPresent(path, (key, entry) -> {
                if (!entry.shareNames().contains(shareName)) {
                    return entry;
                }
                var shares = new HashSet<>(entry.shareNames());
                shares.remove(shareName);
                if (shares.isEmpty()) {
                    pathByAttachmentName.remove(entry.attachmentName(), key);
                    return null;
                }
                return new ProtectedEntry(entry.attachmentName(), entry.sourceType(),
                    Set.copyOf(shares));
            });
        }
    }

    public void unprotectAll(String attachmentName) {
        var path = attachmentName == null ? null : pathByAttachmentName.remove(attachmentName);
        if (path != null) {
            byPath.remove(path);
        }
    }

    public boolean isProtected(String normalizedPath) {
        var entry = normalizedPath == null ? null : byPath.get(normalizedPath);
        if (entry == null) {
            return false;
        }
        return switch (entry.sourceType()) {
            case UPLOADED -> true;
            // 实时读取设置缓存（AtomicReference），后台切换即时生效
            case ATTACHMENT -> shareSettingsService.shouldProtectImportedAttachments();
        };
    }

    public void clear() {
        byPath.clear();
        pathByAttachmentName.clear();
    }

    public int size() {
        return byPath.size();
    }

    /**
     * 请求拉径归一化：基于原始未解码路径，先拒绝异常序列，再严格解码一次。
     * 按路径段判断 {@code .}/{@code ..}，不误杀 {@code a..b.png} 这类正常文件名。
     *
     * @return 归一化相对路径（如 upload/期末试卷.pdf）；非法路径返回 null
     */
    public static String normalizeUploadPath(String rawPath) {
        if (rawPath == null || !rawPath.startsWith(UPLOAD_PREFIX)) {
            return null;
        }
        var lower = rawPath.toLowerCase(Locale.ROOT);
        if (lower.contains("%2f") || lower.contains("%5c") || lower.contains("%00")
            || lower.contains("%2e%2e") || rawPath.indexOf(';') >= 0) {
            return null;
        }
        String decoded;
        try {
            decoded = UriUtils.decode(rawPath, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (!decoded.startsWith(UPLOAD_PREFIX) || decoded.indexOf('\\') >= 0
            || decoded.indexOf('\0') >= 0) {
            return null;
        }
        var relative = decoded.substring(UPLOAD_PREFIX.length());
        return normalizeRelativePath("upload/" + relative);
    }

    /** 索引侧相对路径归一化：统一分隔符，拒绝空段、{@code .} 与 {@code ..} 段。 */
    static String normalizeRelativePath(String relativePath) {
        if (!StringUtils.hasText(relativePath)) {
            return null;
        }
        var normalized = relativePath.replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        if (!normalized.startsWith("upload/")) {
            return null;
        }
        var segments = normalized.split("/", -1);
        var result = new ArrayList<String>(segments.length);
        for (var segment : segments) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                return null;
            }
            result.add(segment);
        }
        return String.join("/", result);
    }
}
