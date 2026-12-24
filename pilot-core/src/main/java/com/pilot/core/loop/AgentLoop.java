package com.pilot.core.loop;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.block.assembly.AssistantBlockAssembler;
import com.pilot.core.browser.BrowserTool;
import com.pilot.core.event.RunOutcome;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.exec.ExecutionBackends.Selection;
import com.pilot.core.flow.WorkflowGuard;
import com.pilot.core.hook.HookTrustStore;
import com.pilot.core.hook.Hooks;
import com.pilot.core.ledger.LedgerModelProjector;
import com.pilot.core.ledger.RunLedger;
import com.pilot.core.lint.LintGate;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.PhaseRoutingModelClient;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.quality.AdversarialReasoningReviewer;
import com.pilot.core.quality.IndependentCodeReviewer;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.core.trace.TraceRecorder;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 单 Agent 主循环对外入口：负责流式配置、启动与续跑编排，并将运行态管理、上下文适配、模型重试、
 * 工具批调度与完成门禁分别委托给同包 {@code AgentLoop*} 与 {@code LoopModel*} 协作者。
 * 实例持有单轮可变状态，每次运行应新建实例并在独立线程执行
 */
public class AgentLoop {

    /**
     * 默认系统提示词（按空工具集过滤），供无会话场景与测试复用
     */
    public static final String DEFAULT_SYSTEM_PROMPT = LoopPromptCatalog.defaultSystemPrompt();

    /**
     * 循环运行配置：步数保险丝、重复调用提醒/熔断阈值、系统提示词、计划快照源、上下文预算与完成门开关
     */
    public record Config(int maxSteps, int repeatRemindAt, int repeatAbortAt, String systemPrompt,
        Supplier<List<PlanItem>> plan, int contextLimit, boolean completionChecks) {

        public Config(int maxSteps, int repeatedToolCallLimit, String systemPrompt, Supplier<List<PlanItem>> plan,
            int contextLimit, boolean completionChecks) {
            this(maxSteps, 0, repeatedToolCallLimit, systemPrompt, plan, contextLimit, completionChecks);
        }

        public Config {
            Checks.isTrue(maxSteps >= 1, "最大步数必须大于等于 1");
            Checks.isTrue(repeatAbortAt >= 1, "重复熔断阈值必须大于等于 1");
            Checks.isTrue(repeatRemindAt >= 0 && (repeatRemindAt == 0 || repeatRemindAt < repeatAbortAt),
                "重复提醒阈值必须为 0 或小于重复熔断阈值");
            Checks.isNotBlank(systemPrompt, "系统提示词不能为空");
            Checks.isTrue(contextLimit >= 1_000, "上下文预算不能小于 1000");
            plan = plan == null ? List::of : plan;
        }

        public Config(int maxSteps, int repeatedToolCallLimit, String systemPrompt, Supplier<List<PlanItem>> plan) {
            this(maxSteps, 0, repeatedToolCallLimit, systemPrompt, plan, DEFAULT_CONTEXT_LIMIT, true);
        }

        public Config(int maxSteps, int repeatedToolCallLimit, String systemPrompt) {
            this(maxSteps, 0, repeatedToolCallLimit, systemPrompt, List::of, DEFAULT_CONTEXT_LIMIT, true);
        }

        /**
         * 渐进提醒配置：达到 repeatRemindAt 注入提醒，达到 repeatAbortAt 熔断
         */
        public Config(int maxSteps, int repeatRemindAt, int repeatAbortAt, String systemPrompt) {
            this(maxSteps, repeatRemindAt, repeatAbortAt, systemPrompt, List::of, DEFAULT_CONTEXT_LIMIT, true);
        }

        /**
         * 默认配置：步数上限仅作保险丝，实际由上下文预算与重复调用检测约束
         */
        public static Config defaults() {
            return new Config(120, 0, 3, DEFAULT_SYSTEM_PROMPT, List::of, DEFAULT_CONTEXT_LIMIT, true);
        }
    }

