package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.util.Ids;
import java.util.HashMap;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.data.domain.Sort;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Group;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 分享文件上传：统一落入 Halo 附件库（按分享隔离的隐藏 Group + 全局存储策略）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AttachmentUploadService {

    public static final String GROUP_PREFIX = "share-";

    private final AttachmentService attachmentService;

    private final ReactiveExtensionClient client;

    private final ShareSettingsService shareSettingsService;

    public Mono<Attachment> upload(String shareName, String shareTitle, String displayPath,
                                   Flux<DataBuffer> content, MediaType mediaType) {
        return ensureGroup(shareName, shareTitle)
            .flatMap(groupName -> shareSettingsService.attachmentPolicyName()
                .flatMap(policyName -> attachmentService.upload(policyName, groupName,
                    fileNameOf(displayPath), content, mediaType)));
    }

    public Mono<String> ensureGroup(String shareName, String shareTitle) {
        var groupName = groupName(shareName);
        return client.fetch(Group.class, groupName)
            .map(group -> groupName)
            .switchIfEmpty(Mono.defer(() -> createGroup(groupName, shareTitle)));
    }

    private Mono<String> createGroup(String groupName, String shareTitle) {
        var group = new Group();
        var metadata = new Metadata();
        metadata.setName(groupName);
        var labels = new HashMap<String, String>();
        labels.put(Group.HIDDEN_LABEL, "true");
        metadata.setLabels(labels);
        group.setMetadata(metadata);
        group.setSpec(new Group.GroupSpec());
        group.getSpec().setDisplayName(StringUtils.hasText(shareTitle)
            ? "分享：" + shareTitle : "分享：" + groupName);
        return client.create(group)
            .map(created -> groupName)
            // 并发创建冲突时容忍并复用已存在的 Group
            .onErrorResume(e -> client.fetch(Group.class, groupName).map(existing -> groupName));
    }

    public static String groupName(String shareName) {
        return GROUP_PREFIX + shareName;
    }

    /**
     * Halo 附件文件名不允许包含路径分隔符：仅取展示路径的最后一段作为 filename。
     */
    static String fileNameOf(String displayPath) {
        if (!StringUtils.hasText(displayPath)) {
            return "file";
        }
        var normalized = displayPath.replace('\\', '/');
        var slash = normalized.lastIndexOf('/');
        var name = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        return name.isBlank() ? "file" : name;
    }

    public static ShareLink.Item toItem(Attachment attachment, String path, long size) {
        var spec = attachment.getSpec();
        var item = new ShareLink.Item();
        item.setId(Ids.randomId(8));
        item.setPath(path);
        item.setSize(size);
        item.setMediaType(spec == null ? null : spec.getMediaType());
        item.setSourceType(ShareLink.SourceType.UPLOADED);
        item.setAttachmentName(attachment.getMetadata().getName());
        item.setPolicyName(spec == null ? null : spec.getPolicyName());
        return item;
    }

    /**
     * 删除单个 UPLOADED 附件（reconciler finalizer 级联删除物理文件）。
     */
    public Mono<Void> deleteAttachment(String attachmentName) {
        if (!StringUtils.hasText(attachmentName)) {
            return Mono.empty();
        }
        return client.fetch(Attachment.class, attachmentName)
            .flatMap(client::delete)
            .onErrorResume(e -> {
                log.warn("删除附件失败: {}", attachmentName, e);
                return Mono.empty();
            })
            .then();
    }

    /** 清理本批次已上传但未写入分享的附件（失败回滚）。 */
    public Mono<Void> cleanup(List<Attachment> attachments) {
        return Flux.fromIterable(attachments)
            .concatMap(attachment -> deleteAttachment(attachment.getMetadata().getName()))
            .then();
    }

    /**
     * 删除分享 Group 下的全部附件与 Group 本身（仅 UPLOADED 文件会进入该 Group）。
     */
    public Mono<Void> deleteShareGroup(String shareName) {
        var groupName = groupName(shareName);
        return client.listAll(Attachment.class, new ListOptions(), Sort.unsorted())
            .filter(attachment -> attachment.getSpec() != null
                && groupName.equals(attachment.getSpec().getGroupName()))
            .concatMap(client::delete)
            .onErrorResume(e -> {
                log.warn("清理分享附件失败: {}", groupName, e);
                return Flux.empty();
            })
            .then(client.fetch(Group.class, groupName)
                .flatMap(client::delete)
                .onErrorResume(e -> Mono.empty())
                .then());
    }
}
