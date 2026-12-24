package com.pilot.server.model;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.pilot.core.message.Message;
import com.pilot.core.model.ModelCapacity;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.NativeCapability;
import com.pilot.core.model.PhaseRoutingModelClient;
import com.pilot.core.model.ToolDefinition;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * 模型客户端热切换代理：每次调用前比对当前配置与版本号，仅在配置变化时重建底层客户端；
 * 同时支持按模型/预设路由、异构审阅候选挑选以及单次运行级故障转移包装。
 */
public class ModelClientProvider implements ModelClient {

    static final Duration DEFAULT_FAILBACK_COOLDOWN = Duration.ofMinutes(3); // 临时故障切换备用后的默认主模型回探冷却期

    private final ModelSettings settings; // 当前生效的模型配置来源
    private final Function<ModelSettings.Snapshot, ModelClient> factory; // 按配置快照构建底层客户端的工厂
    private final Supplier<String> revision; // 运行选项版本号提供器
    private volatile Function<ModelSettings.Snapshot, List<ModelProfileStore.FallbackTarget>> fallbackChainResolver =
        ignored -> List.of(); // 多级备用预设链解析器
    private volatile Function<String, Optional<ModelSettings.Snapshot>> profileResolver =
        ignored -> Optional.empty(); // 按 ID/名称解析跨供应商预设的解析器
    private volatile Clock clock = Clock.systemUTC(); // 冷却回探使用的时钟
    private volatile Duration failbackCooldown = DEFAULT_FAILBACK_COOLDOWN; // 主模型回探冷却时长
    private volatile AppliedClient applied; // 当前缓存的配置快照与客户端绑定

    public ModelClientProvider(ModelSettings settings, Function<ModelSettings.Snapshot, ModelClient> factory) {
        this(settings, factory, () -> "");
    }

    public ModelClientProvider(ModelSettings settings, Function<ModelSettings.Snapshot, ModelClient> factory,
        Supplier<String> revision) {
        this.settings = Checks.isNotNull(settings, "settings 不能为空");
        this.factory = Checks.isNotNull(factory, "factory 不能为空");
        this.revision = revision == null ? () -> "" : revision;
    }

    @Override
    public boolean disableRejectedNativeTools(Throwable failure) {
        return client().disableRejectedNativeTools(failure);
    }

    /** 缓存参数降级交给当前生效的客户端处理，与 snapshot() 透传的语义一致 */
    @Override
    public boolean disableRejectedCache(Throwable failure) {
        return snapshot().disableRejectedCache(failure);
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
        return client().chat(messages, tools);
    }

    @Override
    public ModelClient snapshot() {
        return client().snapshot();
    }

    @Override
    public ModelProfile profile() {
        return client().profile();
    }

    @Override
    public ModelCapacity capacity() {
        return client().capacity();
    }

    @Override
    public Set<NativeCapability> nativeCapabilities() {
        return client().nativeCapabilities();
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> text) {
        return client().chat(messages, tools, text);
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> text,
        Consumer<String> reasoning) {
        return client().chat(messages, tools, text, reasoning);
    }

    /** 配置单级备用预设解析器，传 null 时关闭自动故障转移 */
    public ModelClientProvider
        withFallback(Function<ModelSettings.Snapshot, Optional<ModelProfileStore.FallbackTarget>> resolver) {
        if (resolver == null) {
            this.fallbackChainResolver = ignored -> List.of();
        } else {
            this.fallbackChainResolver = snap -> resolver.apply(snap).map(List::of).orElseGet(List::of);
        }
        return this;
    }

    /** 配置多级备用预设链：前一级备用预设也不可用时按顺序逐级降级，自动去重防止循环 */
    public ModelClientProvider
        withFallbackChain(Function<ModelSettings.Snapshot, List<ModelProfileStore.FallbackTarget>> resolver) {
        this.fallbackChainResolver = resolver == null ? ignored -> List.of() : resolver;
        return this;
    }

    /** 配置按 ID 或名称查找跨供应商预设的解析器 */
    public ModelClientProvider withProfileResolver(Function<String, Optional<ModelSettings.Snapshot>> resolver) {
        this.profileResolver = resolver == null ? ignored -> Optional.empty() : resolver;
        return this;
    }

    ModelClientProvider withFailbackPolicy(Clock clock, Duration cooldown) {
        this.clock = Checks.isNotNull(clock, "clock 不能为空");
        this.failbackCooldown = Checks.isNotNull(cooldown, "cooldown 不能为空");
        return this;
    }

    /** 为单次运行创建支持自动故障转移与冷却期后自动回切主模型的客户端包装 */
    public ModelClient forRun() {
        return new ModelClientFailover(this, this::client);
    }

