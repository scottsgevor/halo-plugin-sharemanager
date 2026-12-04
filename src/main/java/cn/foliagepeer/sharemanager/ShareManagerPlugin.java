package cn.foliagepeer.sharemanager;

import cn.foliagepeer.sharemanager.model.FileStat;
import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.model.ShareStat;
import cn.foliagepeer.sharemanager.service.RateLimiter;
import cn.foliagepeer.sharemanager.service.ShareSettingsService;
import org.springframework.stereotype.Component;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.SchemeManager;
import run.halo.app.extension.index.IndexSpecs;
import run.halo.app.plugin.BasePlugin;
import run.halo.app.plugin.PluginContext;

@Component
public class ShareManagerPlugin extends BasePlugin {

    private final SchemeManager schemeManager;
    private final ShareSettingsService shareSettingsService;
    private final RateLimiter rateLimiter;

    public ShareManagerPlugin(PluginContext pluginContext,
        SchemeManager schemeManager,
        ShareSettingsService shareSettingsService,
        RateLimiter rateLimiter) {
        super(pluginContext);
        this.schemeManager = schemeManager;
        this.shareSettingsService = shareSettingsService;
        this.rateLimiter = rateLimiter;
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
    }

    @Override
    public void stop() {
        rateLimiter.stopCleanup();
        schemeManager.unregister(Scheme.buildFromType(ShareLink.class));
        schemeManager.unregister(Scheme.buildFromType(ShareStat.class));
        schemeManager.unregister(Scheme.buildFromType(FileStat.class));
    }
}
