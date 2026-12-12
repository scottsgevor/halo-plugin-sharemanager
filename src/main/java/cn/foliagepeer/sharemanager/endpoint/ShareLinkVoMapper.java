package cn.foliagepeer.sharemanager.endpoint;

import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.model.ShareStat;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * ShareLink / ShareStat → Console 响应 VO 的纯映射。
 *
 * <p>不注入任何 service：提取码明文由调用方解密后传入，保持本类无副作用、可独立测试。
 */
@Component
public class ShareLinkVoMapper {

    public record ItemVo(String id, String path, Long size, String mediaType,
                         String sourceType, String sourceName, String attachmentName,
                         String policyName) {
    }

    public record ShareLinkVo(String name, String title, String description, String slug,
                              boolean passwordEnabled, String password, Instant expiresAt,
                              boolean enabled, int itemCount, long totalSize,
                              Instant createdAt, long accessCount, long downloadCount,
                              Instant lastAccessAt) {
    }

    public record ShareDetailVo(String name, String title, String description, String slug,
                                boolean passwordEnabled, String password, Instant expiresAt,
                                boolean enabled, int itemCount, long totalSize,
                                Instant createdAt, long accessCount, long downloadCount,
                                Instant lastAccessAt, List<ItemVo> items) {
    }

    /**
     * @param password 已解密的提取码明文；无权限或无提取码时传 null。
     *                 调用方负责解密与权限判定。
     */
    public ShareLinkVo toVo(ShareLink link, ShareStat stat, String password) {
        var spec = link.getSpec();
        long totalSize = spec.getItems() == null ? 0
            : spec.getItems().stream()
                .map(ShareLink.Item::getSize)
                .filter(Objects::nonNull)
                .mapToLong(Long::longValue)
                .sum();
        return new ShareLinkVo(
            link.getMetadata().getName(),
            spec.getTitle(),
            spec.getDescription(),
            spec.getSlug(),
            spec.isPasswordEnabled(),
            password,
            spec.getExpiresAt(),
            spec.isEnabled(),
            spec.getItems() == null ? 0 : spec.getItems().size(),
            totalSize,
            link.getMetadata().getCreationTimestamp(),
            stat.getSpec().getAccessCount(),
            stat.getSpec().getDownloadCount(),
            stat.getSpec().getLastAccessAt()
        );
    }

    public ShareDetailVo toDetailVo(ShareLink link, ShareStat stat, String password) {
        var base = toVo(link, stat, password);
        var itemVos = link.getSpec().getItems() == null ? List.<ItemVo>of()
            : link.getSpec().getItems().stream()
                .map(item -> new ItemVo(item.getId(), item.getPath(), item.getSize(),
                    item.getMediaType(),
                    item.getSourceType() == null ? null : item.getSourceType().name(),
                    item.getSourceName(), item.getAttachmentName(), item.getPolicyName()))
                .toList();
        return new ShareDetailVo(base.name(), base.title(), base.description(), base.slug(),
            base.passwordEnabled(), base.password(), base.expiresAt(), base.enabled(),
            base.itemCount(), base.totalSize(), base.createdAt(), base.accessCount(),
            base.downloadCount(), base.lastAccessAt(), itemVos);
    }

    /** 无统计记录时的零值占位。 */
    public static ShareStat emptyStat() {
        var stat = new ShareStat();
        stat.getSpec().setAccessCount(0);
        stat.getSpec().setDownloadCount(0);
        return stat;
    }
}