    /**
     * 循环终态结果：最终答复文本、失败码（成功为 null）、不含 system 的对话历史、改动文件、验证项与计划快照
     */
    public record Result(String finalText, String failureCode, List<Message> conversation, List<String> changedFiles,
        List<String> checks, List<PlanItem> plan) {

        public Result {
            changedFiles = Copies.list(changedFiles);
            checks = Copies.list(checks);
            plan = Copies.list(plan);
        }

        /**
         * 兼容仅关注最终文本、失败码与对话历史的调用方
         */
        public Result(String finalText, String failureCode, List<Message> conversation) {
            this(finalText, failureCode, conversation, List.of(), List.of(), List.of());
        }

        public boolean failed() {
            return failureCode != null;
        }

        public RunOutcome outcome() {
            return RunOutcome.fromCode(failureCode);
        }
    }

    /**
     * 重试前等待抽象，生产环境休眠，测试可注入即时返回实现
     */
    interface Pause {
        void await(long millis) throws InterruptedException;
    }

    private static final int DEFAULT_CONTEXT_LIMIT = 120_000; // 默认上下文字符预算
    static final int IDLE_OBSERVATION_REMIND_AT = 4; // 连续纯去重无新观察温和提醒阈值
    static final int IDLE_OBSERVATION_ABORT_AT = 10; // 连续纯去重无新观察熔断阈值
    static final int DEFAULT_PHASE_HINT_TURNS = 2; // 阶段尾部提示默认存活的模型请求轮数
    static final String WITHDRAWN_DRAFT_GUIDANCE =
        "[草稿已撤回] 你上一版候选答复已被系统撤回，未展示给用户。请重新输出完整、独立的正式答复（包含全部方案、清单或结论），严禁写“已在上一条给出”“见上文”或仅用简短回顾代替正文。";

    private final AgentLoopState state; // 共享配置与运行状态容器
    private final LoopContextFitter contextFitter; // 上下文窗口与压缩裁剪器
    private final LoopModelCaller modelCaller; // 模型调用与重试自救调度器
    private final AgentLoopRunner runner; // 主循环执行引擎

    public AgentLoop(ModelClient client, ToolRegistry tools, PermissionGate permissionGate, Config config) {
        this(client, tools, permissionGate, ApprovalBroker.denyAll(), config, Cancellation.none());
    }

    public AgentLoop(ModelClient client, ToolRegistry tools, PermissionGate permissionGate, ApprovalBroker approvals,
        Config config) {
        this(client, tools, permissionGate, approvals, config, Cancellation.none());
    }

    public AgentLoop(ModelClient client, ToolRegistry tools, PermissionGate permissionGate, ApprovalBroker approvals,
        Config config, Cancellation cancellation) {
        this(client, tools, permissionGate, approvals, config, cancellation, () -> null);
    }

    public AgentLoop(ModelClient client, ToolRegistry tools, PermissionGate permissionGate, ApprovalBroker approvals,
        Config config, Cancellation cancellation, Supplier<String> pendingInput) {
        this(client, tools, permissionGate, approvals, config, cancellation, pendingInput,
            (call, result, latencyMs) -> {
            }, (Pause)Thread::sleep);
    }

    public AgentLoop(ModelClient client, ToolRegistry tools, PermissionGate permissionGate, ApprovalBroker approvals,
        Config config, Cancellation cancellation, Supplier<String> pendingInput, TraceRecorder traceRecorder) {
        this(client, tools, permissionGate, approvals, config, cancellation, pendingInput, traceRecorder,
            Thread::sleep);
    }

