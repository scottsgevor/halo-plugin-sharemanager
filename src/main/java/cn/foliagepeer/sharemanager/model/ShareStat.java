package cn.foliagepeer.sharemanager.model;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 分享级访问/下载统计，metadata.name 与 ShareLink 的 metadata.name 相同。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(group = "sharemanager.foliagepeer.cn", version = "v1alpha1", kind = "ShareStat",
    plural = "sharestats", singular = "sharestat")
public class ShareStat extends AbstractExtension {

    private Spec spec = new Spec();

    @Data
    @Schema(name = "ShareStatSpec")
    public static class Spec {

        private long accessCount;

        private long downloadCount;

        private Instant lastAccessAt;
    }
}
