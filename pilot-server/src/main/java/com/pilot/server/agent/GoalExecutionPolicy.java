package com.pilot.server.agent;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.pilot.core.browser.BrowserEvidenceRecord;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.flow.GoalIntent;
import com.pilot.core.loop.ExecutionPolicy;
import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.agent.EnableToolsTool;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.kit.util.Checks;
import com.pilot.server.multi.SpawnAgentTool;
import com.pilot.server.run.ExecutionMode;
import com.pilot.server.run.ExecutionPhase;
import com.pilot.server.run.GoalMode;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.TaskControlStatus;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

/**
 * 自适应任务执行策略门面：普通请求直接执行，主 Agent 显式升级 Goal 后跨轮核验；
 * 状态落盘、预算、工作区追踪、工具观察、防撤销、独立审计与核验路由分别委托给 {@code GoalExecution*} 协作者。
 */
@Slf4j
class GoalExecutionPolicy implements ExecutionPolicy {

    static final int DEFAULT_GOAL_MAX_REQUESTS = 240; // Goal 模式默认最大模型请求数
    static final long DEFAULT_MAX_INPUT_TOKENS = 60_000_000L; // Goal 模式默认累计输入 token 上限
    static final long DEFAULT_MAX_EFFECTIVE_INPUT_TOKENS = 12_000_000L; // Goal 模式默认有效加权输入上限
    static final long DEFAULT_MAX_OUTPUT_TOKENS = 1_200_000L; // Goal 模式默认累计输出 token 上限
    private static final Set<String> RESEARCH_TOOLS = Set.of(ToolNames.WEB_SEARCH, ToolNames.WEB_FETCH);
    private static final Set<String> RESEARCH_PHASE_TOOLS = Set.of(ToolNames.WEB_SEARCH, ToolNames.WEB_FETCH,
        EnableToolsTool.NAME, ToolNames.READ_FILE, ToolNames.LIST_DIR, ToolNames.SEARCH_TEXT, ToolNames.GLOB_FILES,
        ToolNames.RECORD_RESEARCH, ToolNames.USE_SKILL, ToolNames.UPDATE_PLAN, ToolNames.PROMOTE_GOAL);

    enum GitRevertKind {
        NONE, PARTIAL, BULK
    }

    private final ObjectMapper mapper; // JSON 编解码器
    private final String session; // 当前会话 ID
    private final BooleanSupplier cancelled; // 外部取消信号
    private final PromptLibrary prompts = PromptLibrary.standard(); // 提示词模板库
    private final InvestigationTracker investigation = new InvestigationTracker(); // 边际收益调查追踪器
    private final GoalExecutionWorkspaceTracker workspace; // 工作区路径与源码版本指纹追踪器
    private final GoalExecutionStateStore store; // 任务契约状态存储协作者
    private final GoalExecutionBudget budget; // 预算与用量统计协作者
    private final GoalExecutionRevertGuard revertGuard = new GoalExecutionRevertGuard(); // 改后撤销防空转守卫
    private final GoalExecutionVerifierTracker verifierTracker = new GoalExecutionVerifierTracker(); // 独立审计追踪器
    private final GoalExecutionObserver observer; // 工具调用观察与证据入账协作者
    private final GoalExecutionReviewer reviewer; // Goal 独立核验编排器
    private boolean readOnlySession; // 是否结构性只读会话
    private BooleanSupplier allowEditNudge = () -> true; // 是否允许发出防停滞调查提醒
    private Set<String> availableTools; // 本轮实际注册的工具名集合（单测场景可为 null）
    private List<Attachment> attachments = List.of(); // 最近一条用户消息附件（透传给核验器）
    private GreenCheckpointManager greenCheckpoints = new GreenCheckpointManager(); // 全绿检查点管理器

    GoalExecutionPolicy(ModelClient model, ObjectMapper mapper, TaskControlService tasks, String session, Path root,
        BooleanSupplier cancelled) {
        this(model, mapper, tasks, session, root, cancelled, DEFAULT_GOAL_MAX_REQUESTS);
    }

    GoalExecutionPolicy(ModelClient model, ObjectMapper mapper, TaskControlService tasks, String session, Path root,
        BooleanSupplier cancelled, int requestBudget) {
        this(model, mapper, tasks, session, root, cancelled, requestBudget, DEFAULT_MAX_INPUT_TOKENS,
            DEFAULT_MAX_OUTPUT_TOKENS, GoalExecutionBudget.DEFAULT_MAX_ACTIVE_MILLIS);
    }

