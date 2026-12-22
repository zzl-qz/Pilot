package com.pilot.core.loop;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntPredicate;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.slf4j.LoggerFactory;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.block.assembly.AssistantBlockAssembler;
import com.pilot.core.browser.BrowserTool;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunOutcome;
import com.pilot.core.event.RunSteered;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.exec.ExecutionBackends.Selection;
import com.pilot.core.flow.WorkflowGuard;
import com.pilot.core.hook.HookTrustStore;
import com.pilot.core.hook.Hooks;
import com.pilot.core.ledger.LedgerEntry;
import com.pilot.core.ledger.LedgerModelProjector;
import com.pilot.core.ledger.RunLedger;
import com.pilot.core.ledger.ToolOutcome;
import com.pilot.core.lint.LintGate;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.PhaseRoutingModelClient;
import com.pilot.core.model.RequestBudget;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.quality.AdversarialReasoningReviewer;
import com.pilot.core.quality.IndependentCodeReviewer;
import com.pilot.core.quality.TextChange;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.agent.ReadToolOutputTool;
import com.pilot.core.tool.agent.RecordHypothesisTool;
import com.pilot.core.tool.code.CodeDiagnosticsTool;
import com.pilot.core.tool.code.LocalCodeChecker;
import com.pilot.core.tool.git.GitDiffTool;
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.core.trace.TraceRecorder;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 单 Agent 循环：请求模型 → 解析工具调用 → 执行工具 → 回填结果 → 继续，直到模型给出纯文本答复。
 *
 * <p>循环本身不关心会话：它只把协议事件交给 {@code events} 回调，
 * 由接入层补上 sessionId / runId 并写入 {@code SessionService}。
 *
 * <p>工具权限、审批挂起与执行细节在 {@link ToolExecutor}。
 * 本类有可变状态，一次运行请创建一个实例；运行应放到独立线程。
 */
public final class AgentLoop {
    /**
     * 默认系统提示词，正文在 {@code prompts/system/*.md}。生产路径由 {@code AgentRunService}
     * 用工作区名等信息重新渲染；这里保留给无会话场景与测试。
     *
     * <p>按空工具集过滤：默认场景没有注册任何工具，条件注册的段落（技能目录、子代理、
     * 并行派发）随之消失——工具不存在，用法教学就不进提示词，也无需提供技能目录变量。
     */
    public static final String DEFAULT_SYSTEM_PROMPT = LoopPromptCatalog.defaultSystemPrompt();

    /**
     * @param repeatRemindAt       相同调用连续得到相同结果达到该次数时注入提醒；0 表示不提醒
     * @param repeatAbortAt         相同失败调用连续重复达到该次数时硬熔断（非失败重复调用的安全上限为 {@code max(repeatAbortAt * 2, 12)}）
     * @param plan                  当前计划快照；启用完成检查时未完成项阻止成功收尾
     * @param contextLimit          上下文预算（按字符估算）；太小会频繁压缩、丢细节
     */
    public record Config(int maxSteps, int repeatRemindAt, int repeatAbortAt, String systemPrompt,
        Supplier<List<PlanItem>> plan, int contextLimit, boolean completionChecks) {
        public Config(int maxSteps, int repeatedToolCallLimit, String systemPrompt, Supplier<List<PlanItem>> plan,
            int contextLimit, boolean completionChecks) {
            this(maxSteps, 0, repeatedToolCallLimit, systemPrompt, plan, contextLimit, completionChecks);
        }

        public Config {
            Checks.isTrue(maxSteps >= 1, () -> new IllegalArgumentException("maxSteps must be >= 1"));
            Checks.isTrue(repeatAbortAt >= 1, () -> new IllegalArgumentException("repeatAbortAt must be >= 1"));
            Checks.isTrue(repeatRemindAt >= 0 && (repeatRemindAt == 0 || repeatRemindAt < repeatAbortAt),
                () -> new IllegalArgumentException("repeatRemindAt must be 0 (disabled) or less than repeatAbortAt"));
            Checks.isNotBlank(systemPrompt, () -> new IllegalArgumentException("systemPrompt must not be blank"));
            Checks.isTrue(contextLimit >= 1_000, () -> new IllegalArgumentException("contextLimit must be >= 1000"));
            plan = plan == null ? List::of : plan;
        }

        public Config(int maxSteps, int repeatedToolCallLimit, String systemPrompt, Supplier<List<PlanItem>> plan) {
            this(maxSteps, 0, repeatedToolCallLimit, systemPrompt, plan, DEFAULT_CONTEXT_LIMIT, true);
        }

        public Config(int maxSteps, int repeatedToolCallLimit, String systemPrompt) {
            this(maxSteps, 0, repeatedToolCallLimit, systemPrompt, List::of, DEFAULT_CONTEXT_LIMIT, true);
        }

        /** 渐进提醒：达到 {@code repeatRemindAt} 提醒，达到 {@code repeatAbortAt} 中断。 */
        public Config(int maxSteps, int repeatRemindAt, int repeatAbortAt, String systemPrompt) {
            this(maxSteps, repeatRemindAt, repeatAbortAt, systemPrompt, List::of, DEFAULT_CONTEXT_LIMIT, true);
        }

        /**
         * 默认步数只作为保险丝：真正约束模型的是上下文预算（{@code compact}）与
         * 重复工具调用检测，触顶后对话历史仍会保留，可以继续下一轮。
         */
        public static Config defaults() {
            return new Config(120, 0, 3, DEFAULT_SYSTEM_PROMPT, List::of, DEFAULT_CONTEXT_LIMIT, true);
        }
    }

