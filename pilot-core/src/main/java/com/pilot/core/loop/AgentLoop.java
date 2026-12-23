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
 * 单 Agent 主循环：反复做「整理上下文 → 调模型 → 跑工具或做交卷前检查 → 存盘」，
 * 直到模型给出通过所有检查的最终答复，或者遇到用户取消、步数/预算用完、反复空转被叫停为止。
 *
 * <h3>一次运行的主流程（{@code run}/{@code resume} → {@code loop}）</h3>
 * <pre>
 * 开跑前准备（拼好历史消息、锁住 lint 基线、创建或恢复 CompletionGate）
 *   └─ 入口钩子：SessionStart（新会话第一轮才跑）→ UserPromptSubmit（钩子拦下就直接结束）
 *   └─ for step = 1 .. maxSteps:
 *        1. 先看有没有取消，再跑 prepareStep（先压旧历史 → 收用户中途插话 → 收后台异步消息 → 快到步数上限时提醒）
 *        2. 调 LoopModelCaller.call 请求模型（预算检查、控制上下文大小、防流式复读、超长自动缩历史、报错重试和切模型）
 *        3. 拿到回复后按顺序检查：取消 → FinishReason 正不正常 → 回复期间用户有没有插话 → 是不是超长被截断
 *        4a. 模型没调工具，想交卷 → 进 completeTurn（自动补跑复验 → 剔掉已还原的文件 → 工作流检查
 *                                   → 独立跑测试 → CompletionGate 检查 → 对抗复核/策略复核/最后抢占检查/Stop 钩子 → RunFinisher 正式交付）
 *        4b. 模型要调工具 → 先记进历史并给界面推中间消息 → ToolTurn 跑这批工具（能并行的并行、要审批的等审批、有插话就停）
 *                         → 检查重复调用/后台轮询/改了又挂的死循环/沙箱拦截/同一错连败 → 顺手做编码中途检查 → 本步存盘
 *   └─ finally：先保底存盘 checkpoint → 触发 SessionEnd 钩子 → 清掉 activeContext
 * </pre>
 *
 * <h3>旁边几个类各自管什么</h3>
 * <ul>
 *   <li>{@link LoopContextFitter}：管上下文别超长——检查请求大小、分四层压缩旧历史、护住前缀缓存，并记着本轮消息从哪条开始（{@code runStartIndex}）。</li>
 *   <li>{@link LoopModelCaller}：管单次调模型——发现流式复读就掐断、超窗就缩历史重发、工具参数 JSON 坏了让模型重吐、遇到临时错误退避重试，电脑休眠醒来还会补偿超时。</li>
 *   <li>{@link ToolTurn} / {@link ToolExecutor}：前者管一批工具怎么串并行调度以及中途插话怎么打断；后者管单个工具的权限、审批、钩子、调用记录和超长输出写文件。</li>
 *   <li>{@link CompletionGate} / {@link RunFinisher}：前者在交卷前核对证据、测试、自查、防偷懒；后者拼最终回复文本并把结束事件发出去。</li>
 *   <li>{@link WorkflowGuard} / {@link IndependentVerificationGate} / {@link ExecutionPolicy}：
 *       分别管强工作流的阶段流转、脱离模型自说自话的独立跑测试，以及整轮任务的权限和预算限制。</li>
 * </ul>
 *
 * <h3>用这个类时必须守住的几点</h3>
 * <ul>
 *   <li>循环本身不管会话怎么存：只把事件交给 {@code events} 回调，由外层补上 sessionId / runId 并写入 {@code SessionService}。</li>
 *   <li>{@code messages[0]} 永远放稳定的 system 提示词，不要原地改它；运行中的动态状态一律追加到尾部或临时拼进请求里，不然会打碎模型方的 prefix cache。</li>
 *   <li>模型想交卷但没过检查时，那条回复会记进 {@code rejectedDrafts}：继续跑时留着让模型知道刚才哪没过，但存盘和最后返回 {@code conversation} 时会自动滤掉，不会给用户看到。</li>
 *   <li>这个类里存了整轮运行过程中的状态，<strong>每次运行请新建一个实例</strong>，放到独立线程里跑。</li>
 * </ul>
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

    // --- 构造时传进来或建好的几个主要对象 ---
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

    // --- 可选检查器、策略和钩子（开跑前用 with* 配进去） ---
    /** 收尾检查门：拿到用户目标后在 run/resume 里建，一次运行一个；加 volatile 是因为工具线程也会把浏览器报错和布局结果报进来。 */
    private volatile CompletionGate completionGate;
    private ConvergenceGuard configuredUnitConvergenceGuard;
    private ConvergenceGuard configuredE2eConvergenceGuard;
    private boolean readOnlySession;
    private boolean selfReviewEnabled = true;
    private boolean boostMode;
    private RecordHypothesisTool hypotheses;
    /** 这轮读过或改过的文件路径；工具并行写或外层来读快照时，都锁这个列表本身。 */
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

    // --- 跑起来之后随手记的临时状态 ---
    /** 上次 update_plan 时已完成几步，用来对比是不是刚新做完了一步，好通知 workflowGuard。 */
    private int lastCompletedPlanSteps;
    private int adversarialChallengeRounds;
    private CounterexampleTracker counterexample;
    private String pendingInitialGuidance = "";
    private String adversarialNote = "";
    /** Boost 模式下在 evaluateCompletionNudge 里先抓一份文件改动快照，留给紧接着的 runAsyncAdversarialReview 用。 */
    private Map<String, TextChange> adversarialChanges = Map.of();
    /** 有没有用文件编辑工具直接改过源码（用来区分单纯跑 git 命令引起的文件变动）。 */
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

    /** Stop 钩子这轮已经拦下几次收尾（最多拦 2 次，免得坏掉的钩子把循环卡死）。 */
    private int stopHookBlocks;
    /** 正在跑的这一轮的 LoopContext；用户中途取消时靠它拿到已改文件和验证记录，finally 里清成 null。 */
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
        // 用户输入
        String goal = Checks.isNotBlank(userInput, () -> new IllegalArgumentException("userInput must not be blank"));
        rejectedDrafts.clear(); // 清理已撤回回复
        pendingInitialGuidance = "";
        List<Message> messages = seed(history);
        // 顺序不能乱：先拿旧历史初始化上下文边界，记下本轮起点，再把这条新 user 消息加进去；
        // 这样 runMessagesSlice 切出来的就只包含这一轮，不会混进前面轮次的旧对话。
        contextFitter.seedObserved(messages, false);
        this.activeGoal = goal == null ? "" : goal;
        if (!this.activeGoal.isBlank()) {
            runLedger.appendEntry(new LedgerEntry.UserGoalEntry(this.activeGoal, List.of(), Instant.now()));
        }
        this.completionGate = createCompletionGate(goal);
        // 趁任何工具还没改文件，先把当前工作区的 lint 存量问题锁成基线，收尾时只拦这轮新引入的毛病。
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
     * 相较于run，resume没有用户输入。
     * 区分：
     *   1. 用户自己输入“请继续任务”走的其实是普通的run
     *   2. 但是如果是直接点击继续，虽然界面会出现“请继续任务”的占位符，但是其实是调用到resume
     */
    public Result resume(List<Message> history, Consumer<SessionEvent> events, Consumer<List<Message>> checkpoint,
        String goal) {
        Objects.requireNonNull(events, "events must not be null");
        Objects.requireNonNull(checkpoint, "checkpoint must not be null");
        rejectedDrafts.clear();
        List<Message> messages = seed(history);
        // 续跑顺序不能乱：先把旧历史按恢复模式标好，再把上次进程崩掉留下的悬空 tool_calls 补齐结果（不然调模型会直接 400 报错），
        // 最后从历史里把 CompletionGate 之前已经跑过的检查和改动记录还原出来。
        contextFitter.seedObserved(messages, true);
        // @focus 这里就是崩溃对齐半截工具调用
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

    /**
     * 通过一个List的方式，将这个systemPrompt先加上，再将本轮对话的历史添加到末尾
     */
    private List<Message> seed(List<Message> history) {
        List<Message> messages = new ArrayList<>();
        messages.add(Message.system(config.systemPrompt()));
        if (history != null) {
            messages.addAll(history);
        }
        return messages;
    }

    /**
     * 主循环：反复「整理上下文 → 问模型 → 跑工具或做交卷检查 → 存盘」，直到模型给出通过所有检查的最终答复，
     * 或者碰到步数用完、预算耗尽、用户取消、空转被叫停。{@link #run} 和 {@link #resume} 最后都会走到这里。
     */
    private Result loop(List<Message> messages, Consumer<SessionEvent> events, Consumer<List<Message>> checkpoint) {
        // ===== 阶段 0：重置这一轮的临时状态，包一层事件回调 =====
        // 必须先把 events 包上，后面发工具事件和结束事件时，AssistantBlockAssembler 才能按正确顺序组装界面消息块。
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
        adversarialChanges = Map.of();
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
            // ===== 阶段 1：跑开场钩子（SessionStart / UserPromptSubmit） =====
            // SessionStart 只在新会话第一轮跑（system + 第一条 user，最多 3 条消息），方便外层塞入环境信息或规矩。
            if (hooks.hasHooks(Hooks.Event.SESSION_START) && messages.size() <= 3) {
                Hooks.Result startHook = fireLifecycleHook(Hooks.Event.SESSION_START, "session",
                    Map.of("message_count", messages.size()), events);
                String startContext =
                    !startHook.additionalContext().isBlank() ? startHook.additionalContext() : startHook.output();
                if (!startContext.isBlank()) {
                    context.runtimeGuidance().add("[SessionStart]\n" + startContext);
                }
            }
            // 用户消息刚提交时的钩子：被拦下就直接结束，放行的话就把钩子吐出的内容塞给模型当本轮提示。
            if (hooks.hasHooks(Hooks.Event.USER_PROMPT_SUBMIT)) {
                int lastUserIdx = Message.lastRealUserTurnIndex(messages);
                String promptText = lastUserIdx >= 0 ? messages.get(lastUserIdx).content() : "";
                Hooks.Result submitHook =
                    fireLifecycleHook(Hooks.Event.USER_PROMPT_SUBMIT, "prompt", Map.of("prompt", promptText), events);
                if (submitHook.blocked()) {
                    loopOutcome = finalizeFailure(context, usage, RunFailureCode.HOOK_BLOCKED.name(),
                        "UserPromptSubmit 钩子阻止了本次运行：" + submitHook.output(), true);
                    return loopOutcome;
                }
                if (!submitHook.additionalContext().isBlank()) {
                    context.runtimeGuidance().add("[UserPromptSubmit]\n" + submitHook.additionalContext());
                } else if (!submitHook.output().isBlank()) {
                    context.runtimeGuidance().add("[UserPromptSubmit]\n" + submitHook.output());
                }
            }
            // ===== 阶段 2：一步一步循环（1 步 = 问一次模型 + 跑它要的工具，或者模型想交卷就过检查） =====
            for (int step = 1; step <= config.maxSteps(); step++) {
                // 2.1 先看有没有取消，再整理上下文（先把旧历史压缩一下，再把用户刚插的话放进来——不然新要求一进来就被压掉了）
                if (cancellation.cancelled()) {
                    loopOutcome = stopForCancellation(messages, events);
                    return loopOutcome;
                }
                prepareStep(step, context);

                // 2.2 调模型：里面包了 ExecutionPolicy.beforeRequest（耗时和有效 Token 预算检查）、
                //     防超长裁剪、流式复读掐断、超窗缩历史重发、工具 JSON 坏了重吐，以及出错重试和切备用模型。
                LoopModelCaller.ModelTurn turn = modelCaller.call(messages, events, usage, context.runtimeGuidance());
                if (turn.stop() != null) {
                    loopOutcome = handleModelStop(turn.stop(), context, usage);
                    return loopOutcome;
                }
                ModelResponse response = turn.response();
                // 2.3 拿到模型回复后，按这个顺序检查：
                //     1. 用户是不是点了取消；2. 结束原因正不正常；
                //     3. 模型输出期间用户有没有插话改要求（有就作废这次工具调用）；
                //     4. 回复是不是超长被截断了（截断时工具参数可能是半截坏的，不能直接跑）
                if (cancellation.cancelled()) {
                    loopOutcome = stopForCancellation(messages, events);
                    return loopOutcome;
                }
                requireValidFinishReason(response);

                String content = response.content() == null ? "" : response.content();
                String reasoning = response.reasoningContent() == null ? "" : response.reasoningContent();
                List<ToolCall> calls = response.toolCalls() == null ? List.of() : response.toolCalls();

                // 模型还在回复时用户插话了：必须在处理 LENGTH 和跑工具之前截住，作废旧工具并补好跳过结果，按新要求重来。
                Message correction = pendingInput.get();
                if (correction != null && correction.hasInput()) {
                    handlePostResponseSteering(content, calls, reasoning, correction, context, repeatState);
                    continue;
                }
                // 回复超长被截断：工具参数的 JSON 可能只吐了一半，绝对不能直接跑；连着截断 3 次就直接停掉。
                if (response.finishReason() == ModelResponse.FinishReason.LENGTH) {
                    handleOutputLimit(content, calls, reasoning, ++outputLimitStreak, context);
                    continue;
                }
                // 这一步正常回完了，把连续截断计数清零，免得后面跨步误报 OUTPUT_LIMIT。
                outputLimitStreak = 0;

                // 2.4a 没调工具：说明模型觉得干完了想交卷，进 completeTurn 过各项检查；返回 null 说明没过，继续下一轮。
                if (calls.isEmpty()) {
                    Result completed = completeTurn(content, reasoning, step, context);
                    if (completed != null) {
                        loopOutcome = completed;
                        return completed;
                    }
                    continue;
                }

                // 2.4b 要调工具：先把这轮发言记进历史并推成中间消息（这里的话只是做事过程，不是最终答复），再跑工具并查有没有空转。
                messages.add(Message.assistant(content, calls, reasoning));
                emitIntermediateResponse(content, reasoning, events);
                Result cancelled = handleToolCalls(calls, context, repeatState, dynamicPolls);
                if (cancelled != null) {
                    loopOutcome = cancelled;
                    return cancelled;
                }
                // 每跑完一步就存一次盘，进程真崩了或被强杀最多丢这一步。
                safeCheckpoint(checkpoint, messages);
                if (cancellation.cancelled()) {
                    loopOutcome = stopForCancellation(messages, events);
                    return loopOutcome;
                }
            }

            // ===== 阶段 3：步数用完，或者中途被直接叫停 =====
            // 步数用完还没交成卷：保留完整对话历史方便后面续跑，顺便让模型不调工具写份阶段总结。
            loopOutcome = finalizeFailure(context, usage, RunFailureCode.MAX_STEPS.name(),
                "已达到本轮步数上限 " + config.maxSteps() + "，历史已保留，可以继续执行。", true);
            return loopOutcome;
        } catch (ExecutionPolicy.Stop stop) {
            // 循环里策略拦停、防空转叫停或模型彻底报错，都会抛 ExecutionPolicy.Stop，统一在这里结束。
            // 如果这时候用户刚好也点了取消，按用户取消算，别被报错盖掉了。
            if (cancellation.cancelled()) {
                loopOutcome = stopForCancellation(messages, events);
                return loopOutcome;
            }
            loopOutcome = finalizeFailure(context, usage, stop.code(), stop.getMessage(), true);
            return loopOutcome;
        } finally {
            // ===== 阶段 4：退出前必做的收尾 =====
            // 不管这轮是正常结束、被取消还是中途报错，最后都要先把对话存盘、触发 SessionEnd 钩子，再清掉 activeContext 引用。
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
     * 发模型请求前按固定顺序整理上下文：
     * 先压缩旧历史，再把用户刚插的话放进来（顺便清掉之前可能已经过时的内部提醒），
     * 接着把后台子代理之类的异步消息塞进来，最后如果剩的步数不多了（总步数的 10%，卡在 2–5 步之间）就提醒模型赶紧收尾。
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

    /**
     * 处理 {@link LoopModelCaller} 返回的异常停止结果：
     * {@code CANCELLED} 和 {@code BUDGET_EXHAUSTED} 那边已经发过结束事件了，直接原样返回；
     * {@code CONTEXT_TOO_LARGE} 已经装不下新请求了，没法再让模型写总结，直接把本地说明写进历史并发 {@link RunFailed}。
     */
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
        // 模型回复这会儿用户插话改要求了：旧方案的工具全都不跑，但必须先用 skipCalls 给每个 tool_call 补上跳过结果，
        // 再追加用户的新消息——不然历史里挂着没回音的 tool_calls，下次调模型接口会直接报错。
        List<Message> messages = context.messages();
        messages.add(Message.assistant(content, calls, reasoning));
        blockAssembler.onPostResponseSteering(content, reasoning, context.events());
        ToolTurn.skipCalls(messages, calls, 0, "用户已纠正当前任务，请根据新指令重新规划。");
        applySteering(messages, context.events(), correction);
        safeCheckpoint(context.checkpoint(), messages);
        repeatState.reset();
    }

    /**
     * 处理模型回复因为太长被截断（{@link ModelResponse.FinishReason#LENGTH}）：
     * 半截工具调用不能跑，先补上 skipped 结果，再提醒模型把活拆小继续；连着截断 3 次就直接停掉，免得一直白耗 token。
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

    /**
     * 跑完这一步的工具，再顺着查一遍有没有卡死或空转：
     * <ol>
     *   <li>{@link RepeatState}：查是不是一直重复调同一个工具，或者 A-B-A-B 来回打转（正常查后台进度的轮询不算，交给 {@link DynamicPollTracker} 管）；</li>
     *   <li>{@link DynamicPollTracker}：管后台命令和子代理的轮询，状态连着没变化就提醒，太久没动静就停成 {@code WAITING}；</li>
     *   <li>{@link VerificationLoopTracker}：查验证挂了之后是不是改来改去没进展，卡住了就切回规划模型重新想办法；</li>
     *   <li>OS 沙箱拦截提示：命令被沙箱拦了就提醒模型换参数或换路径，别原样硬撞；</li>
     *   <li>{@link RuntimeGuidance.FailureCircuitBreaker}：同一个错连着挂太多次就叫停换思路（如果刚才已经发过重复提醒就跳过，免得连刷两条）；</li>
     *   <li>编码中途检查：按冷却时间顺手跑一下本地编译/类型检查，早点发现改坏的地方。</li>
     * </ol>
     * 如果这批工具跑一半被用户插话打断了，上面这些检查全部跳过——旧路线已经作废，别拿老账误伤新方向。
     */
    private Result handleToolCalls(List<ToolCall> calls, LoopContext context, RepeatState repeatState,
        DynamicPollTracker dynamicPolls) {
        String signature = signature(calls);
        // 必须先判断这是不是正常的查后台任务进度；不然查同一个 taskId 两次，跑完会被 RepeatState 当成死循环拦住。
        boolean awaitingDynamicObservation = dynamicPolls.canObserveAgain(signature, calls);
        long batchStartedAt = System.currentTimeMillis();
        ToolTurn.Result batch = toolTurn(context, repeatState).run(calls);
        long batchElapsedMs = Math.max(0L, System.currentTimeMillis() - batchStartedAt);
        if (batch.cancelled() != null) {
            return batch.cancelled();
        }
        // 开着 workflowGuard 时计划由它管，这里别再让通用的 PlanGate 重复催模型调 update_plan。
        if (!workflowGuard.enabled() && batch.outcomes().stream().anyMatch(o -> !ToolResults.isSkipped(o.result()))) {
            planGate.observeToolTurn();
        }
        if (!batch.interrupted()) {
            boolean repeatReminded = false;
            if (!awaitingDynamicObservation) {
                int repeated = repeatState.record(signature, batch.outcomes());
                // 次次都失败的重复按 repeatAbortAt 严格卡死；没报错的重复（比如反复查只读信息）放宽到 max(2x, 12)，免得误杀正常排查。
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
            // 就算这轮已经发过重复调用提醒，也得照常把连败次数记进熔断器，只是别在同一轮叠发两条提醒。
            checkFailureCircuitBreaker(calls, batch.outcomes(), context, repeatReminded);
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
        LoopContext context, boolean suppressReminder) {
        var alert = failureCircuitBreaker.observeBatch(calls, outcomes);
        if (suppressReminder || alert.isEmpty()) {
            return;
        }
        RuntimeGuidance.FailureCircuitBreaker.StrikeAlert strike = alert.get();
        if (phaseRouter != null) {
            phaseRouter.escalateToPlanner("同一错误连续失败 " + strike.count() + " 次，触发策略切换");
        }
        context.runtimeGuidance().addSystemUpdate(strike.line1(), strike.line2());
        context.events().accept(new RunContinued(1, 1, "同一错误连续失败 " + strike.count() + " 次，停止重复修改并重读原始错误"));
    }

    /**
     * 模型没调工具、准备交卷时走这一串检查；返回 {@code null} 说明没过关，得撤回草稿继续下一轮。
     *
     * <p>顺序是从便宜、确定的本地检查，一路走到耗时的跑测试和模型审查：
     * <ol>
     *   <li>自动补跑复验（{@code executionPolicy.reverificationCall()}）：代码改过导致老验证作废时，先自动把指定的验证命令补跑一遍；</li>
     *   <li>剔掉已还原的文件（{@link #pruneRestoredPaths}）：把已经改回原样的文件从改动列表里去掉，免得白要求跑测试；</li>
     *   <li>工作流前置检查（{@link #handleWorkflowGateBeforeVerify}）：在跑耗时测试前，先把需要澄清、计划没批、只读越界这些情况拦下来；</li>
     *   <li>独立跑测试（{@link #handleIndependentVerification}）：真跑一遍测试并核对项目验证规则，挂了允许在次数上限内自动修；</li>
     *   <li>通用完成检查（{@link #evaluateCompletionNudge}）：核对测试、lint、语法、diff 自查、计划剩余项、防偷懒早停和独立代码审查；</li>
     *   <li>最后几道关（{@link #runPostCompletionGates}）：对抗复核 → 策略终审 → 检查取消/最后一刻用户插话和
     *       {@code completionClaim} 占位 → Stop 钩子；</li>
     *   <li>正式交付（{@link RunFinisher#finish}）：全都过了才把验证摘要和对抗说明拼进最终回复，标成已交付。</li>
     * </ol>
     */
    private Result completeTurn(String content, String reasoning, int step, LoopContext context) {
        List<Message> messages = context.messages();
        Consumer<SessionEvent> events = context.events();
        // 先把这份候选答复挂到消息列表末尾，后面各道检查和改写最终文案都好找位置；只要哪道没过，都会走 rejectDraftForContinuation 撤回。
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
        adversarialChanges = boostMode && adversarialReviewer != null ? changes : Map.of();
        CompletionGate.Nudge nudge = completionGate.evaluate(context.changedFiles(), context.checks(),
            planSummary.plan(), planSummary.openSteps(),
            executionPolicy != null && executionPolicy.independentCompletionReview(context.changedFiles()), changes,
            qualityWorkspace, turnReviewer, content);
        // 上下文快装满时，再发那种“不是非改不可”的提醒反而可能把下一轮撑爆；先试着压一下历史，还吃紧就切到 evaluateUnderPressure，只留必须拦住的硬条件。
        if (nudge != null && !nudge.halt() && shouldSkipNudgeUnderPressure(context)) {
            nudge = completionGate.evaluateUnderPressure(context.changedFiles(), context.checks(), qualityWorkspace,
                independentCodeReviewer);
            if (nudge == null) {
                context.events().accept(new RunContinued(1, 1, "上下文接近上限，已跳过非阻断收尾催办"));
            }
        }
        return nudge;
    }

    /**
     * 交卷前的最后几道关（顺序不能乱）：对抗复核 → 执行策略终审 → 看有没有取消、最后一刻用户插话或
     * {@code completionClaim} 没抢到 → Stop 钩子。只要哪一步拦住了，要么直接结束，要么打回继续跑。
     */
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
        // 和外层收消息的入口对一下状态：防止“用户刚发来新要求”和“这边刚好宣布结束”撞车，把用户的新话吞掉。
        if (applySteering(context.messages(), context.events(), pendingInput.get())
            || !completionClaim.getAsBoolean()) {
            workflowGuard.returnToImplementingForFix();
            rejectDraftForContinuation(context, draft, false);
            safeCheckpoint(context.checkpoint(), context.messages());
            return PostGateDecision.CONTINUE;
        }
        return runStopHookGate(summary, context, draft);
    }

    /**
     * 找一个不看主对话历史的独立审查者专门来挑毛病：核对现有证据有没有漏洞；
     * Boost 模式下还能直接出反例实验（{@link CounterexampleTracker}），逼着模型跑真实命令来验证，不能光靠嘴硬。
     * 最多挑 {@code maxAdversarialRounds} 轮，也会看剩余步数，防止收尾时来回扯皮没完没了。
     */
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
                rejectedDrafts.add(draft);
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

    /**
     * 独立跑测试：不光听模型自己说“测过了”，按项目探测或配置真正跑一遍测试；
     * 没过就先走 {@code RETRY_FIX}（有次数上限）切回规划模型修，修到次数用完还不过就停成 {@code VERIFICATION_FAILED}。
     */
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
        // 自定义 runner 没走 runVerificationCommand → recordToolOutcome，所以这里手动把跑过的检查记到 checks 和 CompletionGate 里。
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
        // 确实探测过但这个项目压根没测试套件，就提前告诉 CompletionGate，省得后面又逼着模型跑不存在的测试。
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
        // completeTurn 之前已经把纯文本 draft 放到消息列表最后了；这里先把它临时拿出来，
        // 让自动验证产生的 assistant(tool_calls) → tool 插在它前面，finally 里再放回去——
        // 不然会出现两条 assistant 消息紧挨着，模型接口会报错。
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

    /**
     * 写代码写到一半时顺手做一次编译/类型检查，早点把语法或类型报错揪出来，别让模型在已经编译不过的代码上接着往下写。
     *
     * <p>为了不拖慢速度：Maven/Gradle/Cargo 这类编译重的仓库会加上 {@code HEAVY_CHECKPOINT_COOLDOWN_MS} 的冷却间隔；
     * 如果模型刚自己跑过构建或测试，在 {@code RECENT_VERIFICATION_AVOIDANCE_MS} 这段时间内也会跳过。
     */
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

    /**
     * 只要不是模型本身挂了或被钩子直接拦下，就试着再发一次不让调工具的请求，让模型照着已有记录写一份好读的阶段总结；
     * 要是用户取消、钩子拦下、卡死叫停或者模型接口本身就出错了，就不多发这次请求，直接用本地拼好的提示。
     */
    private Result finalizeFailure(LoopContext context, LoopUsageTracker usage, String code, String reason,
        boolean emitFailure) {
        List<Message> messages = context.messages();
        Consumer<SessionEvent> events = context.events();
        String finalText = "本轮未能完整结束（" + code + "）：" + Texts.oneLine(reason, 500) + (RunFailureCode.NO_PROGRESS.is(code)
            ? "\n\n已有进度已保存。可以先继续一次推进未完成步骤，或直接补充要执行的命令与资料后重新发送。" : "\n\n已有进度已保存。请根据上面的原因补充条件或选择继续执行。");
        String finalReasoning = "";
        if (!cancellation.cancelled() && !WireEnum.in(code, RunFailureCode.NO_PROGRESS, RunFailureCode.MODEL_ERROR,
            RunFailureCode.MODEL_NETWORK, RunFailureCode.MODEL_INCOMPLETE, RunFailureCode.HOOK_BLOCKED)) {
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

    /**
     * 算出这个写文件工具要改哪些路径，用来判断能不能并行跑；返回空集合就老老实实串行。
     *
     * <p>只有同时满足这几个条件才允许并行写：属于 {@link ToolNames#FILE_EDITS}、没被硬拦也不需要人工确认、
     * 权限放行且不是沙箱外不可逆操作、并且报出来的目标路径全都不为空（具体有没有路径冲突由 {@link ToolTurn} 查）。
     */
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

    /**
     * 每条工具跑完后统一在这里记账（就算工具是在虚拟线程里并行跑的，这里也总是由主循环线程按原本的调用顺序挨个回调）：
     * 顺次更新 CompletionGate 的证据、阶段路由、改代码后让旧验证作废、触碰过的文件列表和阶段提示、账本、反例/假设记录，以及工具吐出来的图片。
     */
    private void recordToolOutcome(ToolCall call, ToolExecutor.Outcome outcome, Set<String> changedFiles,
        List<String> checks, List<Message> messages) {
        // 1. 更新各项检查和证据记录（被跳过没真跑的 skipped 结果不算进次数和验证进展）
        outcome = completionGate.scopeCommandResult(call, outcome);
        if (!ToolResults.isSkipped(outcome.result())) {
            completionGate.recordTarget(call);
            completionGate.countToolCall();
            if (RuntimeGuidance.isExternalBlocker(outcome)) {
                completionGate.recordExternalBlocker();
            }
            String rawResult = outcome.result();
            // 被嵌套沙箱拦住、或者纯缺运行环境导致整套测试挂掉，算环境问题，别算成“代码改坏了”去累验证失败次数。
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
            // 只要改了源码，立刻通知 workflowGuard 和 independentVerificationGate，让之前跑过的旧测试结果作废。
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
        // 2. 记录改过/读过的路径，顺手清掉临时的尾部阶段提示（开始改文件或读到相关文件就清掉，免得尾部变来变去打碎前缀缓存）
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
        // 3. 记一下刚才有没有跑构建或测试（跑过了就暂时别触发编码中途检查），再往 runLedger 记一条事实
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
        // 4. 把 tool 结果写回历史，更新反例和假设记录，工具带的图片先攒着等整批跑完再发，最后通知外层策略和监听器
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

    /** 后面必须跟着一个值的 git 全局参数，找 {@code git diff} 子命令时要连着它的值一起跳过。 */
    private static final Set<String> GIT_GLOBAL_VALUE_OPTIONS =
        Set.of("-c", "-C", "--git-dir", "--work-tree", "--namespace", "--super-prefix", "--config-env");

    /** 判断这次调用是不是正常看过当前改动的 diff（{@code git_diff} 工具或 shell 里的 {@code git diff}），好让 CompletionGate 知道模型自己复查过了。 */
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

    /**
     * 把用户中途插进来改要求的消息（steering）加到历史里，顺便把之前按旧方向攒下的卡死、连败、外部阻塞和反例状态全清掉——
     * 不然新要求刚进来就被旧计数器误杀；如果有配置 steeringHintProvider，也会按新要求重新算一份尾部提示。
     */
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
        adversarialChanges = Map.of();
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

    /**
     * 给事件回调包一层，保证原始事件和界面消息块（block）事件不会乱序：
     * 工具和审批事件先发原始事件，再让 blockAssembler 更新块；
     * 结束事件（Completed/Ended/Failed/Cancelled）反过来，必须先让 blockAssembler 把最后的文本块收尾发完，
     * 再往外发结束事件，免得界面都收到“结束了”，屏幕上还挂着半截预览块。
     */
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

    /**
     * 把没过检查的候选答复撤回来，并通知界面撤掉流式预览。
     *
     * <p>{@code keepInLiveContext=true} 用在“打回重做”：这条草稿暂时留在对话里，方便模型对照着改，
     * 同时塞入 {@link #WITHDRAWN_DRAFT_GUIDANCE}，不准模型偷懒写“见上一条”；
     * {@code false} 用在用户插话或自动复验前，直接从消息列表里删掉。
     * 不管哪种情况都会记进 {@link #rejectedDrafts}，存盘和最后返回的 {@link #conversation} 会自动滤掉，绝不给用户看到。
     */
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

    /**
     * 统一处理被取消退出：外层的预算看门狗也会借取消通道来停循环，只是取消原因以 {@code BUDGET_EXHAUSTED} 开头；
     * 这里就靠这个前缀分清是预算用完了（发 {@link RunFailed}），还是用户自己点的取消（发 {@link RunCancelled}）。
     */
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