    /**
     * 核心装配构造器：按依赖顺序拼出状态容器、上下文裁剪、模型调用、门禁链和主循环引擎
     */
    AgentLoop(ModelClient client, ToolRegistry tools, PermissionGate permissionGate, ApprovalBroker approvals,
        Config config, Cancellation cancellation, Supplier<String> pendingInput, TraceRecorder traceRecorder,
        Pause retryPause) {
        // 先搭起共享状态容器和上下文裁剪器，并把账本摘要与压缩快照接进去
        this.state = new AgentLoopState(client, tools, permissionGate, approvals, config, cancellation, pendingInput,
            traceRecorder);
        this.contextFitter = new LoopContextFitter(state.getClient(), state.getTools(), state.getConfig(),
            state.getToolExecutor(), state.getObservedCacheHit(),
            new LoopContextFitter.Callbacks(state::getHooks, state::beforeHookGuard, state::requestMessages));
        this.contextFitter
            .setCompactionFactsSupplier(() -> LedgerModelProjector.renderCompactSummary(state.getRunLedger()));
        this.contextFitter.setStateSnapshotSupplier(state::captureCompactionStateSnapshot);

        // 再把上下文支撑与模型调用器接起来，模型重试和取消检查都走 host 回调
        AgentLoopContextSupport contextSupport = new AgentLoopContextSupport(state, contextFitter);
        this.modelCaller = new LoopModelCaller(state.getClient(), state.getTools(), contextFitter,
            contextSupport.createModelCallerHost(), retryPause);

        // 最后串好工具执行、结果记账、独立验证、对抗复核和完成门，交由主引擎驱动
        AgentLoopOutcomeRecorder outcomeRecorder = new AgentLoopOutcomeRecorder(state);
        AgentLoopToolCoordinator toolCoordinator =
            new AgentLoopToolCoordinator(state, contextSupport, outcomeRecorder);
        AgentLoopVerificationGate verificationGate =
            new AgentLoopVerificationGate(state, contextSupport, outcomeRecorder);
        AgentLoopAdversarialGate adversarialGate =
            new AgentLoopAdversarialGate(state, contextFitter, contextSupport);
        AgentLoopCompletionEvaluator completionEvaluator = new AgentLoopCompletionEvaluator(state, contextFitter,
            contextSupport, outcomeRecorder, verificationGate, adversarialGate);
        this.runner = new AgentLoopRunner(state, contextFitter, modelCaller, contextSupport, toolCoordinator,
            completionEvaluator);
    }

    public AgentLoop withPhaseRouter(PhaseRoutingModelClient phaseRouter) {
        state.setPhaseRouter(phaseRouter);
        return this;
    }

    public AgentLoop withWorkflowGuard(WorkflowGuard guard) {
        state.configureWorkflowGuard(guard);
        return this;
    }

    public AgentLoop withIndependentVerificationGate(IndependentVerificationGate gate) {
        state.setIndependentVerificationGate(
            gate == null ? IndependentVerificationGate.disabled()
                : gate.withCancellation(state.getCancellation()::cancelled));
        return this;
    }

    public AgentLoop withObservationMessages(Supplier<String> observations) {
        state.setPendingObservations(observations == null ? () -> "" : observations);
        return this;
    }

    public AgentLoop withOutcomeListener(BiConsumer<ToolCall, ToolExecutor.Outcome> outcomeListener) {
        state.setOutcomeListener(outcomeListener);
        return this;
    }

    public AgentLoop withContextShrinkListener(Runnable listener) {
        contextFitter.setShrinkListener(listener);
        return this;
    }

    public AgentLoop withInitialPhaseHint(String hint) {
        return withInitialPhaseHint(hint, Set.of());
    }

    public AgentLoop withInitialPhaseHint(String hint, Set<String> candidatePaths) {
        refreshPhaseHint(hint, candidatePaths);
        return this;
    }

    public AgentLoop withSteeringHintProvider(Function<String, String> provider) {
        state.setSteeringHintProvider(provider);
        return this;
    }

    public void refreshPhaseHint(String hint) {
        refreshPhaseHint(hint, Set.of());
    }

    public void refreshPhaseHint(String hint, Set<String> candidatePaths) {
        state.getPhaseHint().refresh(hint, candidatePaths);
    }

    public void clearPhaseHint() {
        state.getPhaseHint().clear();
    }

    public Set<String> observedPathsSnapshot() {
        return state.observedPathsSnapshot();
    }

    public AgentLoop withBlockAssembler(AssistantBlockAssembler assembler) {
        if (assembler != null) {
            state.setBlockAssembler(assembler);
        }
        return this;
    }