    /** 按预设 ID/名称或当前端点模型名解析运行级客户端，并附加自动故障转移能力 */
    public ModelClient forRunModel(String modelOrProfile) {
        ModelClient resolved = clientFor(modelOrProfile);
        return new ModelClientFailover(this, () -> resolved);
    }

    /** 优先解析跨供应商模型预设（按 ID 或名称），未命中时回落为当前端点下切换模型名 */
    public ModelClient clientFor(String modelOrProfile) {
        if (modelOrProfile == null || modelOrProfile.isBlank()) {
            return client();
        }
        String key = modelOrProfile.strip();
        // 先按预设名查，命中时连同那份预设里的地址和凭据一起用。
        Optional<ModelSettings.Snapshot> profileSnap = profileResolver.apply(key);
        if (profileSnap.isPresent()) {
            return factory.apply(profileSnap.get());
        }
        // 找不到预设才当成模型名，沿用当前连接的其他设置。
        ModelSettings.Snapshot current = settings.snapshot();
        if (key.equals(current.model())) {
            return client();
        }
        return factory.apply(current.withChildModel(key));
    }

    /** 在已配置的备用模型预设链中挑选首个与作者模型属于不同家族/供应商的异构客户端，供独立对抗代码审阅复用 */
    public Optional<ModelClient> heterogeneousFallbackFor(ModelProfile authorProfile) {
        if (authorProfile == null) {
            return Optional.empty();
        }
        ModelSettings.Snapshot primarySnap = settings.snapshot();
        List<ModelProfileStore.FallbackTarget> candidates = fallbackChainResolver.apply(primarySnap);
        if (candidates == null || candidates.isEmpty()) {
            return Optional.empty();
        }
        // 排除指回主模型的预设，避免换了名字却还在用同一个目标。
        String primaryKey = ModelClientFailover.targetKey(primarySnap);
        for (ModelProfileStore.FallbackTarget candidate : candidates) {
            if (candidate == null || candidate.snapshot() == null) {
                continue;
            }
            String candidateKey = ModelClientFailover.targetKey(candidate.snapshot());
            if (candidateKey.isEmpty() || candidateKey.equals(primaryKey)) {
                continue;
            }
            // 用实际建出的客户端判断能否提供不同于作者模型的复查视角。
            ModelClient built = factory.apply(candidate.snapshot());
            if (PhaseRoutingModelClient.isHeterogeneous(authorProfile, built.profile())) {
                return Optional.of(built);
            }
        }
        return Optional.empty();
    }

    /** 当前配置快照，供健康检查与设置接口展示 */
    public ModelSettings.Snapshot describe() {
        return settings.snapshot();
    }

    static boolean isFailoverEligible(Throwable failure) {
        return ModelClientFailover.isFailoverEligible(failure, null);
    }

    static boolean isFailoverEligible(Throwable failure, ModelProfile profile) {
        return ModelClientFailover.isFailoverEligible(failure, profile);
    }

    ModelSettings.Snapshot currentSettings() {
        return settings.snapshot();
    }

    List<ModelProfileStore.FallbackTarget> fallbackTargets(ModelSettings.Snapshot snapshot) {
        return fallbackChainResolver.apply(snapshot);
    }

    ModelClient buildClient(ModelSettings.Snapshot snapshot) {
        return factory.apply(snapshot);
    }

    Clock clock() {
        return clock;
    }

    Duration failbackCooldown() {
        return failbackCooldown;
    }

    /** 模型设置和运行参数版本都没变时，继续用现有客户端。 */
    private ModelClient client() {
        ModelSettings.Snapshot current = settings.snapshot();
        AppliedClient local = applied;
        if (local != null && current.equals(local.getSettings())
            && Objects.equals(revision.get(), local.getRevision())) {
            return local.getClient();
        }
        // 等锁时别人可能已经建好了，拿到锁再读一遍配置和缓存。
        synchronized (this) {
            ModelSettings.Snapshot now = settings.snapshot();
            String version = revision.get();
            local = applied;
            if (local == null || !now.equals(local.getSettings()) || !Objects.equals(version, local.getRevision())) {
                local = new AppliedClient(now, version, factory.apply(now));
                applied = local;
            }
            return local.getClient();
        }
    }

    /** 配置快照与对应客户端一次性发布，避免并发读取时把新配置和旧客户端配在一起 */
    @Getter
    private static class AppliedClient {

        private final ModelSettings.Snapshot settings; // 生效的配置快照
        private final String revision; // 运行选项版本号
        private final ModelClient client; // 绑定的底层模型客户端

        private AppliedClient(ModelSettings.Snapshot settings, String revision, ModelClient client) {
            this.settings = settings;
            this.revision = revision;
            this.client = client;
        }
    }
}
