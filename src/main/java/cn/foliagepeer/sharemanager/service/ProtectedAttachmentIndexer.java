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
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ProtectedAttachmentIndexer {

    private final ReactiveExtensionClient client;

    private final ProtectedAttachmentRegistry registry;

    public Mono<Long> rebuild() {
        return Mono.fromRunnable(registry::clear)
            .then(indexUploaded())
            .flatMap(uploaded -> indexImported().map(imported -> uploaded + imported))
            .doOnNext(total -> log.info("受保护附件索引重建完成：{} 个引用", total));
    }

    private Mono<Long> indexUploaded() {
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
                registry.protect(attachment, ShareLink.SourceType.UPLOADED, shareName);
            })
            .count();
    }

    private Mono<Long> indexImported() {
        return client.listAll(ShareLink.class, new ListOptions(), Sort.unsorted())
            .concatMap(link -> {
                var shareName = link.getMetadata().getName();
                var items = link.getSpec() == null || link.getSpec().getItems() == null
                    ? List.<ShareLink.Item>of() : link.getSpec().getItems();
                return Flux.fromIterable(items)
                    .filter(item -> item.getSourceType() == ShareLink.SourceType.ATTACHMENT
                        && StringUtils.hasText(item.getAttachmentName()))
                    .concatMap(item -> client.fetch(Attachment.class, item.getAttachmentName())
                        .doOnNext(attachment -> registry.protect(attachment,
                            ShareLink.SourceType.ATTACHMENT, shareName))
                        .onErrorResume(e -> {
                            log.warn("重建索引时读取附件失败: {}", item.getAttachmentName(), e);
                            return Mono.empty();
                        }));
            })
            .count();
    }
}
