package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.PluginConfigUpdatedEvent;
import run.halo.app.plugin.ReactiveSettingFetcher;

/**
 * 分享前缀设置：校验、缓存与热刷新。
 */
@Slf4j
@Component
public class ShareSettingsService {

    public record PrefixState(String prefix, PathPattern pattern,
                              String configuredPrefix, boolean valid) {
    }

    private static final Set<String> RESERVED_PREFIX_SEGMENTS = Set.of(
        "console", "uc", "apis", "api", "login", "logout", "signup", "upload", "assets",
        "plugins", "themes", "actuator", "webjars", "archives", "categories", "tags",
        "authors", "feed", "sitemap.xml", "robots.txt", "sharemanager");

    private static final PathPatternParser PATH_PATTERN_PARSER = PathPatternParser.defaultInstance;

    private final ReactiveSettingFetcher settingFetcher;

    private final ReactiveExtensionClient client;

    private final AtomicReference<PrefixState> state =
        new AtomicReference<>(compile(ShareManagerConstants.DEFAULT_SHARE_PREFIX,
            ShareManagerConstants.DEFAULT_SHARE_PREFIX, true));

    private final AtomicReference<String> attachmentPolicy = new AtomicReference<>();

    public ShareSettingsService(ReactiveSettingFetcher settingFetcher,
        ReactiveExtensionClient client) {
        this.settingFetcher = settingFetcher;
        this.client = client;
    }

    public record BasicSettings(String sharePrefix, String attachmentPolicyName) {
    }

    public void init() {
        refresh().subscribe();
    }

    public Mono<Void> refresh() {
        return settingFetcher.fetch("basic", BasicSettings.class)
            .doOnNext(settings -> {
                var raw = settings == null ? null : settings.sharePrefix();
                var normalized = normalize(raw);
                if (normalized.isEmpty()) {
                    log.warn("非法分享前缀 [{}]，回退默认值 {}", raw,
                        ShareManagerConstants.DEFAULT_SHARE_PREFIX);
                }
                var configured = raw == null || raw.isBlank()
                    ? ShareManagerConstants.DEFAULT_SHARE_PREFIX : raw.trim();
                var effective =
                    normalized.orElse(ShareManagerConstants.DEFAULT_SHARE_PREFIX);
                state.set(compile(effective, configured, normalized.isPresent()));
                var policy = settings == null || settings.attachmentPolicyName() == null
                    ? null : settings.attachmentPolicyName().trim();
                attachmentPolicy.set(policy == null || policy.isEmpty() ? null : policy);
            })
            .onErrorResume(e -> {
                log.warn("读取分享前缀设置失败，沿用当前值", e);
                return Mono.empty();
            })
            .then();
    }

    @EventListener
    public void onPluginConfigUpdated(PluginConfigUpdatedEvent event) {
        refresh().subscribe();
    }

    public PrefixState current() {
        return state.get();
    }

    public String currentPrefix() {
        return state.get().prefix();
    }

    public String currentAttachmentPolicyName() {
        return attachmentPolicy.get();
    }

    /**
     * 上传可用的存储策略：未配置或策略不存在时返回 400。
     */
    public Mono<String> attachmentPolicyName() {
        var configured = attachmentPolicy.get();
        if (configured == null) {
            return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "未配置存储策略"));
        }
        return client.fetch(Policy.class, configured)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "存储策略不存在: " + configured)))
            .thenReturn(configured);
    }

    public static Optional<String> normalize(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        var value = raw.trim();
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        if (value.isEmpty() || value.length() > 100) {
            return Optional.empty();
        }
        if (value.contains("..") || value.contains("//")) {
            return Optional.empty();
        }
        if (!value.matches("[a-zA-Z0-9_\\-/]+")) {
            return Optional.empty();
        }
        for (var segment : value.split("/")) {
            if (segment.isEmpty()
                || RESERVED_PREFIX_SEGMENTS.contains(segment.toLowerCase(Locale.ROOT))) {
                return Optional.empty();
            }
        }
        return Optional.of(value);
    }

    private static PrefixState compile(String prefix, String configuredPrefix, boolean valid) {
        return new PrefixState(prefix, PATH_PATTERN_PARSER.parse("/" + prefix + "/{slug}"),
            configuredPrefix, valid);
    }
}
