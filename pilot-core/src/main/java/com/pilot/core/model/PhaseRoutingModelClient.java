package com.pilot.core.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.diagnostics.ModelRequestScope;

/**
 * 规划模型与执行模型分离调度客户端。
 *
 * <p>对齐 Antigravity 阶段路由策略：
 * <ol>
 *   <li>初始处于 {@link Phase#PLANNING}，使用推理能力强的规划模型分析代码库并制定计划；</li>
 *   <li>计划落定或进入实际编码阶段后自动切换到更快、更省配额的执行模型（{@link Phase#EXECUTION}）；</li>
 *   <li>当执行模型触发构建/测试失败、连续工具错误或陷入重复卡顿时，自动将控制权交回规划模型
 *       （{@link Phase#REPLAN}）重新诊断与拆解，再交还执行模型推进。</li>
 * </ol>
 */
public final class PhaseRoutingModelClient implements ModelClient {
    private static final Logger LOGGER = LoggerFactory.getLogger(PhaseRoutingModelClient.class);
    private static final int MAX_REPLAN_DIAGNOSTIC_TURNS = 3;
    private static final Set<String> READ_ONLY_DIAGNOSTIC_TOOLS = Set.of(ToolNames.READ_FILE, ToolNames.LIST_DIR,
        ToolNames.SEARCH_TEXT, ToolNames.GLOB_FILES, "code_symbol", "file_outline", "read_tool_output");

    public enum Phase {
        PLANNING, EXECUTION, REPLAN, VERIFY
    }

    public record Transition(Phase from, Phase to, String reason) {
    }

