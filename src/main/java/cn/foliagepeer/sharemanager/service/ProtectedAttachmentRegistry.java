package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.model.ShareLink;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.util.UriUtils;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;

/**
 * 受保护附件索引：归一化相对路径 → 引用计数条目。
 *
 * <p>热路径 {@link #isProtected(String)} 只读 volatile 快照，无锁零 I/O；
 * 重建采用「独立快照构建 + 原子替换 + 期间变更重放」，不存在清空窗口。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ProtectedAttachmentRegistry {

    private static final String UPLOAD_PREFIX = "/upload/";

    /** fail-closed 窗口：启动后该时长内未就绪仍按受保护处理，超出后转 fail-open 并告警。 */
    private static final Duration FAIL_CLOSED_WINDOW = Duration.ofSeconds(30);

    private final ShareSettingsService shareSettingsService;

    private record Snapshot(Map<String, ProtectedEntry> byPath,
                            Map<String, String> pathByAttachmentName) {
        static Snapshot empty() {
            return new Snapshot(new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
        }
    }

    private volatile Snapshot snapshot = Snapshot.empty();

    /** 首个快照提交前 fail-closed：宁可不放行也不泄露受保护直链。 */
    private volatile boolean ready = false;

    /** 启动时刻，fail-closed 窗口自此起算；markStarted 时重置。 */
    private volatile Instant startedAt = Instant.now();

    /** 超时 fail-open 告警只输出一次。 */
    private final AtomicBoolean failOpenWarned = new AtomicBoolean(false);

    private final AtomicBoolean rebuilding = new AtomicBoolean(false);

    private final Queue<Mutation> replayQueue = new ConcurrentLinkedQueue<>();

    private final Object lock = new Object();

    public record ProtectedEntry(String attachmentName, ShareLink.SourceType sourceType,
                                 Set<String> shareNames) {
    }

    /** 实时变更记录，用于快照提交后重放。 */
    private record Mutation(boolean protect, String attachmentName, String key,
                            ShareLink.SourceType sourceType, String shareName) {
    }

    /** 快照构建器：重建期间只写自己的 Map，不触碰 live 索引。 */
    public static final class SnapshotBuilder {

        private final Map<String, ProtectedEntry> byPath = new ConcurrentHashMap<>();

        private final Map<String, String> pathByAttachmentName = new ConcurrentHashMap<>();

        void protect(Attachment attachment, ShareLink.SourceType sourceType,
                     String shareName) {
            if (attachment == null || attachment.getMetadata() == null) {
                return;
            }
            var annotations = attachment.getMetadata().getAnnotations();
            var relativePath = annotations == null ? null
                : annotations.get(Constant.LOCAL_REL_PATH_ANNO_KEY);
            protect(attachment.getMetadata().getName(), relativePath, sourceType, shareName);
        }

        void protect(String attachmentName, String relativePath,
                     ShareLink.SourceType sourceType, String shareName) {
            if (!StringUtils.hasText(attachmentName) || !StringUtils.hasText(shareName)
                || sourceType == null) {
                return;
            }
            var key = normalizeRelativePath(relativePath);
            if (key == null) {
                return;
            }
            applyProtect(byPath, pathByAttachmentName,
                new Mutation(true, attachmentName, key, sourceType, shareName));
        }

        public int size() {
            return byPath.size();
        }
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
        var mutation = new Mutation(true, attachmentName, key, sourceType, shareName);
        synchronized (lock) {
            if (rebuilding.get()) {
                replayQueue.add(mutation);
            }
            applyProtect(snapshot.byPath(), snapshot.pathByAttachmentName(), mutation);
        }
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
        if (attachmentName == null) {
            return;
        }
        synchronized (lock) {
            var path = snapshot.pathByAttachmentName().get(attachmentName);
            if (path == null) {
                return;
            }
            var mutation = new Mutation(false, attachmentName, path, null, shareName);
            if (rebuilding.get()) {
                replayQueue.add(mutation);
            }
            applyUnprotect(snapshot.byPath(), snapshot.pathByAttachmentName(), mutation);
        }
    }

    public void unprotectShare(String shareName) {
        if (!StringUtils.hasText(shareName)) {
            return;
        }
        synchronized (lock) {
            for (var entry : new ArrayList<>(snapshot.byPath().entrySet())) {
                if (entry.getValue().shareNames().contains(shareName)) {
                    // 通过 unprotect 同步记录重放变更（synchronized 可重入）
                    unprotect(entry.getValue().attachmentName(), shareName);
                }
            }
        }
    }

    /** 标记插件启动时刻，fail-closed 窗口自此起算，并重置超时告警标志。 */
    public void markStarted() {
        markStarted(Instant.now());
    }

    void markStarted(Instant instant) {
        this.startedAt = instant == null ? Instant.now() : instant;
        failOpenWarned.set(false);
    }

    /** 索引是否已成功提交过快照；供启动重试任务判断是否仍需重建。 */
    public boolean isReady() {
        return ready;
    }

    public boolean isProtected(String normalizedPath) {
        if (!ready) {
            if (Instant.now().isBefore(startedAt.plus(FAIL_CLOSED_WINDOW))) {
                // 启动窗口内：宁可不放行也不泄露受保护直链
                return true;
            }
            // 超出窗口仍未就绪：转 fail-open，避免全站 /upload/** 长期不可访问
            if (failOpenWarned.compareAndSet(false, true)) {
                log.error("受保护附件索引 {} 内未就绪，已转为 fail-open（/upload/** 不再拦截）。"
                    + "请检查插件日志中的索引重建失败原因并重启插件。", FAIL_CLOSED_WINDOW);
            }
            return false;
        }
        var entry = normalizedPath == null ? null : snapshot.byPath().get(normalizedPath);
        if (entry == null) {
            return false;
        }
        return switch (entry.sourceType()) {
            case UPLOADED -> true;
            // 实时读取设置缓存（AtomicReference），后台切换即时生效
            case ATTACHMENT -> shareSettingsService.shouldProtectImportedAttachments();
        };
    }

    /**
     * 开启重建：此后实时变更额外记入重放队列。
     *
     * @return 构建器；已有重建在进行时返回 null（调用方跳过本轮）
     */
    public SnapshotBuilder beginRebuild() {
        synchronized (lock) {
            if (!rebuilding.compareAndSet(false, true)) {
                return null;
            }
            replayQueue.clear();
            return new SnapshotBuilder();
        }
    }

    /**
     * 提交快照：原子切换引用，随后重放重建期间的实时变更（幂等）。
     */
    public void commitSnapshot(SnapshotBuilder builder) {
        if (builder == null) {
            return;
        }
        synchronized (lock) {
            var newSnapshot = new Snapshot(
                new ConcurrentHashMap<>(builder.byPath),
                new ConcurrentHashMap<>(builder.pathByAttachmentName));
            snapshot = newSnapshot;
            Mutation mutation;
            while ((mutation = replayQueue.poll()) != null) {
                if (mutation.protect()) {
                    applyProtect(newSnapshot.byPath(), newSnapshot.pathByAttachmentName(),
                        mutation);
                } else {
                    applyUnprotect(newSnapshot.byPath(), newSnapshot.pathByAttachmentName(),
                        mutation);
                }
            }
            ready = true;
            failOpenWarned.set(false);
            rebuilding.set(false);
        }
    }

    /** 重建失败/取消：丢弃重放队列，恢复实时写入，保留旧快照。 */
    public void abortRebuild() {
        synchronized (lock) {
            replayQueue.clear();
            rebuilding.set(false);
        }
    }

    /**
     * 清空索引内容但保持就绪状态：插件停用/热重载期间空快照全部放行，
     * 避免 stop → start 窗口因 ready=false 误伤全站 /upload/**。
     */
    public void clear() {
        synchronized (lock) {
            snapshot = Snapshot.empty();
            replayQueue.clear();
            rebuilding.set(false);
        }
    }

    public int size() {
        return snapshot.byPath().size();
    }

    /** 供同包测试断言索引条目（不对外暴露）。 */
    ProtectedEntry entry(String normalizedPath) {
        return normalizedPath == null ? null : snapshot.byPath().get(normalizedPath);
    }

    private static void applyProtect(Map<String, ProtectedEntry> byPath,
                                     Map<String, String> pathIndex, Mutation mutation) {
        byPath.compute(mutation.key(), (path, existing) -> {
            var shares = existing == null
                ? new HashSet<String>() : new HashSet<>(existing.shareNames());
            shares.add(mutation.shareName());
            var type = existing == null ? mutation.sourceType() : existing.sourceType();
            // 同一路径已有条目时保留先到 attachmentName，避免反查映射错乱
            var name = existing == null ? mutation.attachmentName() : existing.attachmentName();
            if (existing != null && !existing.attachmentName().equals(mutation.attachmentName())) {
                log.warn("路径 {} 被多个附件引用（{} 与 {}），保留先到者",
                    path, existing.attachmentName(), mutation.attachmentName());
            }
            return new ProtectedEntry(name, type, Set.copyOf(shares));
        });
        pathIndex.put(mutation.attachmentName(), mutation.key());
    }

    private static void applyUnprotect(Map<String, ProtectedEntry> byPath,
                                       Map<String, String> pathIndex, Mutation mutation) {
        byPath.computeIfPresent(mutation.key(), (key, entry) -> {
            var shares = new HashSet<>(entry.shareNames());
            shares.remove(mutation.shareName());
            if (shares.isEmpty()) {
                // 仅当引用清空时才移除路径反查，避免误删先到者的映射
                pathIndex.remove(entry.attachmentName(), key);
                pathIndex.remove(mutation.attachmentName(), key);
                return null;
            }
            return new ProtectedEntry(entry.attachmentName(), entry.sourceType(),
                Set.copyOf(shares));
        });
    }

    /**
     * 请求路径归一化：先拒绝异常序列，再严格解码一次，按解码后的前缀判定是否位于
     * /upload/ 下。按路径段判断 {@code .}/{@code ..}，不误杀 {@code a..b.png} 这类正常文件名。
     *
     * <p>调用方必须先用路由同口径判定首个路径段（解码值须为 upload）再调用本方法，
     * 否则非 upload 路径会因解码后不以 /upload/ 开头而返回 null。
     *
     * <p>返回 null 表示非法路径，过滤器必须直接 403（不可放行）：
     * 防止 matrix 参数（{@code ;}）或双斜杠在服务端归一化后命中受保护文件造成绕过。
     *
     * @return 归一化相对路径（如 upload/期末试卷.pdf）；非法路径返回 null
     */
    public static String normalizeUploadPath(String rawPath) {
        if (rawPath == null) {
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
