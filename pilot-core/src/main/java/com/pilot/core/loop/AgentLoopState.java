package com.pilot.core.loop;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.block.assembly.AssistantBlockAssembler;
import com.pilot.core.browser.BrowserTool;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.flow.WorkflowGuard;
import com.pilot.core.hook.Hooks;
import com.pilot.core.ledger.RunLedger;
import com.pilot.core.lint.LintGate;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.PhaseRoutingModelClient;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.quality.AdversarialReasoningReviewer;
import com.pilot.core.quality.IndependentCodeReviewer;
import com.pilot.core.quality.TextChange;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.agent.ReadToolOutputTool;
import com.pilot.core.tool.agent.RecordHypothesisTool;
import com.pilot.core.tool.git.GitDiffTool;
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.core.trace.TraceRecorder;
import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * {@link AgentLoop} 的共享运行配置与单轮可变状态容器，集中承载门禁、钩子、账本与路径快照，
 * 供各同包 {@code AgentLoop*} 协作者低耦合访问
 */
@Slf4j
@Getter
@Setter
class AgentLoopState {

    private final ModelClient client; // 主模型调用客户端
    private final ToolRegistry tools; // 当前可用工具注册表
    private final PermissionGate permissionGate; // 权限校验门
    private final ToolExecutor toolExecutor; // 单个工具执行与审批器
    private final AgentLoop.Config config; // 循环步数、重试与系统提示配置
    private final Cancellation cancellation; // 外部取消与预算看门狗信号
    private final AtomicBoolean observedCacheHit = new AtomicBoolean(); // 本轮是否观测到端点精确缓存命中
    private final RunLedger runLedger = new RunLedger(); // 追加式结构化事实账本
    private final Set<Message> rejectedDrafts = Collections.newSetFromMap(new IdentityHashMap<>()); // 被撤回的候选纯文本草稿
    private final List<String> touchedPaths = new ArrayList<>(); // 本轮读写触碰过的文件路径（锁列表本身）
    private final PhaseHintTracker phaseHint = new PhaseHintTracker(AgentLoop.DEFAULT_PHASE_HINT_TURNS); // 阶段尾部提示追踪器
    private final PlanGate planGate = new PlanGate(); // 多步无计划温和提醒门
    private final RuntimeGuidance.FailureCircuitBreaker failureCircuitBreaker =
        new RuntimeGuidance.FailureCircuitBreaker(); // 同一错误连续失败熔断器
    private final List<LoopMessageSupport.PendingToolImages> pendingToolImages = new ArrayList<>(); // 待随工具批刷出的图片