    private final ModelClient plannerClient;
    private final ModelClient executorClient;
    private volatile ModelClient reviewClient;
    private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.PLANNING);
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicInteger plannerTurnsRemaining = new AtomicInteger();
    private final AtomicInteger replanTurnsUsed = new AtomicInteger();
    private final AtomicInteger escalationCount = new AtomicInteger();
    private final List<Transition> transitions = new CopyOnWriteArrayList<>();
    private volatile Consumer<Transition> transitionListener;
    private volatile String previousModel;

    public PhaseRoutingModelClient(ModelClient plannerClient, ModelClient executorClient) {
        this(plannerClient, executorClient, null);
    }

    /** 创建支持独立异构审阅模型的阶段路由客户端。示例：{@code new PhaseRoutingModelClient(planner, executor, reviewer);} */
    public PhaseRoutingModelClient(ModelClient plannerClient, ModelClient executorClient, ModelClient reviewClient) {
        this.plannerClient = Objects.requireNonNull(plannerClient, "plannerClient must not be null");
        this.executorClient = Objects.requireNonNull(executorClient, "executorClient must not be null");
        this.reviewClient = reviewClient;
    }

    /** 从任意 {@link DelegatingModelClient} 包装链（如外层 {@link MeteredModelClient}）中解包出阶段路由器。 */
    public static PhaseRoutingModelClient unwrap(ModelClient client) {
        ModelClient current = client;
        while (current instanceof DelegatingModelClient delegating) {
            current = delegating.delegate();
        }
        return current instanceof PhaseRoutingModelClient router ? router : null;
    }

    public PhaseRoutingModelClient withTransitionListener(Consumer<Transition> listener) {
        this.transitionListener = listener;
        return this;
    }

    /** 绑定专用异构独立代码审阅客户端（可选）。示例：{@code router.withReviewClient(claudeClient);} */
    public PhaseRoutingModelClient withReviewClient(ModelClient reviewClient) {
        this.reviewClient = reviewClient;
        return this;
    }

    /** 返回显式配置的独立审阅客户端（未配置时为 {@code null}）。示例：{@code ModelClient client = router.reviewClient();} */
    public ModelClient reviewClient() {
        return reviewClient;
    }

    /**
     * 选择最适合执行独立对抗 Diff 审阅的客户端：优先显式 {@code reviewClient}，其次跨家族异构的
     * {@code plannerClient} / {@code executorClient}，最后回落 {@code plannerClient}。
     *
     * <p>示例：{@code ModelClient reviewer = router.selectReviewClient(executor);}
     */
    public ModelClient selectReviewClient(ModelClient authorClient) {
        if (reviewClient != null) {
            return reviewClient;
        }
        ModelProfile authorProfile = authorClient == null ? null : authorClient.profile();
        if (authorProfile != null && isHeterogeneous(authorProfile, plannerClient.profile())) {
            return plannerClient;
        }
        if (authorProfile != null && isHeterogeneous(authorProfile, executorClient.profile())) {
            return executorClient;
        }
        return plannerClient;
    }

    /**
     * 判断作者模型与审阅模型是否属于不同模型家族（跨家族对抗审阅），避免同族盲区。
     *
     * <p>示例：{@code boolean crossFamily = PhaseRoutingModelClient.isHeterogeneous(gptProfile, claudeProfile);}
     */
    public static boolean isHeterogeneous(ModelProfile authorProfile, ModelProfile reviewerProfile) {
        if (authorProfile == null || reviewerProfile == null) {
            return false;
        }
        String authorGroup = canonicalFamilyGroup(authorProfile);
        String reviewerGroup = canonicalFamilyGroup(reviewerProfile);
        if (!authorGroup.isEmpty() && !reviewerGroup.isEmpty()) {
            return !authorGroup.equals(reviewerGroup);
        }
        String authorProvider = canonicalProvider(authorProfile.provider());
        String reviewerProvider = canonicalProvider(reviewerProfile.provider());
        if (!authorProvider.isEmpty() && !reviewerProvider.isEmpty() && !authorProvider.equals(reviewerProvider)) {
            return true;
        }
        String authorModel =
            authorProfile.model() == null ? "" : authorProfile.model().strip().toLowerCase(Locale.ROOT);
        String reviewerModel =
            reviewerProfile.model() == null ? "" : reviewerProfile.model().strip().toLowerCase(Locale.ROOT);
        return !authorModel.isEmpty() && !reviewerModel.isEmpty() && !authorModel.equals(reviewerModel);
    }

    private static String canonicalFamilyGroup(ModelProfile profile) {
        String family = profile.modelFamily();
        if (ModelProfile.FAMILY_GPT_5.equals(family) || ModelProfile.FAMILY_GPT_6.equals(family)
            || ModelProfile.FAMILY_CODEX.equals(family) || ModelProfile.supportsOpenAiCacheKey(profile.model())) {
            return ModelProfile.PROVIDER_OPENAI;
        }
        if (!ModelProfile.FAMILY_UNKNOWN.equals(family)) {
            return family;
        }
        return canonicalProvider(profile.provider());
    }

    private static String canonicalProvider(String provider) {
        if (provider == null || provider.isBlank()) {
            return "";
        }
        String normalized = provider.strip().toLowerCase(Locale.ROOT);
        if (ModelProfile.PROVIDER_ANTHROPIC_COMPATIBLE.equals(normalized)) {
            return ModelProfile.PROVIDER_ANTHROPIC;
        }
        if (ModelProfile.PROVIDER_GENERIC.equals(normalized) || ModelProfile.PROVIDER_OPENROUTER.equals(normalized)
            || ModelProfile.AUTO.equals(normalized)) {
            return "";
        }
        return normalized;
    }

    public Phase currentPhase() {
        return phase.get();
    }

    public int escalationCount() {
        return escalationCount.get();
    }

    public List<Transition> transitions() {
        return new ArrayList<>(transitions);
    }

    /** 规划阶段落定（建立计划/发布实施计划或已开始写入代码）后，自动切至执行模型。 */
    public void switchToExecution(String reason) {
        Phase prev = phase.get();
        if (prev == Phase.EXECUTION) {
            return;
        }
        if (prev == Phase.REPLAN && plannerTurnsRemaining.get() > 0) {
            return;
        }
        if (phase.compareAndSet(prev, Phase.EXECUTION)) {
            consecutiveFailures.set(0);
            recordTransition(prev, Phase.EXECUTION, reason);
        }
    }

    /** 执行模型卡住、触发重复提醒或验证持续失败时，立即把控制权交回规划模型重评估。 */
    public void escalateToPlanner(String reason) {
        Phase prev = phase.get();
        consecutiveFailures.set(0);
        plannerTurnsRemaining.set(1);
        replanTurnsUsed.set(0);
        escalationCount.incrementAndGet();
        phase.set(Phase.REPLAN);
        recordTransition(prev, Phase.REPLAN, reason == null || reason.isBlank() ? "执行阶段受阻，交回规划模型" : reason);
    }

    /** 交付前复核/验收阶段切回强规划模型复核结果。 */
    public void enterVerify(String reason) {
        Phase prev = phase.get();
        consecutiveFailures.set(0);
        plannerTurnsRemaining.set(1);
        replanTurnsUsed.set(0);
        phase.set(Phase.VERIFY);
        recordTransition(prev, Phase.VERIFY, reason == null || reason.isBlank() ? "进入交付前复核阶段，切回规划模型" : reason);
    }

    /** 观察每步工具结果以驱动阶段自动流转。 */
    public void onToolOutcome(String toolName, boolean failed, boolean hasCodeChange, boolean verificationFailed) {
        if (verificationFailed) {
            escalateToPlanner("验证失败（" + toolName + "），交回规划模型分析根因");
            return;
        }
        if (failed) {
            int streak = consecutiveFailures.incrementAndGet();
            if (phase.get() == Phase.EXECUTION && streak >= 2) {
                escalateToPlanner("执行阶段连续 " + streak + " 次工具失败（" + toolName + "），交回规划模型调整方案");
            }
            return;
        }
        consecutiveFailures.set(0);
        // 仅当真正开始修改代码时才自动切到执行模型；update_plan / publish_artifact 属于规划期，不得跳过审批提前切走。
        if (hasCodeChange) {
            plannerTurnsRemaining.set(0);
            switchToExecution("已获准进入实施（" + toolName + "），切换至执行模型");
        }
    }

    private ModelClient activeClient() {
        return activeClient(phase.get());
    }

    private ModelClient activeClient(Phase current) {
        return current == Phase.EXECUTION ? executorClient : plannerClient;
    }

    private void afterModelTurn(ModelResponse response) {
        Phase current = phase.get();
        if (current != Phase.REPLAN && current != Phase.VERIFY) {
            return;
        }
        int used = replanTurnsUsed.incrementAndGet();
        if (isReadOnlyDiagnosticTurn(response) && used < MAX_REPLAN_DIAGNOSTIC_TURNS) {
            // 规划模型仅在只读排查根因时保留 REPLAN/VERIFY，避免读完一个文件就被踢回弱执行模型
            plannerTurnsRemaining.set(1);
            return;
        }
        if (plannerTurnsRemaining.decrementAndGet() <= 0) {
            if (phase.compareAndSet(current, Phase.EXECUTION)) {
                String msg = current == Phase.VERIFY ? "规划模型完成交付前复核，交回执行模型" : "规划模型完成重规划，交回执行模型继续执行";
                recordTransition(current, Phase.EXECUTION, msg);
            }
        }
    }

    private static boolean isReadOnlyDiagnosticTurn(ModelResponse response) {
        if (response == null || response.toolCalls() == null || response.toolCalls().isEmpty()) {
            return false;
        }
        for (ToolCall call : response.toolCalls()) {
            if (call == null || !READ_ONLY_DIAGNOSTIC_TOOLS.contains(call.name())) {
                return false;
            }
        }
        return true;
    }

    private void recordTransition(Phase from, Phase to, String reason) {
        Transition transition = new Transition(from, to, reason);
        transitions.add(transition);
        LOGGER.info("模型阶段切换: {} -> {} ({})", from, to, reason);
        Consumer<Transition> listener = this.transitionListener;
        if (listener != null) {
            listener.accept(transition);
        }
    }

    @Override
    public ModelClient snapshot() {
        return this;
    }

    @Override
    public ModelProfile profile() {
        return activeClient().profile();
    }

    @Override
    public ModelCapacity capacity() {
        return activeClient().capacity();
    }

    @Override
    public Set<NativeCapability> nativeCapabilities() {
        return activeClient().nativeCapabilities();
    }

    @Override
    public boolean disableRejectedCache(Throwable failure) {
        return activeClient().disableRejectedCache(failure);
    }

    @Override
    public boolean disableRejectedNativeTools(Throwable failure) {
        return activeClient().disableRejectedNativeTools(failure);
    }

    @Override
    public String failover(Throwable failure) {
        return activeClient().failover(failure);
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
        return invoke(messages, target -> target.chat(prepareOutbound(messages, target), tools));
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta) {
        return invoke(messages, target -> target.chat(prepareOutbound(messages, target), tools, textDelta));
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
        Consumer<String> reasoningDelta) {
        return invoke(messages,
            target -> target.chat(prepareOutbound(messages, target), tools, textDelta, reasoningDelta));
    }

    private ModelResponse invoke(List<Message> messages, java.util.function.Function<ModelClient, ModelResponse> call) {
        Phase activePhase = phase.get();
        ModelClient target = activeClient(activePhase);
        ModelResponse response = ModelRequestScope.withPhase(activePhase.name(), () -> call.apply(target));
        afterModelTurn(response);
        return response;
    }

    private List<Message> prepareOutbound(List<Message> messages, ModelClient target) {
        ModelProfile targetProfile = target.profile();
        String model = targetProfile == null ? "" : targetProfile.model();
        boolean switched = model != null && !model.isBlank() && previousModel != null && !previousModel.equals(model);
        if (model != null && !model.isBlank()) {
            previousModel = model;
        }
        if (!switched) {
            return messages;
        }
        return ReasoningEnvelope.prepareForModelSwitch(messages, targetProfile, model);
    }
}