    public AgentLoop withPendingMessages(Supplier<Message> input) {
        state.setPendingInput(Checks.isNotNull(input, "中途纠偏消息源不能为空"));
        return this;
    }

    public AgentLoop withExecutionPolicy(ExecutionPolicy policy) {
        state.setExecutionPolicy(Checks.isNotNull(policy, "执行策略不能为空"));
        return this;
    }

    public AgentLoop withParallelWorkerScope(Supplier<AutoCloseable> scope) {
        state.setParallelWorkerScope(scope == null ? () -> () -> {
        } : scope);
        return this;
    }

    public AgentLoop withRestoredPaths(Supplier<Set<String>> paths) {
        state.setRestoredPaths(Checks.isNotNull(paths, "已还原路径提供者不能为空"));
        return this;
    }

    public AgentLoop withQualityTexts(Function<String, String> originalText, Function<String, String> currentText) {
        state.configureQualityTexts(originalText, currentText);
        return this;
    }

    public AgentLoop withQualityWorkspace(Path workspace) {
        state.configureQualityWorkspace(workspace);
        return this;
    }

    public AgentLoop withLintGate(LintGate lintGate) {
        state.configureLintGate(lintGate);
        return this;
    }

    public AgentLoop withIndependentCodeReviewer(IndependentCodeReviewer reviewer) {
        state.setIndependentCodeReviewer(reviewer);
        return this;
    }

    public AgentLoop withAdversarialReviewer(AdversarialReasoningReviewer reviewer) {
        state.setAdversarialReviewer(reviewer);
        return this;
    }

    public AgentLoop withToolJournal(String runId, ToolCallJournal journal) {
        state.configureToolJournal(runId, journal);
        return this;
    }

    public AgentLoop withSpilloverDir(Path dir) {
        state.configureSpilloverDir(dir);
        return this;
    }

    public AgentLoop withHooks(Hooks hooks) {
        state.configureHooks(hooks);
        return this;
    }

    public AgentLoop withHookExecution(Selection execution) {
        state.getToolExecutor().withHookExecution(execution);
        return this;
    }

    public AgentLoop withHookTrustStore(HookTrustStore trustStore) {
        state.getToolExecutor().withHookTrustStore(trustStore);
        return this;
    }

    public AgentLoop withRetryBudget(RetryBudget budget) {
        modelCaller.setRetryBudget(budget);
        return this;
    }

    public AgentLoop withTaskContext(Supplier<String> context) {
        state.setTaskContext(Checks.isNotNull(context, "任务上下文提供者不能为空"));
        return this;
    }

    public AgentLoop withCompletionClaim(BooleanSupplier claim) {
        state.setCompletionClaim(Checks.isNotNull(claim, "收尾占位断言不能为空"));
        return this;
    }

    public AgentLoop withCompactionStateOverlay(Supplier<CompactionStateSnapshot> overlaySupplier) {
        state.setCompactionStateOverlay(overlaySupplier == null ? CompactionStateSnapshot::empty : overlaySupplier);
        return this;
    }

    public AgentLoop withConvergenceGuards(ConvergenceGuard unitGuard, ConvergenceGuard e2eGuard) {
        state.configureConvergenceGuards(unitGuard, e2eGuard);
        return this;
    }

    public AgentLoop withReadOnlySession(boolean readOnlySession) {
        state.configureReadOnlySession(readOnlySession);
        return this;
    }

    public AgentLoop withSelfReview(boolean selfReviewEnabled) {
        state.setSelfReviewEnabled(selfReviewEnabled);
        return this;
    }

    public AgentLoop withBoostMode(boolean boostMode) {
        state.configureBoostMode(boostMode);
        return this;
    }

    public AgentLoop withWorktreeSubagentSupported(boolean supported) {
        state.getVerificationLoopTracker().withWorktreeSubagentSupported(supported);
        return this;
    }

    public AgentLoop withScopedRules(Function<List<String>, String> rules) {
        state.setScopedRules(rules == null ? paths -> "" : rules);
        return this;
    }