    GoalExecutionPolicy(ModelClient model, ObjectMapper mapper, TaskControlService tasks, String session, Path root,
        BooleanSupplier cancelled, int requestBudget, long maxInputTokens, long maxOutputTokens, long maxActiveMillis) {
        this(model, mapper, tasks, session, root, cancelled, requestBudget,
            GoalExecutionBudget.DEFAULT_DIRECT_MAX_REQUESTS, GoalExecutionBudget.DEFAULT_DIRECT_MAX_INPUT_TOKENS,
            GoalExecutionBudget.DEFAULT_DIRECT_MAX_OUTPUT_TOKENS, GoalExecutionBudget.DEFAULT_DIRECT_MAX_ACTIVE_MILLIS,
            maxInputTokens, maxOutputTokens, maxActiveMillis);
    }

    GoalExecutionPolicy(ModelClient model, ObjectMapper mapper, TaskControlService tasks, String session, Path root,
        BooleanSupplier cancelled, int requestBudget, int directMaxRequests, long directMaxInputTokens,
        long directMaxOutputTokens, long directMaxActiveMillis, long maxInputTokens, long maxOutputTokens,
        long maxActiveMillis) {
        ModelClient checkedModel = Checks.isNotNull(model, "model 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        TaskControlService checkedTasks = Checks.isNotNull(tasks, "tasks 不能为空");
        this.session = Checks.isNotNull(session, "session 不能为空");
        this.cancelled = Checks.isNotNull(cancelled, "cancelled 不能为空");
        this.workspace = new GoalExecutionWorkspaceTracker(Checks.isNotNull(root, "root 不能为空"),
            checkedTasks.load(this.session));
        this.store = new GoalExecutionStateStore(checkedTasks, this.session, this.workspace);
        this.budget = new GoalExecutionBudget(checkedModel, this.cancelled, this.prompts, store::task, store::state,
            updater -> store.commitExecution(current -> store.stamp(updater.apply(current))), store::notifyCurrentState,
            requestBudget, directMaxRequests, directMaxInputTokens, directMaxOutputTokens, directMaxActiveMillis,
            maxInputTokens, maxOutputTokens, maxActiveMillis);
        this.observer = new GoalExecutionObserver(store, this.mapper, workspace, investigation, revertGuard,
            verifierTracker, this::greenCheckpointManager, () -> researchOnlyGoal() || serviceOpsGoal());
        this.reviewer = new GoalExecutionReviewer(store, workspace, budget, revertGuard, verifierTracker,
            this::greenCheckpointManager, () -> availableTools, this::researchOnlyGoal, this.cancelled, this.mapper,
            prompts);
    }

    static long effectiveInputTokens(long inputTokens, long cachedInputTokens) {
        return GoalExecutionBudget.effectiveInputTokens(inputTokens, cachedInputTokens);
    }

    static GitRevertKind classifyGitRevert(String command) {
        return GoalExecutionSupport.classifyGitRevert(command);
    }

    static boolean isBroadEnvOnlySuiteFailure(TaskControlService.Evidence check) {
        return GoalExecutionEvidenceGate.isBroadEnvOnlySuiteFailure(check);
    }

    GoalExecutionPolicy withMaxEffectiveInputTokens(long maxEffectiveInputTokens) {
        budget.setMaxEffectiveInputTokens(maxEffectiveInputTokens);
        return this;
    }

    GoalExecutionPolicy withUpdates(Consumer<TaskControlService.Execution> updates) {
        store.setUpdates(updates);
        return this;
    }

    GoalExecutionPolicy withAvailableTools(Set<String> availableTools) {
        this.availableTools = availableTools == null ? null : Set.copyOf(availableTools);
        return this;
    }

    GoalExecutionPolicy withCommandLookup(Function<String, CommandTaskManager.Task> lookup) {
        observer.setCommandLookup(lookup);
        return this;
    }

    GoalExecutionPolicy withRestoredPaths(Supplier<Set<String>> restoredPaths) {
        workspace.setRestoredPaths(restoredPaths);
        return this;
    }

    GoalExecutionPolicy withReadOnlySession(boolean readOnly) {
        this.readOnlySession = readOnly;
        return this;
    }

    GoalExecutionPolicy withAllowEditNudge(BooleanSupplier allow) {
        this.allowEditNudge = allow == null ? () -> true : allow;
        return this;
    }

    GoalExecutionPolicy withExplicitGoal(boolean active, String goalText) {
        store.setExplicitGoal(active, goalText);
        return this;
    }

    GoalExecutionPolicy withExplicitGoal(GoalMode mode) {
        return mode == null ? withExplicitGoal(false, "") : withExplicitGoal(mode.active(), mode.prompt());
    }

    GoalExecutionPolicy withGreenCheckpoints(GreenCheckpointManager.CheckpointSnapshotter snapshotter,
        GreenCheckpointManager.RollbackHandler rollbackHandler) {
        this.greenCheckpoints = new GreenCheckpointManager(snapshotter, rollbackHandler);
        return this;
    }

    GoalExecutionPolicy withGreenCheckpointManager(GreenCheckpointManager manager) {
        this.greenCheckpoints = manager == null ? new GreenCheckpointManager() : manager;
        return this;
    }

    GreenCheckpointManager greenCheckpointManager() {
        return greenCheckpoints;
    }

    ModelClient budgetedClient() {
        return budget.budgetedClient();
    }

    SpawnAgentTool.UsageSink subagentUsageSink() {
        return budget.subagentUsageSink();
    }

    Tool promotionTool() {
        return GoalExecutionTools.promotionTool(store, workspace, this::researchOnlyGoal, mapper, prompts);
    }

    Tool researchTool() {
        return GoalExecutionTools.researchTool(store, mapper);
    }

    void captureBrowserEvidence(String callId, List<BrowserEvidenceRecord> records) {
        observer.captureBrowserEvidence(callId, records);
    }

    @Override
    public void beforeRequest(List<Message> history) {
        attachments = history.stream().filter(Message::hasAttachments).reduce((a, b) -> b).map(Message::attachments)
            .orElse(List.of());
        store.ensureInitialized();
        revertGuard.ensureBaseline(workspace.sourceVersion());
        Checks.isTrue(!(observer.isResearchRouteUnavailable() && store.needsResearch()),
            () -> new Stop(RunFailureCode.NEED_INPUT, "开源调研路径连续失败；请恢复网络或检索工具后继续，尚未跳过调研开始实现。"));
        TaskControlService.TaskContract currentTask = store.task();
        Checks.isTrue(currentTask == null || !TaskControlStatus.WAITING.is(currentTask.status()),
            () -> new Stop(RunFailureCode.WAITING, "已预约后续唤醒"));
        if (!budget.isFinalizing()) {
            budget.checkBudget();
        }
    }

    @Override
    public String requestGuidance() {
        TaskControlService.Execution state = store.state();
        String guidance = taskGuidance(state);
        String reminder = budget.approachingBudgetReminder(state);
        return reminder == null ? guidance : guidance == null ? reminder : reminder + "\n\n" + guidance;
    }

    @Override
    public void beginFinalization() {
        budget.beginFinalization();
    }

    @Override
    public boolean goalActive() {
        return store.goalActive();
    }

    @Override
    public boolean independentCompletionReview(Set<String> changedFiles) {
        workspace.addChangedPaths(changedFiles);
        return goalActive();
    }

    @Override
    public Set<String> priorChangedPaths() {
        return Set.copyOf(store.state().changedPaths());
    }

    @Override
    public List<String> priorChecks() {
        return store.state().evidence().stream().filter(GoalEvidence::isVerificationAttempt)
            .map(TaskControlService.Evidence::check).filter(Objects::nonNull).map(String::strip)
            .filter(value -> !value.isBlank()).distinct().toList();
    }

    @Override
    public void beforeTool(ToolCall call) {
        observer.beforeTool(call);
    }

    @Override
    public boolean permits(ToolCall call) {
        TaskControlService.TaskContract currentTask = store.task();
        if (currentTask != null && TaskControlStatus.WAITING.is(currentTask.status())) {
            return false;
        }
        if (store.needsResearch() && !RESEARCH_PHASE_TOOLS.contains(call.name())) {
            return false;
        }
        return !RESEARCH_TOOLS.contains(call.name()) || !observer.isResearchRouteUnavailable();
    }

    @Override
    public String denialReason(ToolCall call) {
        TaskControlService.TaskContract currentTask = store.task();
        if (currentTask != null && TaskControlStatus.WAITING.is(currentTask.status())) {
            return "已预约唤醒，本轮不再执行工具";
        }
        if (store.needsResearch()) {
            return "请先检索并阅读相关开源项目，再通过 record_research 提交可追溯的复用分析。";
        }
        if (RESEARCH_TOOLS.contains(call.name()) && observer.isResearchRouteUnavailable()) {
            return "当前外部检索路径已连续失败；请基于已有证据交付、改用不同证据路径，或明确说明资料限制。";
        }
        return ExecutionPolicy.super.denialReason(call);
    }

    @Override
    public void onSteering() {
        observer.onSteering();
    }

    @Override
    public void observed(ToolCall call, ToolExecutor.Outcome outcome) {
        observer.observed(call, outcome);
    }

    @Override
    public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
        Checks.isTrue(!cancelled.getAsBoolean(), () -> new Stop(RunFailureCode.CANCELLED, "任务已暂停"));
        TaskControlService.TaskContract requirements = store.task();
        Checks.isTrue(requirements == null || !TaskControlStatus.WAITING.is(requirements.status()),
            () -> new Stop(RunFailureCode.WAITING, "已预约后续唤醒"));
        if (store.needsResearch()) {
            return "尚未完成开源调研；请阅读开源仓库并调用 record_research。不能将任务标记完成。";
        }
        workspace.addChangedPaths(changedFiles);
        TaskControlService.Execution state =
            requirements == null || requirements.execution() == null ? store.state() : requirements.execution();
        if (!ExecutionMode.GOAL.is(state.mode())) {
            TaskControlService.Execution finished = store.stamp(GoalExecutionEvidenceGate.computeDirectFinishPhase(
                state, workspace.sourceVersion(), workspace.hasVerifiableCodeChanges(state)));
            return store.commitForRequirements(requirements, finished) ? null : "用户要求已变更，请重新核对目标。";
        }
        return reviewer.reviewGoal(history, state, attachments);
    }

