package cn.foliagepeer.sharemanager;

import cn.foliagepeer.sharemanager.model.FileStat;
import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.model.ShareStat;
import cn.foliagepeer.sharemanager.service.AttachmentUploadService;
import cn.foliagepeer.sharemanager.service.RateLimiter;
import cn.foliagepeer.sharemanager.service.ShareLinkService;
import cn.foliagepeer.sharemanager.service.ShareSettingsService;
import cn.foliagepeer.sharemanager.service.ShareZipService;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.scheduler.Schedulers;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.SchemeManager;
import run.halo.app.extension.index.IndexSpecs;
import run.halo.app.plugin.BasePlugin;
import run.halo.app.plugin.PluginContext;

@Slf4j
@Component
public class ShareManagerPlugin extends BasePlugin {

    private final SchemeManager schemeManager;
    private final ShareSettingsService shareSettingsService;
    private final RateLimiter rateLimiter;
    private final ShareLinkService shareLinkService;

    private final ShareZipService shareZipService;

    private final AttachmentUploadService attachmentUploadService;

    private Disposable orphanCleanupTask;

    public ShareManagerPlugin(PluginContext pluginContext,
        SchemeManager schemeManager,
        ShareSettingsService shareSettingsService,
        RateLimiter rateLimiter,
        ShareLinkService shareLinkService,
        ShareZipService shareZipService,
        AttachmentUploadService attachmentUploadService) {
        super(pluginContext);
        this.schemeManager = schemeManager;
        this.shareSettingsService = shareSettingsService;
        this.rateLimiter = rateLimiter;
        this.shareLinkService = shareLinkService;
        this.shareZipService = shareZipService;
        this.attachmentUploadService = attachmentUploadService;
    }

    @Override
    public void start() {
        schemeManager.register(ShareLink.class, indexSpecs -> {
            indexSpecs.add(IndexSpecs.<ShareLink, String>single("spec.slug", String.class)
                .indexFunc(link -> link.getSpec().getSlug()));
            indexSpecs.add(IndexSpecs.<ShareLink, String>single("spec.title", String.class)
                .indexFunc(link -> link.getSpec().getTitle()));
        });
        schemeManager.register(ShareStat.class);
        schemeManager.register(FileStat.class);
        shareSettingsService.init();
        rateLimiter.startCleanup();
        shareZipService.startCleanup();
        // 孤儿附件扫描：启动 1 小时后首次执行，此后每 24 小时一次
        orphanCleanupTask = Schedulers.boundedElastic().schedulePeriodically(
            () -> attachmentUploadService.cleanupOrphanAttachments()
                .subscribe(count -> { }, e -> log.warn("清理孤儿附件失败", e)),
            1, 24, TimeUnit.HOURS);
        // 延迟执行，避免插件刚启动时索引未就绪导致 listAll 空跑
        Schedulers.parallel().schedule(() -> shareLinkService.migrateLegacyFingerprints()
                .subscribe(result -> { }, e -> log.warn("提取码指纹后台迁移失败", e)),
            30, TimeUnit.SECONDS);
    }

    @Override
    public void stop() {
        rateLimiter.stopCleanup();
        shareZipService.stopCleanup();
        var orphanTask = orphanCleanupTask;
        if (orphanTask != null) {
            orphanTask.dispose();
            orphanCleanupTask = null;
        }
        schemeManager.unregister(Scheme.buildFromType(ShareLink.class));
        schemeManager.unregister(Scheme.buildFromType(ShareStat.class));
        schemeManager.unregister(Scheme.buildFromType(FileStat.class));
    }
}
