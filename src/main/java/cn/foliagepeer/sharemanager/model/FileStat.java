package cn.foliagepeer.sharemanager.model;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 单文件下载统计，metadata.name 为 "{shareName}-{itemId}"。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(group = "sharemanager.foliagepeer.cn", version = "v1alpha1", kind = "FileStat",
    plural = "filestats", singular = "filestat")
public class FileStat extends AbstractExtension {

    private Spec spec = new Spec();

    @Data
    @Schema(name = "FileStatSpec")
    public static class Spec {

        private long downloadCount;

        private Instant lastDownloadAt;
    }
}
