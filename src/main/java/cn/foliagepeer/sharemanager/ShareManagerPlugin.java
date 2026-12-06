package cn.foliagepeer.sharemanager;

import cn.foliagepeer.sharemanager.model.FileStat;
import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.model.ShareStat;
import cn.foliagepeer.sharemanager.service.RateLimiter;
import cn.foliagepeer.sharemanager.service.ShareLinkService;
import cn.foliagepeer.sharemanager.service.ShareSettingsService;
import cn.foliagepeer.sharemanager.service.ShareZipService;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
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

    public ShareManagerPlugin(PluginContext pluginContext,
        SchemeManager schemeManager,
        ShareSettingsService shareSettingsService,
        RateLimiter rateLimiter,
        ShareLinkService shareLinkService,
        ShareZipService shareZipService) {
        super(pluginContext);
        this.schemeManager = schemeManager;
        this.shareSettingsService = shareSettingsService;
        this.rateLimiter = rateLimiter;
        this.shareLinkService = shareLinkService;
        this.shareZipService = shareZipService;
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
        shareZipService.cleanupStaleTempFiles()
            .subscribe(null, e -> log.warn("清理 ZIP 临时文件失败", e));
        // 延迟执行，避免插件刚启动时索引未就绪导致 listAll 空跑
        Schedulers.parallel().schedule(() -> shareLinkService.migrateLegacyFingerprints()
                .subscribe(result -> { }, e -> log.warn("提取码指纹后台迁移失败", e)),
            30, TimeUnit.SECONDS);
    }

    @Override
    public void stop() {
        rateLimiter.stopCleanup();
        schemeManager.unregister(Scheme.buildFromType(ShareLink.class));
        schemeManager.unregister(Scheme.buildFromType(ShareStat.class));
        schemeManager.unregister(Scheme.buildFromType(FileStat.class));
    }
}
