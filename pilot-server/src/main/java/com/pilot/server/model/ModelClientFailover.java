package com.pilot.server.model;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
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
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * 单次运行级模型故障转移与冷却回切包装：故障时按备用链逐级降级，不改写全局主配置；
 * 仅对临时性故障在冷却期满后探测主模型健康并在恢复后自动切回。
 */
@Slf4j
class ModelClientFailover implements ModelClient {

    private static final Set<ModelFailureKind> NON_FAILOVER_KINDS = Set.of(ModelFailureKind.INTERRUPTED,
        ModelFailureKind.CONTEXT_OVERFLOW, ModelFailureKind.INVALID_IMAGE, ModelFailureKind.MALFORMED_TOOL_CALL); // 明确不触发主备切换的失败类型
    private static final Set<ModelFailureKind> RETRYABLE_FAILOVER_KINDS =
        Set.of(ModelFailureKind.NETWORK, ModelFailureKind.TRANSIENT, ModelFailureKind.INCOMPLETE); // 允许故障转移的可重试失败类型
    private static final Set<Integer> FAILOVER_HTTP_STATUSES = Set.of(401, 402, 403, 404, 408, 429); // 允许故障转移的 HTTP 状态码
    private static final Set<Integer> PERMANENT_HTTP_STATUSES = Set.of(401, 402, 403, 404); // 不允许自动回探的永久失败状态码

    private final ModelClientProvider provider; // 所属客户端提供器（提供配置、备用链、工厂与回切策略）
    private final Supplier<ModelClient> primarySupplier; // 主模型客户端提供函数
    private final Set<String> triedTargets = new LinkedHashSet<>(); // 本次运行已尝试过的备用目标键，防循环切换
    private volatile ModelClient backup; // 当前生效的备用客户端（未降级时为 null）
    private volatile ModelSettings.Snapshot activeTargetSnapshot; // 当前生效备用目标的配置快照
    private volatile boolean allowFailback; // 是否允许冷却期后自动回探主模型
    private volatile long nextFailbackProbeMs; // 下次允许探测主模型的时间戳（毫秒）

    ModelClientFailover(ModelClientProvider provider, Supplier<ModelClient> primarySupplier) {
        this.provider = Checks.isNotNull(provider, "provider 不能为空");
        this.primarySupplier = Checks.isNotNull(primarySupplier, "primarySupplier 不能为空");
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
        // 原生工具回退属于协议选择层，冻结后的单个协议适配器不知道如何重选路由
        ModelClient active = backup;
        return (active != null ? active : primarySupplier.get()).disableRejectedNativeTools(failure);
    }

    /** 本次运行遇到可切换的故障时，找一个还没试过的备用模型接手。 */
    @Override
    public synchronized String failover(Throwable failure) {
        ModelProfile activeProfile = snapshot().profile();
        if (!isFailoverEligible(failure, activeProfile)) {
            return "";
        }

        // 1. 收集主模型与当前活跃备用目标后续的候选备用链
        ModelSettings.Snapshot primarySnap = provider.currentSettings();
        String primaryKey = targetKey(primarySnap);
        List<ModelProfileStore.FallbackTarget> candidates = collectCandidates(primarySnap);

        // 2. 跳过与主模型相同或本轮已尝试过的目标，防循环降级
        ModelProfileStore.FallbackTarget next = pickNextTarget(candidates, primaryKey);
        if (next == null) {
            return "";
        }

        // 3. 绑定新一跳备用客户端并刷新冷却回探窗口
        boolean firstHop = backup == null;
        triedTargets.add(targetKey(next.snapshot()));
        activeTargetSnapshot = next.snapshot();
        backup = provider.buildClient(next.snapshot());
        if (firstHop) {
            allowFailback = isTransientFailbackEligible(failure, activeProfile);
        }
        nextFailbackProbeMs = provider.clock().millis() + Math.max(0L, provider.failbackCooldown().toMillis());
        log.warn("模型调用失败，本次运行自动故障转移至备用预设（第 {} 级）：name={} model={} endpoint={} allowFailback={}",
            triedTargets.size(), next.name(), next.snapshot().model(), next.snapshot().endpoint(), allowFailback);
        return next.name() + "（" + next.snapshot().model() + "）";
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
        return callWithOptionalFailback(client -> client.chat(messages, tools), null);
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> text) {
        AtomicBoolean emitted = new AtomicBoolean();
        Consumer<String> tracked = trackConsumer(text, emitted);
        return callWithOptionalFailback(client -> client.chat(messages, tools, tracked), emitted);
    }

