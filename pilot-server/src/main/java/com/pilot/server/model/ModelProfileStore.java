package com.pilot.server.model;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.kit.wire.ApiStatus;
import com.pilot.server.config.EndpointSecurity;
import com.pilot.server.store.SettingsStore;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * 多模型配置预设管理（本地 Ollama、免费路由、主力模型、子代理模型等）：
 * API Key 仅持久化在本地 SettingsStore 中，对外仅返回存在态与脱敏掩码。
 */
@Component
@Slf4j
public class ModelProfileStore {

    private static final String KEY_PROFILES = "model.profiles";
    private static final String KEY_ACTIVE = "model.active-profile";
    private static final String KEY_FALLBACK = "model.fallback-profile";
    private static final int MAX_PROFILES = 30; // 允许保存的最大模型预设数
    private static final int MAX_NAME_LENGTH = 60; // 预设名称最大字符长度

    private final SettingsStore store; // 持久化设置存储
    private final ModelSettings models; // 当前生效模型配置
    private final ObjectMapper mapper; // 预设列表 JSON 编解码器
    private final List<StoredProfile> profiles = new ArrayList<>(); // 内存中的有序预设列表
    private String activeProfileId = ""; // 最近一次激活的预设 ID
    private String fallbackProfileId = ""; // 自动故障转移备用预设 ID

    public ModelProfileStore(SettingsStore store, ModelSettings models, ObjectMapper mapper) {
        this.store = Checks.isNotNull(store, "SettingsStore 不能为空");
        this.models = Checks.isNotNull(models, "ModelSettings 不能为空");
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        restore();
    }

    /** 根据当前生效的地址和模型标出正在用的预设，另标出备用项。 */
    public synchronized ProfilesView list() {
        ModelSettings.Snapshot current = models.snapshot();
        String effectiveActive = resolveEffectiveActive(current);
        String effectiveFallback = resolveEffectiveFallback();
        List<ProfileView> views = profiles.stream().map(profile -> toView(profile,
            profile.getId().equals(effectiveActive), profile.getId().equals(effectiveFallback))).toList();
        return new ProfilesView(effectiveActive, effectiveFallback, views);
    }

