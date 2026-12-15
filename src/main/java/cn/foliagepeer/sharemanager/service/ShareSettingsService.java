package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import cn.foliagepeer.sharemanager.util.ClientIpResolver;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.core.extension.Plugin;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.ReactiveSettingFetcher;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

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

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final ReactiveSettingFetcher settingFetcher;

    private final ReactiveExtensionClient client;

    private final AtomicReference<PrefixState> state =
        new AtomicReference<>(compile(ShareManagerConstants.DEFAULT_SHARE_PREFIX,
            ShareManagerConstants.DEFAULT_SHARE_PREFIX, true));

    private final AtomicReference<String> attachmentPolicy = new AtomicReference<>();

    private final AtomicReference<Boolean> deleteShareAttachments =
        new AtomicReference<>(true);

    private final AtomicReference<List<ClientIpResolver.Cidr>> trustedProxies =
        new AtomicReference<>(List.of());

    private final AtomicReference<String> trustedProxyCidrsRaw =
        new AtomicReference<>("");

    private final AtomicReference<Boolean> protectImportedAttachments =
        new AtomicReference<>(false);

    private final AtomicReference<Boolean> autoCleanOrphanAttachments =
        new AtomicReference<>(true);

    private final AtomicReference<Boolean> zipDownloadEnabled = new AtomicReference<>(true);

    private final AtomicReference<Boolean> preferCustomDomain = new AtomicReference<>(false);

    /** 已应用的 ConfigMap 版本；防止并发保存与 watcher 乱序导致旧值覆盖新值。 */
    private final AtomicLong appliedVersion = new AtomicLong(Long.MIN_VALUE);

    /** 已应用 ConfigMap 的创建时间；创建时间变新说明对象被删除重建，需重置版本门控。 */
    private Instant appliedCreation;

    public ShareSettingsService(ReactiveSettingFetcher settingFetcher,
        ReactiveExtensionClient client) {
        this.settingFetcher = settingFetcher;
        this.client = client;
    }

    public record BasicSettings(String sharePrefix, String attachmentPolicyName,
                                Boolean deleteShareAttachments, String trustedProxyCidrs,
                                Boolean protectImportedAttachments,
                                Boolean autoCleanOrphanAttachments,
                                Boolean zipDownloadEnabled,
                                Boolean preferCustomDomain) {
    }

    private static final int MAX_TRUSTED_PROXIES = 16;

    public void init() {
        refresh().subscribe();
    }

    public Mono<Void> refresh() {
        return refreshSettings()
            .onErrorResume(e -> {
                log.warn("读取分享前缀设置失败，沿用当前值", e);
                return Mono.empty();
            })
            .then();
    }

    private Mono<BasicSettings> refreshSettings() {
        return settingFetcher.fetch("basic", BasicSettings.class)
            .doOnNext(this::applySettings);
    }

    private void applySettings(BasicSettings settings) {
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
        deleteShareAttachments.set(settings == null
            || settings.deleteShareAttachments() == null
            || settings.deleteShareAttachments());
        var trustedRaw = settings == null ? null : settings.trustedProxyCidrs();
        trustedProxyCidrsRaw.set(trustedRaw == null ? "" : trustedRaw);
        trustedProxies.set(parseTrustedProxies(trustedRaw));
        protectImportedAttachments.set(settings != null
            && Boolean.TRUE.equals(settings.protectImportedAttachments()));
        autoCleanOrphanAttachments.set(settings == null
            || settings.autoCleanOrphanAttachments() == null
            || settings.autoCleanOrphanAttachments());
        zipDownloadEnabled.set(settings == null || settings.zipDownloadEnabled() == null
            || settings.zipDownloadEnabled());
        preferCustomDomain.set(settings != null
            && Boolean.TRUE.equals(settings.preferCustomDomain()));
    }

    private static List<ClientIpResolver.Cidr> parseTrustedProxies(String raw) {
        if (!StringUtils.hasText(raw)) {
            return List.of();
        }
        var parsed = new ArrayList<ClientIpResolver.Cidr>();
        var invalid = new ArrayList<String>();
        for (var part : raw.split(",")) {
            var value = part.trim();
            if (value.isEmpty()) {
                continue;
            }
            if (parsed.size() >= MAX_TRUSTED_PROXIES) {
                invalid.add(value);
                continue;
            }
            ClientIpResolver.parseCidr(value)
                .ifPresentOrElse(parsed::add, () -> invalid.add(value));
        }
        if (!invalid.isEmpty()) {
            log.warn("忽略非法可信代理网段: {}", invalid);
        }
        return List.copyOf(parsed);
    }

    /**
     * 直接按插件 ConfigMap 内容刷新内存缓存（不经过 settingFetcher 缓存）。
     * 供 ConfigMap 变更监听与写入路径调用，保证保存设置后无需访问分享页即可即时生效。
     *
     * <p>synchronized 使版本门控与 applySettings 整体原子，避免旧版本通过门控后
     * 晚于新版本写入内存。
     */
    public synchronized void applyConfigMap(ConfigMap configMap) {
        if (configMap == null) {
            // 没有权威来源：保持最后已知值，与 onDelete 语义一致
            log.debug("applyConfigMap 收到 null，保持当前设置");
            return;
        }
        var metadata = configMap.getMetadata();
        var version = metadata == null ? null : metadata.getVersion();
        var createdAt = metadata == null ? null : metadata.getCreationTimestamp();
        if (createdAt != null && appliedCreation != null
            && createdAt.isBefore(appliedCreation)) {
            // 旧世代对象的延迟事件：无论 version 多大都不得覆盖新世代配置
            log.debug("忽略旧世代 ConfigMap 事件: createdAt={} < {}",
                createdAt, appliedCreation);
            return;
        }
        var newGeneration = createdAt != null
            && (appliedCreation == null || createdAt.isAfter(appliedCreation));
        if (!newGeneration && version != null && version < appliedVersion.get()) {
            log.debug("忽略过期的 ConfigMap 版本 {}（已应用 {}）",
                version, appliedVersion.get());
            return;
        }
        var data = configMap.getData();
        var basic = data == null ? null : data.get("basic");
        if (!StringUtils.hasText(basic)) {
            log.debug("ConfigMap 缺少 basic 配置，保留当前设置");
            return;
        }
        BasicSettings settings;
        try {
            settings = MAPPER.readValue(basic, BasicSettings.class);
        } catch (JacksonException e) {
            log.warn("解析插件设置 basic 组失败，沿用当前值", e);
            return;
        }
        if (isBlankSettings(settings)) {
            log.debug("ConfigMap basic 配置为空，保留当前设置");
            return;
        }
        // 配置确认可应用后才推进世代游标与版本门控，避免空/无效配置改动游标
        if (newGeneration) {
            appliedVersion.set(Long.MIN_VALUE);
            appliedCreation = createdAt;
        }
        if (version != null) {
            appliedVersion.accumulateAndGet(version, Math::max);
        }
        applySettings(settings);
    }

    private static boolean isBlankSettings(BasicSettings settings) {
        return settings == null
            || (isBlank(settings.sharePrefix())
                && isBlank(settings.attachmentPolicyName())
                && settings.deleteShareAttachments() == null
                && isBlank(settings.trustedProxyCidrs())
                && settings.protectImportedAttachments() == null
                && settings.autoCleanOrphanAttachments() == null
                && settings.zipDownloadEnabled() == null
                && settings.preferCustomDomain() == null);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** ConfigMap 被删除/重建后重置版本门控，使重建的低版本配置仍可生效。 */
    public synchronized void resetAppliedVersion() {
        appliedVersion.set(Long.MIN_VALUE);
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

    public boolean shouldDeleteShareAttachments() {
        return Boolean.TRUE.equals(deleteShareAttachments.get());
    }

    public List<ClientIpResolver.Cidr> trustedProxies() {
        return trustedProxies.get();
    }

    public String configuredTrustedProxyCidrs() {
        return trustedProxyCidrsRaw.get();
    }

    public boolean shouldProtectImportedAttachments() {
        return Boolean.TRUE.equals(protectImportedAttachments.get());
    }

    /** 后台定时孤儿扫描是否执行；关闭不影响请求级回滚。 */
    public boolean shouldAutoCleanOrphanAttachments() {
        return Boolean.TRUE.equals(autoCleanOrphanAttachments.get());
    }

    public boolean isZipDownloadEnabled() {
        return Boolean.TRUE.equals(zipDownloadEnabled.get());
    }

    public boolean shouldPreferCustomDomain() {
        return Boolean.TRUE.equals(preferCustomDomain.get());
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

    /**
     * 更新存储策略到插件设置 ConfigMap。
     *
     * <p>只覆盖 basic 组内的 attachmentPolicyName，保留 sharePrefix 等其他字段；
     * 空字符串表示清除配置。写入后直接用 {@code client.update} 返回的最新 ConfigMap
     * 调 {@link #applyConfigMap}，不读 settingFetcher（其缓存可能滞后于本次写入）；
     * 版本号单调门控保证 watcher 乱序投递不会把缓存回退到旧值。
     */
    public Mono<Void> updateAttachmentPolicy(String attachmentPolicyName) {
        var value = attachmentPolicyName == null ? "" : attachmentPolicyName.trim();
        return Mono.defer(() -> {
            Mono<Void> validate = Mono.empty();
            if (!value.isEmpty()) {
                validate = client.fetch(Policy.class, value)
                    .switchIfEmpty(Mono.error(new ResponseStatusException(
                        HttpStatus.BAD_REQUEST, "存储策略不存在: " + value)))
                    .then();
            }
            return validate.then(Mono.defer(() ->
                updateBasicSettings(Map.of("attachmentPolicyName", value))));
        });
    }

    /**
     * 更新「删除分享时是否删除附件」开关。
     * 只覆盖 basic 组内的 deleteShareAttachments，保留其他字段。
     */
    public Mono<Void> updateDeleteShareAttachments(boolean delete) {
        return updateBasicSettings(Map.of("deleteShareAttachments", delete));
    }

    /**
     * 原子更新 basic 组内的多个字段：一次 ConfigMap 读改写，避免部分生效。
     * null 条目会被忽略（不会写成空串）；写入成功后用返回的 ConfigMap
     * 直接刷新内存缓存，不再从 settingFetcher 读回。
     */
    public Mono<Void> updateBasicSettings(Map<String, Object> fields) {
        if (fields == null || fields.isEmpty()) {
            return Mono.empty();
        }
        var effective = new LinkedHashMap<String, Object>();
        fields.forEach((field, value) -> {
            if (field != null && value != null) {
                effective.put(field, value);
            }
        });
        if (effective.isEmpty()) {
            return Mono.empty();
        }
        return Mono.defer(() -> writeBasicFields(effective))
            .retryWhen(Retry.backoff(5, Duration.ofMillis(100))
                .filter(ShareSettingsService::isWriteConflict))
            // 直接用写入返回的最新 ConfigMap 刷新缓存，不经 settingFetcher（其缓存可能滞后于本次写入）
            .doOnNext(this::applyConfigMap)
            .then();
    }

    private static boolean isWriteConflict(Throwable e) {
        if (e instanceof OptimisticLockingFailureException) {
            return true;
        }
        var simpleName = e.getClass().getSimpleName();
        return simpleName.contains("Conflict") || simpleName.contains("AlreadyExists");
    }

    private Mono<ConfigMap> writeBasicFields(Map<String, Object> fields) {
        return client.fetch(Plugin.class, ShareManagerConstants.PLUGIN_NAME)
            .switchIfEmpty(Mono.error(new ResponseStatusException(
                HttpStatus.INTERNAL_SERVER_ERROR, "插件未安装")))
            .flatMap(plugin -> {
                var configMapName = plugin.getSpec() == null ? null
                    : plugin.getSpec().getConfigMapName();
                if (!StringUtils.hasText(configMapName)) {
                    return Mono.error(new ResponseStatusException(
                        HttpStatus.INTERNAL_SERVER_ERROR, "插件设置存储未初始化"));
                }
                return client.fetch(ConfigMap.class, configMapName)
                    // ConfigMap 不存在时先创建空壳，后续统一走 update 路径
                    .switchIfEmpty(Mono.defer(() -> createEmptyConfigMap(configMapName)))
                    .flatMap(configMap -> updateBasicFields(configMap, fields));
            });
    }

    private Mono<ConfigMap> createEmptyConfigMap(String configMapName) {
        var configMap = new ConfigMap();
        var metadata = new Metadata();
        metadata.setName(configMapName);
        configMap.setMetadata(metadata);
        configMap.setData(new HashMap<>());
        return client.create(configMap);
    }

    private Mono<ConfigMap> updateBasicFields(ConfigMap configMap,
                                              Map<String, Object> fields) {
        var data = configMap.getData() == null
            ? new HashMap<String, String>()
            : new HashMap<>(configMap.getData());
        var basic = basicNode(data.get("basic"));
        fields.forEach((field, value) -> putBasicValue(basic, field, value));
        data.put("basic", toJson(basic));
        configMap.setData(data);
        return client.update(configMap);
    }

    private static void putBasicValue(ObjectNode basic, String field, Object value) {
        if (value instanceof Boolean flag) {
            basic.put(field, flag.booleanValue());
        } else {
            basic.put(field, value == null ? "" : value.toString());
        }
    }

    private static ObjectNode basicNode(String raw) {
        if (!StringUtils.hasText(raw)) {
            return MAPPER.createObjectNode();
        }
        try {
            var node = MAPPER.readTree(raw);
            if (node != null && node.isObject()) {
                return (ObjectNode) node;
            }
        } catch (JacksonException e) {
            log.warn("插件设置 basic 组不是合法 JSON，将重建");
        }
        return MAPPER.createObjectNode();
    }

    private static String toJson(ObjectNode node) {
        try {
            return MAPPER.writeValueAsString(node);
        } catch (JacksonException e) {
            throw new IllegalStateException("序列化插件设置失败", e);
        }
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
