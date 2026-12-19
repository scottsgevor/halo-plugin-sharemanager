package cn.foliagepeer.sharemanager;

import cn.foliagepeer.sharemanager.model.FileStat;
import cn.foliagepeer.sharemanager.model.ShareLink;
import cn.foliagepeer.sharemanager.model.ShareStat;
import cn.foliagepeer.sharemanager.service.AttachmentUploadService;
import cn.foliagepeer.sharemanager.service.PluginConfigChangeWatcher;
import cn.foliagepeer.sharemanager.service.ProtectedAttachmentIndexer;
import cn.foliagepeer.sharemanager.service.ProtectedAttachmentRegistry;
import cn.foliagepeer.sharemanager.service.RateLimiter;
import cn.foliagepeer.sharemanager.service.ShareLinkService;
import cn.foliagepeer.sharemanager.service.ShareSettingsService;
import cn.foliagepeer.sharemanager.service.ShareStatsService;
import cn.foliagepeer.sharemanager.service.ShareZipService;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import reactor.core.Disposable;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.Plugin;
import run.halo.app.extension.ReactiveExtensionClient;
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

    private final ShareStatsService shareStatsService;

    private final AttachmentUploadService attachmentUploadService;

    private final ProtectedAttachmentRegistry protectedAttachmentRegistry;

    private final ProtectedAttachmentIndexer protectedAttachmentIndexer;

    private final ReactiveExtensionClient client;

    private PluginConfigChangeWatcher configWatcher;

    private Disposable configWatcherRegistration;

    private volatile boolean stopped;

    private Disposable orphanCleanupTask;

    private Disposable indexInitialTask;

    private Disposable indexRetryTask;

    private Disposable indexRebuildTask;

    private Disposable indexRetryUntilReadyTask;

    private Disposable migrateLegacyTask;

    public ShareManagerPlugin(PluginContext pluginContext,
        SchemeManager schemeManager,
        ShareSettingsService shareSettingsService,
        RateLimiter rateLimiter,
        ShareLinkService shareLinkService,
        ShareZipService shareZipService,
        ShareStatsService shareStatsService,
        AttachmentUploadService attachmentUploadService,
        ProtectedAttachmentRegistry protectedAttachmentRegistry,
        ProtectedAttachmentIndexer protectedAttachmentIndexer,
        ReactiveExtensionClient client) {
        super(pluginContext);
        this.schemeManager = schemeManager;
        this.shareSettingsService = shareSettingsService;
        this.rateLimiter = rateLimiter;
        this.shareLinkService = shareLinkService;
        this.shareZipService = shareZipService;
        this.shareStatsService = shareStatsService;
        this.attachmentUploadService = attachmentUploadService;
        this.protectedAttachmentRegistry = protectedAttachmentRegistry;
        this.protectedAttachmentIndexer = protectedAttachmentIndexer;
        this.client = client;
    }

    @Override
    public void start() {
        stopped = false;
        // fail-closed 窗口从 start() 起算，精确覆盖首次索引重建
        protectedAttachmentRegistry.markStarted();
        schemeManager.register(ShareLink.class, indexSpecs -> {
            indexSpecs.add(IndexSpecs.<ShareLink, String>single("spec.slug", String.class)
                .indexFunc(link -> link.getSpec().getSlug()));
            indexSpecs.add(IndexSpecs.<ShareLink, String>single("spec.title", String.class)
                .indexFunc(link -> link.getSpec().getTitle()));
            indexSpecs.add(IndexSpecs.<ShareLink, Boolean>single("spec.enabled", Boolean.class)
                .indexFunc(link -> link.getSpec().isEnabled()));
            indexSpecs.add(IndexSpecs.<ShareLink, Boolean>single("spec.passwordEnabled",
                    Boolean.class)
                .indexFunc(link -> link.getSpec().isPasswordEnabled()));
            indexSpecs.add(IndexSpecs.<ShareLink, Instant>single("spec.expiresAt", Instant.class)
                .indexFunc(link -> link.getSpec().getExpiresAt()));
            // SingleValueIndex 按 Instant 自然序比较；永久有效用 Instant.MAX 让升序排在最后
            indexSpecs.add(IndexSpecs.<ShareLink, Instant>single("spec.expiresAtSort",
                    Instant.class)
                .indexFunc(link -> {
                    var expiresAt = link.getSpec().getExpiresAt();
                    return expiresAt == null ? Instant.MAX : expiresAt;
                }));
        });
        schemeManager.register(ShareStat.class);
        schemeManager.register(FileStat.class);
        shareSettingsService.init();
        registerConfigWatcher();
        rateLimiter.startCleanup();
        shareZipService.startCleanup();
        shareStatsService.startFlush();
        // 孤儿附件扫描：启动 1 小时后首次执行，此后每 24 小时一次
        orphanCleanupTask = Schedulers.boundedElastic().schedulePeriodically(
            () -> {
                if (!shareSettingsService.shouldAutoCleanOrphanAttachments()) {
                    return;
                }
                attachmentUploadService.cleanupOrphanAttachments()
                    .subscribe(count -> { }, e -> log.warn("清理孤儿附件失败", e));
            },
            1, 24, TimeUnit.HOURS);
        // 延迟执行，避免插件刚启动时索引未就绪导致 listAll 空跑
        migrateLegacyTask = Schedulers.parallel().schedule(
            () -> shareLinkService.migrateLegacyFingerprints()
                .subscribe(result -> { }, e -> log.warn("提取码指纹后台迁移失败", e)),
            30, TimeUnit.SECONDS);
        // 直链保护索引：立即重建，30 秒后兜底重试一次，此后每 24 小时重建
        indexInitialTask = protectedAttachmentIndexer.rebuild()
            .subscribe(count -> { }, e -> log.warn("初始化直链保护索引失败", e));
        indexRetryTask = Schedulers.parallel().schedule(
            () -> protectedAttachmentIndexer.rebuild()
                .subscribe(count -> { }, e -> log.warn("重试直链保护索引失败", e)),
            30, TimeUnit.SECONDS);
        indexRebuildTask = Schedulers.boundedElastic().schedulePeriodically(
            () -> protectedAttachmentIndexer.rebuild()
                .subscribe(count -> { }, e -> log.warn("重建直链保护索引失败", e)),
            1, 24, TimeUnit.HOURS);
        // 索引仍未就绪时每 5 分钟重试一次；就绪后短路，不再触发重建
        indexRetryUntilReadyTask = Schedulers.boundedElastic().schedulePeriodically(
            () -> {
                if (protectedAttachmentRegistry.isReady()) {
                    return;
                }
                protectedAttachmentIndexer.rebuild()
                    .subscribe(count -> { }, e -> log.warn("未就绪重试直链保护索引失败", e));
            },
            5, 5, TimeUnit.MINUTES);
    }

    @Override
    public void stop() {
        stopped = true;
        rateLimiter.stopCleanup();
        shareZipService.stopCleanup();
        shareStatsService.stopFlush();
        var orphanTask = orphanCleanupTask;
        if (orphanTask != null) {
            orphanTask.dispose();
            orphanCleanupTask = null;
        }
        var registration = configWatcherRegistration;
        if (registration != null) {
            registration.dispose();
            configWatcherRegistration = null;
        }
        var watcher = configWatcher;
        if (watcher != null) {
            watcher.dispose();
            configWatcher = null;
        }
        disposeTask(indexInitialTask);
        indexInitialTask = null;
        disposeTask(indexRetryTask);
        indexRetryTask = null;
        disposeTask(indexRebuildTask);
        indexRebuildTask = null;
        disposeTask(indexRetryUntilReadyTask);
        indexRetryUntilReadyTask = null;
        disposeTask(migrateLegacyTask);
        migrateLegacyTask = null;
        protectedAttachmentRegistry.clear();
        schemeManager.unregister(Scheme.buildFromType(ShareLink.class));
        schemeManager.unregister(Scheme.buildFromType(ShareStat.class));
        schemeManager.unregister(Scheme.buildFromType(FileStat.class));
    }

    private void registerConfigWatcher() {
        configWatcherRegistration = client.fetch(Plugin.class, ShareManagerConstants.PLUGIN_NAME)
            .map(plugin -> plugin.getSpec() == null ? null
                : plugin.getSpec().getConfigMapName())
            .filter(StringUtils::hasText)
            .subscribe(configMapName -> {
                if (stopped) {
                    return;
                }
                var watcher = new PluginConfigChangeWatcher(
                    shareSettingsService, configMapName);
                configWatcher = watcher;
                client.watch(watcher);
                if (stopped) {
                    watcher.dispose();
                    configWatcher = null;
                    return;
                }
                log.info("已监听插件配置变更: {}", configMapName);
            }, e -> log.warn("注册插件配置监听失败", e));
    }

    private static void disposeTask(Disposable task) {
        if (task != null) {
            task.dispose();
        }
    }
}