    @Override
    public ToolCall reverificationCall() {
        return null;
    }

    boolean researchOnlyGoal() {
        if (isStructuralReadOnly()) return true;
        TaskControlService.TaskContract current = store.task();
        if (current == null) return false;
        if (current.corrections().isEmpty()) return GoalIntent.isResearchOnly(current.originalGoal());
        String latest = current.corrections().getLast();
        if (GoalIntent.isExplicitReadOnly(latest)) return true;
        if (GoalIntent.looksLikeAction(latest)) return false;
        return GoalIntent.isResearchOnly(current.originalGoal());
    }

    boolean serviceOpsGoal() {
        if (researchOnlyGoal()) return false;
        TaskControlService.TaskContract current = store.task();
        if (current == null) return false;
        if (current.corrections().isEmpty()) return GoalIntent.isServiceOpsGoal(current.originalGoal());
        String latest = current.corrections().getLast();
        if (GoalIntent.looksLikeAction(latest)) return false;
        if (GoalIntent.isServiceOpsGoal(latest)) return true;
        return GoalIntent.isServiceOpsGoal(current.originalGoal());
    }

    private String taskGuidance(TaskControlService.Execution state) {
        if (store.needsResearch()) {
            return "本任务必须先参考开源产品。先用 web_search 查找相关仓库，再用 web_fetch 阅读源码或文档，"
                + "然后调用 record_research 记录实际阅读的仓库链接、复用决定、许可证与不复用的原因。调研完成前不能修改文件、运行命令或派发子代理。";
        }
        GoalExecutionRevertGuard.GuidanceResult revertGuidance = revertGuard.consumeGuidance();
        if (revertGuidance.getStopReason() != null) {
            store.updatePhase(state, ExecutionPhase.NO_PROGRESS, revertGuidance.getStopReason());
            throw new Stop(RunFailureCode.NO_PROGRESS, revertGuidance.getStopReason());
        }
        if (revertGuidance.getGuidance() != null) {
            return revertGuidance.getGuidance();
        }
        String investigationNudge = investigationGuidance(state);
        return investigationNudge != null ? investigationNudge : reviewer.nextContinuationGuidance(state);
    }

