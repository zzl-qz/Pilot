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

import com.pilot.core.loop.ModelRetryPolicy;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelCapacity;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelClientException;
import com.pilot.core.model.ModelFailureKind;
import com.pilot.core.model.ModelFailureSignals;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.NativeCapability;
import com.pilot.core.model.ToolDefinition;

import lombok.extern.slf4j.Slf4j;

/**
 * 模型客户端代理：每次调用前比对当前配置，变了就用新配置重建底层客户端。
 *
 * <p>这样改模型 / 端点 / API Key 不需要重启服务；配置没变时直接复用已有实例，
 * 不会每次请求都新建 HTTP 客户端。
 */
@Slf4j
public final class ModelClientProvider implements ModelClient {
    static final Duration DEFAULT_FAILBACK_COOLDOWN = Duration.ofMinutes(3);

    private final ModelSettings settings;
    private final Function<ModelSettings.Snapshot, ModelClient> factory;
    private final java.util.function.Supplier<String> revision;
    private volatile Function<ModelSettings.Snapshot, Optional<ModelProfileStore.FallbackTarget>> fallbackResolver =
        ignored -> Optional.empty();
    private volatile Function<String, Optional<ModelSettings.Snapshot>> profileResolver = ignored -> Optional.empty();
    private volatile Clock clock = Clock.systemUTC();
    private volatile Duration failbackCooldown = DEFAULT_FAILBACK_COOLDOWN;

    /** 配置与对应客户端一次性发布，避免并发读取时把新配置和旧客户端配在一起。 */
    private record AppliedClient(ModelSettings.Snapshot settings, String revision, ModelClient client) {
    }

    private volatile AppliedClient applied;

    public ModelClientProvider(ModelSettings settings, Function<ModelSettings.Snapshot, ModelClient> factory) {
        this(settings, factory, () -> "");
    }

    public ModelClientProvider(ModelSettings settings, Function<ModelSettings.Snapshot, ModelClient> factory,
        java.util.function.Supplier<String> revision) {
        this.settings = Objects.requireNonNull(settings, "settings must not be null");
        this.factory = Objects.requireNonNull(factory, "factory must not be null");
        this.revision = revision;
    }

    @Override
    public boolean disableRejectedNativeTools(Throwable failure) {
        return client().disableRejectedNativeTools(failure);
    }

    /** 缓存参数降级交给当前生效的客户端处理，与 {@link #snapshot()} 透传的语义一致。 */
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
    public com.pilot.core.model.ModelProfile profile() {
        return client().profile();
    }

    @Override
    public ModelCapacity capacity() {
        return client().capacity();
    }

    @Override
    public java.util.Set<com.pilot.core.model.NativeCapability> nativeCapabilities() {
        return client().nativeCapabilities();
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools,
        java.util.function.Consumer<String> text) {
        return client().chat(messages, tools, text);
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools,
        java.util.function.Consumer<String> text, java.util.function.Consumer<String> reasoning) {
        return client().chat(messages, tools, text, reasoning);
    }

    public ModelClientProvider
        withFallback(Function<ModelSettings.Snapshot, Optional<ModelProfileStore.FallbackTarget>> resolver) {
        this.fallbackResolver = resolver == null ? ignored -> Optional.empty() : resolver;
        return this;
    }

    public ModelClientProvider withProfileResolver(Function<String, Optional<ModelSettings.Snapshot>> resolver) {
        this.profileResolver = resolver == null ? ignored -> Optional.empty() : resolver;
        return this;
    }

