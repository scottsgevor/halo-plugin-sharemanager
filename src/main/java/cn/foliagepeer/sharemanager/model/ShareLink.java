package cn.foliagepeer.sharemanager.model;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 分享链接。metadata.name 为内部不可变 ID，spec.slug 为公开 URL 标识。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(group = "sharemanager.foliagepeer.cn", version = "v1alpha1", kind = "ShareLink",
    plural = "sharelinks", singular = "sharelink")
public class ShareLink extends AbstractExtension {

    private Spec spec = new Spec();

    @Data
    @Schema(name = "ShareLinkSpec")
    public static class Spec {

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, maxLength = 200)
        private String title;

        @Schema(maxLength = 2000)
        private String description;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minLength = 2, maxLength = 64)
        private String slug;

        private boolean passwordEnabled;

        private String passwordEnc;

        private String passwordFingerprint;

        private Instant expiresAt;

        private boolean enabled = true;

        private List<Item> items = new ArrayList<>();
    }

    @Data
    @Schema(name = "ShareLinkItem")
    public static class Item {

        private String id;

        private String path;

        private Long size;

        private String mediaType;

        private SourceType sourceType = SourceType.UPLOADED;

        private String sourceName;
    }

    public enum SourceType {
        UPLOADED,
        ATTACHMENT
    }
}
