package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import cn.foliagepeer.sharemanager.model.ShareLink;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 全量重建受保护附件索引：UPLOADED 按分享 label 扫描，ATTACHMENT 遍历 ShareLink 引用。
 *
 * <p>构建期间写入独立快照，完成后一次原子替换；重建期间的实时变更在提交后重放。
 * 重建失败或被取消时保留旧索引，不会产生保护空窗。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ProtectedAttachmentIndexer {

    private final ReactiveExtensionClient client;

    private final ProtectedAttachmentRegistry registry;

    public Mono<Long> rebuild() {
        return Mono.defer(() -> {
            var builder = registry.beginRebuild();
            if (builder == null) {
                log.debug("已有重建在进行，跳过本轮");
                return Mono.empty();
            }
            return indexUploaded(builder)
                .flatMap(uploaded -> indexImported(builder)
                    .map(imported -> uploaded + imported))
                .doOnNext(total -> log.info("受保护附件索引重建完成：{} 个引用", total))
                .doOnSuccess(total -> registry.commitSnapshot(builder))
                .doOnError(e -> {
                    log.warn("受保护附件索引重建失败，保留旧索引", e);
                    registry.abortRebuild();
                })
                // 仅拿到 builder 的这次重建负责 abort；防重入跳过的分支不触碰状态
                .doOnCancel(registry::abortRebuild);
        });
    }

    private Mono<Long> indexUploaded(ProtectedAttachmentRegistry.SnapshotBuilder builder) {
        var options = ListOptions.builder()
            .labelSelector()
            .exists(ShareManagerConstants.LABEL_SHARE_ATTACHMENT)
            .end()
            .build();
        return client.listAll(Attachment.class, options, Sort.unsorted())
            .doOnNext(attachment -> {
                var labels = attachment.getMetadata() == null ? null
                    : attachment.getMetadata().getLabels();
                var shareName = labels == null ? null
                    : labels.get(ShareManagerConstants.LABEL_SHARE_ATTACHMENT);
                builder.protect(attachment, ShareLink.SourceType.UPLOADED, shareName);
            })
            .count();
    }

    private Mono<Long> indexImported(ProtectedAttachmentRegistry.SnapshotBuilder builder) {
        return client.listAll(ShareLink.class, new ListOptions(), Sort.unsorted())
            .concatMap(link -> {
                var shareName = link.getMetadata().getName();
                var items = link.getSpec() == null || link.getSpec().getItems() == null
                    ? List.<ShareLink.Item>of() : link.getSpec().getItems();
                return Flux.fromIterable(items)
                    .filter(item -> item.getSourceType() == ShareLink.SourceType.ATTACHMENT
                        && StringUtils.hasText(item.getAttachmentName()))
                    .concatMap(item -> client.fetch(Attachment.class, item.getAttachmentName())
                        .doOnNext(attachment -> builder.protect(attachment,
                            ShareLink.SourceType.ATTACHMENT, shareName))
                        .onErrorResume(e -> {
                            log.warn("重建索引时读取附件失败: {}", item.getAttachmentName(), e);
                            return Mono.empty();
                        }));
            })
            .count();
    }
}