    /**
     * @param finalText    成功时的最终文本
     * @param failureCode  失败码；成功为 {@code null}
     * @param conversation 本次运行后的对话历史（不含 system 消息），可用于同一会话的下一轮
     * @param changedFiles 本轮改过的文件（失败/部分交付也要保留）
     * @param checks       本轮跑过的验证项（失败/部分交付也要保留）
     * @param plan         运行结束时的计划快照
     */
    public record Result(String finalText, String failureCode, List<Message> conversation, List<String> changedFiles,
        List<String> checks, List<PlanItem> plan) {
        public Result {
            changedFiles = Copies.list(changedFiles);
            checks = Copies.list(checks);
            plan = Copies.list(plan);
        }

        /** 兼容只关心文本/失败码/历史的调用方。 */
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

    private static final int DEFAULT_CONTEXT_LIMIT = 120_000;
    /** 非失败类相同工具调用连续重复的兜底熔断下限，避免失控模型空转耗尽 maxSteps。 */
    private static final int MIN_NON_ERROR_REPEAT_ABORT = 12;
    private static final int MAX_EMPTY_BROWSER_SNAPSHOTS = 3;
    /** 连续多少轮仅返回去重缓存结果时给出温和提醒，避免正常复核被误中断。 */
    static final int IDLE_OBSERVATION_REMIND_AT = 4;
    /** 连续多少轮纯去重零新观察后触发兜底熔断，避免失控模型无限空转。 */
    static final int IDLE_OBSERVATION_ABORT_AT = 10;
    /** 阶段尾部候选提示默认存活的模型请求次数；进入探索或首次编辑后立即清退以保持前缀 append_only。 */
    static final int DEFAULT_PHASE_HINT_TURNS = 2;
    /** 纯文本草稿被完成门/审查打回撤回时，向下一轮明确告知用户未看到上一版，禁止引用「上一条」。 */
    static final String WITHDRAWN_DRAFT_GUIDANCE =
        "[草稿已撤回] 你上一版候选答复已被系统撤回，未展示给用户。" + "请重新输出完整、独立的正式答复（包含全部方案、清单或结论），严禁写“已在上一条给出”“见上文”或仅用简短回顾代替正文。";

    private final ModelClient client;
    private final ToolRegistry tools;
    private final PermissionGate permissionGate;
    /** 本 run 是否已观测到端点缓存命中；兼容网关据此决定摘要是否值得复用前缀。 */
    private final AtomicBoolean observedCacheHit = new AtomicBoolean();
    private final ToolExecutor toolExecutor;
    private final LoopContextFitter contextFitter;
    private final LoopModelCaller modelCaller;
    private final Config config;
    private final Cancellation cancellation;
    private Supplier<Message> pendingInput;
    private Supplier<String> pendingObservations = () -> "";
    /** 助手消息块装配器：统一产出 assistant.block / assistant.block.preview 事件。 */
    private AssistantBlockAssembler blockAssembler = new AssistantBlockAssembler("run");
    /** 收尾门：有了目标之后在 run/resume 里创建，一次运行一个。 */
    private volatile CompletionGate completionGate;
    private ConvergenceGuard configuredUnitConvergenceGuard;
    private ConvergenceGuard configuredE2eConvergenceGuard;
    private boolean readOnlySession;
    private boolean selfReviewEnabled = true;
    private boolean boostMode;
    private RecordHypothesisTool hypotheses;
    private final List<String> touchedPaths = new ArrayList<>();
    private int emptyBrowserSnapshots;
    private int idleDedupRounds;
    private Function<List<String>, String> scopedRules = paths -> "";
    private ExecutionPolicy executionPolicy;
    private PhaseRoutingModelClient phaseRouter;
    private AdversarialReasoningReviewer adversarialReviewer;
    private WorkflowGuard workflowGuard = WorkflowGuard.disabled();
    private IndependentVerificationGate independentVerificationGate = IndependentVerificationGate.disabled();
    private final RunLedger runLedger = new RunLedger();
    /** 本轮运行中被撤回的纯文本候选草稿（按对象身份追踪，从落盘和最终 conversation 中排除）。 */
    private final Set<Message> rejectedDrafts = Collections.newSetFromMap(new IdentityHashMap<>());
    private int lastCompletedPlanSteps;
    private int adversarialChallengeRounds;
    private CounterexampleTracker counterexample;
    private String pendingInitialGuidance = "";
    private String adversarialNote = "";
    private Map<String, TextChange> adversarialChanges = Map.of();
    private boolean editedCodeDirectly;
    private String activeGoal = "";
    private BiConsumer<ToolCall, ToolExecutor.Outcome> outcomeListener;
    private Hooks hooks = Hooks.none();
    private final PhaseHintTracker phaseHint = new PhaseHintTracker(DEFAULT_PHASE_HINT_TURNS);
    private Function<String, String> steeringHintProvider;
    private VerificationLoopTracker verificationLoopTracker = new VerificationLoopTracker();
    private final RuntimeGuidance.FailureCircuitBreaker failureCircuitBreaker =
        new RuntimeGuidance.FailureCircuitBreaker();

    /** 绑定规划/执行双模型阶段路由器：工具产出与卡住/验证失败事件自动驱动阶段切换与回退。 */
    public AgentLoop withPhaseRouter(PhaseRoutingModelClient phaseRouter) {
        this.phaseRouter = phaseRouter;
        return this;
    }

    /** 绑定强约束工作流守卫（入口分流、非编码只读隔离、编码前计划审批与编码中阶段检查点）。 */
    public AgentLoop withWorkflowGuard(WorkflowGuard guard) {
        this.workflowGuard = guard == null ? WorkflowGuard.disabled() : guard;
        this.toolExecutor.withWorkflowGuard(this.workflowGuard);
        return this;
    }

    /** 绑定独立于执行者的编码后验证门禁（自动探测测试命令、真实运行输出与有界自动修复循环）。 */
    public AgentLoop withIndependentVerificationGate(IndependentVerificationGate gate) {
        this.independentVerificationGate =
            gate == null ? IndependentVerificationGate.disabled() : gate.withCancellation(cancellation::cancelled);
        return this;
    }

    /** 非中断异步观察通道（如后台子代理完成回传）：在下一步边界注入上下文，不中断正在执行的工具批。 */
    public AgentLoop withObservationMessages(Supplier<String> observations) {
        this.pendingObservations = observations == null ? () -> "" : observations;
        return this;
    }

    /** 工具调用产生结果时通知宿主机追踪器（用于实时绑定验证证据，不改变循环语义）。 */
    public AgentLoop withOutcomeListener(BiConsumer<ToolCall, ToolExecutor.Outcome> outcomeListener) {
        this.outcomeListener = outcomeListener;
        return this;
    }

    /** 上下文发生裁剪或摘要压缩时回调（用于失效已交付读取视图，防止重读被「文件未变化」卡死）。 */
    public AgentLoop withContextShrinkListener(Runnable listener) {
        this.contextFitter.setShrinkListener(listener);
        return this;
    }

    /** 阶段级非持久化尾部引导（如候选定位点）：不落盘、不改历史前缀，命中候选读取、首次编辑或耗尽轮次后自动退场。 */
    public AgentLoop withInitialPhaseHint(String hint) {
        return withInitialPhaseHint(hint, Set.of());
    }

    /** 带候选路径集合的阶段引导：首轮一旦开始读取任意候选文件即清退，避免后续回合尾部反复移位。 */
    public AgentLoop withInitialPhaseHint(String hint, Set<String> candidatePaths) {
        refreshPhaseHint(hint, candidatePaths);
        return this;
    }

    /** 用户 steering 纠正时按新输入重算阶段尾部引导。 */
    public AgentLoop withSteeringHintProvider(Function<String, String> provider) {
        this.steeringHintProvider = provider;
        return this;
    }

    /** 刷新当前阶段尾部引导；传入空文本等价于清空。 */
    public void refreshPhaseHint(String hint) {
        refreshPhaseHint(hint, Set.of());
    }

    /** 刷新当前阶段尾部引导及对应候选路径集合；传入空文本等价于清空。 */
    public void refreshPhaseHint(String hint, Set<String> candidatePaths) {
        phaseHint.refresh(hint, candidatePaths);
    }

    /** 清空当前阶段尾部引导。 */
    public void clearPhaseHint() {
        phaseHint.clear();
    }

    /** 返回本轮已读取或修改过的路径快照（供外层排除已读候选和统计命中率）。 */
    public Set<String> observedPathsSnapshot() {
        synchronized (touchedPaths) {
            return Set.copyOf(touchedPaths);
        }
    }

    /** 指定助手消息块装配器（绑定具体 runId），统一产出 assistant.block / assistant.block.preview 事件。 */
    public AgentLoop withBlockAssembler(AssistantBlockAssembler assembler) {
        if (assembler != null) {
            blockAssembler = assembler;
        }
        return this;
    }

    /** 引导与普通输入一样保留图片及其在正文中的位置。仅在启动循环前配置。 */
    public AgentLoop withPendingMessages(Supplier<Message> input) {
        pendingInput = Objects.requireNonNull(input);
        return this;
    }

    public AgentLoop withExecutionPolicy(ExecutionPolicy policy) {
        executionPolicy = Objects.requireNonNull(policy);
        return this;
    }

    private Supplier<Set<String>> restoredPaths = Set::of;
    /** 本轮写前文本；null 表示文件原本不存在。读取失败由接入层抛异常。 */
    private Function<String, String> originalFileText = path -> null;
    /** 当前工作区文本；null 表示文件已删除或无法按文本读取。 */
    private Function<String, String> currentFileText = path -> null;
    private Path qualityWorkspace;
    private LintGate lintGate = LintGate.enabled();
    private IndependentCodeReviewer independentCodeReviewer;

    private Supplier<AutoCloseable> parallelWorkerScope = () -> () -> {
    };

    /** 绑定并行工具虚拟线程的运行期上下文（如快照作用域），由接入层按需配置。 */
    public AgentLoop withParallelWorkerScope(Supplier<AutoCloseable> scope) {
        this.parallelWorkerScope = scope == null ? () -> () -> {
        } : scope;
        return this;
    }

    /** 接入层用本轮写前快照确认已经还原的路径；历史调用记录仍保留。 */
    public AgentLoop withRestoredPaths(Supplier<Set<String>> paths) {
        restoredPaths = Objects.requireNonNull(paths);
        return this;
    }

    /**
     * 接入代码质量收尾门。两个读取器都按工作区相对路径返回全文；当前文本读不到时返回 {@code null}。
     */
    public AgentLoop withQualityTexts(Function<String, String> originalText, Function<String, String> currentText) {
        originalFileText = Objects.requireNonNull(originalText, "original text reader must not be null");
        currentFileText = Objects.requireNonNull(currentText, "current text reader must not be null");
        lintGate.setOriginalText(originalFileText);
        return this;
    }

    /** 工作区根目录。收尾 lint 在这里发现并执行仓库自己的检查命令。 */
    public AgentLoop withQualityWorkspace(Path workspace) {
        qualityWorkspace = workspace;
        toolExecutor.withLint(lintGate, qualityWorkspace);
        return this;
    }

    /** 收尾 lint 开关。默认开启；进程配置关掉时传入 {@link LintGate#disabled()}。 */
    public AgentLoop withLintGate(LintGate lintGate) {
        this.lintGate = lintGate == null ? LintGate.disabled() : lintGate;
        this.lintGate.setOriginalText(originalFileText);
        toolExecutor.withLint(this.lintGate, qualityWorkspace);
        return this;
    }

    /** 接入轻量独立语义代码审查器，仅在改动达到阈值且测试通过后最多运行一次。 */
    public AgentLoop withIndependentCodeReviewer(IndependentCodeReviewer reviewer) {
        independentCodeReviewer = reviewer;
        return this;
    }

    /** 接入复杂调试/架构决策/生产排查异步对抗性审查 Agent（不继承主对话历史）。 */
    public AgentLoop withAdversarialReviewer(AdversarialReasoningReviewer reviewer) {
        this.adversarialReviewer = reviewer;
        return this;
    }

    /** 工具调用幂等账本：重启接管后同一参数写文件调用不重复落盘。 */
    public AgentLoop withToolJournal(String runId, ToolCallJournal journal) {
        this.toolExecutor.withJournal(runId, journal);
        if (journal != null) {
            tools.remove(ToolNames.READ_TOOL_OUTPUT);
            tools.registerTail(new ReadToolOutputTool(journal, toolExecutor.spilloverDir()));
        }
        return this;
    }

    /** 指定超长工具输出溢出目录，便于测试隔离或在无账本模式下保留可恢复落盘句柄。 */
    public AgentLoop withSpilloverDir(Path dir) {
        this.toolExecutor.withSpilloverDir(dir);
        if (dir != null && tools.find(ToolNames.READ_TOOL_OUTPUT).isEmpty()) {
            tools.registerTail(new ReadToolOutputTool(ToolCallJournal.none(), dir));
        }
        return this;
    }

    /** 确定性钩子：编辑后自动格式化/lint 之类的事情交给配置，不占用模型注意力。 */
    public AgentLoop withHooks(Hooks hooks) {
        Hooks base = hooks == null ? Hooks.none() : hooks;
        this.hooks = readOnlySession ? base.withReadOnly(true) : base;
        // 执行器在构造时已经建好，这里补挂一次，否则配置的钩子不会生效
        this.toolExecutor.withHooks(this.hooks);
        return this;
    }

    public AgentLoop withHookExecution(Selection execution) {
        this.toolExecutor.withHookExecution(execution);
        return this;
    }

    public AgentLoop withHookTrustStore(HookTrustStore trustStore) {
        this.toolExecutor.withHookTrustStore(trustStore);
        return this;
    }

    /** 供循环自身、上层服务与子代理统一触发非工具级生命周期钩子。 */
    public Hooks.Result fireLifecycleHook(Hooks.Event event, String target, Map<String, Object> payload,
        Consumer<SessionEvent> events) {
        return fireLifecycleHook(event, target, payload, events, false);
    }

    /**
     * 触发生命周期钩子。
     *
     * @param nonInteractive 为 {@code true} 时以非交互方式执行（跳过人工弹窗审批且不受取消门禁阻断），
     *                       适用于 {@code SessionEnd} / {@code SubagentStop} / {@code Notification} 等收尾与旁路钩子。
     */
    public Hooks.Result fireLifecycleHook(Hooks.Event event, String target, Map<String, Object> payload,
        Consumer<SessionEvent> events, boolean nonInteractive) {
        Consumer<SessionEvent> sink = events == null ? ignored -> {
        } : events;
        Supplier<String> guard = nonInteractive ? () -> "" : this::beforeHookGuard;
        return toolExecutor.runLifecycleHook(event, target, payload, sink, guard, nonInteractive);
    }

    /** 检查当前循环是否配置了指定事件的钩子，便于上层零开销快速跳过。 */
    public boolean hasHooks(Hooks.Event event) {
        return hooks.hasHooks(event);
    }

    private String beforeHookGuard() {
        return cancellation.cancelled() ? "运行已取消" : "";
    }

    private int stopHookBlocks;
    private LoopContext activeContext;

    private Supplier<String> taskContext = () -> "";
    private Supplier<CompactionStateSnapshot> compactionStateOverlay = CompactionStateSnapshot::empty;
    private BooleanSupplier completionClaim = () -> true;
    /** 计划门：长任务前段一直没有 update_plan 时提醒一次。 */
    private final PlanGate planGate = new PlanGate();

    /** 替换重试治理；替换后从干净状态开始。 */
    public AgentLoop withRetryBudget(RetryBudget budget) {
        this.modelCaller.setRetryBudget(budget);
        return this;
    }

    /** 每次模型请求重新注入持久化目标，避免压缩、续跑或纠正使约束丢失。 */
    public AgentLoop withTaskContext(Supplier<String> context) {
        taskContext = Objects.requireNonNull(context, "task context must not be null");
        return this;
    }

    /** 与消息入口共享的收尾占位：失败表示仍有新纠正或暂停需要处理。 */
    public AgentLoop withCompletionClaim(BooleanSupplier claim) {
        completionClaim = Objects.requireNonNull(claim, "completion claim must not be null");
        return this;
    }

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

    /**
     * @param pendingInput 在模型请求和工具执行之间拉取当前任务纠正；返回 null 表示没有
     */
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
     * @param retryPause 重试前的等待。生产环境睡觉，测试里记下来立刻返回。
     */
    AgentLoop(ModelClient client, ToolRegistry tools, PermissionGate permissionGate, ApprovalBroker approvals,
        Config config, Cancellation cancellation, Supplier<String> pendingInput, TraceRecorder traceRecorder,
        Pause retryPause) {
        Objects.requireNonNull(pendingInput, "pendingInput must not be null");
        Objects.requireNonNull(traceRecorder, "traceRecorder must not be null");
        this.pendingInput = () -> {
            String text = pendingInput.get();
            return text == null || text.isBlank() ? null : Message.user(text.strip());
        };
        this.client = Objects.requireNonNull(client, "client must not be null");
        this.tools = Objects.requireNonNull(tools, "tools must not be null");
        this.permissionGate = Objects.requireNonNull(permissionGate, "permissionGate must not be null");
        this.toolExecutor = new ToolExecutor(tools, this.permissionGate,
            Objects.requireNonNull(approvals, "approvals must not be null"), traceRecorder, hooks);
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.cancellation = Objects.requireNonNull(cancellation, "cancellation must not be null");
        this.contextFitter =
            new LoopContextFitter(this.client, this.tools, this.config, this.toolExecutor, this.observedCacheHit,
                new LoopContextFitter.Callbacks(() -> this.hooks, this::beforeHookGuard, this::requestMessages));
        this.contextFitter.setCompactionFactsSupplier(() -> LedgerModelProjector.renderCompactSummary(this.runLedger));
        this.contextFitter.setStateSnapshotSupplier(this::captureCompactionStateSnapshot);
        this.modelCaller =
            new LoopModelCaller(this.client, this.tools, this.contextFitter, createModelCallerHost(), retryPause);
    }

    private LoopModelCaller.Host createModelCallerHost() {
        return new LoopModelCaller.Host() {
            @Override
            public boolean cancelled() {
                return cancellation.cancelled();
            }

            @Override
            public Result stopForCancellation(List<Message> messages, Consumer<SessionEvent> events) {
                return AgentLoop.this.stopForCancellation(messages, events);
            }

            @Override
            public boolean applySteering(List<Message> messages, Consumer<SessionEvent> events, Message input) {
                return AgentLoop.this.applySteering(messages, events, input);
            }

            @Override
            public Message pollPendingInput() {
                return pendingInput.get();
            }

            @Override
            public ExecutionPolicy executionPolicy() {
                return executionPolicy;
            }

            @Override
            public List<PlanItem> planSnapshot() {
                return AgentLoop.this.planSnapshot();
            }

            @Override
            public PlanGate planGate() {
                return planGate;
            }

            @Override
            public void refreshTaskContext(List<Message> messages) {
                AgentLoop.this.refreshTaskContext(messages);
            }

            @Override
            public List<Message> requestMessages(List<Message> messages, String guidance) {
                return AgentLoop.this.requestMessages(messages, guidance);
            }

            @Override
            public boolean hasPhaseHint() {
                return phaseHint.hasHint();
            }

            @Override
            public void clearPhaseHint() {
                AgentLoop.this.clearPhaseHint();
            }

            @Override
            public void consumePhaseHintTurn() {
                AgentLoop.this.consumePhaseHintTurn();
            }

            @Override
            public AssistantBlockAssembler blockAssembler() {
                return blockAssembler;
            }

            @Override
            public List<Message> conversation(List<Message> messages) {
                return AgentLoop.this.conversation(messages);
            }
        };
    }

    public Result run(String userInput, List<Message> history, Consumer<SessionEvent> events) {
        return run(userInput, history, events, messages -> {
        });
    }

    /**
     * @param checkpoint 每步结束后的记忆快照，用于把对话落盘（进程重启后仍可续跑）
     */
    public Result run(String userInput, List<Message> history, Consumer<SessionEvent> events,
        Consumer<List<Message>> checkpoint) {
        return run(userInput, List.of(), history, events, checkpoint);
    }

    /**
     * @param attachments 随本条用户消息提交的附件（图片等），由模型客户端在发送时编码
     */
    public Result run(String userInput, List<Attachment> attachments, List<Message> history,
        Consumer<SessionEvent> events, Consumer<List<Message>> checkpoint) {
        return run(userInput, attachments, List.of(), history, events, checkpoint);
    }

    public Result run(String userInput, List<Attachment> attachments, List<Integer> imagePositions,
        List<Message> history, Consumer<SessionEvent> events, Consumer<List<Message>> checkpoint) {
        Objects.requireNonNull(events, "events must not be null");
        Objects.requireNonNull(checkpoint, "checkpoint must not be null");
        String goal = Checks.isNotBlank(userInput, () -> new IllegalArgumentException("userInput must not be blank"));
        rejectedDrafts.clear();
        pendingInitialGuidance = "";
        List<Message> messages = seed(history);
        contextFitter.seedObserved(messages, false);
        this.activeGoal = goal == null ? "" : goal;
        if (!this.activeGoal.isBlank()) {
            runLedger.appendEntry(new LedgerEntry.UserGoalEntry(this.activeGoal, List.of(), Instant.now()));
        }
        this.completionGate = createCompletionGate(goal);
        lintGate.lock(qualityWorkspace);
        contextFitter.setRunStartIndex(messages.size());
        modelCaller.beginRun();
        messages.add(Message.user(goal, attachments == null ? List.of() : attachments,
            imagePositions == null ? List.of() : imagePositions));
        return loop(messages, events, checkpoint);
    }

    /** 返回当前运行的追加式结构化事实账本，供审计、验证与压缩投影使用。 */
    public RunLedger ledger() {
        return runLedger;
    }

    /** 注入外部运行态工作态快照叠加层（如活跃受管服务、任务契约与计划路径），在上下文压缩时确定性合并入 {@code <state_snapshot>}。 */
    public AgentLoop withCompactionStateOverlay(Supplier<CompactionStateSnapshot> overlaySupplier) {
        this.compactionStateOverlay = overlaySupplier == null ? CompactionStateSnapshot::empty : overlaySupplier;
        return this;
    }

    private CompactionStateSnapshot captureCompactionStateSnapshot() {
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

    /** 注入单测与 E2E/运行态双通道防死循环收敛守卫，供测试或上层自定义收敛上限。 */
    public AgentLoop withConvergenceGuards(ConvergenceGuard unitGuard, ConvergenceGuard e2eGuard) {
        this.configuredUnitConvergenceGuard = unitGuard;
        this.configuredE2eConvergenceGuard = e2eGuard;
        CompletionGate gate = this.completionGate;
        if (gate != null) {
            gate.withConvergenceGuards(unitGuard, e2eGuard);
        }
        return this;
    }

    /**
     * 接收 {@link BrowserTool} 产出的结构化运行态健康信号并直连当前 {@link CompletionGate} 硬门禁。
     * 仅在包含运行态报错、布局失败、有效页面巡检或干净页面观测（{@code observe}/{@code snapshot}）时更新门禁，
     * 透传原始可空 {@code layoutPass} 避免未检布局动作洗白既有布局失败；代码修改后旧状态自动标脏失效。
     */
    public void recordBrowserRuntimeHealth(BrowserTool.BrowserRuntimeHealth health) {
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

    /** 直接向当前 {@link CompletionGate} 上报浏览器运行态健康计数与布局结果；{@code layoutPassed} 为 {@code null} 时保留当前版本已记录的布局状态。 */
    public void recordBrowserRuntimeHealth(int consoleErrors, int pageErrors, int failedRequests,
        Boolean layoutPassed) {
        CompletionGate gate = this.completionGate;
        if (gate != null) {
            gate.recordBrowserRuntimeHealth(consoleErrors, pageErrors, failedRequests, layoutPassed);
        }
    }

    /** 直接向当前 {@link CompletionGate} 上报浏览器运行态健康计数与布局结果。 */
    public void recordBrowserRuntimeHealth(int consoleErrors, int pageErrors, int failedRequests,
        boolean layoutPassed) {
        recordBrowserRuntimeHealth(consoleErrors, pageErrors, failedRequests, Boolean.valueOf(layoutPassed));
    }

    private CompletionGate createCompletionGate(String goal) {
        CompletionGate gate = new CompletionGate(this::strictCompletionChecks, goal, lintGate,
            () -> readOnlySession || workflowGuard.isConfirmedReadOnly(), selfReviewEnabled)
            .withCommandVerificationAvailable(tools.find(ToolNames.RUN_COMMAND).isPresent())
            .withFileEditingAvailable(tools.names().stream().anyMatch(ToolNames.FILE_EDITS::contains))
            .withDiffInspectionAvailable(
                tools.find(GitDiffTool.NAME).isPresent() || tools.find(ToolNames.RUN_COMMAND).isPresent());
        if (configuredUnitConvergenceGuard != null || configuredE2eConvergenceGuard != null) {
            gate.withConvergenceGuards(configuredUnitConvergenceGuard, configuredE2eConvergenceGuard);
        } else if (isGoalActive()) {
            // Goal 模式面向长周期自主迭代：对齐 VerificationLoopTracker 墙钟与总尝试容忍度，并将 zeroEditRerunLimit 放宽至 3 避免缩窄复现误杀。
            gate.withConvergenceGuards(
                new ConvergenceGuard(ConvergenceGuard.Config.forGate(4, 3, 16,
                    VerificationLoopTracker.DEFAULT_TRACKER_MAX_WALL_CLOCK_MS)),
                new ConvergenceGuard(ConvergenceGuard.Config.forGate(3, 3, 10,
                    VerificationLoopTracker.DEFAULT_TRACKER_MAX_WALL_CLOCK_MS)));
        }
        return gate;
    }

    /** 显式只读会话（如 mode="plan" 或 review）：收尾门直接放行无改动结果，不依赖 GoalIntent 动词推断。 */
    public AgentLoop withReadOnlySession(boolean readOnlySession) {
        this.readOnlySession = readOnlySession;
        if (this.hooks != null) {
            this.hooks = this.hooks.withReadOnly(readOnlySession);
            this.toolExecutor.withHooks(this.hooks);
        }
        return this;
    }

    /** 是否在收尾前强制追加一轮模型自审；关闭后通过验证的改动可直接交付，避免撤回流式草稿重跑。 */
    public AgentLoop withSelfReview(boolean selfReviewEnabled) {
        this.selfReviewEnabled = selfReviewEnabled;
        return this;
    }

    public AgentLoop withBoostMode(boolean boostMode) {
        this.boostMode = boostMode;
        hypotheses =
            boostMode && tools.find(ToolNames.RECORD_HYPOTHESIS).orElse(null) instanceof RecordHypothesisTool tool
                ? tool : null;
        return this;
    }

    /** 注入墙钟与单调钟供休眠唤醒测试使用。 */
    AgentLoop withClocks(LongSupplier wallClock, LongSupplier monoClock) {
        this.modelCaller.setClocks(wallClock, monoClock);
        return this;
    }

    /** 替换验证失败防空转追踪器，供测试注入更紧凑的阈值。 */
    AgentLoop withVerificationLoopTracker(VerificationLoopTracker tracker) {
        this.verificationLoopTracker = tracker == null ? new VerificationLoopTracker() : tracker;
        return this;
    }

    /** 告知验证防空转追踪器当前运行是否支持隔离 Worktree 子代理。示例：{@code loop.withWorktreeSubagentSupported(true);} */
    public AgentLoop withWorktreeSubagentSupported(boolean supported) {
        this.verificationLoopTracker.withWorktreeSubagentSupported(supported);
        return this;
    }

    /** 续跑：不追加用户消息，直接用已有记忆继续，服务「跑一半」之后的恢复。 */
    public Result resume(List<Message> history, Consumer<SessionEvent> events, Consumer<List<Message>> checkpoint) {
        return resume(history, events, checkpoint, null);
    }

    /**
     * 带原始目标续跑。服务层从持久任务契约传入 goal，使只读调研的完成门在进程重启或
     * 用户显式继续后仍能按同一个目标核对覆盖范围。
     */
    public Result resume(List<Message> history, Consumer<SessionEvent> events, Consumer<List<Message>> checkpoint,
        String goal) {
        Objects.requireNonNull(events, "events must not be null");
        Objects.requireNonNull(checkpoint, "checkpoint must not be null");
        rejectedDrafts.clear();
        List<Message> messages = seed(history);
        contextFitter.seedObserved(messages, true);
        RequestBudget.closeDanglingToolCalls(messages);
        Checks.isTrue(messages.size() > 1, () -> new IllegalArgumentException("history is empty, nothing to resume"));
        this.activeGoal = goal == null ? "" : goal;
        if (!this.activeGoal.isBlank()) {
            runLedger.appendEntry(new LedgerEntry.UserGoalEntry(this.activeGoal, List.of(), Instant.now()));
        }
        this.completionGate = createCompletionGate(goal);
        lintGate.lock(qualityWorkspace);
        contextFitter.setRunStartIndex(LoopContextFitter.locateResumeStartIndex(messages, goal));
        this.completionGate.restoreFrom(history);
        modelCaller.beginRun();
        pendingInitialGuidance = resumeContinuationGuidance(messages);
        return loop(messages, events, checkpoint);
    }

    private static String resumeContinuationGuidance(List<Message> messages) {
        if (messages.size() <= 1) {
            return "";
        }
        Message last = messages.getLast();
        if (!"assistant".equals(last.role()) || !last.toolCalls().isEmpty()) {
            return "";
        }
        return "本轮为续跑/新预算分段，之前的步数或预算上限已重置。不要重复上一条未完成、PARTIAL 或预算耗尽的停止摘要；请直接对照剩余未完成项调用工具继续推进并验证，直至任务真正完成。";
    }

    private List<Message> seed(List<Message> history) {
        List<Message> messages = new ArrayList<>();
        messages.add(Message.system(config.systemPrompt()));
        if (history != null) {
            messages.addAll(history);
        }
        return messages;
    }

    /**
     * 主循环：反复「问模型 → 执行它要的工具 → 把结果喂回去」，直到模型给出最终答复，
     * 或撞上步数上限、取消、熔断。run() 和 resume() 都从这里进入。
     */
    private Result loop(List<Message> messages, Consumer<SessionEvent> events, Consumer<List<Message>> checkpoint) {
        // 本轮的一次性状态：事件包装、重复调用/用量/轮询计数、上下文容器
        events = wrapBlockEvents(events);
        RepeatState repeatState = new RepeatState();
        int outputLimitStreak = 0;
        LoopUsageTracker usage = new LoopUsageTracker(events, this::noteUsage, client::capacity);
        DynamicPollTracker dynamicPolls = new DynamicPollTracker(config.repeatRemindAt(), config.repeatAbortAt());
        LoopContext context = initLoopContext(messages, events, checkpoint);
        this.activeContext = context;
        stopHookBlocks = 0;
        adversarialChallengeRounds = 0;
        counterexample = null;
        adversarialNote = "";
        editedCodeDirectly = false;
        idleDedupRounds = 0;
        verificationLoopTracker.reset();
        failureCircuitBreaker.reset();
        toolExecutor.resetSandboxDenials();
        if (completionGate != null) {
            completionGate.clearExternalBlocker();
        }

        Result loopOutcome = null;
        try {
            // 新会话首轮启动钩子（SessionStart）：允许注入强制环境/规则上下文
            if (hooks.hasHooks(Hooks.Event.SESSION_START) && messages.size() <= 3) {
                Hooks.Result startHook = fireLifecycleHook(Hooks.Event.SESSION_START, "session",
                    Map.of("message_count", messages.size()), events);
                String startContext =
                    !startHook.additionalContext().isBlank() ? startHook.additionalContext() : startHook.output();
                if (!startContext.isBlank()) {
                    context.runtimeGuidance().add("[SessionStart]\n" + startContext);
                }
            }
            // 用户提示词提交钩子：被拦下就直接结束运行，否则把它补充的内容当作本轮指引交给模型
            if (hooks.hasHooks(Hooks.Event.USER_PROMPT_SUBMIT)) {
                int lastUserIdx = Message.lastRealUserTurnIndex(messages);
                String promptText = lastUserIdx >= 0 ? messages.get(lastUserIdx).content() : "";
                Hooks.Result submitHook =
                    fireLifecycleHook(Hooks.Event.USER_PROMPT_SUBMIT, "prompt", Map.of("prompt", promptText), events);
                if (submitHook.blocked()) {
                    loopOutcome = finalizeFailure(context, usage, "HOOK_BLOCKED",
                        "UserPromptSubmit 钩子阻止了本次运行：" + submitHook.output(), false);
                    return loopOutcome;
                }
                if (!submitHook.additionalContext().isBlank()) {
                    context.runtimeGuidance().add("[UserPromptSubmit]\n" + submitHook.additionalContext());
                } else if (!submitHook.output().isBlank()) {
                    context.runtimeGuidance().add("[UserPromptSubmit]\n" + submitHook.output());
                }
            }
            // 一步 = 一次模型调用 + 它要求的这批工具调用
            for (int step = 1; step <= config.maxSteps(); step++) {
                if (cancellation.cancelled()) {
                    loopOutcome = stopForCancellation(messages, events);
                    return loopOutcome;
                }
                // 发请求前先整理上下文：压缩历史、接入用户中途插话、提醒剩余步数
                prepareStep(step, context);

                // 真实调用模型，并判断处理stop和response，stop（cancel、上下文爆了、达到重试次数上限）
                LoopModelCaller.ModelTurn turn = modelCaller.call(messages, events, usage, context.runtimeGuidance());
                if (turn.stop() != null) {
                    loopOutcome = handleModelStop(turn.stop(), context, usage);
                    return loopOutcome;
                }
                ModelResponse response = turn.response();
                if (cancellation.cancelled()) {
                    loopOutcome = stopForCancellation(messages, events);
                    return loopOutcome;
                }
                requireValidFinishReason(response);

                String content = response.content() == null ? "" : response.content();
                String reasoning = response.reasoningContent() == null ? "" : response.reasoningContent();
                List<ToolCall> calls = response.toolCalls() == null ? List.of() : response.toolCalls();

                // 模型返回期间用户插了话：这批工具调用全部作废，下一轮按新指令重新规划
                Message correction = pendingInput.get();
                if (correction != null && correction.hasInput()) {
                    handlePostResponseSteering(content, calls, reasoning, correction, context, repeatState);
                    continue;
                }
                // 输出被长度上限截断：半截的工具调用不能执行，连续 3 次就停下来
                if (response.finishReason() == ModelResponse.FinishReason.LENGTH) {
                    handleOutputLimit(content, calls, reasoning, ++outputLimitStreak, context);
                    continue;
                }
                // 这轮正常收尾，清空连续截断计数，避免影响后面的判断
                outputLimitStreak = 0;
                // 带工具调用的正文属于中间轮次，不是给用户的答复；只提交最终轮正文。
                // 没有工具调用说明模型自认为说完了：过完成门，没过就继续循环。
                if (calls.isEmpty()) {
                    Result completed = completeTurn(content, reasoning, step, context);
                    if (completed != null) {
                        loopOutcome = completed;
                        return completed;
                    }
                    continue;
                }

                // 有工具调用：先把模型这轮的发言记进历史并推给界面，再执行工具（内含重复调用熔断）
                messages.add(Message.assistant(content, calls, reasoning));
                emitIntermediateResponse(content, reasoning, events);
                Result cancelled = handleToolCalls(calls, context, repeatState, dynamicPolls);
                if (cancelled != null) {
                    loopOutcome = cancelled;
                    return cancelled;
                }
                // 每步落盘，进程被打断时最多丢当前这一步
                safeCheckpoint(checkpoint, messages);
                if (cancellation.cancelled()) {
                    loopOutcome = stopForCancellation(messages, events);
                    return loopOutcome;
                }
            }

            // 步数用完还没收尾：按失败返回，历史保留所以可以直接续跑
            loopOutcome = finalizeFailure(context, usage, RunFailureCode.MAX_STEPS.name(),
                "已达到本轮步数上限 " + config.maxSteps() + "，历史已保留，可以继续执行。", true);
            return loopOutcome;
        } catch (ExecutionPolicy.Stop stop) {
            // 循环里的各种熔断/中止都以 Stop 抛出，这里统一转成失败结果
            if (cancellation.cancelled()) {
                loopOutcome = stopForCancellation(messages, events);
                return loopOutcome;
            }
            loopOutcome = finalizeFailure(context, usage, stop.code(), stop.getMessage(), true);
            return loopOutcome;
        } finally {
            // 不管从哪条路退出，都先落盘并确定性触发 SessionEnd 生命周期钩子
            safeCheckpoint(checkpoint, messages);
            try {
                fireSessionEndHook(context, loopOutcome);
            } finally {
                this.activeContext = null;
            }
        }
    }

    private void fireSessionEndHook(LoopContext context, Result outcome) {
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
            // SessionEnd 属于收尾生命周期钩子；用户已取消时以非交互方式执行，避免 finally 阻塞等待弹窗审批。
            toolExecutor.runLifecycleHook(Hooks.Event.SESSION_END, "session", payload, context.events(), () -> "",
                cancellation.cancelled());
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(AgentLoop.class).warn("SessionEnd 钩子执行失败: {}", e.getMessage());
        }
    }

    private LoopContext initLoopContext(List<Message> messages, Consumer<SessionEvent> events,
        Consumer<List<Message>> checkpoint) {
        LinkedHashSet<String> changedFiles = new LinkedHashSet<>();
        ArrayList<String> checks = new ArrayList<>();
        if (executionPolicy != null) {
            addNonBlank(executionPolicy.priorChangedPaths(), changedFiles);
            addNonBlank(executionPolicy.priorChecks(), checks);
            completionGate.baseline(List.copyOf(checks));
        }
        planGate.reset();
        planGate.observeChangedFiles(changedFiles.size());
        RuntimeGuidance guidance = new RuntimeGuidance();
        if (hasText(pendingInitialGuidance)) {
            guidance.add(pendingInitialGuidance);
            pendingInitialGuidance = "";
        }
        return new LoopContext(messages, events, checkpoint, changedFiles, checks, guidance, Set.copyOf(changedFiles));
    }

    private static void addNonBlank(Collection<String> source, Collection<String> target) {
        if (source == null) {
            return;
        }
        source.stream().filter(Objects::nonNull).map(String::strip).filter(item -> !item.isBlank())
            .forEach(target::add);
    }

    /**
     * 压缩历史、接入用户中途插话、提醒剩余步数
     */
    private void prepareStep(int step, LoopContext context) {
        List<Message> messages = context.messages();
        contextFitter.applyStepBudget(messages, context.events());
        if (applySteering(messages, context.events(), pendingInput.get())) {
            // 真实用户纠正优先，上一状态推导出的内部催办可能已经过期。
            context.runtimeGuidance().clear();
        }
        String observation = pendingObservations.get();
        if (observation != null && !observation.isBlank()) {
            context.runtimeGuidance().add(observation.strip());
        }
        int remainingSteps = config.maxSteps() - step + 1;
        if (config.maxSteps() >= 4 && remainingSteps <= Math.clamp(config.maxSteps() / 10, 2, 5)) {
            context.runtimeGuidance().add(LoopPromptCatalog.render("loop/budget-approaching", Map.of()));
        }
    }

    private Result handleModelStop(Result stop, LoopContext context, LoopUsageTracker usage) {
        if (RunFailureCode.CANCELLED.is(stop.failureCode()) || RunFailureCode.BUDGET_EXHAUSTED.is(stop.failureCode())) {
            return stop;
        }
        if (RunFailureCode.CONTEXT_TOO_LARGE.is(stop.failureCode())) {
            List<Message> messages = context.messages();
            messages.add(Message.assistant(stop.finalText(), List.of()));
            emitFinalTextBlock(stop.finalText(), "", context.events());
            context.events().accept(new RunFailed(RunFailureCode.CONTEXT_TOO_LARGE, stop.finalText(), true));
            return new Result(stop.finalText(), stop.failureCode(), conversation(messages),
                List.copyOf(context.changedFiles()), List.copyOf(context.checks()), planSnapshot());
        }
        return finalizeFailure(context, usage, stop.failureCode(), "模型请求未能完成；已有进度保留。", false);
    }

    private static void requireValidFinishReason(ModelResponse response) {
        ModelResponse.FinishReason reason = response.finishReason();
        Checks.isTrue(
            reason != ModelResponse.FinishReason.CONTENT_FILTER && reason != ModelResponse.FinishReason.ERROR
                && reason != ModelResponse.FinishReason.UNKNOWN,
            () -> new ExecutionPolicy.Stop(RunFailureCode.MODEL_INCOMPLETE, "模型未正常结束（" + reason + "），现有进度已保留。"));
    }

    private void handlePostResponseSteering(String content, List<ToolCall> calls, String reasoning, Message correction,
        LoopContext context, RepeatState repeatState) {
        // 模型返回时已经有纠正：旧方案的工具都不执行，补齐协议结果后重新规划。
        List<Message> messages = context.messages();
        messages.add(Message.assistant(content, calls, reasoning));
        blockAssembler.onPostResponseSteering(content, reasoning, context.events());
        ToolTurn.skipCalls(messages, calls, 0, "用户已纠正当前任务，请根据新指令重新规划。");
        applySteering(messages, context.events(), correction);
        safeCheckpoint(context.checkpoint(), messages);
        repeatState.reset();
    }

    /**
     * 输出被截断
     */
    private void handleOutputLimit(String content, List<ToolCall> calls, String reasoning, int outputLimitStreak,
        LoopContext context) {
        List<Message> messages = context.messages();
        messages.add(Message.assistant(content, calls, reasoning));
        ToolTurn.skipCalls(messages, calls, 0, "模型输出在工具参数完整返回前达到长度上限，本次调用未执行。");
        Checks.isTrue(outputLimitStreak < 3,
            () -> new ExecutionPolicy.Stop(RunFailureCode.OUTPUT_LIMIT, "模型连续 3 次达到输出长度上限，已停止自动续写以避免重复消耗。"));
        // 被截断的中间稿作废：留着会和下一轮重新生成的内容拼成重复段落。
        blockAssembler.onOutputLengthContinuation(content, reasoning, context.events());
        context.runtimeGuidance().add("上一条响应因输出长度上限被截断。不要重复已经完成的内容；把剩余工作拆小，" + "优先完成当前最小可验证步骤。若工作已完成，直接给出简洁最终答复。");
        context.events().accept(new RunContinued(outputLimitStreak, 3, "模型输出被截断，按剩余工作继续"));
        safeCheckpoint(context.checkpoint(), messages);
    }

    private Result handleToolCalls(List<ToolCall> calls, LoopContext context, RepeatState repeatState,
        DynamicPollTracker dynamicPolls) {
        String signature = signature(calls);
        boolean awaitingDynamicObservation = dynamicPolls.canObserveAgain(signature, calls);
        long batchStartedAt = System.currentTimeMillis();
        ToolTurn.Result batch = toolTurn(context, repeatState).run(calls);
        long batchElapsedMs = Math.max(0L, System.currentTimeMillis() - batchStartedAt);
        if (batch.cancelled() != null) {
            return batch.cancelled();
        }
        if (!workflowGuard.enabled() && batch.outcomes().stream().anyMatch(o -> !ToolResults.isSkipped(o.result()))) {
            planGate.observeToolTurn();
        }
        if (!batch.interrupted()) {
            boolean repeatReminded = false;
            if (!awaitingDynamicObservation) {
                int repeated = repeatState.record(signature, batch.outcomes());
                boolean allFailed = !batch.outcomes().isEmpty() && batch.outcomes().stream()
                    .allMatch(o -> ToolResults.isError(o.result()) || ToolResults.isSkipped(o.result()));
                int abortAt = allFailed ? config.repeatAbortAt()
                    : Math.clamp(config.repeatAbortAt() * 2L, MIN_NON_ERROR_REPEAT_ABORT, Integer.MAX_VALUE);
                Checks.isTrue(repeated < abortAt, () -> {
                    String toolNames = calls.stream().map(ToolCall::name).distinct().collect(Collectors.joining(", "));
                    return new ExecutionPolicy.Stop(RunFailureCode.NO_PROGRESS, "工具调用 " + toolNames + " 连续 " + repeated
                        + " 次以相同参数返回相同" + (allFailed ? "错误" : "结果") + "，已熔断停止以避免空转消耗；请调整思路或补充缺失条件后继续。");
                });
                if (config.repeatRemindAt() > 0 && repeated >= config.repeatRemindAt()) {
                    repeatReminded = true;
                    if (phaseRouter != null) {
                        phaseRouter.escalateToPlanner("执行阶段连续 " + repeated + " 次重复调用无进展");
                    }
                    context.runtimeGuidance().add(repeatReminder(calls, repeated));
                    context.events().accept(new RunContinued(1, 1, "重复调用提醒：连续第 " + repeated + " 次无新结果"));
                }
            } else {
                repeatState.reset();
            }
            checkDynamicPolls(dynamicPolls, signature, calls, batch.outcomes(), context);
            checkVerificationLoop(calls, batch.outcomes(), batchElapsedMs, context);
            checkSandboxDenialShortCircuit(batch.outcomes(), context);
            if (!repeatReminded) {
                checkFailureCircuitBreaker(calls, batch.outcomes(), context);
            }
            runMidCodingCheckpointIfDue(context);
        }
        return null;
    }

    /** 把工具批的执行交给 ToolTurn；结果的记账与循环共享状态仍留在这里。 */
    private ToolTurn toolTurn(LoopContext context, RepeatState repeatState) {
        ToolTurn.Callbacks callbacks = new ToolTurn.Callbacks(
            (call, outcome) -> recordToolOutcome(call, outcome, context.changedFiles(), context.checks(),
                context.messages()),
            correction -> applySteering(context.messages(), context.events(), correction), outcomes -> {
                flushToolImages(context.messages());
                stopIfObservationWentIdle(outcomes, context);
            }, repeatState::reset, () -> stopForCancellation(context.messages(), context.events()));
        ToolTurn.ParallelPolicy parallelPolicy = new ToolTurn.ParallelPolicy(permissionGate.supportsParallelPrecheck(),
            this::parallelSafe, this::parallelWriteTargets, parallelWorkerScope);
        return new ToolTurn(
            new ToolTurn.Runtime(toolExecutor, cancellation, pendingInput, executionPolicy, parallelPolicy, callbacks),
            context);
    }

    private static void checkDynamicPolls(DynamicPollTracker dynamicPolls, String signature, List<ToolCall> calls,
        List<ToolExecutor.Outcome> outcomes, LoopContext context) {
        DynamicPollTracker.Decision decision = dynamicPolls.observe(signature, calls, outcomes);
        if (decision.remind()) {
            context.runtimeGuidance().add(stuckReminder(calls, decision.unchangedCount(), "后台任务仍处于运行中，状态与日志没有产生新观察"));
            context.events().accept(new RunContinued(1, 1, "后台状态连续 " + decision.unchangedCount() + " 次未变化，提示换路或等待"));
        }
        Checks.isTrue(!decision.abort(), () -> new ExecutionPolicy.Stop(RunFailureCode.WAITING,
            "后台任务连续 " + decision.unchangedCount() + " 次有界观察都没有新状态，已暂停高频轮询；稍后使用原 taskId 继续查询，" + "观察状态或日志是否发生变化。"));
    }

    private void checkVerificationLoop(List<ToolCall> calls, List<ToolExecutor.Outcome> outcomes, long batchElapsedMs,
        LoopContext context) {
        VerificationLoopTracker.Decision decision =
            verificationLoopTracker.observeBatch(calls, outcomes, batchElapsedMs);
        Checks.isTrue(!decision.abort(),
            () -> new ExecutionPolicy.Stop(RunFailureCode.NO_PROGRESS, decision.abortMessage()));
        if (decision.hasGuidance()) {
            if (phaseRouter != null) {
                phaseRouter.escalateToPlanner(decision.eventReason());
            }
            context.runtimeGuidance().add(decision.guidance());
            context.events().accept(new RunContinued(1, 1, decision.eventReason()));
        }
    }

    private void checkSandboxDenialShortCircuit(List<ToolExecutor.Outcome> outcomes, LoopContext context) {
        if (outcomes == null) {
            return;
        }
        for (ToolExecutor.Outcome outcome : outcomes) {
            if (outcome != null && RuntimeGuidance.SandboxDenialTracker.isShortCircuited(outcome.result())) {
                context.runtimeGuidance().addSystemUpdate("重复命令已被 OS 沙箱短路拦截（[SANDBOX_DENIED]），原样重试不会成功。",
                    "请立即按工具结果中的换路建议修改参数（如 --incremental false）或改用工作区内缓存目录后再执行。");
                return;
            }
        }
    }

    private void checkFailureCircuitBreaker(List<ToolCall> calls, List<ToolExecutor.Outcome> outcomes,
        LoopContext context) {
        failureCircuitBreaker.observeBatch(calls, outcomes).ifPresent(alert -> {
            if (phaseRouter != null) {
                phaseRouter.escalateToPlanner("同一错误连续失败 " + alert.count() + " 次，触发策略切换");
            }
            context.runtimeGuidance().addSystemUpdate(alert.line1(), alert.line2());
            context.events().accept(new RunContinued(1, 1, "同一错误连续失败 " + alert.count() + " 次，停止重复修改并重读原始错误"));
        });
    }

    /** 返回 null 表示需要下一轮；只有完成门、模式审查和输入交接均通过才结束。 */
    private Result completeTurn(String content, String reasoning, int step, LoopContext context) {
        List<Message> messages = context.messages();
        Consumer<SessionEvent> events = context.events();
        Message draft = Message.assistant(content, List.of(), reasoning);
        messages.add(draft);
        String summary = content.isBlank() ? "任务完成（模型未返回文本）" : content;
        PlanSummary planSummary = currentPlanSummary();
        // 旧版本成功的定向检查不能证明当前源码；仅复跑策略明确选出的受限命令。
        ToolCall reverification = executionPolicy == null ? null : executionPolicy.reverificationCall();
        if (reverification != null) {
            rejectDraftForContinuation(context, draft, false);
            return reverifyCandidate(reverification, context);
        }
        pruneRestoredPaths(context);
        WorkflowGateOutcome wfOutcome = handleWorkflowGateBeforeVerify(content, reasoning, planSummary, context, draft);
        if (wfOutcome.handled()) {
            return wfOutcome.result();
        }
        VerifyGateOutcome verifyOutcome = handleIndependentVerification(reasoning, planSummary, context, draft);
        if (verifyOutcome.handled()) {
            return verifyOutcome.result();
        }
        CompletionGate.Nudge nudge = evaluateCompletionNudge(content, planSummary, context);
        if (nudge != null) {
            if (!nudge.halt()) {
                reopenForFix("收尾门禁打回：" + nudge.reason());
            }
            return finisher(context, draft).nudge(nudge, content, reasoning, planSummary.plan(), context);
        }
        PostGateDecision postGate = runPostCompletionGates(content, reasoning, summary, step, context, draft);
        if (postGate.handled()) {
            return postGate.result();
        }
        // 仅在全部门禁通过、确认终态交付时附加独立验证摘要，避免写入被打回的中间草稿
        String finalContent = appendVerifyReport(content, verifyOutcome);
        if (!adversarialNote.isBlank()) {
            finalContent += "\n\n> " + adversarialNote;
        }
        if (!finalContent.equals(content)) {
            messages.set(messages.size() - 1, Message.assistant(finalContent, List.of(), reasoning));
        }
        String finalSummary = finalContent.isBlank() ? "任务完成（模型未返回文本）" : finalContent;
        boolean readOnlyDelivery = completionGate.isReadOnlySession()
            || (workflowGuard.enabled() && workflowGuard.phase() == WorkflowGuard.Phase.READ_ONLY_ANSWER);
        Result finished = finisher(context, draft).finish(finalContent, reasoning, finalSummary, planSummary, context,
            readOnlyDelivery, completionGate.isVerifiedDelivery(context.changedFiles(), context.checks()));
        if (finished != null && finished.failureCode() == null) {
            workflowGuard.markDelivered();
        }
        return finished;
    }

    private record PostGateDecision(boolean handled, Result result) {
        private static final PostGateDecision PASS = new PostGateDecision(false, null);
        private static final PostGateDecision CONTINUE = new PostGateDecision(true, null);

        private static PostGateDecision stop(Result result) {
            return new PostGateDecision(true, result);
        }
    }

    private CompletionGate.Nudge evaluateCompletionNudge(String content, PlanSummary planSummary, LoopContext context) {
        List<Message> messages = context.messages();
        IndependentCodeReviewer turnReviewer = independentCodeReviewer == null ? null
            : independentCodeReviewer.withEvidence(() -> IndependentCodeReviewer.ReviewEvidence
                .from(contextFitter.runMessagesSlice(messages), context.changedFiles(), context.checks()));
        Map<String, TextChange> changes = qualityChanges(context.changedFiles());
        if (boostMode && adversarialReviewer != null) {
            adversarialChanges = changes;
        }
        CompletionGate.Nudge nudge = completionGate.evaluate(context.changedFiles(), context.checks(),
            planSummary.plan(), planSummary.openSteps(),
            executionPolicy != null && executionPolicy.independentCompletionReview(context.changedFiles()), changes,
            qualityWorkspace, turnReviewer, content);
        if (nudge != null && !nudge.halt() && shouldSkipNudgeUnderPressure(context)) {
            nudge = completionGate.evaluateUnderPressure(context.changedFiles(), context.checks(), qualityWorkspace,
                independentCodeReviewer);
            if (nudge == null) {
                context.events().accept(new RunContinued(1, 1, "上下文接近上限，已跳过非阻断收尾催办"));
            }
        }
        return nudge;
    }

    private PostGateDecision runPostCompletionGates(String content, String reasoning, String summary, int step,
        LoopContext context, Message draft) {
        PostGateDecision adversarial = runAdversarialGate(content, reasoning, step, context, draft);
        if (adversarial.handled()) {
            return adversarial;
        }
        PostGateDecision policy = runExecutionPolicyReview(context, draft);
        if (policy.handled()) {
            return policy;
        }
        if (cancellation.cancelled()) {
            rejectedDrafts.add(draft);
            return PostGateDecision.stop(stopForCancellation(context.messages(), context.events()));
        }
        if (applySteering(context.messages(), context.events(), pendingInput.get())
            || !completionClaim.getAsBoolean()) {
            workflowGuard.returnToImplementingForFix();
            rejectDraftForContinuation(context, draft, false);
            safeCheckpoint(context.checkpoint(), context.messages());
            return PostGateDecision.CONTINUE;
        }
        return runStopHookGate(summary, context, draft);
    }

    private PostGateDecision runAdversarialGate(String content, String reasoning, int step, LoopContext context,
        Message draft) {
        int maxAdversarialRounds = boostMode ? 2 : 1;
        if (adversarialReviewer == null) {
            return PostGateDecision.PASS;
        }
        String guidance = "";
        String reason = "";
        String challengeBrief = "";
        if (counterexample == null) {
            if (adversarialChallengeRounds >= maxAdversarialRounds || step >= config.maxSteps()) {
                if (boostMode && step >= config.maxSteps() && adversarialChallengeRounds == 0) {
                    adversarialNote = "对抗复核未完成，本轮步骤预算已用尽。";
                }
                return PostGateDecision.PASS;
            }
            List<Message> runSlice = contextFitter.runMessagesSlice(context.messages());
            int runToolCalls = (int)runSlice.stream().filter(msg -> "tool".equals(msg.role())).count();
            if (!boostMode && !AdversarialReasoningReviewer.shouldReview(activeGoal, runToolCalls, content)) {
                return PostGateDecision.PASS;
            }
            var review = runAsyncAdversarialReview(content, reasoning, runSlice, context);
            if (cancellation.cancelled()) {
                return PostGateDecision.stop(stopForCancellation(context.messages(), context.events()));
            }
            adversarialNote = "";
            if (review.verdict() != AdversarialReasoningReviewer.Verdict.CHALLENGE_REQUIRED) {
                if (boostMode && review.verdict() != AdversarialReasoningReviewer.Verdict.PASSED) {
                    adversarialNote = review.verdict() == AdversarialReasoningReviewer.Verdict.SKIPPED
                        ? "对抗复核未完成，等待超时或已中断。" : "对抗复核未完成，未获得有效审查结果。";
                }
                return PostGateDecision.PASS;
            }
            if (boostMode && review.experiment() != null) {
                int latestInput = Message.lastRealUserTurnIndex(runSlice);
                String requirement = latestInput < 0 ? activeGoal : runSlice.get(latestInput).content();
                if (!review.experiment().appliesTo(requirement, context.changedFiles(), context.checks())) {
                    return PostGateDecision.PASS;
                }
                counterexample = new CounterexampleTracker(review.experiment());
                challengeBrief = review.formattedGuidance();
            } else {
                guidance = review.formattedGuidance();
                reason = "对抗性审查提出 " + review.challenges().size() + " 条逻辑质疑，要求回应或修正";
            }
        }
        if (counterexample != null) {
            String test = counterexample.request.testCommand();
            if (!counterexample.check.isEmpty()
                && completionGate.currentPassingTests().contains(counterexample.check)) {
                adversarialNote = counterexample.source + "　" + counterexample.check;
                return PostGateDecision.PASS;
            }
            Set<String> available = tools.names();
            boolean canTest = available.contains(ToolNames.SPAWN_AGENT) || available.contains(ToolNames.RUN_COMMAND);
            if (!canTest || step + 2 > config.maxSteps() || adversarialChallengeRounds >= maxAdversarialRounds) {
                String gap = !canTest ? "缺少可用验证工具" : "本轮复核预算已用尽";
                String result = counterexample.check.isEmpty() ? "缺少当前版本的定向测试记录 " + test
                    : counterexample.source + "　" + counterexample.check;
                adversarialNote = "反例未通过核验。" + gap + "，" + result + "。";
                return PostGateDecision.PASS;
            }
            reason = "复核反例，核对当前版本的定向测试记录";
            String probeGuidance = counterexample.request.guidance(available);
            guidance = challengeBrief.isBlank() ? probeGuidance : challengeBrief + "\n\n" + probeGuidance;
            if (adversarialChallengeRounds > 0) {
                guidance += counterexample.check.isEmpty() ? "\n尚无匹配的工具检查记录，文字说明不能替代实测。"
                    : "\n上次实测记录　" + counterexample.source + "　" + counterexample.check;
            }
        }
        adversarialChallengeRounds++;
        reopenForFix("对抗性审查提出逻辑质疑，交回规划模型重新核验");
        rejectDraftForContinuation(context, draft, true);
        context.runtimeGuidance().add(guidance);
        context.events().accept(new RunContinued(adversarialChallengeRounds, maxAdversarialRounds, reason));
        safeCheckpoint(context.checkpoint(), context.messages());
        return PostGateDecision.CONTINUE;
    }

    private PostGateDecision runExecutionPolicyReview(LoopContext context, Message draft) {
        if (executionPolicy == null) {
            return PostGateDecision.PASS;
        }
        String remaining =
            executionPolicy.review(List.copyOf(context.messages()), context.changedFiles(), context.checks());
        if (cancellation.cancelled()) {
            rejectedDrafts.add(draft);
            return PostGateDecision.stop(stopForCancellation(context.messages(), context.events()));
        }
        if (remaining == null) {
            return PostGateDecision.PASS;
        }
        workflowGuard.returnToImplementingForFix();
        rejectDraftForContinuation(context, draft, true);
        context.runtimeGuidance().add(remaining);
        context.events().accept(new RunContinued(1, 1, "核对目标后继续：" + Texts.oneLine(remaining, 120)));
        safeCheckpoint(context.checkpoint(), context.messages());
        return PostGateDecision.CONTINUE;
    }

    private PostGateDecision runStopHookGate(String summary, LoopContext context, Message draft) {
        if (!hooks.hasHooks(Hooks.Event.STOP) || stopHookBlocks >= 2) {
            return PostGateDecision.PASS;
        }
        Hooks.Result stopHook = fireLifecycleHook(Hooks.Event.STOP, "stop",
            Map.of("summary", summary, "changed_files", List.copyOf(context.changedFiles())), context.events());
        if (!stopHook.blocked()) {
            return PostGateDecision.PASS;
        }
        workflowGuard.returnToImplementingForFix();
        rejectDraftForContinuation(context, draft, true);
        stopHookBlocks++;
        String feedback = stopHook.output().isBlank() ? "Stop 钩子要求在结束前补充验证或收尾工作。" : stopHook.output();
        context.runtimeGuidance().add("[Stop 钩子要求继续]\n" + feedback);
        context.events().accept(new RunContinued(1, 1, "Stop 钩子要求继续：" + Texts.oneLine(feedback, 120)));
        safeCheckpoint(context.checkpoint(), context.messages());
        return PostGateDecision.CONTINUE;
    }

    private void reopenForFix(String reason) {
        workflowGuard.returnToImplementingForFix();
        if (phaseRouter != null) {
            phaseRouter.escalateToPlanner(reason);
        }
    }

    private static String appendVerifyReport(String content, VerifyGateOutcome verifyOutcome) {
        if (verifyOutcome == null || verifyOutcome.reportSummary().isBlank()) {
            return content;
        }
        if (!verifyOutcome.verificationPath().isBlank() && content.contains(verifyOutcome.verificationPath())) {
            return content;
        }
        return (content.isBlank() ? "" : content + "\n\n") + verifyOutcome.reportSummary();
    }

    private record WorkflowGateOutcome(boolean handled, Result result) {
        static WorkflowGateOutcome pass() {
            return new WorkflowGateOutcome(false, null);
        }

        static WorkflowGateOutcome continueLoop() {
            return new WorkflowGateOutcome(true, null);
        }

        static WorkflowGateOutcome stop(Result result) {
            return new WorkflowGateOutcome(true, result);
        }
    }

    private record VerifyGateOutcome(boolean handled, Result result, String reportSummary, String verificationPath) {
        static VerifyGateOutcome pass(String reportSummary, String verificationPath) {
            return new VerifyGateOutcome(false, null, reportSummary == null ? "" : reportSummary,
                verificationPath == null ? "" : verificationPath);
        }

        static VerifyGateOutcome continueLoop() {
            return new VerifyGateOutcome(true, null, "", "");
        }

        static VerifyGateOutcome stop(Result result) {
            return new VerifyGateOutcome(true, result, "", "");
        }
    }

    private WorkflowGateOutcome handleWorkflowGateBeforeVerify(String content, String reasoning,
        PlanSummary planSummary, LoopContext context, Message draft) {
        if (!workflowGuard.enabled()) {
            return WorkflowGateOutcome.pass();
        }
        WorkflowGuard.GateAction action =
            workflowGuard.checkCompletionBeforeVerify(context.changedFiles(), planSummary.plan(), content);
        if (action.type() == WorkflowGuard.GateActionType.ALLOW) {
            return WorkflowGateOutcome.pass();
        }
        if (action.type() == WorkflowGuard.GateActionType.NUDGE) {
            rejectDraftForContinuation(context, draft, true);
            context.runtimeGuidance().add(action.guidance());
            context.events().accept(new RunContinued(1, 2, action.reason()));
            safeCheckpoint(context.checkpoint(), context.messages());
            return WorkflowGateOutcome.continueLoop();
        }
        List<String> changed = List.copyOf(context.changedFiles());
        List<String> checksOut = List.copyOf(context.checks());
        if (action.type() == WorkflowGuard.GateActionType.HALT_CLARIFYING) {
            emitFinalTextBlock(content, reasoning, context.events());
            context.events().accept(RunEnded.of(RunOutcome.NEED_INPUT, RunFailureCode.NEED_INPUT.name(), content,
                changed, checksOut, planSummary.plan(), List.of("补充澄清信息后继续")));
            return WorkflowGateOutcome.stop(new Result(content, RunFailureCode.NEED_INPUT.name(),
                conversation(context.messages()), changed, checksOut, planSummary.plan()));
        }
        String blockedText = content.isBlank() ? action.reason() : content + "\n\n> [!WARNING]\n> " + action.reason();
        context.messages().set(context.messages().size() - 1, Message.assistant(blockedText, List.of(), reasoning));
        emitFinalTextBlock(blockedText, reasoning, context.events());
        context.events().accept(RunEnded.of(RunOutcome.BLOCKED, RunFailureCode.BLOCKED.name(), blockedText, changed,
            checksOut, planSummary.plan(), List.of("确认计划或重新发起请求")));
        return WorkflowGateOutcome.stop(new Result(blockedText, RunFailureCode.BLOCKED.name(),
            conversation(context.messages()), changed, checksOut, planSummary.plan()));
    }

    private VerifyGateOutcome handleIndependentVerification(String reasoning, PlanSummary planSummary,
        LoopContext context, Message draft) {
        if (!independentVerificationGate.enabled() || context.changedFiles().isEmpty()) {
            return VerifyGateOutcome.pass("", "");
        }
        workflowGuard.enterVerifying();
        List<String> currentTests = completionGate.currentPassingTests();
        var startGuard = new ToolStartGuard(cancellation, pendingInput);
        // 纯 Git 操作不自动启动源码测试，显式配置的路径策略仍应在交付前核对。
        var outcome = !editedCodeDirectly && VerificationCheck.isRoutineVcsTask(activeGoal)
            ? IndependentVerificationGate.Outcome.pass("", "", "")
            : independentVerificationGate.evaluate(context.changedFiles(), currentTests, !currentTests.isEmpty(),
                workflowGuard.phase() == WorkflowGuard.Phase.SCOPED_EDIT && !isGoalActive(),
                (dir, command) -> runVerificationCommand(dir, command, context, startGuard));
        if (cancellation.cancelled()) {
            rejectedDrafts.add(draft);
            return VerifyGateOutcome.stop(stopForCancellation(context.messages(), context.events()));
        }
        if (startGuard.correction() != null && startGuard.correction().hasInput()) {
            rejectDraftForContinuation(context, draft, false);
            workflowGuard.returnToImplementingForFix();
            applySteering(context.messages(), context.events(), startGuard.correction());
            return VerifyGateOutcome.continueLoop();
        }
        if (independentVerificationGate.usesCustomRunner() && !outcome.executedCheckLine().isBlank()) {
            if (!context.checks().contains(outcome.executedCheckLine())) {
                context.checks().add(outcome.executedCheckLine());
            }
            completionGate.recordOutcome(List.of(), List.of(outcome.executedCheckLine()));
        }
        outcome = independentVerificationGate.checkProjectPolicy(outcome, context.changedFiles(),
            completionGate.currentChecks(), workflowGuard.phase() != WorkflowGuard.Phase.SCOPED_EDIT);
        boolean verifyFailed = outcome.status() != IndependentVerificationGate.Status.PASS;
        List<String> verifyFailureSummaries =
            verifyFailed && !outcome.reason().isBlank() ? List.of(outcome.reason()) : List.of();
        runLedger
            .appendEntry(new LedgerEntry.VerificationEntry(new ToolOutcome.VerifyOutcome("independent-verification",
                !verifyFailed, verifyFailed ? 0 : 1, verifyFailed ? 1 : 0, verifyFailureSummaries), "", Instant.now()));
        if (!verifyFailed && independentVerificationGate.lastPassNoSuite()) {
            completionGate.markAssessedWithoutTestSuite();
        }
        if (outcome.status() == IndependentVerificationGate.Status.RETRY_FIX) {
            workflowGuard.returnToImplementingForFix();
            if (phaseRouter != null) {
                phaseRouter.escalateToPlanner("独立验证门禁失败，交回规划模型定位根因：" + outcome.reason());
            }
            rejectDraftForContinuation(context, draft, true);
            context.runtimeGuidance().add(outcome.guidance());
            int attempt = Math.max(1, outcome.attempt());
            int maxAttempts = Math.max(attempt, outcome.maxAttempts());
            context.events().accept(new RunContinued(attempt, maxAttempts, outcome.reason()));
            safeCheckpoint(context.checkpoint(), context.messages());
            return VerifyGateOutcome.continueLoop();
        }
        if (outcome.status() == IndependentVerificationGate.Status.HALT_FAILED) {
            workflowGuard.markVerificationFailed();
            List<String> changed = List.copyOf(context.changedFiles());
            List<String> checksOut = List.copyOf(context.checks());
            String failedText = outcome.reportSummary().isBlank() ? outcome.reason() : outcome.reportSummary();
            context.messages().set(context.messages().size() - 1, Message.assistant(failedText, List.of(), reasoning));
            emitFinalTextBlock(failedText, reasoning, context.events());
            context.events()
                .accept(RunEnded.of(RunOutcome.VERIFICATION_FAILED, RunFailureCode.VERIFICATION_FAILED.name(),
                    failedText, changed, checksOut, planSummary.plan(), List.of("查看验证记录并排查失败测试", "修复后重新验证")));
            return VerifyGateOutcome.stop(new Result(failedText, RunFailureCode.VERIFICATION_FAILED.name(),
                conversation(context.messages()), changed, checksOut, planSummary.plan()));
        }
        return VerifyGateOutcome.pass(outcome.reportSummary(), outcome.verificationPath());
    }

    /** 自动验证与手动命令使用同一权限、沙箱、钩子和变更追踪。后台释放后只查询原任务。 */
    private IndependentVerificationGate.CommandExecution runVerificationCommand(Path directory, String command,
        LoopContext context, ToolStartGuard guard) {
        String workdir = directory.toString();
        if (qualityWorkspace != null && directory.startsWith(qualityWorkspace.toAbsolutePath().normalize())) {
            workdir = qualityWorkspace.toAbsolutePath().normalize().relativize(directory).toString();
        }
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("command", command);
        if (!workdir.isBlank()) {
            args.put("workdir", workdir);
        }
        int timeoutSeconds = verificationTimeoutSeconds(command);
        int maxWaits = verificationMaxWaits(timeoutSeconds);
        args.put("timeoutSeconds", timeoutSeconds);
        ToolCall call = new ToolCall("verify_" + UUID.randomUUID(), ToolNames.RUN_COMMAND, args);
        List<Message> messages = context.messages();
        Message draft = messages.removeLast();
        try {
            for (int waits = 0;; waits++) {
                if (executionPolicy != null && !executionPolicy.permits(call)) {
                    return new IndependentVerificationGate.CommandExecution(-1, executionPolicy.denialReason(call), "");
                }
                if (executionPolicy != null) {
                    executionPolicy.beforeTool(call);
                }
                messages.add(Message.assistant("核对本次修改的测试结果。", List.of(call)));
                ToolExecutor.Outcome result = toolExecutor.execute(call, context.events(), guard, true);
                recordToolOutcome(call, result, context.changedFiles(), context.checks(), messages);
                if (result.status() != ToolExecutor.OutcomeStatus.RUNNING || cancellation.cancelled()
                    || guard.correction() != null || waits >= maxWaits) {
                    return IndependentVerificationGate.CommandExecution.fromTool(result);
                }
                String id = ToolResults.commandTaskId(result.result());
                if (id.isEmpty()) {
                    return IndependentVerificationGate.CommandExecution.fromTool(result);
                }
                call = new ToolCall("verify_" + UUID.randomUUID(), ToolNames.COMMAND_STATUS,
                    Map.of("taskId", id, "waitSeconds", 30));
            }
        } finally {
            messages.add(draft);
        }
    }

    static int verificationTimeoutSeconds(String command) {
        if (command == null || command.isBlank()) {
            return 300;
        }
        String lower = command.toLowerCase(Locale.ROOT);
        // 多模块 JVM/Rust 全量测试（mvnw/mvn/gradle/cargo test）常需 3–8 分钟，180s 会误判超时。
        if (lower.contains("mvnw") || lower.contains("mvn ") || lower.contains("gradle")
            || lower.contains("cargo test")) {
            return 600;
        }
        return 300;
    }

    static int verificationMaxWaits(int timeoutSeconds) {
        return Math.max(7, (Math.max(0, timeoutSeconds) / 30) + 2);
    }

    private void runMidCodingCheckpointIfDue(LoopContext context) {
        if (!workflowGuard.enabled() || qualityWorkspace == null || cancellation.cancelled()
            || !workflowGuard.isMidCodingCheckpointDue()) {
            return;
        }
        String target = latestVerifiableChangedFile(context.changedFiles());
        long cooldownMs =
            isHeavyBuildWorkspace(qualityWorkspace, target) ? WorkflowGuard.HEAVY_CHECKPOINT_COOLDOWN_MS : 0L;
        if (!workflowGuard.consumeMidCodingCheckpointDue(cooldownMs, WorkflowGuard.RECENT_VERIFICATION_AVOIDANCE_MS)) {
            return;
        }
        try {
            LocalCodeChecker checker = LocalCodeChecker.installed(qualityWorkspace);
            if (!checker.available()) {
                return;
            }
            long started = System.nanoTime();
            String diagnostic = checker.diagnose(target);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            LoggerFactory.getLogger(AgentLoop.class).info("Mid-coding checkpoint completed in {}ms (target={})",
                elapsedMs, target);
            if (diagnostic != null && !diagnostic.isBlank() && !diagnostic.startsWith("ERROR: 没有可用")
                && !diagnostic.startsWith("当前文件无诊断错误")) {
                String bounded = diagnostic.length() > 1_200 ? diagnostic.substring(0, 1_200) + "\n…（已截断）" : diagnostic;
                context.runtimeGuidance().add("[编码中途检查点] 阶段性编译/类型诊断发现以下问题，请先就地修复再继续下一改动：\n" + bounded);
            }
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(AgentLoop.class).debug("编码中途检查点跳过: {}", e.getMessage());
        }
    }

    private static boolean isHeavyBuildWorkspace(Path workspace, String target) {
        if (workspace == null) {
            return false;
        }
        if (Files.isRegularFile(workspace.resolve("pom.xml")) || Files.isRegularFile(workspace.resolve("Cargo.toml"))
            || Files.isRegularFile(workspace.resolve("build.gradle"))
            || Files.isRegularFile(workspace.resolve("build.gradle.kts"))
            || Files.isRegularFile(workspace.resolve("settings.gradle"))
            || Files.isRegularFile(workspace.resolve("settings.gradle.kts"))) {
            return true;
        }
        if (target == null || target.isBlank()) {
            return false;
        }
        String lower = target.toLowerCase(Locale.ROOT);
        return lower.endsWith(".java") || lower.endsWith(".kt") || lower.endsWith(".kts") || lower.endsWith(".rs");
    }

    private static String latestVerifiableChangedFile(Set<String> changedFiles) {
        if (changedFiles == null || changedFiles.isEmpty()) {
            return null;
        }
        String last = null;
        for (String path : changedFiles) {
            if (VerificationCheck.touchesVerifiableCode(List.of(path))) {
                last = path;
            }
        }
        return last;
    }

    private AdversarialReasoningReviewer.ReviewOutcome runAsyncAdversarialReview(String content, String reasoning,
        List<Message> runSlice, LoopContext context) {
        AdversarialReasoningReviewer.EvidencePacket packet =
            AdversarialReasoningReviewer.buildPacket(activeGoal, content, reasoning, runSlice, context.changedFiles(),
                context.checks(), hypotheses == null ? "" : hypotheses.reviewNotes());
        if (boostMode) {
            packet = packet.forBoost(adversarialChanges, tools.names());
        }
        AtomicBoolean timedOut = new AtomicBoolean(false);
        CompletableFuture<AdversarialReasoningReviewer.ReviewOutcome> future =
            adversarialReviewer.reviewAsync(packet, timedOut::get);
        long timeoutSeconds = adversarialReviewTimeoutSeconds();
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (!future.isDone()) {
            if (cancellation.cancelled() || System.nanoTime() >= deadlineNanos) {
                timedOut.set(true);
                future.cancel(true);
                return AdversarialReasoningReviewer.ReviewOutcome.skipped("cancelled_or_timeout");
            }
            try {
                future.get(50, TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                // 短超时轮询以保证用户取消时立即退出
                LoggerFactory.getLogger(AgentLoop.class).trace("对抗性审查等待中: {}", timeout.getClass().getSimpleName());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                timedOut.set(true);
                future.cancel(true);
                return AdversarialReasoningReviewer.ReviewOutcome.skipped("interrupted");
            } catch (ExecutionException error) {
                return AdversarialReasoningReviewer.ReviewOutcome.failed(error.getMessage());
            }
        }
        return future.getNow(AdversarialReasoningReviewer.ReviewOutcome.skipped("empty"));
    }

    private long adversarialReviewTimeoutSeconds() {
        long defaultSeconds = boostMode ? 90L : 45L;
        long configured = Long.getLong("pilot.loop.adversarial-timeout-seconds", defaultSeconds);
        return Math.max(5L, Math.min(300L, configured));
    }

    private boolean isGoalActive() {
        return executionPolicy != null && executionPolicy.goalActive();
    }

    private boolean strictCompletionChecks() {
        return config.completionChecks() || isGoalActive();
    }

    private RunFinisher finisher(LoopContext context, Message draft) {
        var policy = new RunFinisher.Policy(lintGate::releaseSummary, lintGate::stopsOnFailure,
            config::completionChecks, this::isGoalActive);
        return new RunFinisher(policy, this::emitFinalTextBlock, this::conversation,
            events -> rejectDraftForContinuation(context, draft, true),
            messages -> safeCheckpoint(context.checkpoint(), messages));
    }

    private PlanSummary currentPlanSummary() {
        List<PlanItem> plan = planSnapshot();
        int done = (int)plan.stream().filter(PlanItem::done).count();
        List<String> openSteps = plan.stream().filter(PlanItem::open).map(PlanItem::step).toList();
        List<String> blockedSteps = plan.stream().filter(PlanItem::blocked).map(PlanItem::step).toList();
        return new PlanSummary(plan, done, openSteps, blockedSteps);
    }

    private void pruneRestoredPaths(LoopContext context) {
        // 只能用写前快照排除本轮已经还原的文件，不能相信模型声称撤销或 git status 为空。
        // 续跑继承的修改无法由本轮基线证明还原，仍保留并要求验证。
        try {
            Set<String> restored = restoredPaths.get();
            if (restored != null) {
                context.changedFiles()
                    .removeIf(path -> restored.contains(path) && !context.inheritedPaths().contains(path));
                planGate.observeChangedFiles(context.changedFiles().size());
            }
        } catch (RuntimeException ignored) {
            // 无法核验时保守保留改动，继续走验证门。
        }
    }

    private boolean shouldSkipNudgeUnderPressure(LoopContext context) {
        List<Message> messages = context.messages();
        if (!CompletionPressure.tooFull(messages, tools.definitions(), contextFitter.contextLimit(),
            client.capacity())) {
            return false;
        }
        contextFitter.fitHistoryToInputBudget(messages, context.events(), null);
        return CompletionPressure.tooFull(messages, tools.definitions(), contextFitter.contextLimit(),
            client.capacity());
    }

    private Result reverifyCandidate(ToolCall reverification, LoopContext context) {
        List<Message> messages = context.messages();
        Consumer<SessionEvent> events = context.events();
        Consumer<List<Message>> checkpoint = context.checkpoint();
        Set<String> changedFiles = context.changedFiles();
        List<String> checks = context.checks();
        messages.add(Message.assistant("当前源码变化使先前验证失效，自动复跑定向检查。", List.of(reverification)));
        events.accept(new RunContinued(1, 1, "当前源码变化，自动复跑先前成功的定向检查"));
        ToolStartGuard startGuard = new ToolStartGuard(cancellation, pendingInput);
        ToolExecutor.Outcome outcome;
        if (!executionPolicy.permits(reverification)) {
            outcome = new ToolExecutor.Outcome(reverification.name(),
                ToolResults.skipped(executionPolicy.denialReason(reverification)), null, null);
        } else {
            executionPolicy.beforeTool(reverification);
            outcome = toolExecutor.execute(reverification, events, startGuard);
        }
        recordToolOutcome(reverification, outcome, changedFiles, checks, messages);
        flushToolImages(messages);
        if (startGuard.correction() != null && startGuard.correction().hasInput()) {
            applySteering(messages, events, startGuard.correction());
        }
        safeCheckpoint(checkpoint, messages);
        if (cancellation.cancelled()) {
            return stopForCancellation(messages, events);
        }
        return null;
    }

    /** 非模型故障可请求一次禁用工具的收尾；端点失败或预算耗尽时直接保留本地说明。 */
    private Result finalizeFailure(LoopContext context, LoopUsageTracker usage, String code, String reason,
        boolean emitFailure) {
        List<Message> messages = context.messages();
        Consumer<SessionEvent> events = context.events();
        String finalText = "本轮未能完整结束（" + code + "）：" + Texts.oneLine(reason, 500) + (RunFailureCode.NO_PROGRESS.is(code)
            ? "\n\n已有进度已保存。可以先继续一次推进未完成步骤，或直接补充要执行的命令与资料后重新发送。" : "\n\n已有进度已保存。请根据上面的原因补充条件或选择继续执行。");
        String finalReasoning = "";
        if (!cancellation.cancelled() && !WireEnum.in(code, RunFailureCode.NO_PROGRESS, RunFailureCode.MODEL_ERROR,
            RunFailureCode.MODEL_NETWORK, RunFailureCode.MODEL_INCOMPLETE)) {
            try {
                if (executionPolicy != null) {
                    executionPolicy.beginFinalization();
                }
                refreshTaskContext(messages);
                ArrayList<Message> request = new ArrayList<>(messages);
                request.add(
                    Message.user("[系统收尾要求] 本轮必须现在结束，禁止调用工具，也不要假装任务已经完成。" + "请基于已有对话和证据给用户一份可直接阅读的阶段交付：先说明实际完成了什么和证据，"
                        + "再说明未完成项；最后写明停止原因与恢复所需条件。停止代码：" + code + "；停止原因：" + reason));
                Checks.isTrue(RequestBudget
                    .assessRequest(request, List.of(), contextFitter.contextLimit(), client.capacity()).fits(),
                    () -> new IllegalStateException("收尾请求超出安全上下文预算"));
                usage.start(request, contextFitter.contextLimit());
                ModelResponse response = client.chat(List.copyOf(request), List.of());
                usage.finish(response);
                if (response.finishReason() == ModelResponse.FinishReason.STOP
                    && (response.toolCalls() == null || response.toolCalls().isEmpty())
                    && hasText(response.content())) {
                    finalText = response.content();
                    finalReasoning = response.reasoningContent() == null ? "" : response.reasoningContent();
                }
            } catch (RuntimeException ignored) {
                usage.abort();
                // 收尾请求失败同样要清掉中断标记，避免池化线程带着它影响后续任务
                Thread.interrupted();
            }
        }
        messages.add(Message.assistant(finalText, List.of(), finalReasoning));
        emitFinalTextBlock(finalText, finalReasoning, events);
        List<PlanItem> plan = planSnapshot();
        List<String> changed = List.copyOf(context.changedFiles());
        List<String> checksOut = List.copyOf(context.checks());
        RunOutcome outcome = RunOutcome.fromCode(code);
        if (emitFailure) {
            if (outcome.failure()) {
                events.accept(new RunFailed(code, reason, true));
            } else {
                events.accept(RunEnded.of(outcome, code, finalText, changed, checksOut, plan, List.of("根据停止原因处理后继续")));
            }
        }
        return new Result(finalText, code, conversation(messages), changed, checksOut, plan);
    }

    private static boolean hasText(String value) {
        return LoopMessageSupport.hasText(value);
    }

    private boolean parallelSafe(ToolCall call) {
        return tools.find(call.name())
            .map(tool -> tool.parallelSafe(call.args()) && permissionGate.check(call, tool).isAllowed()).orElse(false);
    }

    private Set<String> parallelWriteTargets(ToolCall call) {
        if (!ToolNames.FILE_EDITS.contains(call.name())) {
            return Set.of();
        }
        return tools.find(call.name()).map(tool -> {
            if (tool.hardBlocked(call.args()) || tool.confirm(call.args())) {
                return Set.<String>of();
            }
            var permission = permissionGate.check(call, tool);
            if (!permission.isAllowed() || permission.tier() == PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE) {
                return Set.<String>of();
            }
            List<String> targets = tool.writtenPaths(call.args());
            if (targets == null || targets.isEmpty()) {
                return Set.<String>of();
            }
            Set<String> out = new LinkedHashSet<>();
            for (String target : targets) {
                if (target == null || target.isBlank()) {
                    return Set.<String>of();
                }
                out.add(target.strip());
            }
            return Set.copyOf(out);
        }).orElse(Set.of());
    }

    /** 工具产出的图片；等本批 tool 结果全部落进历史后再统一作为一条 user 消息发出。 */
    private final List<LoopMessageSupport.PendingToolImages> pendingToolImages = new ArrayList<>();

    private void flushToolImages(List<Message> messages) {
        LoopMessageSupport.flushToolImages(pendingToolImages, messages);
    }

    private void recordToolOutcome(ToolCall call, ToolExecutor.Outcome outcome, Set<String> changedFiles,
        List<String> checks, List<Message> messages) {
        outcome = completionGate.scopeCommandResult(call, outcome);
        if (!ToolResults.isSkipped(outcome.result())) {
            completionGate.recordTarget(call);
            completionGate.countToolCall();
            if (RuntimeGuidance.isExternalBlocker(outcome)) {
                completionGate.recordExternalBlocker();
            }
            String rawResult = outcome.result();
            boolean envBlockedFailure = ToolResults.isNestedSandboxFailure(rawResult) || (!outcome.checks().isEmpty()
                && outcome.checks().stream().allMatch(VerificationCheck::isFailing)
                && outcome.checks().stream().allMatch(c -> VerificationCheck.isBroadEnvOnlySuiteFailure(c, rawResult)));
            completionGate.recordOutcome(outcome.changedPaths(), outcome.checks(), envBlockedFailure);
            if (isSuccessfulDiffInspection(call, outcome)) {
                completionGate.markDiffInspected(isWideOrFullDiffInspection(call, changedFiles));
            }
            if (!envBlockedFailure && !outcome.failureDigest().isBlank()) {
                completionGate.recordVerificationFailure(outcome.failureDigest(), outcome.failureSignature());
            }
            if (ToolNames.RUN_E2E_SPEC.equals(call.name())) {
                recordE2eSpecGateOutcome(outcome);
            }
            if (phaseRouter != null) {
                phaseRouter.onToolOutcome(call.name(), ToolResults.isError(outcome.result()),
                    !outcome.changedPaths().isEmpty(), !outcome.failureDigest().isBlank());
                if (ToolNames.REQUEST_PLAN_APPROVAL.equals(call.name())
                    && workflowGuard.phase() == WorkflowGuard.Phase.IMPLEMENTING) {
                    phaseRouter.switchToExecution("编码计划已获用户批准，切换至执行模型");
                }
            }
            if (!outcome.changedPaths().isEmpty() && !ToolResults.isError(outcome.result())
                && ToolNames.FILE_EDITS.contains(call.name())) {
                completionGate.recordFileEditDiagnostics(outcome.changedPaths(), outcome.result(), qualityWorkspace);
            }
            if (!outcome.changedPaths().isEmpty() && VerificationCheck.touchesVerifiableCode(outcome.changedPaths())) {
                if (ToolNames.FILE_EDITS.contains(call.name())) {
                    editedCodeDirectly = true;
                    completionGate.markDirectCodeEdit();
                }
                workflowGuard.recordCodeEdit(outcome.changedPaths());
                independentVerificationGate.onCodeChanged();
            }
            if (ToolNames.UPDATE_PLAN.equals(call.name()) && !ToolResults.isError(outcome.result())) {
                List<PlanItem> latestPlan = planSnapshot();
                int completedNow = (int)latestPlan.stream().filter(PlanItem::done).count();
                if (completedNow > lastCompletedPlanSteps) {
                    workflowGuard.onPlanStepCompleted();
                }
                lastCompletedPlanSteps = completedNow;
                workflowGuard.syncPlanProgress(latestPlan);
            }
        }
        changedFiles.addAll(outcome.changedPaths());
        if (!workflowGuard.enabled()) {
            planGate.observeChangedFiles(changedFiles.size());
        }
        synchronized (touchedPaths) {
            touchedPaths.addAll(outcome.changedPaths());
            Object readPath = call.args() == null ? null : call.args().get("path");
            if (readPath != null && !readPath.toString().isBlank()) {
                touchedPaths.add(readPath.toString());
            }
        }
        if (!outcome.changedPaths().isEmpty()) {
            clearPhaseHint();
        } else if (!ToolResults.isError(outcome.result()) && !ToolResults.isSkipped(outcome.result())) {
            clearPhaseHintIfExplored(call);
        }
        boolean ranBuildOrTest = CodeDiagnosticsTool.NAME.equals(call.name());
        for (String check : outcome.checks()) {
            if (!checks.contains(check)) {
                checks.add(check);
            }
            VerificationCheck.Kind kind = VerificationCheck.classifySummary(check);
            if (kind == VerificationCheck.Kind.BUILD || kind == VerificationCheck.Kind.TEST) {
                ranBuildOrTest = true;
            }
        }
        if (ranBuildOrTest) {
            workflowGuard.recordVerificationActivity();
        }
        recordLedgerToolFact(call, outcome);
        messages.add(Message.tool(call.callId(), outcome.result()));
        if (counterexample != null) {
            counterexample.observe(call, outcome);
        }
        if (hypotheses != null) {
            if (!outcome.changedPaths().isEmpty() || ToolResults.isChangeTrackingIncomplete(outcome.result())) {
                hypotheses.invalidateObservations(null);
            } else {
                // 失败实验的真实输出可以推翻假设。拒绝、取消、超时和启动错误不提供执行证据。
                boolean running = outcome.status() == ToolExecutor.OutcomeStatus.RUNNING;
                boolean exited =
                    (ToolNames.RUN_COMMAND.equals(call.name()) || ToolNames.COMMAND_STATUS.equals(call.name()))
                        && outcome.status() == ToolExecutor.OutcomeStatus.PERMANENT_FAILURE && outcome.check() != null
                        && (outcome.check().contains(" → exit ") || VerificationCheck.isFailing(outcome.check()));
                if (outcome.usableEvidence() || running || exited) {
                    hypotheses.observe(call, outcome.result(), running);
                }
            }
        }
        stopIfBrowserHasNothingToClick(outcome.result());
        if (!outcome.images().isEmpty()) {
            pendingToolImages.add(new LoopMessageSupport.PendingToolImages(call, outcome.images()));
        }
        if (executionPolicy != null) {
            executionPolicy.observed(call, outcome);
        }
        if (outcomeListener != null) {
            outcomeListener.accept(call, outcome);
        }
    }

    private void recordE2eSpecGateOutcome(ToolExecutor.Outcome outcome) {
        boolean passed = outcome.checks().stream()
            .anyMatch(check -> VerificationCheck.passingKind(check) == VerificationCheck.Kind.TEST);
        boolean failed =
            outcome.checks().stream().anyMatch(VerificationCheck::isFailing) || ToolResults.isError(outcome.result());
        if (passed && !failed) {
            completionGate.recordE2eOutcome(true, "", "");
            return;
        }
        if (failed) {
            String raw = outcome.result() == null ? "" : outcome.result().strip();
            String digest = !outcome.failureDigest().isBlank() ? outcome.failureDigest() : Texts.oneLine(raw, 400);
            String sig =
                !outcome.failureSignature().isBlank() ? outcome.failureSignature() : deriveE2eFailureSignature(raw);
            completionGate.recordE2eOutcome(false, digest, sig);
        }
    }

    private static String deriveE2eFailureSignature(String raw) {
        if (raw == null || raw.isBlank()) {
            return "e2e:failed";
        }
        String failedLines = raw.lines().map(String::strip)
            .filter(line -> line.startsWith("- [FAIL]") || line.startsWith("E2E 验收结果 [") || line.startsWith("ERROR:"))
            .map(line -> line.replaceAll(",\\s*\\d+ms\\)", ")").replaceAll("耗时\\s*\\d+ms", "耗时"))
            .collect(Collectors.joining("\n"));
        String basis = failedLines.isBlank() ? Texts.oneLine(raw, 240) : failedLines;
        return "e2e:" + Sha256.hex(basis).substring(0, 12);
    }

    private void recordLedgerToolFact(ToolCall call, ToolExecutor.Outcome outcome) {
        LoopMessageSupport.recordLedgerToolFact(runLedger, call, outcome);
    }

    /** 快照连续三次都是 0 个可点击元素时停手。读文件、跑检查这种重复不在这里中断。 */
    private void stopIfBrowserHasNothingToClick(String result) {
        if (result == null || !result.contains("可交互元素:")) {
            return;
        }
        if (result.contains("可交互元素: 0")) {
            emptyBrowserSnapshots++;
            Checks.isTrue(emptyBrowserSnapshots < MAX_EMPTY_BROWSER_SNAPSHOTS,
                () -> new ExecutionPolicy.Stop(RunFailureCode.NO_PROGRESS,
                    "浏览器连续 " + emptyBrowserSnapshots + " 次打开的页面都没有可点击元素，验收停在这里。不要重复打开同一地址。"));
            return;
        }
        emptyBrowserSnapshots = 0;
    }

    /** 连续多轮全都是「没变化」的短结果时先温和提醒，持续空转达到高安全阈值再熔断。 */
    private void stopIfObservationWentIdle(List<ToolExecutor.Outcome> outcomes, LoopContext context) {
        if (outcomes.isEmpty()) {
            return;
        }
        boolean idle = outcomes.stream().allMatch(outcome -> {
            String result = outcome.result();
            return result != null && (result.startsWith("文件未变化") || result.startsWith("与上次相同，未再执行"));
        });
        if (!idle) {
            idleDedupRounds = 0;
            return;
        }
        idleDedupRounds++;
        Checks.isTrue(idleDedupRounds < IDLE_OBSERVATION_ABORT_AT,
            () -> new ExecutionPolicy.Stop(RunFailureCode.NO_PROGRESS,
                "连续 " + idleDedupRounds + " 轮没有新观察，验收停在这里。请直接根据已有信息收尾，或改一个还没试过的做法。"));
        if (executionPolicy == null && idleDedupRounds == IDLE_OBSERVATION_REMIND_AT) {
            context.runtimeGuidance()
                .add("最近连续 " + idleDedupRounds + " 轮只读查询均命中未变化缓存，没有获取新信息。请改查新的文件/行区间，或基于已有上下文直接推进修改、运行验证或给出明确答复。");
        }
    }

    private static final Set<String> GIT_GLOBAL_VALUE_OPTIONS =
        Set.of("-c", "-C", "--git-dir", "--work-tree", "--namespace", "--super-prefix", "--config-env");

    private static boolean isSuccessfulDiffInspection(ToolCall call, ToolExecutor.Outcome outcome) {
        if (call == null || outcome == null || !outcome.changedPaths().isEmpty()
            || ToolResults.isError(outcome.result()) || ToolResults.isSkipped(outcome.result())) {
            return false;
        }
        if (outcome.status() != ToolExecutor.OutcomeStatus.SUCCESS
            && outcome.status() != ToolExecutor.OutcomeStatus.EMPTY) {
            return false;
        }
        if (GitDiffTool.NAME.equals(call.name())) {
            return true;
        }
        if (!ToolNames.RUN_COMMAND.equals(call.name()) || call.args() == null) {
            return false;
        }
        Object command = call.args().get("command");
        return command != null && isGitDiffCommand(String.valueOf(command));
    }

    static boolean isGitDiffCommand(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        for (String segment : splitCommandSegments(command)) {
            if (isGitDiffSegment(segment)) {
                return true;
            }
        }
        return false;
    }

    static boolean isWideOrFullDiffInspection(ToolCall call, Set<String> changedFiles) {
        if (call == null) {
            return false;
        }
        if (GitDiffTool.NAME.equals(call.name())) {
            Object path = call.args() == null ? null : call.args().get("path");
            return path == null || String.valueOf(path).isBlank() || (changedFiles != null && changedFiles.size() <= 1);
        }
        if (!ToolNames.RUN_COMMAND.equals(call.name()) || call.args() == null) {
            return false;
        }
        Object rawCmd = call.args().get("command");
        if (rawCmd == null) {
            return false;
        }
        for (String segment : splitCommandSegments(String.valueOf(rawCmd))) {
            if (isWideOrFullGitDiffSegment(segment, changedFiles)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isWideOrFullGitDiffSegment(String segment, Set<String> changedFiles) {
        List<String> tokens = splitOutsideQuotes(segment, false, Character::isWhitespace);
        int argStart = findGitDiffArgStart(tokens);
        if (argStart < 0) {
            return false;
        }
        return isWideOrFullGitDiffArgs(tokens, argStart, changedFiles);
    }

    private static int findGitDiffArgStart(List<String> tokens) {
        int idx = 0;
        while (idx < tokens.size() && isEnvAssignment(tokens.get(idx))) {
            idx++;
        }
        if (idx >= tokens.size() || !isGitExecutable(tokens.get(idx))) {
            return -1;
        }
        idx++;
        while (idx < tokens.size()) {
            String token = tokens.get(idx);
            if (GIT_GLOBAL_VALUE_OPTIONS.contains(token)) {
                idx += 2;
            } else if (token.startsWith("-")) {
                idx++;
            } else {
                return "diff".equals(token) ? idx + 1 : -1;
            }
        }
        return -1;
    }

    private static boolean isWideOrFullGitDiffArgs(List<String> tokens, int start, Set<String> changedFiles) {
        boolean hasWideContext = false;
        for (int idx = start; idx < tokens.size(); idx++) {
            String token = tokens.get(idx);
            if ("--".equals(token)) {
                break;
            }
            if (token.startsWith("-U")) {
                String num =
                    token.length() > 2 ? token.substring(2) : (idx + 1 < tokens.size() ? tokens.get(++idx) : "");
                hasWideContext |= parsePositiveInt(num) >= 10;
            } else if (token.startsWith("--unified=")) {
                hasWideContext |= parsePositiveInt(token.substring("--unified=".length())) >= 10;
            }
        }
        return hasWideContext;
    }

    private static int parsePositiveInt(String text) {
        if (text == null || text.isBlank()) {
            return -1;
        }
        try {
            return Integer.parseInt(text.strip());
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static List<String> splitCommandSegments(String command) {
        return splitOutsideQuotes(command, true, ch -> ch == ';' || ch == '|' || ch == '&' || ch == '\n' || ch == '\r');
    }

    private static boolean isGitDiffSegment(String segment) {
        return findGitDiffArgStart(splitOutsideQuotes(segment, false, Character::isWhitespace)) >= 0;
    }

    private static List<String> splitOutsideQuotes(String text, boolean keepQuotes, IntPredicate delimiter) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quote != 0) {
                char next = i + 1 < text.length() ? text.charAt(i + 1) : 0;
                if (ch == '\\' && quote == '"' && (next == '"' || next == '\\')) {
                    if (keepQuotes) {
                        current.append(ch);
                    }
                    current.append(next);
                    i++;
                } else if (ch == quote) {
                    if (keepQuotes) {
                        current.append(ch);
                    }
                    quote = 0;
                } else {
                    current.append(ch);
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                if (keepQuotes) {
                    current.append(ch);
                }
            } else if (delimiter.test(ch)) {
                if (!current.isEmpty()) {
                    parts.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(ch);
            }
        }
        if (!current.isEmpty()) {
            parts.add(current.toString());
        }
        return parts;
    }

    private static boolean isEnvAssignment(String token) {
        int eq = token.indexOf('=');
        return eq > 0 && Character.isLetter(token.charAt(0));
    }

    private static boolean isGitExecutable(String token) {
        int slash = Math.max(token.lastIndexOf('/'), token.lastIndexOf('\\'));
        String base = (slash >= 0 ? token.substring(slash + 1) : token).toLowerCase(Locale.ROOT);
        return "git".equals(base) || "git.exe".equals(base);
    }

    private Map<String, TextChange> qualityChanges(Set<String> changedFiles) {
        return LoopMessageSupport.qualityChanges(changedFiles, originalFileText, currentFileText);
    }

    private boolean applySteering(List<Message> messages, Consumer<SessionEvent> events, Message input) {
        if (input == null || !input.hasInput()) {
            return false;
        }
        messages.add(input);
        workflowGuard.onSteering(input.content());
        verificationLoopTracker.reset();
        failureCircuitBreaker.reset();
        idleDedupRounds = 0;
        if (completionGate != null) {
            completionGate.clearExternalBlocker();
        }
        if (executionPolicy != null) {
            executionPolicy.onSteering();
        }
        if (hypotheses != null) {
            hypotheses.invalidateObservations(input.content());
        }
        counterexample = null;
        adversarialNote = "";
        if (steeringHintProvider != null) {
            try {
                refreshPhaseHint(steeringHintProvider.apply(input.content()));
            } catch (RuntimeException ignored) {
                clearPhaseHint();
            }
        } else {
            clearPhaseHint();
        }
        events.accept(new RunSteered(input.content(), input.attachments(), input.imagePositions()));
        return true;
    }

    private void refreshTaskContext(List<Message> messages) {
        String context = taskContext.get();
        // 系统提示词保持稳定，运行时任务状态作为追加的 user reminder 进入历史。
        // 这样每次状态变化只改尾部，不会重写 system 前缀，也不会破坏供应商的 prefix cache。
        if (hasText(context)) {
            String state = "<system-reminder>\n[Runtime task context]\n" + context + "\n</system-reminder>";
            String previous = messages.stream().filter(AgentLoop::runtimeContext).map(Message::content)
                .reduce((a, b) -> b).orElse("");
            if (!state.equals(previous)) {
                messages.add(Message.user(state));
            }
        }
    }

    private static boolean runtimeContext(Message message) {
        return LoopMessageSupport.isRuntimeContext(message);
    }

    /** 构造单次请求的只读消息快照：不修改底层历史列表，确保临时上下文仅作用于本次调用。 */
    private List<Message> requestMessages(List<Message> messages, String guidance) {
        List<String> touched;
        synchronized (touchedPaths) {
            touched = List.copyOf(touchedPaths);
        }
        ModelProfile profile = client.profile();
        if (profile != null && !messages.isEmpty() && "system".equals(messages.getFirst().role())) {
            String system = messages.getFirst().content();
            String projected = PromptLibrary.standard().withModelGuidance(system, profile, tools.definitions());
            if (!system.equals(projected)) {
                messages = new ArrayList<>(messages);
                messages.set(0, Message.system(projected));
            }
        }
        String rules = scopedRules.apply(touched);
        String activeHint = phaseHint.activeContent();
        boolean hasHint = hasText(activeHint);
        boolean hasRules = hasText(rules);
        boolean hasGuidance = hasText(guidance);
        if (!hasGuidance && !hasRules && !hasHint) {
            return List.copyOf(messages);
        }
        return new RuntimePromptAssembler().assemble(new RuntimePromptAssembler.Input(messages,
            hasGuidance ? guidance : "", hasHint ? activeHint : "", hasRules ? "[路径规则]\n" + rules.strip() : ""));
    }

    private void consumePhaseHintTurn() {
        phaseHint.consumeTurn();
    }

    private void clearPhaseHintIfExplored(ToolCall call) {
        phaseHint.clearIfExplored(call);
    }

    public AgentLoop withScopedRules(Function<List<String>, String> rules) {
        this.scopedRules = rules == null ? paths -> "" : rules;
        return this;
    }

    private void safeCheckpoint(Consumer<List<Message>> checkpoint, List<Message> messages) {
        try {
            checkpoint.accept(conversation(messages));
        } catch (RuntimeException ignored) {
            // 记忆落盘失败不应中断本次运行
        }
    }

    private static String repeatReminder(List<ToolCall> calls, int count) {
        return LoopMessageSupport.repeatReminder(calls, count);
    }

    private static String stuckReminder(List<ToolCall> calls, int count, String unchangedState) {
        return LoopMessageSupport.stuckReminder(calls, count, unchangedState);
    }

    /** 计划快照读失败不应影响收尾：退化成「无计划」，仅少一条完成度信息。 */
    private List<PlanItem> planSnapshot() {
        try {
            List<PlanItem> plan = config.plan().get();
            return plan == null ? List.of() : plan;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private Consumer<SessionEvent> wrapBlockEvents(Consumer<SessionEvent> raw) {
        return event -> {
            if (event instanceof ToolStarted || event instanceof ApprovalRequired || event instanceof ApprovalResolved
                || event instanceof ToolCompleted) {
                raw.accept(event);
                blockAssembler.onSessionEvent(event, raw);
                return;
            }
            if (event instanceof RunCompleted || event instanceof RunEnded || event instanceof RunFailed
                || event instanceof RunCancelled) {
                blockAssembler.onSessionEvent(event, raw);
                raw.accept(event);
                return;
            }
            raw.accept(event);
        };
    }

    private void emitIntermediateResponse(String content, String reasoning, Consumer<SessionEvent> events) {
        blockAssembler.onIntermediateResponse(content, reasoning, events);
    }

    private void emitFinalTextBlock(String finalText, String reasoning, Consumer<SessionEvent> events) {
        blockAssembler.settleFinalText(finalText, reasoning, events);
    }

    private void rejectDraftForContinuation(LoopContext context, Message draft, boolean keepInLiveContext) {
        blockAssembler.onTurnRejectedForContinuation(context.events());
        if (draft == null) {
            return;
        }
        rejectedDrafts.add(draft);
        if (!keepInLiveContext) {
            removeMessageByIdentity(context.messages(), draft);
            return;
        }
        if (draft.content() != null && !draft.content().isBlank()) {
            context.runtimeGuidance().add(WITHDRAWN_DRAFT_GUIDANCE);
        }
    }

    private static void removeMessageByIdentity(List<Message> messages, Message target) {
        LoopMessageSupport.removeMessageByIdentity(messages, target);
    }

    private Result stopForCancellation(List<Message> messages, Consumer<SessionEvent> events) {
        LoopContext ctx = this.activeContext;
        List<String> changed = ctx == null ? List.of() : List.copyOf(ctx.changedFiles());
        List<String> checksOut = ctx == null ? List.of() : List.copyOf(ctx.checks());
        List<PlanItem> plan = planSnapshot();
        String reason = cancellation.reason();
        if (reason != null && reason.startsWith(RunFailureCode.BUDGET_EXHAUSTED.name())) {
            events.accept(new RunFailed(RunFailureCode.BUDGET_EXHAUSTED, reason, false));
            return new Result(null, RunFailureCode.BUDGET_EXHAUSTED.name(), conversation(messages), changed, checksOut,
                plan);
        }
        return cancel(messages, events, changed, checksOut, plan);
    }

    private Result cancel(List<Message> messages, Consumer<SessionEvent> events, List<String> changed,
        List<String> checksOut, List<PlanItem> plan) {
        events.accept(new RunCancelled("运行已被用户取消。"));
        return new Result(null, RunFailureCode.CANCELLED.name(), conversation(messages), changed, checksOut, plan);
    }

    /** 端点报告了缓存命中或写入（且用量确实来自端点）才认；估出来的缓存量不能当证据。 */
    private void noteUsage(ModelUsage usage) {
        if (!usage.exact() || usage.inputTokens() <= 0) {
            return;
        }
        boolean hit = usage.cacheReadObserved() && usage.cachedInputTokens() > 0;
        boolean warmWrite = usage.cacheWriteObserved() && usage.cacheWriteTokens() > 0;
        if (hit || warmWrite) {
            observedCacheHit.set(true);
        }
    }

    /** 真正会拿去发给模型的输入上限。界面和日常压缩都用这一口径，避免本地 40 万字符预算把 10 万的发送线挡住。 */
    int admissionLimit() {
        return contextFitter.admissionLimit();
    }

    private List<Message> conversation(List<Message> messages) {
        List<Message> tail = messages.subList(1, messages.size());
        if (rejectedDrafts.isEmpty()) {
            return List.copyOf(tail);
        }
        return tail.stream().filter(msg -> !rejectedDrafts.contains(msg)).toList();
    }

    private static String signature(List<ToolCall> calls) {
        return LoopMessageSupport.signature(calls);
    }

    /** 重试前等待。测试传入立刻返回的实现，避免真的睡几秒。 */
    interface Pause {
        void await(long millis) throws InterruptedException;
    }
}