    /** 保存一套可切换的模型设置，只有勾选立即启用才改当前连接。 */
    public synchronized ProfilesView create(SaveRequest request) {
        Checks.isNotNull(request, "请求体不能为空");
        Checks.isTrue(profiles.size() < MAX_PROFILES, "模型预设数量已达上限（最多 " + MAX_PROFILES + " 个）");
        String name = requireValidName(request.name());
        ensureUniqueName(name, null);
        String endpoint = requireHttpEndpoint(request.endpoint());
        String model = Checks.isNotBlank(request.model(), "模型名称不能为空");
        String apiKey = resolveCreateKey(request);

        // 用独立编号引用预设，以后改名也能找到同一条记录。
        String id = "prof_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        StoredProfile created = new StoredProfile(id, name, endpoint, model, apiKey,
            positiveLong(request.contextTokens()), positiveInt(request.maxOutputTokens()),
            Copies.trimmed(request.childModel()));
        profiles.add(created);
        // 保存预设和切换模型是两件事，不能一新增就切走正在用的模型。
        if (Boolean.TRUE.equals(request.activate())) {
            models.applySnapshot(toSnapshot(created));
            activeProfileId = id;
        }
        persist();
        return list();
    }

    /** 编辑预设时保留没提交的字段，换到其他站点则不能照搬原密钥。 */
    public synchronized ProfilesView update(String id, SaveRequest request) {
        Checks.isNotNull(request, "请求体不能为空");
        int index = requireIndex(id);
        StoredProfile existing = profiles.get(index);
        String name = Texts.isBlank(request.name()) ? existing.getName() : requireValidName(request.name());
        ensureUniqueName(name, existing.getId());
        String endpoint =
            Texts.isBlank(request.endpoint()) ? existing.getEndpoint() : requireHttpEndpoint(request.endpoint());
        String model = Texts.isBlank(request.model()) ? existing.getModel() : request.model().strip();

        // 明确清空优先于填入新值，表单留空时再判断旧密钥还能不能沿用。
        String apiKey;
        if (Boolean.TRUE.equals(request.clearApiKey())) {
            apiKey = "";
        } else if (!Texts.isBlank(request.apiKey())) {
            apiKey = request.apiKey().strip();
        } else {
            apiKey = EndpointSecurity.sameOrigin(existing.getEndpoint(), endpoint) ? existing.getApiKey() : "";
        }
        // 数量没传表示沿用旧值，传了非正数则去掉原来的限制值。
        Long context =
            request.contextTokens() == null ? existing.getContextTokens() : positiveLong(request.contextTokens());
        Integer output =
            request.maxOutputTokens() == null ? existing.getMaxOutputTokens() : positiveInt(request.maxOutputTokens());
        String child = request.childModel() == null ? existing.getChildModel() : request.childModel().strip();

        StoredProfile updated =
            new StoredProfile(existing.getId(), name, endpoint, model, apiKey, context, output, child);
        profiles.set(index, updated);
        // 用户要求马上启用时才把更新后的设置交给当前模型。
        if (Boolean.TRUE.equals(request.activate())) {
            models.applySnapshot(toSnapshot(updated));
            activeProfileId = updated.getId();
        }
        persist();
        return list();
    }

    /** 删除预设后一起清掉引用它的当前和备用标记。 */
    public synchronized ProfilesView delete(String id) {
        int index = requireIndex(id);
        profiles.remove(index);
        if (id.equals(activeProfileId)) {
            activeProfileId = "";
        }
        if (id.equals(fallbackProfileId)) {
            fallbackProfileId = "";
        }
        persist();
        return list();
    }

    /** 先把预设应用到模型，再把它标成当前项。 */
    public synchronized ProfilesView activate(String id) {
        int index = requireIndex(id);
        StoredProfile target = profiles.get(index);
        models.applySnapshot(toSnapshot(target));
        activeProfileId = target.getId();
        persist();
        return list();
    }

    /** 指定或清除主模型失败时自动切换的备用预设；传空或空白表示取消自动故障转移 */
    public synchronized ProfilesView setFallback(String id) {
        if (Texts.isBlank(id)) {
            fallbackProfileId = "";
            persist();
            return list();
        }
        int index = requireIndex(id);
        fallbackProfileId = profiles.get(index).getId();
        persist();
        return list();
    }

    /** 解析当前配置对应的自动故障转移目标；未配置、已删除或与当前模型/端点一致时返回空 */
    public synchronized Optional<FallbackTarget> fallbackTarget(ModelSettings.Snapshot current) {
        if (Texts.isBlank(fallbackProfileId)) {
            return Optional.empty();
        }
        int index = findIndex(fallbackProfileId);
        if (index < 0) {
            return Optional.empty();
        }
        StoredProfile target = profiles.get(index);
        // 即使是两份不同的预设，只要地址和模型相同就不用再试一遍。
        if (current != null && target.getEndpoint().equals(Copies.trimmed(current.endpoint()))
            && target.getModel().equals(Copies.trimmed(current.model()))) {
            return Optional.empty();
        }
        return Optional.of(new FallbackTarget(target.getId(), target.getName(), toSnapshot(target)));
    }

    /** 按预设 ID 或名称查找对应的完整模型快照（支持跨端点规划/执行拆模与定时任务指定档位） */
    public synchronized Optional<ModelSettings.Snapshot> findSnapshot(String idOrName) {
        if (Texts.isBlank(idOrName)) {
            return Optional.empty();
        }
        String target = idOrName.strip();
        for (StoredProfile profile : profiles) {
            if (profile.getId().equals(target) || profile.getName().equalsIgnoreCase(target)) {
                return Optional.of(toSnapshot(profile));
            }
        }
        return Optional.empty();
    }

    /** 只有用户选择继承、而且服务地址同源，才能带上当前密钥。 */
    private String resolveCreateKey(SaveRequest request) {
        if (Boolean.TRUE.equals(request.clearApiKey())) {
            return "";
        }
        if (!Texts.isBlank(request.apiKey())) {
            return request.apiKey().strip();
        }
        if (Boolean.TRUE.equals(request.inheritCurrentKey())) {
            String currentKey = models.snapshot().apiKey();
            return currentKey == null || !EndpointSecurity.sameOrigin(models.snapshot().endpoint(), request.endpoint())
                ? "" : currentKey;
        }
        return "";
    }

    /** 用户可能在预设之外改过连接，原来的选中标记不一定还有效。 */
    private String resolveEffectiveActive(ModelSettings.Snapshot current) {
        if (Texts.isBlank(activeProfileId)) {
            return "";
        }
        for (StoredProfile profile : profiles) {
            if (profile.getId().equals(activeProfileId)) {
                boolean matches = profile.getEndpoint().equals(Copies.trimmed(current.endpoint()))
                    && profile.getModel().equals(Copies.trimmed(current.model()));
                return matches ? profile.getId() : "";
            }
        }
        return "";
    }

    private String resolveEffectiveFallback() {
        return findIndex(fallbackProfileId) >= 0 ? fallbackProfileId : "";
    }

    private int findIndex(String id) {
        if (Texts.isBlank(id)) {
            return -1;
        }
        String needle = id.strip();
        for (int i = 0; i < profiles.size(); i++) {
            if (profiles.get(i).getId().equals(needle)) {
                return i;
            }
        }
        return -1;
    }

    private int requireIndex(String id) {
        int index = findIndex(id);
        Checks.isTrue(index >= 0, () -> new NotFoundException("未找到指定的模型预设: " + id));
        return index;
    }

    /** 改名时排除预设自己，其他名称只差大小写也算重名。 */
    private void ensureUniqueName(String name, String ignoreId) {
        for (StoredProfile profile : profiles) {
            if (profile.getId().equals(ignoreId)) {
                continue;
            }
            Checks.isTrue(!profile.getName().equalsIgnoreCase(name), "预设名称已存在：" + name);
        }
    }

    /** 启动时读回保存的预设，列表损坏也不能挡住服务启动。 */
    private void restore() {
        activeProfileId = store.find(KEY_ACTIVE).orElse("").strip();
        fallbackProfileId = store.find(KEY_FALLBACK).orElse("").strip();
        String raw = store.find(KEY_PROFILES).orElse("");
        if (raw.isBlank()) return;
        List<StoredProfile> loaded;
        try {
            loaded = mapper.readValue(raw, new TypeReference<List<StoredProfile>>() {});
        } catch (RuntimeException e) {
            log.warn("读取模型预设失败，已忽略损坏数据");
            return;
        }
        if (loaded == null) return;
        // 单条缺必要字段就跳过，其他完整预设仍然保留。
        for (StoredProfile item : loaded) {
            if (item == null || Texts.isBlank(item.getId()) || Texts.isBlank(item.getName())
                || Texts.isBlank(item.getEndpoint()) || Texts.isBlank(item.getModel())) {
                continue;
            }
            profiles.add(new StoredProfile(item.getId().strip(), item.getName().strip(),
                item.getEndpoint().strip(), item.getModel().strip(),
                item.getApiKey() == null ? "" : item.getApiKey(), positiveLong(item.getContextTokens()),
                positiveInt(item.getMaxOutputTokens()), Copies.trimmed(item.getChildModel())));
        }
    }

    /** 一起保存预设列表和当前、备用两处选择，没选时写空值。 */
    private void persist() {
        try {
            store.save(KEY_PROFILES, mapper.writeValueAsString(profiles));
            store.save(KEY_ACTIVE, activeProfileId == null ? "" : activeProfileId);
            store.save(KEY_FALLBACK, fallbackProfileId == null ? "" : fallbackProfileId);
        } catch (RuntimeException e) {
            throw new IllegalStateException("保存模型预设失败", e);
        }
    }

    private static ModelSettings.Snapshot toSnapshot(StoredProfile profile) {
        return new ModelSettings.Snapshot(profile.getEndpoint(), profile.getModel(), profile.getApiKey(),
            profile.getContextTokens(), profile.getMaxOutputTokens(), profile.getChildModel());
    }

    /** 返回配置列表时只展示密钥是否设置和遮挡后的样子，完整密钥留在服务端。 */
    private static ProfileView toView(StoredProfile profile, boolean active, boolean fallback) {
        ModelSettings.Snapshot snap = toSnapshot(profile);
        return new ProfileView(profile.getId(), profile.getName(), profile.getEndpoint(), profile.getModel(),
            snap.hasApiKey(), snap.maskedApiKey(), profile.getContextTokens(), profile.getMaxOutputTokens(),
            profile.getChildModel(), active, fallback);
    }

    private static String requireValidName(String name) {
        String trimmed = Checks.isNotBlank(name, "预设名称不能为空");
        Checks.isTrue(trimmed.length() <= MAX_NAME_LENGTH, "预设名称不能超过 " + MAX_NAME_LENGTH + " 个字符");
        return trimmed;
    }

    /** 地址先按 URL 解析，再限定只能用 HTTP 或 HTTPS。 */
    private static String requireHttpEndpoint(String endpoint) {
        String trimmed = Checks.isNotBlank(endpoint, "模型端点不能为空");
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("模型端点不是合法 URL：" + trimmed);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        Checks.isTrue("http".equals(scheme) || "https".equals(scheme), "模型端点必须是 http/https 地址：" + trimmed);
        return trimmed;
    }

    private static Long positiveLong(Long value) {
        return value != null && value > 0 ? value : null;
    }

    private static Integer positiveInt(Integer value) {
        return value != null && value > 0 ? value : null;
    }

    @ApiStatus(value = 404, fallback = "未找到指定的模型预设")
    public static class NotFoundException extends RuntimeException {
        public NotFoundException(String message) {
            super(message);
        }
    }

    public record FallbackTarget(String id, String name, ModelSettings.Snapshot snapshot) {
    }

    public record SaveRequest(String name, String endpoint, String model, String apiKey, Boolean clearApiKey,
        Boolean inheritCurrentKey, Long contextTokens, Integer maxOutputTokens, String childModel, Boolean activate) {
    }

    public record ProfileView(String id, String name, String endpoint, String model, boolean apiKeySet,
        String apiKeyMasked, Long contextTokens, Integer maxOutputTokens, String childModel, boolean active,
        boolean fallback) {
        public ProfileView(String id, String name, String endpoint, String model, boolean apiKeySet,
            String apiKeyMasked, Long contextTokens, Integer maxOutputTokens, String childModel, boolean active) {
            this(id, name, endpoint, model, apiKeySet, apiKeyMasked, contextTokens, maxOutputTokens, childModel, active,
                false);
        }
    }

    public record ProfilesView(String activeProfileId, String fallbackProfileId, List<ProfileView> profiles) {
        public ProfilesView(String activeProfileId, List<ProfileView> profiles) {
            this(activeProfileId, "", profiles);
        }
    }

    /** 本地持久化模型预设条目（保持原 JSON 键名兼容，toString 脱敏密钥） */
    @Getter
    @Setter
    private static class StoredProfile {
        private String id; // 预设唯一 ID
        private String name; // 预设展示名称
        private String endpoint; // 模型接口地址
        private String model; // 模型名称
        private String apiKey; // 本地保存的密钥
        private Long contextTokens; // 自定义上下文窗口上限
        private Integer maxOutputTokens; // 自定义单次输出上限
        private String childModel; // 子代理模型名

        StoredProfile() {
        }

        StoredProfile(String id, String name, String endpoint, String model, String apiKey, Long contextTokens,
            Integer maxOutputTokens, String childModel) {
            this.id = id;
            this.name = name;
            this.endpoint = endpoint;
            this.model = model;
            this.apiKey = apiKey;
            this.contextTokens = contextTokens;
            this.maxOutputTokens = maxOutputTokens;
            this.childModel = childModel;
        }

        @Override
        public String toString() {
            return "StoredProfile[id=" + id + ", name=" + name + ", endpoint=" + endpoint + ", model=" + model
                + ", apiKey=" + (!Texts.isBlank(apiKey) ? "***" : "") + "]";
        }
    }
}