    private String investigationGuidance(TaskControlService.Execution state) {
        if (!allowEditNudge.getAsBoolean()) {
            return null;
        }
        InvestigationTracker.Nudge nudge = investigation.nextNudge(isStructuralReadOnly(), serviceOpsGoal());
        if (nudge == null) {
            return null;
        }
        Checks.isTrue(
            !(nudge.lowGain()
                && investigation.consecutiveLowGainNudges() >= InvestigationTracker.NO_PROGRESS_STOP_AFTER_NUDGES),
            () -> new Stop(RunFailureCode.NO_PROGRESS, "连续 " + investigation.consecutiveLowGainNudges()
                + " 次调查收敛提醒后仍无实质性改动或验证，已停止以避免空转。最近诊断：" + nudge.summary()));
        log.info("Investigation nudge: session={} lowGain={} obs={} files={} diag={} summary={}", session,
            nudge.lowGain(), investigation.phaseObservations(), investigation.distinctReadFiles(), nudge.diagnostics(),
            nudge.summary());
        return prompts.render("loop/investigation-nudge", Map.of("summary", nudge.summary(), "action", nudge.action()))
            .strip();
    }

    private boolean isStructuralReadOnly() {
        return readOnlySession
            || (availableTools != null && availableTools.stream().noneMatch(ToolNames.FILE_EDITS::contains));
    }
}