    private Supplier<Message> pendingInput; // 用户中途插话拉取通道
    private Supplier<String> pendingObservations = () -> ""; // 非中断后台异步观察通道
    private AssistantBlockAssembler blockAssembler = new AssistantBlockAssembler("run"); // 消息块事件装配器
    private volatile CompletionGate completionGate; // 当前运行的收尾门（工具线程也会回写浏览器健康状态）
    private ConvergenceGuard configuredUnitConvergenceGuard; // 自定义单测收敛守卫
    private ConvergenceGuard configuredE2eConvergenceGuard; // 自定义 E2E 收敛守卫
    private boolean readOnlySession; // 是否显式只读会话
    private boolean selfReviewEnabled = true; // 收尾前是否启用模型自审
    private boolean boostMode; // 是否启用 Boost 强对抗模式
    private RecordHypothesisTool hypotheses; // Boost 模式假设记录工具
    private Function<List<String>, String> scopedRules = paths -> ""; // 按触碰路径动态装配的规则文本
    private ExecutionPolicy executionPolicy; // 任务级预算与证据复核策略
    private PhaseRoutingModelClient phaseRouter; // 规划/执行双模型阶段路由器
    private AdversarialReasoningReviewer adversarialReviewer; // 独立异步对抗审查器
    private WorkflowGuard workflowGuard = WorkflowGuard.disabled(); // 强约束工作流守卫
    private IndependentVerificationGate independentVerificationGate = IndependentVerificationGate.disabled(); // 独立验证门禁
    private BiConsumer<ToolCall, ToolExecutor.Outcome> outcomeListener; // 宿主机工具结果监听器
    private Hooks hooks = Hooks.none(); // 生命周期与工具确定性钩子
    private Function<String, String> steeringHintProvider; // 用户插话后重算阶段提示的提供者
    private VerificationLoopTracker verificationLoopTracker = new VerificationLoopTracker(); // 验证失败防空转追踪器
    private Supplier<Set<String>> restoredPaths = Set::of; // 写前快照确认已还原的路径提供者
    private Function<String, String> originalFileText = path -> null; // 写前文件文本读取器
    private Function<String, String> currentFileText = path -> null; // 当前工作区文件文本读取器
    private Path qualityWorkspace; // 质量与 lint 检查工作区根目录
    private LintGate lintGate = LintGate.enabled(); // 代码规范收尾门
    private IndependentCodeReviewer independentCodeReviewer; // 独立语义代码审查器
    private Supplier<AutoCloseable> parallelWorkerScope = () -> () -> {
    }; // 并行工具虚拟线程上下文作用域
    private Supplier<String> taskContext = () -> ""; // 持久化任务上下文提供者
    private Supplier<CompactionStateSnapshot> compactionStateOverlay = CompactionStateSnapshot::empty; // 压缩工作态快照叠加层
    private BooleanSupplier completionClaim = () -> true; // 与消息入口共享的收尾占位断言

    private int emptyBrowserSnapshots; // 连续 0 可交互元素浏览器快照计数
    private int idleDedupRounds; // 连续全量命中未变化缓存轮次计数
    private int lastCompletedPlanSteps; // 上次 update_plan 时已完成步骤数
    private int adversarialChallengeRounds; // 本轮对抗审查已触发质疑轮次
    private CounterexampleTracker counterexample; // Boost 反例实验追踪器
    private String pendingInitialGuidance = ""; // 开跑前注入的一次性引导文案（如续跑提醒）
    private String adversarialNote = ""; // 终态附带的对抗复核摘要说明
    private Map<String, TextChange> adversarialChanges = Map.of(); // 供 Boost 对抗审查消费的文件改动快照
    private boolean editedCodeDirectly; // 是否通过文件编辑工具直接改过源码
    private String activeGoal = ""; // 当前运行目标文本
    private int stopHookBlocks; // 本轮 Stop 钩子已阻断收尾次数
    private LoopContext activeContext; // 当前活跃轮次的上下文引用（取消时读取改动与检查记录）

    // 初始化共享运行态并把纯文本纠偏源包成 Message 供应商、装配默认 ToolExecutor
    AgentLoopState(ModelClient client, ToolRegistry tools, PermissionGate permissionGate, ApprovalBroker approvals,
        AgentLoop.Config config, Cancellation cancellation, Supplier<String> pendingInput, TraceRecorder traceRecorder) {
        // 先校验全部必填底座依赖，避免跑到一半才炸空指针
        Checks.isNotNull(pendingInput, "中途纠偏输入源不能为空");
        Checks.isNotNull(traceRecorder, "工具追踪记录器不能为空");
        this.client = Checks.isNotNull(client, "模型客户端不能为空");
        this.tools = Checks.isNotNull(tools, "工具注册表不能为空");
        this.permissionGate = Checks.isNotNull(permissionGate, "权限门不能为空");
        ApprovalBroker checkedApprovals = Checks.isNotNull(approvals, "审批代理不能为空");
        this.config = Checks.isNotNull(config, "循环配置不能为空");
        this.cancellation = Checks.isNotNull(cancellation, "取消信号不能为空");

        // 统一把外部纯文本插话适配成 Message，再构造本轮专属的工具执行器
        this.pendingInput = () -> {
            String text = pendingInput.get();
            return text == null || text.isBlank() ? null : Message.user(text.strip());
        };
        this.toolExecutor = new ToolExecutor(this.tools, this.permissionGate, checkedApprovals, traceRecorder, hooks);
    }