    AgentLoop withClocks(LongSupplier wallClock, LongSupplier monoClock) {
        modelCaller.setClocks(wallClock, monoClock);
        return this;
    }

    AgentLoop withVerificationLoopTracker(VerificationLoopTracker tracker) {
        state.setVerificationLoopTracker(tracker == null ? new VerificationLoopTracker() : tracker);
        return this;
    }

    /**
     * 触发生命周期钩子（交互模式）
     */
    public Hooks.Result fireLifecycleHook(Hooks.Event event, String target, Map<String, Object> payload,
        Consumer<SessionEvent> events) {
        return fireLifecycleHook(event, target, payload, events, false);
    }

    /**
     * 触发生命周期钩子；nonInteractive 为 true 时跳过人工审批与取消门禁阻断
     */
    public Hooks.Result fireLifecycleHook(Hooks.Event event, String target, Map<String, Object> payload,
        Consumer<SessionEvent> events, boolean nonInteractive) {
        return state.fireLifecycleHook(event, target, payload, events, nonInteractive);
    }

    public boolean hasHooks(Hooks.Event event) {
        return state.getHooks().hasHooks(event);
    }

    public RunLedger ledger() {
        return state.getRunLedger();
    }

    /**
     * 接收浏览器运行态健康信号并直连当前完成门硬门禁
     */
    public void recordBrowserRuntimeHealth(BrowserTool.BrowserRuntimeHealth health) {
        state.recordBrowserRuntimeHealth(health);
    }

    public void recordBrowserRuntimeHealth(int consoleErrors, int pageErrors, int failedRequests,
        Boolean layoutPassed) {
        state.recordBrowserRuntimeHealth(consoleErrors, pageErrors, failedRequests, layoutPassed);
    }

    public void recordBrowserRuntimeHealth(int consoleErrors, int pageErrors, int failedRequests,
        boolean layoutPassed) {
        recordBrowserRuntimeHealth(consoleErrors, pageErrors, failedRequests, Boolean.valueOf(layoutPassed));
    }

    public Result run(String userInput, List<Message> history, Consumer<SessionEvent> events) {
        return run(userInput, history, events, messages -> {
        });
    }

    public Result run(String userInput, List<Message> history, Consumer<SessionEvent> events,
        Consumer<List<Message>> checkpoint) {
        return run(userInput, List.of(), history, events, checkpoint);
    }

    public Result run(String userInput, List<Attachment> attachments, List<Message> history,
        Consumer<SessionEvent> events, Consumer<List<Message>> checkpoint) {
        return run(userInput, attachments, List.of(), history, events, checkpoint);
    }

    // 启动新一轮带用户输入的对话主循环
    public Result run(String userInput, List<Attachment> attachments, List<Integer> imagePositions,
        List<Message> history, Consumer<SessionEvent> events, Consumer<List<Message>> checkpoint) {
        return runner.run(userInput, attachments, imagePositions, history, events, checkpoint);
    }

    public Result resume(List<Message> history, Consumer<SessionEvent> events, Consumer<List<Message>> checkpoint) {
        return resume(history, events, checkpoint, null);
    }

    // 续跑上一轮中断或未完成的任务（不新增用户输入，点“继续”走这里）
    public Result resume(List<Message> history, Consumer<SessionEvent> events, Consumer<List<Message>> checkpoint,
        String goal) {
        return runner.resume(history, events, checkpoint, goal);
    }

    int admissionLimit() {
        return contextFitter.admissionLimit();
    }

    static int verificationTimeoutSeconds(String command) {
        return AgentLoopVerificationGate.verificationTimeoutSeconds(command);
    }

    static int verificationMaxWaits(int timeoutSeconds) {
        return AgentLoopVerificationGate.verificationMaxWaits(timeoutSeconds);
    }

    static boolean isGitDiffCommand(String command) {
        return AgentLoopDiffDetector.isGitDiffCommand(command);
    }

    static boolean isWideOrFullDiffInspection(ToolCall call, Set<String> changedFiles) {
        return AgentLoopDiffDetector.isWideOrFullDiffInspection(call, changedFiles);
    }
}