    ModelClientProvider withFailbackPolicy(Clock clock, Duration cooldown) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.failbackCooldown = Objects.requireNonNull(cooldown, "cooldown must not be null");
        return this;
    }

    /**
     * 为单次运行创建支持自动故障转移与冷却期后自动回切主模型的客户端包装：正常时随主配置热更新，
     * 触发限流/额度耗尽/服务故障且配置了备用预设时，仅在本次运行内切换到备用预设，不影响其他会话或全局主配置；
     * 若故障属于临时限流/5xx/网络抖动，冷却期满后自动探测主模型健康并在恢复后无缝切回。
     */
    public ModelClient forRun() {
        return new RunFailoverClient(this::client);
    }

    /**
     * 按预设 ID/名称或当前端点模型名解析运行级客户端：若命中跨端点/跨供应商模型预设，
     * 直接用该预设的 endpoint + apiKey + model 构建客户端；否则在当前端点切换模型名。
     */
    public ModelClient forRunModel(String modelOrProfile) {
        ModelClient resolved = clientFor(modelOrProfile);
        return new RunFailoverClient(() -> resolved);
    }

    /** 优先解析跨供应商模型预设（按 ID 或名称），未命中时回落为当前端点下切换模型名。 */
    public ModelClient clientFor(String modelOrProfile) {
        if (modelOrProfile == null || modelOrProfile.isBlank()) {
            return client();
        }
        String key = modelOrProfile.strip();
        Optional<ModelSettings.Snapshot> profileSnap = profileResolver.apply(key);
        if (profileSnap.isPresent()) {
            return factory.apply(profileSnap.get());
        }
        ModelSettings.Snapshot current = settings.snapshot();
        if (key.equals(current.model())) {
            return client();
        }
        return factory.apply(current.withChildModel(key));
    }

    static boolean isFailoverEligible(Throwable failure) {
        if (failure == null) {
            return false;
        }
        RuntimeException runtimeFailure = failure instanceof RuntimeException re ? re : new RuntimeException(failure);
        ModelFailureKind kind = ModelRetryPolicy.classify(runtimeFailure);
        if (kind == ModelFailureKind.INTERRUPTED || kind == ModelFailureKind.CONTEXT_OVERFLOW
            || kind == ModelFailureKind.INVALID_IMAGE || kind == ModelFailureKind.MALFORMED_TOOL_CALL) {
            return false;
        }
        if (kind == ModelFailureKind.NETWORK || kind == ModelFailureKind.TRANSIENT
            || kind == ModelFailureKind.INCOMPLETE) {
            return true;
        }
        if (failure instanceof ModelClientException mce) {
            int status = mce.statusCode();
            if (status == 400 || status == 422) {
                return false;
            }
            if (status == 401 || status == 402 || status == 403 || status == 404 || status == 408 || status == 429
                || status >= 500) {
                return true;
            }
        }
        return ModelFailureSignals.billingOrQuota(failure.getMessage());
    }

    /** 仅临时故障（429/5xx/网络/超时）允许冷却后自动探测回切；认证/余额/模型不存在等永久故障不反复撞墙。 */
    private static boolean isTransientFailbackEligible(Throwable failure) {
        if (failure == null || ModelFailureSignals.billingOrQuota(failure.getMessage())) {
            return false;
        }
        if (failure instanceof ModelClientException mce) {
            int status = mce.statusCode();
            if (status == 401 || status == 402 || status == 403 || status == 404) {
                return false;
            }
        }
        RuntimeException runtimeFailure = failure instanceof RuntimeException re ? re : new RuntimeException(failure);
        ModelFailureKind kind = ModelRetryPolicy.classify(runtimeFailure);
        return kind == ModelFailureKind.TRANSIENT || kind == ModelFailureKind.NETWORK
            || kind == ModelFailureKind.INCOMPLETE;
    }

    private final class RunFailoverClient implements ModelClient {
        private final Supplier<ModelClient> primarySupplier;
        private volatile ModelClient backup;
        private volatile boolean allowFailback;
        private volatile long nextFailbackProbeMs;

        RunFailoverClient(Supplier<ModelClient> primarySupplier) {
            this.primarySupplier = primarySupplier;
        }

        @Override
        public ModelClient snapshot() {
            ModelClient active = backup;
            return (active != null ? active : primarySupplier.get()).snapshot();
        }

        @Override
        public ModelProfile profile() {
            return snapshot().profile();
        }

        @Override
        public ModelCapacity capacity() {
            return snapshot().capacity();
        }

        @Override
        public Set<NativeCapability> nativeCapabilities() {
            return snapshot().nativeCapabilities();
        }

        @Override
        public boolean disableRejectedCache(Throwable failure) {
            return snapshot().disableRejectedCache(failure);
        }

        @Override
        public boolean disableRejectedNativeTools(Throwable failure) {
            // 原生工具回退属于协议选择层，冻结后的单个协议适配器不知道如何重选路由。
            ModelClient active = backup;
            return (active != null ? active : primarySupplier.get()).disableRejectedNativeTools(failure);
        }

        @Override
        public synchronized String failover(Throwable failure) {
            if (backup != null || !isFailoverEligible(failure)) {
                return "";
            }
            Optional<ModelProfileStore.FallbackTarget> resolved = fallbackResolver.apply(settings.snapshot());
            if (resolved.isEmpty()) {
                return "";
            }
            ModelProfileStore.FallbackTarget target = resolved.get();
            backup = factory.apply(target.snapshot());
            allowFailback = isTransientFailbackEligible(failure);
            nextFailbackProbeMs = clock.millis() + Math.max(0L, failbackCooldown.toMillis());
            log.warn("主模型调用失败，本次运行自动故障转移至备用预设：name={} model={} endpoint={} allowFailback={}", target.name(),
                target.snapshot().model(), target.snapshot().endpoint(), allowFailback);
            return target.name() + "（" + target.snapshot().model() + "）";
        }

        @Override
        public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
            return callWithOptionalFailback(client -> client.chat(messages, tools), null);
        }

        @Override
        public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> text) {
            java.util.concurrent.atomic.AtomicBoolean emitted = new java.util.concurrent.atomic.AtomicBoolean();
            Consumer<String> tracked = trackConsumer(text, emitted);
            return callWithOptionalFailback(client -> client.chat(messages, tools, tracked), emitted);
        }

        @Override
        public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> text,
            Consumer<String> reasoning) {
            java.util.concurrent.atomic.AtomicBoolean emitted = new java.util.concurrent.atomic.AtomicBoolean();
            Consumer<String> trackedText = trackConsumer(text, emitted);
            Consumer<String> trackedReasoning = trackConsumer(reasoning, emitted);
            return callWithOptionalFailback(client -> client.chat(messages, tools, trackedText, trackedReasoning),
                emitted);
        }

        private static Consumer<String> trackConsumer(Consumer<String> delegate,
            java.util.concurrent.atomic.AtomicBoolean emitted) {
            if (delegate == null) {
                return null;
            }
            return chunk -> {
                if (chunk != null && !chunk.isEmpty()) {
                    emitted.set(true);
                }
                delegate.accept(chunk);
            };
        }

        private ModelResponse callWithOptionalFailback(Function<ModelClient, ModelResponse> invocation,
            java.util.concurrent.atomic.AtomicBoolean emitted) {
            ModelClient activeBackup = backup;
            if (activeBackup == null) {
                return invocation.apply(primarySupplier.get());
            }
            if (allowFailback && clock.millis() >= nextFailbackProbeMs) {
                ModelClient primary = primarySupplier.get();
                try {
                    ModelResponse recovered = invocation.apply(primary);
                    synchronized (this) {
                        if (backup == activeBackup) {
                            backup = null;
                            allowFailback = false;
                            log.info("主模型已恢复健康，本次运行自动切回主模型");
                        }
                    }
                    return recovered;
                } catch (RuntimeException probeFailure) {
                    // 主模型回探已流出局部增量后绝不再改用备模型重放，避免前后两段流式输出拼接串台
                    if ((emitted != null && emitted.get()) || !isFailoverEligible(probeFailure)) {
                        throw probeFailure;
                    }
                    synchronized (this) {
                        if (backup == activeBackup) {
                            allowFailback = isTransientFailbackEligible(probeFailure);
                            nextFailbackProbeMs = clock.millis() + Math.max(0L, failbackCooldown.toMillis());
                        }
                    }
                    log.debug("主模型冷却期探测仍未恢复，继续使用备用预设：{}", probeFailure.getMessage());
                }
            }
            return invocation.apply(activeBackup);
        }
    }

    /** 当前配置快照，供健康检查与设置接口展示。 */
    public ModelSettings.Snapshot describe() {
        return settings.snapshot();
    }

    private ModelClient client() {
        ModelSettings.Snapshot current = settings.snapshot();
        AppliedClient local = applied;
        if (local != null && current.equals(local.settings()) && Objects.equals(revision.get(), local.revision())) {
            return local.client();
        }
        synchronized (this) {
            ModelSettings.Snapshot now = settings.snapshot();
            String version = revision.get();
            local = applied;
            if (local == null || !now.equals(local.settings()) || !Objects.equals(version, local.revision())) {
                local = new AppliedClient(now, version, factory.apply(now));
                applied = local;
            }
            return local.client();
        }
    }
}