    // 绑定工作流守卫并同步下发到工具执行器
    void configureWorkflowGuard(WorkflowGuard guard) {
        WorkflowGuard effective = guard == null ? WorkflowGuard.disabled() : guard;
        this.workflowGuard = effective;
        this.toolExecutor.withWorkflowGuard(effective);
    }

    // 配置写前/当前文本读取器，供完成门算 diff 和 lint 基线对比
    void configureQualityTexts(Function<String, String> originalText, Function<String, String> currentText) {
        this.originalFileText = Checks.isNotNull(originalText, "写前文件读取器不能为空");
        this.currentFileText = Checks.isNotNull(currentText, "当前文件读取器不能为空");
        this.lintGate.setOriginalText(this.originalFileText);
    }

    // 设定质量检查工作区目录，并透传给工具执行器
    void configureQualityWorkspace(Path workspace) {
        this.qualityWorkspace = workspace;
        this.toolExecutor.withLint(this.lintGate, workspace);
    }

    // 装配 lint 收尾门并回填写前文本源与工作区
    void configureLintGate(LintGate gate) {
        this.lintGate = gate == null ? LintGate.disabled() : gate;
        this.lintGate.setOriginalText(this.originalFileText);
        this.toolExecutor.withLint(this.lintGate, this.qualityWorkspace);
    }

    // 挂载工具调用日志，并在末尾注册 read_tool_output 方便模型回查溢写长输出
    void configureToolJournal(String runId, ToolCallJournal journal) {
        this.toolExecutor.withJournal(runId, journal);
        if (journal != null) {
            this.tools.remove(ToolNames.READ_TOOL_OUTPUT);
            this.tools.registerTail(new ReadToolOutputTool(journal, this.toolExecutor.spilloverDir()));
        }
    }

    // 配置长输出落盘目录；若还没挂过 read_tool_output 就补注册一个
    void configureSpilloverDir(Path dir) {
        this.toolExecutor.withSpilloverDir(dir);
        if (dir != null && this.tools.find(ToolNames.READ_TOOL_OUTPUT).isEmpty()) {
            this.tools.registerTail(new ReadToolOutputTool(ToolCallJournal.none(), dir));
        }
    }

    // 绑定钩子集合；只读会话自动套上只读限制再交给工具执行器
    void configureHooks(Hooks hooks) {
        Hooks base = hooks == null ? Hooks.none() : hooks;
        this.hooks = this.readOnlySession ? base.withReadOnly(true) : base;
        this.toolExecutor.withHooks(this.hooks);
    }

    // 设置单测与 E2E 收敛守卫，如果完成门已建好则立刻热更新进去
    void configureConvergenceGuards(ConvergenceGuard unitGuard, ConvergenceGuard e2eGuard) {
        this.configuredUnitConvergenceGuard = unitGuard;
        this.configuredE2eConvergenceGuard = e2eGuard;
        CompletionGate gate = this.completionGate;
        if (gate != null) {
            gate.withConvergenceGuards(unitGuard, e2eGuard);
        }
    }

    // 切换只读会话标记并同步收紧已挂钩子的写权限
    void configureReadOnlySession(boolean readOnly) {
        this.readOnlySession = readOnly;
        if (this.hooks != null) {
            this.hooks = this.hooks.withReadOnly(readOnly);
            this.toolExecutor.withHooks(this.hooks);
        }
    }

    // 开启或关闭 Boost 强对抗模式；开启时顺手从工具表里捞出假设记录工具
    void configureBoostMode(boolean enabled) {
        this.boostMode = enabled;
        this.hypotheses =
            enabled && this.tools.find(ToolNames.RECORD_HYPOTHESIS).orElse(null) instanceof RecordHypothesisTool found
                ? found : null;
    }