    /** 正文和推理内容只要有一项发出，换模型重试都可能让用户看到重复内容。 */
    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> text,
        Consumer<String> reasoning) {
        AtomicBoolean emitted = new AtomicBoolean();
        Consumer<String> trackedText = trackConsumer(text, emitted);
        Consumer<String> trackedReasoning = trackConsumer(reasoning, emitted);
        return callWithOptionalFailback(client -> client.chat(messages, tools, trackedText, trackedReasoning), emitted);
    }

    /** 判断指定失败是否适合触发单次运行内主备切换 */
    static boolean isFailoverEligible(Throwable failure, ModelProfile profile) {
        if (failure == null) {
            return false;
        }
        // 优先看已经识别出的失败原因，再用状态码或额度提示补判断。
        ModelFailureKind kind = classifyFailure(failure, profile);
        if (NON_FAILOVER_KINDS.contains(kind)) {
            return false;
        }
        if (RETRYABLE_FAILOVER_KINDS.contains(kind)) {
            return true;
        }
        if (!(failure instanceof ModelClientException mce)) {
            return ModelFailureSignals.billingOrQuota(failure.getMessage());
        }
        int status = mce.statusCode();
        // 请求本身有问题时，换一个服务重发也未必能解决。
        if (status == 400 || status == 422) return false;
        if (FAILOVER_HTTP_STATUSES.contains(status) || status >= 500) return true;
        return ModelFailureSignals.billingOrQuota(failure.getMessage());
    }

    /** 仅临时故障（429/5xx/网络/超时）允许冷却后自动探测回切；认证/余额/模型不存在等永久故障不反复撞墙 */
    static boolean isTransientFailbackEligible(Throwable failure, ModelProfile profile) {
        if (failure == null || ModelFailureSignals.billingOrQuota(failure.getMessage())) {
            return false;
        }
        if (failure instanceof ModelClientException mce && PERMANENT_HTTP_STATUSES.contains(mce.statusCode())) {
            return false;
        }
        ModelFailureKind kind = classifyFailure(failure, profile);
        return RETRYABLE_FAILOVER_KINDS.contains(kind);
    }

    /** 按端点与模型名构造去重键，用于避免备用链命中主模型或形成环路 */
    static String targetKey(ModelSettings.Snapshot snap) {
        if (snap == null) {
            return "";
        }
        String endpoint = snap.endpoint() == null ? "" : snap.endpoint().strip();
        String model = snap.model() == null ? "" : snap.model().strip();
        return endpoint + "\n" + model;
    }

    /** 先看主模型列出的备用项，再接上当前备用模型自己的候选项。 */
    private List<ModelProfileStore.FallbackTarget> collectCandidates(ModelSettings.Snapshot primarySnap) {
        List<ModelProfileStore.FallbackTarget> candidates = new ArrayList<>();
        List<ModelProfileStore.FallbackTarget> fromPrimary = provider.fallbackTargets(primarySnap);
        if (fromPrimary != null) {
            candidates.addAll(fromPrimary);
        }
        if (activeTargetSnapshot == null) return candidates;
        List<ModelProfileStore.FallbackTarget> fromActive = provider.fallbackTargets(activeTargetSnapshot);
        if (fromActive != null) candidates.addAll(fromActive);
        return candidates;
    }

    /** 排除主模型和已经试过的目标，防止几份预设互相指回去。 */
    private ModelProfileStore.FallbackTarget pickNextTarget(List<ModelProfileStore.FallbackTarget> candidates,
        String primaryKey) {
        for (ModelProfileStore.FallbackTarget candidate : candidates) {
            if (candidate == null || candidate.snapshot() == null) {
                continue;
            }
            String key = targetKey(candidate.snapshot());
            if (key.isEmpty() || key.equals(primaryKey) || triedTargets.contains(key)) {
                continue;
            }
            return candidate;
        }
        return null;
    }

    /** 冷却期过后借下一次真实请求试主模型，成功就切回去。 */
    private ModelResponse callWithOptionalFailback(Function<ModelClient, ModelResponse> invocation,
        AtomicBoolean emitted) {
        ModelClient activeBackup = backup;
        if (activeBackup == null) return invocation.apply(primarySupplier.get());
        if (!allowFailback || provider.clock().millis() < nextFailbackProbeMs) return invocation.apply(activeBackup);
        ModelClient primary = primarySupplier.get();
        try {
            ModelResponse recovered = invocation.apply(primary);
            markPrimaryRecovered(activeBackup);
            return recovered;
        } catch (RuntimeException probeFailure) {
            ModelProfile primaryProfile = primary.profile();
            // 主模型回探已流出局部增量后绝不再改用备模型重放，避免前后两段流式输出拼接串台
            if ((emitted != null && emitted.get()) || !isFailoverEligible(probeFailure, primaryProfile)) {
                throw probeFailure;
            }
            recordFailbackProbeFailure(activeBackup, probeFailure, primaryProfile);
            log.debug("主模型冷却期探测仍未恢复，继续使用备用预设：{}", probeFailure.getMessage());
        }
        return invocation.apply(activeBackup);
    }

    /** 确认备用模型没被其他请求换过，才清掉这轮的切换记录。 */
    private synchronized void markPrimaryRecovered(ModelClient activeBackup) {
        if (backup != activeBackup) return;
        backup = null;
        activeTargetSnapshot = null;
        triedTargets.clear();
        allowFailback = false;
        log.info("主模型已恢复健康，本次运行自动切回主模型");
    }

    private synchronized void recordFailbackProbeFailure(ModelClient activeBackup, RuntimeException probeFailure,
        ModelProfile primaryProfile) {
        if (backup != activeBackup) return;
        allowFailback = isTransientFailbackEligible(probeFailure, primaryProfile);
        nextFailbackProbeMs = provider.clock().millis() + Math.max(0L, provider.failbackCooldown().toMillis());
    }

    private static ModelFailureKind classifyFailure(Throwable failure, ModelProfile profile) {
        if (failure instanceof ModelClientException mce) {
            return ModelFailureSignals.classifyClientFailure(mce, profile);
        }
        RuntimeException runtimeFailure = failure instanceof RuntimeException re ? re : new RuntimeException(failure);
        return ModelRetryPolicy.classify(runtimeFailure);
    }

    /** 记住有没有文字已经发给用户，决定失败后还能不能安全重试。 */
    private static Consumer<String> trackConsumer(Consumer<String> delegate, AtomicBoolean emitted) {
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
}