    /**
     * 每轮主循环启动时重置所有瞬态计数器与阻断状态
     */
    void resetRunState() {
        // 先清零钩子阻断、对抗复核、反例、直接改码和去重空转等本轮瞬态标记
        stopHookBlocks = 0;
        adversarialChallengeRounds = 0;
        counterexample = null;
        adversarialNote = "";
        adversarialChanges = Map.of();
        editedCodeDirectly = false;
        idleDedupRounds = 0;

        // 再把验证追踪器、连败熔断器、沙箱拒绝缓存和外部阻塞状态一并归零
        verificationLoopTracker.reset();
        failureCircuitBreaker.reset();
        toolExecutor.resetSandboxDenials();
        if (completionGate != null) {
            completionGate.clearExternalBlocker();
        }
    }

    void resetEmptyBrowserSnapshots() {
        emptyBrowserSnapshots = 0;
    }

    int incrementEmptyBrowserSnapshots() {
        return ++emptyBrowserSnapshots;
    }

    int incrementIdleDedupRounds() {
        return ++idleDedupRounds;
    }

    int incrementAdversarialChallengeRounds() {
        return ++adversarialChallengeRounds;
    }

    int incrementStopHookBlocks() {
        return ++stopHookBlocks;
    }

    String beforeHookGuard() {
        return cancellation.cancelled() ? "运行已取消" : "";
    }

    boolean isGoalActive() {
        return executionPolicy != null && executionPolicy.goalActive();
    }

    boolean strictCompletionChecks() {
        return config.completionChecks() || isGoalActive();
    }

    // 收尾被打回时切回编码态，并把控制权升级回规划模型定位根因
    void reopenForFix(String reason) {
        workflowGuard.returnToImplementingForFix();
        if (phaseRouter != null) {
            phaseRouter.escalateToPlanner(reason);
        }
    }

    /**
     * 为当前目标构建新的收尾检查门，并按 Goal/自定义配置装配收敛守卫
     */
    CompletionGate createCompletionGate(String goal) {
        CompletionGate gate = new CompletionGate(this::strictCompletionChecks, goal, lintGate,
            () -> readOnlySession || workflowGuard.isConfirmedReadOnly(), selfReviewEnabled)
            .withCommandVerificationAvailable(tools.find(ToolNames.RUN_COMMAND).isPresent())
            .withFileEditingAvailable(tools.names().stream().anyMatch(ToolNames.FILE_EDITS::contains))
            .withDiffInspectionAvailable(
                tools.find(GitDiffTool.NAME).isPresent() || tools.find(ToolNames.RUN_COMMAND).isPresent());
        if (configuredUnitConvergenceGuard != null || configuredE2eConvergenceGuard != null) {
            gate.withConvergenceGuards(configuredUnitConvergenceGuard, configuredE2eConvergenceGuard);
        } else if (isGoalActive()) {
            // Goal 模式面向长周期自主迭代，对齐墙钟容忍度并放宽 zeroEditRerunLimit 避免误杀
            gate.withConvergenceGuards(
                new ConvergenceGuard(ConvergenceGuard.Config.forGate(4, 3, 16,
                    VerificationLoopTracker.DEFAULT_TRACKER_MAX_WALL_CLOCK_MS)),
                new ConvergenceGuard(ConvergenceGuard.Config.forGate(3, 3, 10,
                    VerificationLoopTracker.DEFAULT_TRACKER_MAX_WALL_CLOCK_MS)));
        }
        return gate;
    }

    /**
     * 合并账本工作态快照与外部运行态叠加层，供上下文压缩确定性保留现场
     */
    CompactionStateSnapshot captureCompactionStateSnapshot() {
        CompactionStateSnapshot ledgerSnapshot =
            CompactionStateSnapshot.fromLedger(activeGoal, runLedger, verificationLoopTracker.activeFailureSummary());
        CompactionStateSnapshot overlay;
        try {
            overlay = compactionStateOverlay.get();
        } catch (RuntimeException ignored) {
            overlay = CompactionStateSnapshot.empty();
        }
        return (overlay == null ? CompactionStateSnapshot.empty() : overlay).merge(ledgerSnapshot);
    }

    /**
     * 构造单次请求的只读消息快照，不修改底层历史列表，确保动态引导仅作用于本次调用
     */
    List<Message> requestMessages(List<Message> messages, String guidance) {
        // 先拿一份触碰路径快照，再按当前模型族投影 system 提示词和动态路径规则
        List<String> touched;
        synchronized (touchedPaths) {
            touched = List.copyOf(touchedPaths);
        }
        messages = projectSystemMessage(messages);
        String rules = scopedRules.apply(touched);

        // 如果引导、阶段提示和路径规则全为空就直接返回，避免无谓拷贝拼接
        String activeHint = phaseHint.activeContent();
        boolean hasHint = LoopMessageSupport.hasText(activeHint);
        boolean hasRules = LoopMessageSupport.hasText(rules);
        boolean hasGuidance = LoopMessageSupport.hasText(guidance);
        if (!hasGuidance && !hasRules && !hasHint) return List.copyOf(messages);
        return new RuntimePromptAssembler().assemble(new RuntimePromptAssembler.Input(messages,
            hasGuidance ? guidance : "", hasHint ? activeHint : "", hasRules ? "[路径规则]\n" + rules.strip() : ""));
    }

    // 按当前模型家族动态补丁首条 system 提示词，只在文案真的变化时才复制消息列表
    private List<Message> projectSystemMessage(List<Message> messages) {
        ModelProfile profile = client.profile();
        if (profile == null || messages.isEmpty() || !"system".equals(messages.getFirst().role())) return messages;
        String system = messages.getFirst().content();
        String projected = PromptLibrary.standard().withModelGuidance(system, profile, tools.definitions());
        if (system.equals(projected)) return messages;
        List<Message> copy = new ArrayList<>(messages);
        copy.set(0, Message.system(projected));
        return copy;
    }

    // 记录本轮读写触碰到的文件路径，后续用来按目录匹配 scopedRules
    void recordTouchedPaths(List<String> changedPaths, ToolCall call) {
        synchronized (touchedPaths) {
            touchedPaths.addAll(changedPaths);
            Object readPath = call.args() == null ? null : call.args().get("path");
            if (readPath != null && !readPath.toString().isBlank()) {
                touchedPaths.add(readPath.toString());
            }
        }
    }

    // 线程安全拍一份本轮触碰过的文件路径快照
    Set<String> observedPathsSnapshot() {
        synchronized (touchedPaths) {
            return Set.copyOf(touchedPaths);
        }
    }

    // 把浏览器工具产出的页面健康指标过滤后灌进完成门（过滤掉非检查类的普通导航动作）
    void recordBrowserRuntimeHealth(BrowserTool.BrowserRuntimeHealth health) {
        if (health == null) {
            return;
        }
        boolean cleanPageObservation = !health.observationFailed() && "ok".equals(health.status())
            && ("observe".equals(health.action()) || "snapshot".equals(health.action()));
        if (!health.inspected() && !health.hasRuntimeErrors() && !health.layoutFailed() && !cleanPageObservation) {
            return;
        }
        recordBrowserRuntimeHealth(health.consoleErrors(), health.pageErrors(), health.failedRequests(),
            health.layoutPass());
    }

    // 直接写入浏览器控制台、页面异常、失败请求和布局结果到当前完成门
    void recordBrowserRuntimeHealth(int consoleErrors, int pageErrors, int failedRequests, Boolean layoutPassed) {
        CompletionGate gate = this.completionGate;
        if (gate != null) {
            gate.recordBrowserRuntimeHealth(consoleErrors, pageErrors, failedRequests, layoutPassed);
        }
    }

    /**
     * 仅在端点精确上报缓存命中或写入时置位缓存观测标记
     */
    void noteUsage(ModelUsage usage) {
        if (!usage.exact() || usage.inputTokens() <= 0) {
            return;
        }
        boolean hit = usage.cacheReadObserved() && usage.cachedInputTokens() > 0;
        boolean warmWrite = usage.cacheWriteObserved() && usage.cacheWriteTokens() > 0;
        if (hit || warmWrite) {
            observedCacheHit.set(true);
        }
    }

    /**
     * 安全获取计划快照；读取异常时退化为空计划，避免阻断收尾
     */
    List<PlanItem> planSnapshot() {
        try {
            List<PlanItem> plan = config.plan().get();
            return plan == null ? List.of() : plan;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    // 汇总当前计划的已完成数、未完成步骤与阻塞步骤
    PlanSummary currentPlanSummary() {
        List<PlanItem> plan = planSnapshot();
        int done = (int)plan.stream().filter(PlanItem::done).count();
        List<String> openSteps = plan.stream().filter(PlanItem::open).map(PlanItem::step).toList();
        List<String> blockedSteps = plan.stream().filter(PlanItem::blocked).map(PlanItem::step).toList();
        return new PlanSummary(plan, done, openSteps, blockedSteps);
    }

    /**
     * 投影落盘与对外返回的对话历史：去掉首位 system 消息并过滤已被撤回的候选草稿
     */
    List<Message> conversation(List<Message> messages) {
        List<Message> tail = messages.subList(1, messages.size());
        if (rejectedDrafts.isEmpty()) {
            return List.copyOf(tail);
        }
        return tail.stream().filter(msg -> !rejectedDrafts.contains(msg)).toList();
    }

    // 静默兜底落盘，避免持久化偶发故障把主循环打崩
    void safeCheckpoint(Consumer<List<Message>> checkpoint, List<Message> messages) {
        try {
            checkpoint.accept(conversation(messages));
        } catch (RuntimeException ignored) {
            // 记忆落盘失败不应中断当前运行
        }
    }

    // 统一转发生命周期钩子调用，非交互模式跳过取消拦截
    Hooks.Result fireLifecycleHook(Hooks.Event event, String target, Map<String, Object> payload,
        Consumer<SessionEvent> events, boolean nonInteractive) {
        Consumer<SessionEvent> sink = events == null ? ignored -> {
        } : events;
        Supplier<String> guard = nonInteractive ? () -> "" : this::beforeHookGuard;
        return toolExecutor.runLifecycleHook(event, target, payload, sink, guard, nonInteractive);
    }

    // 循环退出时上报 SessionEnd 钩子（携带终态码、改动与检查清单），异常仅记警告不影响返回
    void fireSessionEndHook(LoopContext context, AgentLoop.Result outcome) {
        if (hooks == null || !hooks.hasHooks(Hooks.Event.SESSION_END)) {
            return;
        }
        String failureCode = outcome == null ? (cancellation.cancelled() ? RunFailureCode.CANCELLED.name() : "")
            : (outcome.failureCode() == null ? "" : outcome.failureCode());
        String status = failureCode.isEmpty() ? "completed" : failureCode.toLowerCase(Locale.ROOT);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", status);
        payload.put("failure_code", failureCode);
        payload.put("message_count", context.messages().size());
        payload.put("changed_files", List.copyOf(context.changedFiles()));
        payload.put("checks", List.copyOf(context.checks()));
        try {
            // SessionEnd 在用户取消时以非交互模式执行，避免 finally 阻塞等待弹窗审批
            toolExecutor.runLifecycleHook(Hooks.Event.SESSION_END, "session", payload, context.events(), () -> "",
                cancellation.cancelled());
        } catch (RuntimeException e) {
            log.warn("SessionEnd 钩子执行失败: {}", e.getMessage());
        }
    }
}
