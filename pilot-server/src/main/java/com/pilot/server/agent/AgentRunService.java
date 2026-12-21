package com.pilot.server.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.ModelRequestCompleted;
import com.pilot.core.event.PlanUpdated;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunOutcome;
import com.pilot.core.event.RunStarted;
import com.pilot.core.event.RunUsageUpdated;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.hook.Hooks;
import com.pilot.core.http.BoundedHttp;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.model.MeteredModelClient;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.RequestReport;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.quality.IndependentCodeReviewer;
import com.pilot.core.quality.WorkspaceTexts;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.agent.AskUserTool;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.core.trace.JsonlTraceRecorder;
import com.pilot.core.util.Texts;
import com.pilot.core.util.WireEnum;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.provider.WireClient;
import com.pilot.kit.util.Copies;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.CompletionGateSettings;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.multi.SpawnAgentTool;
import com.pilot.server.run.ExecutionMode;
import com.pilot.server.run.ExecutionPhase;
import com.pilot.server.run.GoalMode;
import com.pilot.server.run.PlanSlashMode;
import com.pilot.server.run.ReviewMode;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.RunStateTracker;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.TaskControlStatus;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.usage.BudgetSettings;
import com.pilot.server.usage.UsageService;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 在独立线程上执行 {@link AgentLoop}，把循环产生的事件写入会话。
 *
 * <p>对话记忆通过 {@code ConversationRepository} 落盘（默认 SQLite），每步结束都会 checkpoint，
 * 因此进程重启后可以用 {@code /continue} 接着跑；计划通过 {@code PlanRepository} 保存，
 * 并在每次运行时重新注入 system，保证压缩之后计划仍然可见。
 */
@Component
@org.springframework.context.annotation.DependsOn("historyEditCoordinator")
@Slf4j
public class AgentRunService implements RunStarter {
    private static final long DEFAULT_NETWORK_RECONNECT_DELAY_MS = 3_000L;
    /** 这些失败码与任务状态同名：运行停下后任务直接记为同名状态，不归并成 INTERRUPTED。 */
    private static final Set<TaskControlStatus> PRESERVED_FAILURE_STATUSES =
        Set.of(TaskControlStatus.BLOCKED, TaskControlStatus.BUDGET_LIMITED, TaskControlStatus.WAITING,
            TaskControlStatus.NEED_INPUT, TaskControlStatus.UNVERIFIED, TaskControlStatus.NO_PROGRESS,
            TaskControlStatus.REVIEW_UNAVAILABLE, TaskControlStatus.VERIFICATION_FAILED);
    private final RepositoryContext repositoryContext;
    private final SessionService sessions;
    private final ModelClient modelClient;
    private final WorkspaceToolFactory toolFactory;
    private final PermissionGate permissionGate;
    private final ApprovalBroker approvals;
    private final AgentProperties properties;
    private final ModelSettings modelSettings;
    private final RunSnapshotService snapshots;
    private final RunRegistry registry;
    private final TaskControlService taskControls;
    private final CommandTaskManager commandTasks;
    private volatile ServiceHarness serviceHarness;
    private final com.pilot.core.session.repository.RunRepository runRepository;
    private final ExecutorService executor;
    private final ConversationRepository conversations;
    private final com.pilot.core.session.repository.PlanRepository plans;
    private final ConcurrentMap<String, RunHandle> runs = new ConcurrentHashMap<>();
    /** 记录每个会话上一次运行是否处于规划模式，用于批准/修订计划时保留原目标与计划清单。 */
    private final ConcurrentMap<String, Boolean> lastRunWasPlanMode = new ConcurrentHashMap<>();
    /** 会话级非中断异步观察队列（如后台子代理完成回传），在下一步边界注入上下文而不中断当前工具批。 */
    private final ConcurrentMap<String, java.util.Queue<String>> sessionObservations = new ConcurrentHashMap<>();
    /** 等待其他会话释放工作区写锁的会话集合；任意写锁/独占锁释放后主动唤醒。 */
    private final Set<String> workspaceWaiters = ConcurrentHashMap.newKeySet();
    /** 会话级消息队列：排队、引导与暂停状态。 */
    private final SessionQueue sessionQueue;
    /** 自动续跑策略：普通续跑、预算分段、目标轮次与网络重连的判断都在这里。 */
    private final AutoContinuePolicy autoContinuePolicy;
    long networkReconnectDelayMs =
        Long.getLong("pilot.retry.network-reconnect-delay-ms", DEFAULT_NETWORK_RECONNECT_DELAY_MS);
    /** 框架层意外异常的接手冷却：网络抖动等几秒正常，但确定性异常不能无限冷却重试。 */
    long infrastructureRecoveryDelayMs = Long.getLong("pilot.agent.infrastructure-recovery-delay-ms", 5_000L);
    /** 测试接缝：覆盖循环内模型请求重试预算，避免测试被默认 1s→16s 退避拖慢。 */
    com.pilot.core.loop.RetryBudget.Settings retryBudgetSettings;
    /** 测试接缝：覆盖工作区钩子加载器与执行后端，避免测试受本机用户级 settings.json 干扰。 */
    Function<Path, Hooks> hooksLoader = Hooks::load;
    ExecutionBackends.Selection hookExecutionOverride;
    /** 旁路通知钩子专用虚拟线程执行器：隔离 Notification 钩子的耗时、超时与失败，绝不阻塞或拖垮主运行。 */
    private final ExecutorService notificationHookExecutor = Executors.newVirtualThreadPerTaskExecutor();
    /** 会话级已启用的延迟工具，按激活顺序保存，让续跑与追问沿用同一个尾部扩展段。 */
    private final AgentRunPreparation preparation;
    private final DeferredToolRegistry deferredTools;
    private final SessionContextMaintenance contextMaintenance;
    private final CompactionStateCollector compactionStateCollector;
    private static final long[] TERMINAL_RETRY_BACKOFF_MS = {25L, 50L, 100L};
    private final ObjectMapper objectMapper;
    private final PilotDataDir dataDir;
    private final com.pilot.server.observability.RunMetrics metrics;
    /** 聚合全部可选外围扩展协作者；轻量单元测试默认使用空实现，Spring 环境通过 {@link #setExtensions} 注入。 */
    private volatile RunExtensions extensions = RunExtensions.empty();
    /** 可恢复调度状态；为空时（测试构造）不做检查点，也不影响执行。 */
    private final RunStateTracker runStates;
    private final com.pilot.server.store.ToolCallJournalFactory journals;
    private final com.pilot.server.validation.ValidationLedger validations;
    private final RunValidationRecorder validationRecorder;
    private com.pilot.server.work.products.WalkthroughService walkthroughs;
    private com.pilot.server.memory.SessionMemoryDistiller memoryDistiller;
    private com.pilot.server.config.WorkflowSettings workflowSettings;
    private BudgetSettings budgetSettings;
    private UsageService usageService;
    private ContextMentionResolver contextMentions;
    private com.pilot.core.hook.HookTrustStore hookTrustStore;
    private com.pilot.server.permission.GuardianApprovalService guardianApprovalService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void
        setGuardianApprovalService(com.pilot.server.permission.GuardianApprovalService guardianApprovalService) {
        this.guardianApprovalService = guardianApprovalService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setHookTrustStore(com.pilot.core.hook.HookTrustStore hookTrustStore) {
        this.hookTrustStore = hookTrustStore;
    }

    private com.pilot.core.hook.HookTrustStore resolveHookTrustStore() {
        if (hookTrustStore != null) {
            return hookTrustStore;
        }
        return dataDir == null ? null : new com.pilot.core.hook.HookTrustStore(dataDir.file("hook-trust.json"));
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setContextMentions(ContextMentionResolver contextMentions) {
        this.contextMentions = contextMentions;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setWalkthroughs(com.pilot.server.work.products.WalkthroughService walkthroughs) {
        this.walkthroughs = walkthroughs;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMemoryDistiller(com.pilot.server.memory.SessionMemoryDistiller memoryDistiller) {
        this.memoryDistiller = memoryDistiller;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setWorkflowSettings(com.pilot.server.config.WorkflowSettings workflowSettings) {
        this.workflowSettings = workflowSettings;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setBudgetSettings(BudgetSettings budgetSettings) {
        this.budgetSettings = budgetSettings;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setUsageService(UsageService usageService) {
        this.usageService = usageService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setExtensions(RunExtensions extensions) {
        this.extensions = extensions == null ? RunExtensions.empty() : extensions;
    }

    public void setCompletionGateSettings(CompletionGateSettings completionGateSettings) {
        this.extensions.setCompletionGateSettings(completionGateSettings);
    }

    private ApprovalBroker wrapWithGuardian(String sessionId, ApprovalBroker base, ToolRegistry tools,
        java.util.function.Supplier<List<Message>> historySupplier, Consumer<SessionEvent> sink) {
        if (guardianApprovalService == null) {
            return base;
        }
        return guardianApprovalService.wrap(base,
            new com.pilot.server.permission.GuardianApprovalService.WrapContext(sessionId, tools, historySupplier,
                sink));
    }

    private IndependentCodeReviewer buildIndependentCodeReviewer(ModelClient executionClient, Path resolvedWorkspace,
        RunHandle handle, String sessionId, String runId, Consumer<RequestReport> reports) {
        ModelClient reviewClient =
            preparation.meteredReviewClient(modelClient, executionClient, modelSettings, sessionId, runId, reports);
        ModelClient fallback = reviewClient == executionClient ? null : executionClient;
        return new IndependentCodeReviewer(reviewClient, fallback, resolvedWorkspace, handle.cancelled::get)
            .withAuthorProfile(executionClient.profile());
    }

    private boolean isWorktreeSubagentSupported(ToolRegistry tools, Path resolvedWorkspace) {
        if (tools == null || resolvedWorkspace == null
            || tools.find(com.pilot.core.message.ToolNames.SPAWN_AGENT).isEmpty()) {
            return false;
        }
        return Files.exists(resolvedWorkspace.resolve(".git"));
    }

    private boolean effectiveLintGateEnabled() {
        CompletionGateSettings gateSettings = this.extensions.completionGateSettings();
        return gateSettings == null ? properties.lintGateEnabledValue() : gateSettings.lintGateEnabled();
    }

    private com.pilot.core.lint.LintGate effectiveLintGate() {
        CompletionGateSettings gateSettings = this.extensions.completionGateSettings();
        return gateSettings == null ? properties.lintGate() : gateSettings.effectiveLintGate();
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AgentRunService(SessionService sessions, ModelClient modelClient, WorkspaceToolFactory toolFactory,
        PermissionGate permissionGate, ApprovalBroker approvals, AgentProperties properties,
        ModelSettings modelSettings, RunSnapshotService snapshots, RunRegistry registry,
        com.pilot.core.session.repository.RunRepository runRepository, ConversationRepository conversations,
        com.pilot.core.session.repository.PlanRepository plans, ObjectMapper objectMapper, PilotDataDir dataDir,
        com.pilot.server.store.QueuedMessageRepository queuedMessages,
        com.pilot.server.observability.RunMetrics metrics, TaskControlService taskControls,
        CommandTaskManager commandTasks, AgentRunPreparation preparation, DeferredToolRegistry deferredTools,
        RunStateTracker runStates, com.pilot.server.store.ToolCallJournalFactory journals,
        com.pilot.server.validation.ValidationLedger validations) {
        this.sessions = sessions;
        this.runStates = runStates;
        this.journals = journals;
        this.validations = validations;
        this.validationRecorder = new RunValidationRecorder(validations, snapshots, toolFactory, taskControls,
            () -> this.extensions.verificationPolicies());
        this.taskControls = taskControls;
        this.commandTasks = commandTasks;
        this.conversations = conversations;
        this.plans = plans;
        this.modelClient = modelClient;
        this.toolFactory = toolFactory;
        this.permissionGate = permissionGate;
        this.approvals = approvals;
        this.properties = properties;
        this.modelSettings = modelSettings;
        this.snapshots = snapshots;
        this.registry = registry;
        this.runRepository = runRepository;
        this.objectMapper = objectMapper;
        this.dataDir = dataDir;
        this.repositoryContext = new RepositoryContext(properties, toolFactory,
            new RepositoryBriefCache(dataDir == null ? null : dataDir.file("repository-briefs")),
            this::effectiveLintGateEnabled);
        this.sessionQueue = new SessionQueue(queuedMessages, id -> registry.activeRun(id).isPresent());
        this.metrics = metrics;
        this.preparation = preparation;
        this.deferredTools = deferredTools;
        this.compactionStateCollector =
            new CompactionStateCollector(this::activeServiceHarness, taskControls, plans, snapshots);
        this.contextMaintenance = new SessionContextMaintenance(
            new SessionContextMaintenance.ContextDeps(sessions, conversations, registry, sessionQueue),
            new SessionContextMaintenance.ModelDeps(modelClient, properties, modelSettings), preparation, deferredTools,
            this::publish, compactionStateCollector);
        this.autoContinuePolicy = new AutoContinuePolicy(plans, taskControls, runStates, conversations, properties);
        // 每次运行使用独立虚拟线程：审批/AskUser 阻塞不再占满固定平台线程池造成后续运行饥饿。
        this.executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("pilot-agent-run-", 0).factory());
    }

    @Override
    public void start(String sessionId, String runId, String input) {
        launch(sessionId, runId, input, List.of(), List.of(), null, LaunchOptions.begin());
    }

    @Override
    public void start(String sessionId, String runId, String input, List<Attachment> attachments) {
        launch(sessionId, runId, input, attachments == null ? List.of() : attachments, List.of(), null,
            LaunchOptions.begin());
    }

    @Override
    public void start(String sessionId, String runId, String input, List<Attachment> attachments,
        TaskControlService.Requirements task) {
        launch(sessionId, runId, input, attachments, List.of(), task, LaunchOptions.begin());
    }

    @Override
    public void start(String sessionId, String runId, String input, List<Attachment> attachments,
        List<Integer> imagePositions, TaskControlService.Requirements task) {
        launch(sessionId, runId, input, attachments, imagePositions, task, LaunchOptions.begin());
    }

    /** 指定技能启动：技能存在性由控制器校验，指引注入由 run 执行链完成。 */
    @Override
    public void start(String sessionId, String runId, String input, List<Attachment> attachments,
        TaskControlService.Requirements task, String skill) {
        launch(sessionId, runId, input, attachments == null ? List.of() : attachments, List.of(), task,
            LaunchOptions.begin().skill(skill == null || skill.isBlank() ? null : skill.strip()));
    }

    /** 图片位置与技能同时支持的完整启动：控制器的合并链路走这里。 */
    @Override
    public void start(String sessionId, String runId, String input, List<Attachment> attachments,
        List<Integer> imagePositions, TaskControlService.Requirements task, String skill) {
        start(sessionId, runId, input, new StartOptions(attachments, imagePositions, task, skill, null));
    }

    /** 带显式执行模式（plan / act，缺省按 act）、按轮推理力度、模型预设与 /boost 的完整启动入口。 */
    @Override
    public void start(String sessionId, String runId, String input, StartOptions options) {
        StartOptions opts = options == null ? new StartOptions(List.of(), List.of(), null, null, null, false) : options;
        preparation.resetNegotiationForSession(sessionId);
        launch(sessionId, runId, input, opts.attachments(), opts.imagePositions(), opts.task(),
            LaunchOptions.begin().skill(opts.skill() == null || opts.skill().isBlank() ? null : opts.skill().strip())
                .planMode("plan".equalsIgnoreCase(opts.mode())).collaborative(opts.collaborative())
                .reasoningEffort(opts.reasoningEffort()).modelProfileId(opts.modelProfileId()).boost(opts.boost()));
    }

    @Override
    public boolean steer(String sessionId, String text) {
        return steer(sessionId, registry.activeRun(sessionId).orElse(null), text);
    }

    @Override
    public boolean steer(String sessionId, String expectedRunId, String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return sessionQueue.withLock(sessionId, () -> {
            String runId = registry.activeRun(sessionId).orElse(null);
            if (runId == null || !runId.equals(expectedRunId)) {
                return false;
            }
            RunHandle handle = runs.get(runId);
            if (handle == null || !handle.accepting || handle.cancelled.get()) {
                return false;
            }
            taskControls.correct(sessionId, text.strip());
            sessionQueue.appendSteering(sessionId,
                QueuedMessageCodec.encode(new QueuedMessage(text.strip(), List.of(), List.of())));
            releaseWaiters(handle, null);
            return true;
        });
    }

    @Override
    public void discardSteering(String sessionId) {
        sessionQueue.clearSteering(sessionId);
    }

    @Override
    public boolean steerQueued(String sessionId, String expectedRunId, int index, String revision) {
        return sessionQueue.withQueue(sessionId, queue -> {
            String runId = registry.activeRun(sessionId).orElse(null);
            RunHandle handle = runId == null ? null : runs.get(runId);
            if (runId == null || !runId.equals(expectedRunId) || handle == null || !handle.accepting
                || handle.cancelled.get() || index < 0 || index >= queue.size()
                || !RunStarter.queueRevision(queuedMessages(sessionId)).equals(revision)) {
                return false;
            }
            ArrayList<String> remaining = new ArrayList<>(queue);
            String raw = remaining.remove(index);
            var item = QueuedMessageCodec.decode(raw);
            ArrayList<String> pending = new ArrayList<>(sessionQueue.steering(sessionId));
            pending.add(raw);
            sessionQueue.saveAll(sessionId, remaining, pending);
            queue.clear();
            queue.addAll(remaining);
            taskControls.correct(sessionId, item.content().isBlank() ? "请参考补充的图片" : item.content());
            releaseWaiters(handle, null);
            return true;
        });
    }

    private Message pollSteering(String sessionId) {
        String raw = sessionQueue.pollSteeringRaw(sessionId);
        if (raw == null) {
            return null;
        }
        var item = QueuedMessageCodec.decode(raw);
        return Message.user(item.content(), item.attachments(), item.imagePositions());
    }

    private boolean claimCompletion(String sessionId, RunHandle handle) {
        return sessionQueue.withLock(sessionId, () -> {
            if (handle.cancelled.get() || sessionQueue.hasSteering(sessionId)) {
                return false;
            }
            handle.accepting = false;
            return true;
        });
    }

    @Override
    public boolean pause(String runId) {
        RunHandle handle = runs.get(runId);
        if (handle == null) {
            return false;
        }
        return sessionQueue.withLock(handle.sessionId, () -> {
            if (!handle.accepting) {
                return false;
            }
            handle.paused = true;
            handle.accepting = false;
            handle.cancelled.set(true);
            // 暂停等待当前工具在安全边界自然结束以保留结果（不强行 interrupt 工作线程），
            // 但立即解除阻塞在审批、提问和浏览器人工接管上的等待。
            releaseWaiters(handle, "运行已暂停");
            return true;
        });
    }

    /** 记录会话最近一次非续跑显式选择的推理档位/预设/Boost，作为快照缺失或无持久化检查点时的 resume 兜底。 */
    private final Map<String, RunSnapshotService.RunSelection> lastSessionSelections =
        java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, RunSnapshotService.RunSelection> eldest) {
                return size() > 256;
            }
        });

    /** 续跑：不追加用户消息，用落盘的记忆与上次检查点的模式/技能/账本组/延迟工具接着跑。 */
    @Override
    public void resume(String sessionId, String runId) {
        com.pilot.core.session.model.RunCheckpoint previous = runStates == null ? null
            : runStates.latest(sessionId).filter(state -> sessionId.equals(state.sessionId())).orElse(null);
        boolean planMode = previous != null && previous.isPlanMode();
        String skill = previous == null ? null : previous.skill();
        String journalGroupId = previous == null ? runId : previous.journalGroupId();
        if (previous != null && !previous.deferredTools().isEmpty() && deferredTools.snapshot(sessionId) == null) {
            deferredTools.remember(sessionId, previous.deferredTools());
        }
        LaunchOptions options =
            LaunchOptions.resume(skill, planMode, journalGroupId, previous == null ? null : previous.updatedAt())
                .restoreSelection(sessionId, previous == null ? null : snapshots.conversation(previous.runId()));
        if (options.reasoningEffort() == null && options.modelProfileId() == null && !options.boost()) {
            options = options.restoreSelectionDirect(sessionId, lastSessionSelections.get(sessionId));
        }
        launch(sessionId, runId, null, List.of(), List.of(), null, options);
    }

    @Override
    public boolean resumable(String sessionId) {
        return registry.activeRun(sessionId).isEmpty() && !conversations.load(sessionId).isEmpty();
    }

    @Override
    public String resumableExecutionMode(String sessionId) {
        if (runStates == null) {
            return "act";
        }
        return runStates.latest(sessionId).filter(com.pilot.core.session.model.RunCheckpoint::isPlanMode)
            .map(ignored -> "plan").orElse("act");
    }

    @Override
    public ContextStatus contextStatus(String sessionId) {
        return contextMaintenance.contextStatus(sessionId);
    }

    @Override
    public CompactionResult compactContext(String sessionId) {
        return compactContext(sessionId, null);
    }

    @Override
    public CompactionResult compactContext(String sessionId, String focus) {
        return contextMaintenance.compactContext(sessionId, focus);
    }

    @Override
    public CompactionResult summarizeFrom(String sessionId, int fromIndex, String focus) {
        return contextMaintenance.summarizeFrom(sessionId, fromIndex, focus);
    }

    @Override
    public NextStepSuggestionResponse suggestNextStep(String sessionId, boolean force) {
        return contextMaintenance.suggestNextStep(sessionId, force);
    }

    @Override
    public boolean followup(String sessionId, String text) {
        return followup(sessionId, text, List.of(), List.of());
    }

    @Override
    public boolean followup(String sessionId, String text, List<Attachment> attachments, List<Integer> imagePositions) {
        return followup(sessionId, text, attachments, imagePositions, null);
    }

    @Override
    public boolean followup(String sessionId, String text, List<Attachment> attachments, List<Integer> imagePositions,
        RunStarter.QueueRequirements requirements) {
        return followup(sessionId, text, attachments, imagePositions, requirements, null);
    }

    @Override
    public boolean followup(String sessionId, String text, List<Attachment> attachments, List<Integer> imagePositions,
        RunStarter.QueueRequirements requirements, String mode) {
        return followup(sessionId, text, attachments, imagePositions, requirements, mode, null);
    }

    @Override
    public boolean followup(String sessionId, String text, List<Attachment> attachments, List<Integer> imagePositions,
        RunStarter.QueueRequirements requirements, String mode, String skill) {
        return followup(sessionId, new QueuedMessage(text, attachments, imagePositions, requirements, mode, skill));
    }

    @Override
    public boolean followup(String sessionId, QueuedMessage message) {
        if (message.content().isBlank() && message.attachments().isEmpty()) {
            return false;
        }
        String encoded = QueuedMessageCodec.encode(message.withContent(message.content().strip()));
        // 与运行结束后的队列交接共用同一把队列锁，避免检查完活动运行后才入队，消息无人接走。
        return sessionQueue.enqueue(sessionId, encoded);
    }

    @Override
    public List<String> queued(String sessionId) {
        return sessionQueue.contents(sessionId);
    }

    @Override
    public List<QueuedMessage> queuedMessages(String sessionId) {
        return sessionQueue.messages(sessionId);
    }

    @Override
    public boolean editQueued(String sessionId, int index, String text, String revision) {
        return editQueued(sessionId, index, text, null, revision);
    }

    @Override
    public boolean editQueued(String sessionId, int index, String text, RunStarter.QueueRequirements requirements,
        String revision) {
        return sessionQueue.update(sessionId, revision, items -> {
            if (text == null || text.isBlank() || index < 0 || index >= items.size()) {
                return false;
            }
            // 只改文字与要求，图片附件跟着这条消息走；requirements 为 null 表示保留原要求。
            QueuedMessage current = QueuedMessageCodec.decode(items.get(index));
            QueuedMessage next = current.withContent(text.strip());
            if (requirements != null) {
                next = next.withRequirements(requirements.empty() ? null : requirements);
            }
            items.set(index, QueuedMessageCodec.encode(next));
            return true;
        });
    }

    @Override
    public boolean moveQueued(String sessionId, int from, int to, String revision) {
        return sessionQueue.update(sessionId, revision, items -> {
            if (from < 0 || from >= items.size() || to < 0 || to >= items.size() || from == to) {
                return false;
            }
            items.add(to, items.remove(from));
            return true;
        });
    }

    @Override
    public boolean removeQueued(String sessionId, int index, String revision) {
        return sessionQueue.update(sessionId, revision, items -> {
            if (index < 0 || index >= items.size()) {
                return false;
            }
            items.remove(index);
            return true;
        });
    }

    @Override
    public boolean editQueued(String sessionId, int index, String text) {
        return editQueued(sessionId, index, text, null);
    }

    @Override
    public boolean moveQueuedUp(String sessionId, int index) {
        return moveQueued(sessionId, index, index - 1, null);
    }

    @Override
    public boolean moveQueued(String sessionId, int from, int to) {
        return moveQueued(sessionId, from, to, null);
    }

    @Override
    public boolean removeQueued(String sessionId, int index) {
        return removeQueued(sessionId, index, null);
    }

    @Override
    public void rewindToRun(String sessionId, String targetRunId) {
        RunSnapshotService.ConversationCheckpoint checkpoint =
            targetRunId == null || targetRunId.isBlank() ? null : snapshots.conversation(targetRunId);
        if (checkpoint != null) {
            conversations.save(sessionId, checkpoint.messages());
            plans.save(sessionId, checkpoint.plan());
        } else {
            plans.delete(sessionId);
        }
        discardSteering(sessionId);
    }

    /** 一次启动的模式位；用静态工厂表达常见组合，避免多层重载。 */
    record LaunchOptions(boolean continuation, boolean regenerate, String skill, boolean planMode,
        boolean collaborative, String journalGroupId, java.time.Instant previousCheckpointAt, String reasoningEffort,
        String modelProfileId, boolean boost) {
        static LaunchOptions begin() {
            return new LaunchOptions(false, false, null, false, false, null, null, null, null, false);
        }

        static LaunchOptions resume(String skill, boolean planMode, String journalGroupId,
            java.time.Instant previousCheckpointAt) {
            return new LaunchOptions(true, false, skill, planMode, false, journalGroupId, previousCheckpointAt, null,
                null, false);
        }

        LaunchOptions restoreSelection(String sessionId, RunSnapshotService.ConversationCheckpoint checkpoint) {
            return restoreSelectionDirect(sessionId, checkpoint == null ? null : checkpoint.selection());
        }

        LaunchOptions restoreSelectionDirect(String sessionId, RunSnapshotService.RunSelection selection) {
            if (selection == null || !sessionId.equals(selection.sessionId())) {
                return this;
            }
            return reasoningEffort(selection.reasoningEffort()).modelProfileId(selection.modelProfileId())
                .boost(selection.boost());
        }

        static LaunchOptions continuation(RunHandle handle) {
            return new LaunchOptions(true, false, handle.skill, handle.planMode, handle.collaborative,
                handle.journalGroupId, java.time.Instant.now(), handle.reasoningEffort, handle.modelProfileId,
                handle.boostMode);
        }

        LaunchOptions skill(String value) {
            return new LaunchOptions(continuation, regenerate, value, planMode, collaborative, journalGroupId,
                previousCheckpointAt, reasoningEffort, modelProfileId, boost);
        }

        LaunchOptions planMode(boolean value) {
            return new LaunchOptions(continuation, regenerate, skill, value, collaborative, journalGroupId,
                previousCheckpointAt, reasoningEffort, modelProfileId, boost);
        }

        LaunchOptions collaborative(boolean value) {
            return new LaunchOptions(continuation, regenerate, skill, planMode, value, journalGroupId,
                previousCheckpointAt, reasoningEffort, modelProfileId, boost);
        }

        LaunchOptions reasoningEffort(String value) {
            return new LaunchOptions(continuation, regenerate, skill, planMode, collaborative, journalGroupId,
                previousCheckpointAt, value, modelProfileId, boost);
        }

        LaunchOptions modelProfileId(String value) {
            return new LaunchOptions(continuation, regenerate, skill, planMode, collaborative, journalGroupId,
                previousCheckpointAt, reasoningEffort, value, boost);
        }

        LaunchOptions boost(boolean value) {
            return new LaunchOptions(continuation, regenerate, skill, planMode, collaborative, journalGroupId,
                previousCheckpointAt, reasoningEffort, modelProfileId, value);
        }

        LaunchOptions regeneration() {
            return new LaunchOptions(false, true, skill, planMode, collaborative, journalGroupId, previousCheckpointAt,
                reasoningEffort, modelProfileId, boost);
        }
    }

    private void launch(String sessionId, String runId, String input, List<Attachment> attachments,
        List<Integer> imagePositions, TaskControlService.Requirements requirements, LaunchOptions options) {
        boolean continuation = options.continuation();
        boolean regenerate = options.regenerate();
        String skill = options.skill();
        boolean sideSession = sessions.find(sessionId).map(Session::isSide).orElse(false);
        boolean grillActive = !continuation && com.pilot.server.run.GrillMode.parse(input, skill).active();
        boolean planMode = options.planMode() || sideSession || grillActive
            || (!continuation && PlanSlashMode.parse(input).active() && !ReviewMode.parse(input).active());
        boolean collaborative = options.collaborative();
        String journalGroupId = options.journalGroupId();
        boolean boostMode = options.boost() || (!continuation && com.pilot.server.run.BoostMode.parse(input).active());
        sessionQueue.withLock(sessionId, () -> {
            String effectiveJournalGroup =
                journalGroupId == null || journalGroupId.isBlank() ? runId : journalGroupId.strip();
            RunHandle handle = new RunHandle(sessionId, skill, planMode, collaborative, effectiveJournalGroup,
                options.previousCheckpointAt(),
                new RunHandle.ExecutionTuning(options.reasoningEffort(), options.modelProfileId(), boostMode));
            handle.continuation = continuation;
            runs.put(runId, handle);
            boolean leaseClaimed = false;
            try {
                registry.register(runId, sessionId, sessionWorkspaces(sessionId), planMode, collaborative);
                if (runStates != null) {
                    List<String> knownDeferred = deferredTools.snapshot(sessionId);
                    runStates.begin(sessionId, runId, sessionWorkspace(sessionId).toString(),
                        planMode ? com.pilot.core.session.model.RunCheckpoint.MODE_PLAN
                            : com.pilot.core.session.model.RunCheckpoint.MODE_ACT,
                        skill, effectiveJournalGroup, knownDeferred == null ? List.of() : knownDeferred);
                    leaseClaimed = true;
                }
                RunSnapshotService.RunSelection currentSelection = new RunSnapshotService.RunSelection(sessionId,
                    handle.reasoningEffort, handle.modelProfileId, handle.boostMode);
                if (!continuation || handle.reasoningEffort != null || handle.modelProfileId != null
                    || handle.boostMode) {
                    lastSessionSelections.put(sessionId, currentSelection);
                }
                snapshots.saveConversation(runId, conversations.load(sessionId), plans.load(sessionId),
                    planMode ? "plan" : "act", skill, currentSelection);
                taskControls.snapshot(sessionId, runId);
                TaskControlService.TaskContract previous = taskControls.load(sessionId);
                boolean priorWasPlan = Boolean.TRUE.equals(lastRunWasPlanMode.get(sessionId));
                List<PlanItem> existingPlan = plans.load(sessionId);
                boolean hasExplicitReq = requirements != null
                    && (!requirements.constraints().isEmpty() || !requirements.acceptance().isEmpty());
                boolean planReviewFollowUp = isPlanReviewReply(input);
                boolean planApprovalFollowUp = isPlanApprovalReply(input);
                boolean preservePlanAndGoal = !continuation && !regenerate && previous != null && !hasExplicitReq
                    && (TaskControlStatus.WAITING.is(previous.status())
                        || TaskControlStatus.NEED_INPUT.is(previous.status())
                        || (priorWasPlan && (!existingPlan.isEmpty() || planReviewFollowUp))
                        || (!existingPlan.isEmpty() && planReviewFollowUp));
                if (preservePlanAndGoal) {
                    // 交接、澄清回复或计划审批/修订：新消息是对同一任务的延续，绝不能清空计划或覆盖原始目标。
                    taskControls.correct(sessionId, input);
                    // 仅当用户明确批准执行计划（非疑问/非拒绝/非仅切回普通对话）才跳过二次审批直接进入 IMPLEMENTING
                    if (!planMode && planApprovalFollowUp && (!existingPlan.isEmpty() || priorWasPlan)) {
                        handle.planApprovedFromPriorTurn = true;
                    }
                } else if (!continuation && !regenerate) {
                    if (previous != null) {
                        plans.delete(sessionId);
                    }
                    preparation.clearSwarmBoard(sessionId);
                    com.pilot.core.flow.WorkflowRecordStore.clearState(sessionWorkspace(sessionId), sessionId);
                    taskControls.start(sessionId, input, requirements == null ? List.of() : requirements.constraints(),
                        requirements == null ? List.of() : requirements.acceptance());
                    if (requirements != null && requirements.automation() != null) {
                        taskControls.configureAutomation(sessionId, requirements.automation());
                    }
                    sessionQueue.clearSteering(sessionId);
                } else if (previous != null) {
                    if (continuation && TaskControlStatus.BUDGET_LIMITED.is(previous.status())) {
                        taskControls.extendBudget(sessionId);
                    }
                    if (regenerate) {
                        taskControls.reassess(sessionId);
                        plans.delete(sessionId);
                        taskControls.update(sessionId, previous.constraints(),
                            previous.acceptance().stream()
                                .map(item -> new TaskControlService.Acceptance(item.text(), false, item.evidence()))
                                .toList());
                        sessionQueue.clearSteering(sessionId);
                    }
                    taskControls.status(sessionId, TaskControlStatus.ACTIVE);
                } else {
                    String original = sessions.events(sessionId).stream()
                        .filter(event -> event.payload() instanceof RunStarted started
                            && !started.input().equals("（继续上一次未完成的任务）"))
                        .map(event -> ((RunStarted)event.payload()).input()).reduce((first, last) -> last)
                        .orElse("继续对话中尚未完成的任务");
                    taskControls.start(sessionId, original, List.of(), List.of());
                }
                lastRunWasPlanMode.put(sessionId, planMode);
                runRepository.started(runId, sessionId, java.time.Instant.now());
                // 不在整轮运行外层长期持有 maintenance 读锁，避免等待审批/模型响应时阻塞清理与备份。
                handle.future = executor.submit(
                    () -> runOnWorker(sessionId, runId, input, attachments, imagePositions, handle, continuation));
            } catch (RuntimeException e) {
                runs.remove(runId, handle);
                releaseWaiters(handle, null);
                registry.unregister(runId);
                if (leaseClaimed) {
                    runStates.finish(sessionId, runId, TaskControlStatus.FAILED.name());
                }
                throw e;
            }
        });
    }

    /** 工作线程主体：无论怎么结束都要注销槽位，否则 /continue 会永久 409；注入 sessionId/runId 到 MDC。 */
    private void runOnWorker(String sessionId, String runId, String input, List<Attachment> attachments,
        List<Integer> imagePositions, RunHandle handle, boolean continuation) {
        String previousSessionId = MDC.get("sessionId");
        String previousRunId = MDC.get("runId");
        MDC.put("sessionId", sessionId);
        MDC.put("runId", runId);
        try {
            executeOnWorker(sessionId, runId, input, attachments, imagePositions, handle, continuation);
        } finally {
            restoreMdc("sessionId", previousSessionId);
            restoreMdc("runId", previousRunId);
        }
    }

    private static void restoreMdc(String key, String previous) {
        if (previous == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, previous);
        }
    }

    /** 测试接缝：准备阶段真正开始前的钩子，测试可覆盖它注入一次性的框架层故障。 */
    void prepareHook() {
    }

    private void executeOnWorker(String sessionId, String runId, String input, List<Attachment> attachments,
        List<Integer> imagePositions, RunHandle handle, boolean continuation) {
        boolean alreadyCancelled;
        synchronized (handle) {
            handle.workerThread = Thread.currentThread();
            alreadyCancelled = handle.cancelled.get();
        }
        if (alreadyCancelled) {
            // 若取消请求在工作线程绑定前已到达，立即置位中断标记使后续步骤零延迟退出。
            Thread.currentThread().interrupt();
        }
        long startedAt = System.currentTimeMillis();
        String status = TaskControlStatus.FAILED.name();
        boolean continued = false;
        boolean resultCaptured = false;
        boolean infrastructureFailure = false;
        boolean failedByCancellation = false;
        RunPhase runPhase = RunPhase.PREPARING;
        try {
            prepareHook();
            BudgetProgress before = BudgetProgress.from(plans.load(sessionId), taskControls.load(sessionId));
            PreparedRunContext runContext = prepareExecutionContext(sessionId, runId, input,
                attachments != null && !attachments.isEmpty(), handle, continuation);
            ExecutionRunContext execution = configureExecutionContext(sessionId, runId, runContext, handle);
            runPhase = RunPhase.EXECUTING;
            status = execute(sessionId, runId, input, attachments, imagePositions, handle, continuation, execution);
            runPhase = RunPhase.SETTLING;
            captureResult(sessionId, runId);
            resultCaptured = true;
            autoContinuePolicy.noteRunSettled(sessionId);
            continued = continueAfterRun(sessionId, runId, status, handle, before);
        } catch (Throwable e) {
            log.error("Run {} 收尾失败", runId, e);
            taskControls.status(sessionId, TaskControlStatus.FAILED);
            String detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            publish(sessionId, runId,
                new RunFailed(RunFailureCode.INTERNAL_ERROR, "执行失败：" + detail, !(e instanceof Error)));
            // 用户取消或虚拟机级错误不接手；其余意外异常在槽位释放后自动再跑一轮。
            // 循环已把模型错误写进运行结果的除外：鉴权/额度/不支持重试不会变好，框架层再接手只会空转。
            infrastructureFailure =
                runPhase != RunPhase.EXECUTING && !handle.settledModelFailure && !isSettledModelFailure(status);
            failedByCancellation = handle.cancelled.get();
            if (e instanceof VirtualMachineError || e instanceof ThreadDeath) {
                throw (Error)e;
            }
        } finally {
            RecoveryOrigin recoveryOrigin = infrastructureFailure && !failedByCancellation
                ? new RecoveryOrigin(runPhase, continuation, input, attachments, imagePositions) : null;
            finishWorkerLifecycle(sessionId, runId, handle,
                new WorkerOutcome(status, continued, resultCaptured, startedAt, recoveryOrigin));
        }
    }

    /**
     * 这一轮跑到哪一步。循环内部已经按分类处理过模型错误（含重试/故障转移），
     * 从循环里漏出来的异常不算框架故障；只有准备或收尾阶段炸掉才值得原地再跑一轮。
     */
    private enum RunPhase {
        PREPARING, EXECUTING, SETTLING
    }

    private record RecoveryOrigin(RunPhase phase, boolean continuation, String input, List<Attachment> attachments,
        List<Integer> imagePositions) {
    }

    private record WorkerOutcome(String status, boolean continued, boolean resultCaptured, long startedAt,
        RecoveryOrigin recoveryOrigin) {
    }

    /** 循环已经把模型错误写进运行结果时，异常只是同一个错误的余波，不再当成框架故障重跑。 */
    private static boolean isSettledModelFailure(String status) {
        return RunFailureCode.MODEL_ERROR.is(status) || RunFailureCode.MODEL_NETWORK.is(status)
            || RunFailureCode.MODEL_INCOMPLETE.is(status) || RunFailureCode.MODEL_REPEATED.is(status);
    }

    private void finishWorkerLifecycle(String sessionId, String runId, RunHandle handle, WorkerOutcome outcome) {
        String status = outcome.status();
        boolean continued = outcome.continued();
        synchronized (handle) {
            handle.workerThread = null;
            handle.accepting = false;
        }
        runs.remove(runId, handle);
        releaseWaiters(handle, null);
        if (!continued) {
            try {
                preparation.releaseBrowserControl(sessionId);
            } catch (RuntimeException e) {
                log.warn("清理会话 {} 浏览器控制态失败", sessionId, e);
            }
        }
        // 部分交付不是失败：runs 表记成 INTERRUPTED，和 checkpoint 的可恢复语义一致。
        String recordedStatus = RunFailureCode.TASK_INCOMPLETE.is(status) ? "INTERRUPTED" : status;
        try {
            runRepository.finished(runId, recordedStatus, java.time.Instant.now());
        } catch (RuntimeException e) {
            log.warn("记录 run {} 结束状态失败", runId, e);
        }
        if (runStates != null) {
            runStates.finish(sessionId, runId, recordedStatus);
        }
        if (!outcome.resultCaptured()) {
            captureResult(sessionId, runId);
        }
        extensions.cancelSubagents(runId);
        try {
            List<Path> releasedWorkspaces = sessionQueue.withQueue(sessionId, queue -> {
                List<Path> released = registry.lockOfSession(sessionId)
                    .map(lock -> lock.workspaces().stream().map(Path::of).toList()).orElse(List.of());
                // 释放槽位和启动排队消息必须连在一起，HTTP 新请求不能抢进交接窗口。
                registry.unregister(runId);
                if (!continued && TaskControlStatus.COMPLETED.is(status) && !handle.cancelled.get()) {
                    drainQueue(sessionId, queue);
                }
                return released;
            });
            if (!continued) {
                releaseSessionClaimsAndNotifyPeers(sessionId);
                wakeWaitingWorkspaceSessions(sessionId, releasedWorkspaces);
                notifyDelegationSettledAsync(sessionId);
            }
        } catch (RuntimeException e) {
            log.error("会话 {} 的排队消息交接失败，保留队列等待重试", sessionId, e);
        } finally {
            metrics.recordRun(status, System.currentTimeMillis() - outcome.startedAt());
        }
        if (outcome.recoveryOrigin() != null && !continued) {
            continueAfterInfrastructureFailure(sessionId, runId, status, handle, outcome.recoveryOrigin());
        }
    }

    /** 运行结束时自动释放本会话持有的路径占用，并向等待的并发会话发送非阻塞提醒（绝不在锁内调用 steer）。 */
    private void releaseSessionClaimsAndNotifyPeers(String sessionId) {
        Optional<String> title = sessions.find(sessionId).map(Session::title);
        extensions.releaseClaimsAndNotifyPeers(sessionId, title,
            notice -> steer(notice.peerSessionId(), notice.message()));
    }

    private void captureResult(String sessionId, String runId) {
        try {
            taskControls.snapshotResult(sessionId, runId);
        } catch (RuntimeException e) {
            log.warn("保存运行 {} 的结果快照失败", runId, e);
        }
    }

    @Override
    public java.util.Optional<String> claimRun(String sessionId) {
        return claimRun(sessionId, "act");
    }

    @Override
    public java.util.Optional<String> claimRun(String sessionId, String mode) {
        return claimRun(sessionId, mode, false);
    }

    @Override
    public java.util.Optional<String> claimRun(String sessionId, String mode, boolean collaborative) {
        boolean readOnly = "plan".equalsIgnoreCase(mode);
        return sessionQueue.withLock(sessionId, () -> {
            String runId = "run_" + java.util.UUID.randomUUID();
            return registry.claim(runId, sessionId, sessionWorkspaces(sessionId), readOnly, collaborative)
                ? java.util.Optional.of(runId) : java.util.Optional.empty();
        });
    }

    @Override
    public Optional<WorkspaceConflict> workspaceWriteConflict(String sessionId) {
        List<Path> workspaces = sessionWorkspaces(sessionId);
        Optional<RunRegistry.Occupant> found = registry.writeOccupier(workspaces, sessionId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        RunRegistry.Occupant occupant = found.get();
        String occupantId = occupant.sessionId() == null ? "" : occupant.sessionId();
        String title = occupantId.isBlank() ? "" : sessions.find(occupantId).map(Session::title).orElse(occupantId);
        Path primary = workspaces.isEmpty() ? sessionWorkspace(sessionId) : workspaces.getFirst();
        boolean gitRepo = hasGitMetadata(primary);
        String message;
        if (occupant.operation()) {
            message = "工作区正在执行回退、切换分支或 Git 写操作，暂不能同时修改同一目录";
        } else if (!title.isBlank()) {
            message = "工作区正被会话「" + title + "」写入，不能同时修改同一目录";
        } else {
            message = "工作区正被其他会话写入，不能同时修改同一目录";
        }
        return Optional.of(new WorkspaceConflict(WorkspaceConflict.CODE, occupantId, title, occupant.runId(),
            primary.toString(), gitRepo, occupant.operation(), message));
    }

    @Override
    public boolean enqueueWaitingForWorkspace(String sessionId, String text, List<Attachment> attachments,
        List<Integer> imagePositions, QueueRequirements requirements, String mode, String skill) {
        return enqueueWaitingForWorkspace(sessionId,
            new QueuedMessage(text, attachments, imagePositions, requirements, mode, skill));
    }

    @Override
    public boolean enqueueWaitingForWorkspace(String sessionId, QueuedMessage message) {
        if (message.content().isBlank() && message.attachments().isEmpty()) {
            return false;
        }
        String encoded = QueuedMessageCodec.encode(message.withContent(message.content().strip()));
        return sessionQueue.withQueue(sessionId, queue -> {
            if (registry.activeRun(sessionId).isPresent()) {
                return false;
            }
            if (registry.writeOccupier(sessionWorkspaces(sessionId), sessionId).isEmpty()) {
                return false;
            }
            queue.offer(encoded);
            sessionQueue.persist(sessionId, queue);
            workspaceWaiters.add(sessionId);
            // 双重检查：若入队瞬间对方刚好释放了锁，立刻拉起避免漏唤醒
            if (registry.writeOccupier(sessionWorkspaces(sessionId), sessionId).isEmpty()) {
                drainQueue(sessionId, queue);
                if (queue.isEmpty()) {
                    workspaceWaiters.remove(sessionId);
                }
            }
            return true;
        });
    }

    private Path sessionWorkspace(String sessionId) {
        return toolFactory.resolve(sessions.find(sessionId).map(Session::workspace).orElse(null));
    }

    private List<Path> sessionWorkspaces(String sessionId) {
        if (preparation != null) {
            return preparation.sessionWorkspaces(sessionId, extensions.worktrees());
        }
        return List.of(sessionWorkspace(sessionId));
    }

    private static boolean hasGitMetadata(Path dir) {
        if (dir == null) {
            return false;
        }
        Path current = dir.toAbsolutePath().normalize();
        while (current != null) {
            if (Files.exists(current.resolve(".git"))) {
                return true;
            }
            current = current.getParent();
        }
        return false;
    }

    private void wakeWaitingWorkspaceSessions(String finishedSessionId, List<Path> releasedWorkspaces) {
        if (workspaceWaiters.isEmpty()) {
            return;
        }
        for (String waiterId : List.copyOf(workspaceWaiters)) {
            if (waiterId.equals(finishedSessionId)) {
                continue;
            }
            List<Path> waiterWorkspaces = sessionWorkspaces(waiterId);
            if (releasedWorkspaces != null && !releasedWorkspaces.isEmpty()
                && !RunRegistry.pathsOverlap(releasedWorkspaces, waiterWorkspaces)) {
                continue;
            }
            sessionQueue.runWithQueue(waiterId, waiterQueue -> {
                if (waiterQueue.isEmpty()) {
                    workspaceWaiters.remove(waiterId);
                    return;
                }
                if (registry.activeRun(waiterId).isPresent() || sessionQueue.held(waiterId)) {
                    return;
                }
                try {
                    drainQueue(waiterId, waiterQueue);
                    if (waiterQueue.isEmpty()) {
                        workspaceWaiters.remove(waiterId);
                    }
                } catch (RuntimeException e) {
                    log.error("唤醒等待工作区的会话 {} 失败，队列已保留", waiterId, e);
                }
            });
        }
    }

    @Override
    public boolean lockWorkspace(String operationId, Path workspace) {
        if (commandTasks.hasRunningInWorkspace(workspace) || !registry.lockWorkspace(operationId, workspace)) {
            return false;
        }
        if (commandTasks.hasRunningInWorkspace(workspace)) {
            registry.unregister(operationId);
            return false;
        }
        return true;
    }

    @Override
    public Optional<String> workspaceOccupant(Path workspace) {
        List<CommandTaskManager.Task> commands = commandTasks.runningInWorkspace(workspace);
        if (!commands.isEmpty()) {
            String owners = commands.stream().map(task -> task.taskId() + "（会话 " + task.sessionId() + "）")
                .collect(Collectors.joining("、"));
            return Optional.of("后台命令 " + owners);
        }
        return registry.occupier(workspace).map(occupant -> "会话 " + occupant.sessionId() + " 的运行 " + occupant.runId());
    }

    @Override
    public void abandon(String runId) {
        registry.unregister(runId);
        wakeWaitingWorkspaceSessions(null, List.of());
    }

    @Override
    public boolean queueHeld(String sessionId) {
        return sessionQueue.held(sessionId);
    }

    @Override
    public boolean setQueueHeld(String sessionId, boolean held) {
        return sessionQueue.withQueue(sessionId, queue -> {
            boolean current = sessionQueue.held(sessionId);
            if (current == held) {
                return true;
            }
            sessionQueue.setHeld(sessionId, held);
            if (!held) {
                // 空闲且验收已满足时只启动队首一次；运行中则等它结束时由 drainQueue 接手
                drainQueueIfIdle(sessionId, queue, "恢复队列后启动队首失败，队列已保留：{}");
            }
            return true;
        });
    }

    /** 条件满足时在队列锁内尝试启动队首一次；不满足则静默等待常规交接。 */
    private void drainQueueIfIdle(String sessionId, Deque<String> queue, String failureLog) {
        if (registry.activeRun(sessionId).isPresent()) {
            return;
        }
        TaskControlService.TaskContract task = taskControls.load(sessionId);
        if (task == null || !TaskControlStatus.COMPLETED.is(task.status())) {
            return;
        }
        try {
            drainQueue(sessionId, queue);
        } catch (RuntimeException e) {
            log.error(failureLog, sessionId, e);
        }
    }

    @Override
    public String queueWaitingReason(String sessionId) {
        if (sessionQueue.held(sessionId)) {
            return "队列已暂停，恢复后才会开始下一条";
        }
        if (registry.activeRun(sessionId).isPresent()) {
            return "等待本轮结束";
        }
        Optional<WorkspaceConflict> conflict = workspaceWriteConflict(sessionId);
        if (conflict.isPresent() && !queued(sessionId).isEmpty()) {
            String owner = conflict.get().occupantSessionTitle();
            return owner.isBlank() ? "等待工作区空闲" : "等待工作区空闲（当前被「" + owner + "」占用）";
        }
        TaskControlService.TaskContract task = taskControls.load(sessionId);
        if (task == null || !TaskControlStatus.COMPLETED.is(task.status())) {
            return "等待验收";
        }
        return "";
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setServiceHarness(ServiceHarness serviceHarness) {
        this.serviceHarness = serviceHarness;
    }

    private ServiceHarness activeServiceHarness() {
        ServiceHarness injected = this.serviceHarness;
        return injected != null ? injected : preparation.serviceHarness();
    }

    private void stopManagedServicesForSession(String sessionId) {
        ServiceHarness harness = activeServiceHarness();
        if (harness == null) {
            return;
        }
        try {
            harness.stopBySession(sessionId);
        } catch (RuntimeException e) {
            log.warn("回收会话 {} 受管本地服务失败：{}", sessionId, e.getMessage());
        }
    }

    @Override
    public void forget(String sessionId) {
        stopManagedServicesForSession(sessionId);
        registry.forget(sessionId);
        sessionQueue.withLock(sessionId, () -> {
            sessionQueue.forget(sessionId);
            workspaceWaiters.remove(sessionId);
            try {
                sessionQueue.clearHold(sessionId);
            } catch (RuntimeException e) {
                log.warn("清理会话 {} 的队列暂停状态失败", sessionId, e);
            }
            try {
                sessionQueue.clear(sessionId);
                sessionQueue.clearSteering(sessionId);
            } catch (RuntimeException e) {
                log.warn("清理会话 {} 的排队消息失败（会话可能已被删除）", sessionId, e);
            }
        });
        autoContinuePolicy.forget(sessionId);
        deferredTools.forget(sessionId);
        preparation.resetNegotiationForSession(sessionId);
        extensions.releaseCoordinationQuietly(sessionId);
        snapshots.clearUndoPoint(sessionId);
        contextMaintenance.removePrefix(sessionId);
        lastRunWasPlanMode.remove(sessionId);
        sessionObservations.remove(sessionId);
        if (runStates != null) {
            try {
                runStates.forget(sessionId);
            } catch (RuntimeException e) {
                // 删除会话时的清理失败不应阻断删除本身，但要留一条告警方便定位泄漏。
                log.warn("清理会话 {} 的可恢复运行状态失败", sessionId, e);
            }
        }
    }

    /** 当前任务完整结束后，在队列锁内按严格 FIFO 顺序启动队首下一条；失败或暂停时不消费。 */
    private void drainQueue(String sessionId, Deque<String> queue) {
        // 手动暂停时保留队列；当前运行照常继续，恢复后再走同一条启动路径
        if (sessionQueue.held(sessionId) || queue.isEmpty()) {
            return;
        }
        QueuedMessage next = QueuedMessageCodec.decode(queue.peekFirst());
        String runId = claimRun(sessionId, next.mode()).orElse(null);
        if (runId == null) {
            if (workspaceWriteConflict(sessionId).isPresent()) {
                workspaceWaiters.add(sessionId);
            }
            return;
        }
        try {
            sessions.publish(sessionId, runId,
                new RunStarted(next.content(), next.attachments(), next.imagePositions()));
            TaskControlService.Requirements requirements =
                next.requirements() == null ? null : next.requirements().toRequirements();
            launch(sessionId, runId, next.content(), next.attachments(), next.imagePositions(), requirements,
                LaunchOptions.begin().skill(next.skill()).planMode("plan".equalsIgnoreCase(next.mode()))
                    .reasoningEffort(next.reasoningEffort()).modelProfileId(next.modelProfileId()).boost(next.boost()));
        } catch (RuntimeException e) {
            registry.unregister(runId);
            publish(sessionId, runId, new RunFailed(RunFailureCode.QUEUE_START_FAILED, "排队消息启动失败，消息已保留", false));
            throw e;
        }
        queue.pollFirst();
        sessionQueue.persist(sessionId, queue);
    }

    @Override
    public void requirementsUpdated(String sessionId) {
        sessionQueue.runWithQueue(sessionId, queue -> drainQueueIfIdle(sessionId, queue, "验收后的排队消息启动失败，队列已保留：{}"));
    }

    /** 执行自动续跑决策：普通续跑直接启动；网络重连先做有界冷却。 */
    private boolean continueAfterRun(String sessionId, String runId, String status, RunHandle handle,
        BudgetProgress before) {
        AutoContinuePolicy.Decision decision = autoContinuePolicy.decide(sessionId, runId, status,
            new AutoContinuePolicy.RunSignals(handle.cancelled.get(), handle.transientModelError), before);
        if (decision instanceof AutoContinuePolicy.Continue cont) {
            return startContinuationRun(sessionId, "run_" + UUID.randomUUID(), handle,
                new RunContinued(cont.attempt(), cont.cap(), cont.reason()), "自动续跑启动失败：", null);
        }
        if (decision instanceof AutoContinuePolicy.Reconnect reconnect) {
            if (!waitReconnectCooldown(handle)) {
                autoContinuePolicy.abandonReconnect(sessionId);
                return false;
            }
            return startContinuationRun(sessionId, "run_" + UUID.randomUUID(), handle,
                new RunContinued(reconnect.attempt(), reconnect.cap(), reconnect.reason()), "网络自动续跑启动失败：",
                () -> autoContinuePolicy.abandonReconnect(sessionId));
        }
        return false;
    }

    /**
     * 框架层意外异常（不是模型/网络问题）后的自动接手：首轮准备阶段可按原输入重放，
     * 其余阶段只要已有落盘记忆就续跑。调用点在会话槽位释放之后，需重新原子占位。
     */
    private boolean continueAfterInfrastructureFailure(String sessionId, String runId, String status, RunHandle handle,
        RecoveryOrigin origin) {
        boolean replayPreparingInput = origin.phase() == RunPhase.PREPARING && !origin.continuation()
            && origin.input() != null && !origin.input().isBlank();
        AutoContinuePolicy.Decision decision =
            autoContinuePolicy.decideAfterInfrastructureFailure(sessionId, runId, status, replayPreparingInput);
        if (!(decision instanceof AutoContinuePolicy.Reconnect reconnect)) {
            return false;
        }
        if (!waitCooldown(handle, infrastructureRecoveryDelayMs)) {
            autoContinuePolicy.abandonReconnect(sessionId);
            return false;
        }
        String nextRunId = claimRun(sessionId, handle.planMode ? "plan" : "act", handle.collaborative).orElse(null);
        if (nextRunId == null) {
            autoContinuePolicy.abandonReconnect(sessionId);
            return false;
        }
        RunContinued continuedEvent = new RunContinued(reconnect.attempt(), reconnect.cap(), reconnect.reason());
        if (replayPreparingInput) {
            return startPreparedReplayRun(sessionId, nextRunId, handle, origin, continuedEvent);
        }
        return startContinuationRun(sessionId, nextRunId, handle, continuedEvent, "意外异常后自动续跑启动失败：",
            () -> autoContinuePolicy.abandonReconnect(sessionId));
    }

    private boolean startPreparedReplayRun(String sessionId, String runId, RunHandle handle, RecoveryOrigin origin,
        RunContinued continuedEvent) {
        List<Attachment> safeAttachments = Copies.list(origin.attachments());
        List<Integer> safePositions = Copies.list(origin.imagePositions());
        TaskControlService.TaskContract previous = taskControls.load(sessionId);
        TaskControlService.Requirements requirements = previous == null ? null
            : new TaskControlService.Requirements(previous.constraints(), previous.acceptance(), previous.automation());
        LaunchOptions options =
            LaunchOptions.begin().skill(handle.skill).planMode(handle.planMode).collaborative(handle.collaborative)
                .reasoningEffort(handle.reasoningEffort).modelProfileId(handle.modelProfileId).boost(handle.boostMode);
        return startRecoveredRun(sessionId, runId,
            new RecoveredLaunch(new RunStarted(origin.input(), safeAttachments, safePositions), continuedEvent,
                origin.input(), safeAttachments, safePositions, requirements, options, "意外异常后自动重新接手启动失败：",
                () -> autoContinuePolicy.abandonReconnect(sessionId)));
    }

    private boolean startContinuationRun(String sessionId, String runId, RunHandle handle, RunContinued continuedEvent,
        String failurePrefix, Runnable onFailure) {
        return startRecoveredRun(sessionId, runId, new RecoveredLaunch(new RunStarted("（继续上一次未完成的任务）"), continuedEvent,
            null, List.of(), List.of(), null, LaunchOptions.continuation(handle), failurePrefix, onFailure));
    }

    private record RecoveredLaunch(RunStarted startedEvent, RunContinued continuedEvent, String input,
        List<Attachment> attachments, List<Integer> imagePositions, TaskControlService.Requirements requirements,
        LaunchOptions options, String failurePrefix, Runnable onFailure) {
    }

    private boolean startRecoveredRun(String sessionId, String runId, RecoveredLaunch spec) {
        try {
            publish(sessionId, runId, spec.startedEvent());
            publish(sessionId, runId, spec.continuedEvent());
            launch(sessionId, runId, spec.input(), spec.attachments(), spec.imagePositions(), spec.requirements(),
                spec.options());
            return true;
        } catch (RuntimeException e) {
            if (spec.onFailure() != null) {
                spec.onFailure().run();
            }
            taskControls.status(sessionId, TaskControlStatus.FAILED);
            String detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            publish(sessionId, runId,
                new RunFailed(RunFailureCode.INTERNAL_ERROR, spec.failurePrefix() + detail, true));
            registry.unregister(runId);
            if (runStates != null) {
                runStates.finish(sessionId, runId, TaskControlStatus.FAILED.name());
            }
            return false;
        }
    }

    private boolean waitReconnectCooldown(RunHandle handle) {
        return waitCooldown(handle, networkReconnectDelayMs);
    }

    private boolean waitCooldown(RunHandle handle, long delayMs) {
        long remaining = delayMs;
        while (remaining > 0L) {
            if (handle.cancelled.get()) {
                return false;
            }
            long slice = Math.min(200L, remaining);
            try {
                Thread.sleep(slice);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            remaining -= slice;
        }
        return !handle.cancelled.get();
    }

    @Override
    public java.util.Optional<String> activeRun(String sessionId) {
        return registry.activeRun(sessionId);
    }

    /** 重新生成：先丢掉上一轮对话（含最后一条用户消息），再用同样的输入重跑，避免历史重复。 */
    @Override
    public void regenerate(String sessionId, String runId, String input) {
        regenerate(sessionId, runId, input, null);
    }

    @Override
    public void regenerate(String sessionId, String runId, String input, String targetRunId) {
        regenerate(sessionId, runId, input, targetRunId, List.of(), List.of());
    }

    @Override
    public void regenerate(String sessionId, String runId, String input, String targetRunId,
        List<Attachment> attachments, List<Integer> imagePositions) {
        List<Attachment> safeAttachments = Copies.list(attachments);
        List<Integer> safePositions = Copies.list(imagePositions);
        TaskControlService.TaskContract task = taskControls.load(sessionId);
        String originalInput = task == null ? input : task.originalGoal();
        RunSnapshotService.ConversationCheckpoint checkpoint =
            targetRunId == null || targetRunId.isBlank() ? null : snapshots.conversation(targetRunId);
        if (checkpoint != null) {
            conversations.save(sessionId, checkpoint.messages());
            plans.save(sessionId, checkpoint.plan());
            boolean planMode = "plan".equalsIgnoreCase(checkpoint.mode());
            LaunchOptions options = LaunchOptions.begin().skill(checkpoint.skill()).planMode(planMode);
            launch(sessionId, runId, originalInput, safeAttachments, safePositions, null,
                task != null ? options.regeneration() : options);
            return;
        }
        List<Message> history = conversations.load(sessionId);
        int lastUser = -1;
        for (int i = history.size() - 1; i >= 0; i--) {
            if ("user".equals(history.get(i).role()) && originalInput.equals(history.get(i).content())) {
                lastUser = i;
                break;
            }
        }
        if (lastUser >= 0) {
            conversations.save(sessionId, history.subList(0, lastUser));
        }
        launch(sessionId, runId, originalInput, safeAttachments, safePositions, null,
            task != null ? LaunchOptions.begin().regeneration() : LaunchOptions.begin());
    }

    @Override
    public boolean cancel(String runId) {
        RunHandle handle = runs.get(runId);
        if (handle == null) {
            return false;
        }
        boolean firstCancel;
        Thread worker;
        synchronized (handle) {
            handle.accepting = false;
            firstCancel = !handle.cancelled.getAndSet(true);
            worker = handle.workerThread;
        }
        if (worker != null) {
            worker.interrupt();
            BoundedHttp.abortThread(worker);
            WireClient.abortThread(worker);
        }
        releaseWaiters(handle, "运行已取消");
        if (firstCancel) {
            log.info("Run {} cancel requested", runId);
        } else {
            log.debug("Run {} duplicate cancel requested", runId);
        }
        return true;
    }

    private PreparedRunContext prepareExecutionContext(String sessionId, String runId, String input,
        boolean hasCurrentAttachments, RunHandle handle, boolean continuation) {
        List<Message> history = conversations.load(sessionId);
        TaskControlService.TaskContract executionTask = taskControls.load(sessionId);
        boolean unattended = executionTask != null && executionTask.automation() != null;
        String rawInput = unattended && executionTask != null ? executionTask.originalGoal() : input;
        boolean reviewActive = ReviewMode.parse(rawInput).active();
        boolean effectivePlanMode = (handle.planMode || PlanSlashMode.parse(rawInput).active()) && !reviewActive;
        ModelClient effectiveClient =
            resolveEffectiveModelClient(handle.modelProfileId, effectivePlanMode, reviewActive);
        Set<com.pilot.core.model.NativeCapability> nativeCapabilities = effectiveClient.nativeCapabilities();
        AtomicReference<AgentLoop> activeLoopRef = new AtomicReference<>();
        AtomicReference<Path> resolvedWorkspaceRef = new AtomicReference<>();
        AtomicReference<PathValidator> workspaceValidatorRef = new AtomicReference<>();
        AtomicReference<List<PlanItem>> previousPlanRef = new AtomicReference<>(plans.load(sessionId));
        PlanSink planSink = (items, explanation) -> {
            List<PlanItem> beforePlan = previousPlanRef.getAndSet(items);
            plans.save(sessionId, items);
            publish(sessionId, runId, new PlanUpdated(items.stream().map(
                item -> new PlanUpdated.PlanItemPayload(item.step(), item.status(), item.note(), item.verification()))
                .toList(), explanation));
            preparation.refreshPlanPhaseHint(activeLoopRef.get(), resolvedWorkspaceRef.get(),
                workspaceValidatorRef.get(), beforePlan, items);
        };
        AgentRunPreparation.PreparationInput preparationInput = new AgentRunPreparation.PreparationInput(sessionId,
            runId, input, handle.skill, continuation, history, unattended,
            executionTask == null ? null : executionTask.originalGoal(),
            executionTask != null && executionTask.automation() != null && executionTask.automation().fullAccess(),
            nativeCapabilities, deferredTools.snapshot(sessionId), hasCurrentAttachments, effectiveClient.profile());
        AgentRunPreparation.PreparedRun prepared = preparation.prepare(preparationInput, planSink, tools -> {
            if (unattended && !effectivePlanMode) {
                extensions.registerWakeTool(sessionId, tools);
            }
        }, handle.planMode, handle.boostMode);
        resolvedWorkspaceRef.set(prepared.resolvedWorkspace());
        workspaceValidatorRef.set(prepared.workspaceValidator());
        Path resolvedWorkspace = toolFactory.resolve(prepared.workspace());
        boolean unattendedFullAccess = unattended && executionTask.automation().fullAccess();
        PermissionGate sessionGate = preparation.sessionPermissionGate(sessionId, prepared.planMode(),
            unattendedFullAccess, permissionGate, resolvedWorkspace);
        List<Message> activatedHistory = continuation ? history
            : preparation.activateSkill(repositoryContext.withRepositoryBrief(history, prepared.workspace(), sessionId),
                prepared.workspace(), handle.skill);
        AtomicReference<PreFlightLocator.Result> preflight = new AtomicReference<>();
        String recalledMemory = (!continuation && !prepared.review().active())
            ? preparation.recallMemoryForTurn(resolvedWorkspace, input) : "";
        Consumer<AgentLoop> configurePreflight =
            loop -> preflight.set(preparation.configurePreflight(loop, prepared, input, continuation, recalledMemory));
        Consumer<AgentLoop.Result> logPreflightTelemetry = result -> preparation.logPreflightTelemetry(runId,
            preflight.get(), activeLoopRef.get().observedPathsSnapshot(), result.changedFiles());
        RunUsageAccumulator runUsage = new RunUsageAccumulator();
        AtomicReference<RunCompleted> lastCompleted = new AtomicReference<>();
        Consumer<SessionEvent> sink =
            runEventSink(sessionId, runId, handle, planSink, runUsage, lastCompleted, activeLoopRef);
        return new PreparedRunContext(history, executionTask, unattended, planSink, prepared, sessionGate,
            preparation.readGuardOf(prepared.tools()), activeLoopRef, configurePreflight, activatedHistory,
            logPreflightTelemetry, preparation.taskContextSource(sessionId), runUsage, lastCompleted, sink);
    }

    /** 在装配工具集与提示词之前先解析本轮实际生效的模型客户端，确保单轮模型预设与双模型执行端覆盖对工具路由生效。 */
    private ModelClient resolveEffectiveModelClient(String modelProfileOverride, boolean planMode,
        boolean reviewActive) {
        if (!(modelClient instanceof com.pilot.server.model.ModelClientProvider provider)) {
            return modelClient;
        }
        if (modelProfileOverride != null && !modelProfileOverride.isBlank()) {
            return provider.clientFor(modelProfileOverride);
        }
        if (modelSettings != null) {
            ModelSettings.Snapshot snap = modelSettings.snapshot();
            if (planMode && !snap.planningModel().isBlank()) {
                return provider.clientFor(snap.planningModel());
            }
            if (!reviewActive && !planMode && snap.hasDualModelRouting()) {
                return provider.clientFor(snap.effectiveExecutionModel());
            }
        }
        return modelClient;
    }

    private ExecutionRunContext configureExecutionContext(String sessionId, String runId, PreparedRunContext runContext,
        RunHandle handle) {
        java.util.function.BooleanSupplier cancelled = handle.cancelled::get;
        var prepared = runContext.prepared();
        boolean unattended = runContext.unattended();
        TaskControlService.TaskContract executionTask = runContext.executionTask();
        String workspace = prepared.workspace();
        boolean reviewActive = prepared.review().active();
        RunUsageAccumulator runUsage = runContext.runUsage();
        AtomicReference<RunCompleted> lastCompleted = runContext.lastCompleted();
        Consumer<SessionEvent> sink = runContext.sink();
        BudgetSettings.Snapshot caps =
            budgetSettings == null ? BudgetSettings.Snapshot.DISABLED : budgetSettings.snapshot();
        double todayPriorUsd =
            usageService == null || caps.dailyCostCapUsd() <= 0.0 ? 0.0 : usageService.todayUsdCost();
        handle.budgetCaps = caps;
        handle.todayPriorUsd = todayPriorUsd;
        Consumer<RequestReport> reports = report -> {
            if (isWarmCacheReport(report)) {
                markPrefixWarm(sessionId);
            }
            synchronized (runUsage) {
                publish(sessionId, runId, new ModelRequestCompleted(report));
                RunUsageUpdated updated = runUsage.request(report);
                if (runUsage.shouldPublish(updated)) {
                    publish(sessionId, runId, updated);
                }
                enforceBudgetCap(runId, handle, runUsage, caps, todayPriorUsd);
            }
        };
        ModelClient measuredMain = preparation.meteredMainClient(prepared, modelClient, sessionId, runId, reports,
            new AgentRunPreparation.MainModelRouting(modelSettings, handle.modelProfileId,
                phaseEvent -> publish(sessionId, runId, phaseEvent)));
        if (prepared.boostMode()
            && prepared.tools().find(com.pilot.core.message.ToolNames.RECORD_HYPOTHESIS).isEmpty()) {
            prepared.tools()
                .registerTail(new com.pilot.core.tool.agent.RecordHypothesisTool(
                    entry -> sink.accept(new com.pilot.core.event.HypothesisUpdated(entry.hypothesisId(), entry.title(),
                        entry.status(), entry.falsificationCriteria(), entry.evidence(), entry.round(),
                        entry.evidenceCallId(), entry.evidenceVersion(), entry.reason())),
                    prepared.workspaceValidator()::resolve, runContext.readGuard()));
        }
        ModelClient runChildBase = modelClient instanceof com.pilot.server.model.ModelClientProvider provider
            ? provider.forRun() : modelClient;
        var nativePolicy = preparation.nativeToolPolicy(prepared.workspace());
        ModelClient measuredChild =
            new MeteredModelClient(runChildBase, sessionId + ":subagent", "subagent", List.of(), reports)
                .withRunContext(sessionId, runId).withNativeToolPolicy(nativePolicy);
        // 子代理切换模型时也走同一记账边界，不再返回裸客户端
        java.util.function.Function<String, ModelClient> routedChild =
            AgentRunPreparation.meteredChildRoute(modelClient, sessionId, runId, reports, nativePolicy);
        AgentLoop.Config config = preparation.loopConfig(prepared, sessionId);
        Path goalWorkspace = toolFactory.resolve(workspace);
        GoalExecutionPolicy goalPolicy =
            (unattended || prepared.goalMode().active() || (!reviewActive && properties.goalModeEnabledValue()))
                ? new GoalExecutionPolicy(measuredMain, objectMapper, taskControls, sessionId, goalWorkspace, cancelled,
                    properties.maxSteps(), properties.directMaxRequests(), properties.directMaxInputTokens(),
                    properties.directMaxOutputTokens(), properties.directMaxActiveMillis(),
                    properties.goalMaxInputTokens(), properties.goalMaxOutputTokens(), properties.goalMaxActiveMillis())
                    .withRestoredPaths(snapshots::restoredPaths).withExplicitGoal(prepared.goalMode())
                    .withGreenCheckpoints(
                        (version, passedChecks) -> snapshots == null ? Optional.empty()
                            : snapshots.captureCheckpoint(goalWorkspace),
                        checkpoint -> snapshots != null && checkpoint != null && !checkpoint.snapshotHandle().isEmpty()
                            && snapshots.restoreCheckpoint(goalWorkspace, checkpoint.snapshotHandle()))
                : null;
        ModelClient executionClient = goalPolicy == null ? measuredMain : goalPolicy.budgetedClient();
        SpawnAgentTool.UsageSink childUsage = childUsageSink(goalPolicy, runUsage, sessionId, runId);
        var profiles = preparation.profilesFor(workspace);
        ApprovalBroker sessionApprovals = wrapWithGuardian(sessionId, ApprovalBroker.forSession(approvals, sessionId),
            prepared.tools(), runContext::activatedHistory, sink);
        preparation.configureExecutionTools(new AgentRunPreparation.ExecutionToolsContext(prepared, goalPolicy,
            sessionId, runId, workspace, unattended, executionTask, measuredChild, routedChild,
            runContext.sessionGate(), config, cancelled, childUsage, profiles, sink, sessionApprovals, conversations,
            modelSettings, extensions.worktrees(), this::enqueueObservation,
            () -> handle.writesAllowed.get().getAsBoolean(), runContext.activeLoopRef()::get));
        if (!reviewActive) {
            recordPrefixSnapshot(sessionId, prepared);
        }
        return new ExecutionRunContext(runContext, runUsage, lastCompleted, sink, measuredMain, config, goalPolicy,
            executionClient);
    }

    private String execute(String sessionId, String runId, String input, List<Attachment> attachments,
        List<Integer> imagePositions, RunHandle handle, boolean continuation, ExecutionRunContext execution) {
        PreparedRunContext runContext = execution.prepared();
        RunUsageAccumulator runUsage = execution.runUsage();
        AtomicReference<RunCompleted> lastCompleted = execution.lastCompleted();
        Consumer<SessionEvent> sink = execution.sink();
        ModelClient measuredMain = execution.measuredMain();
        AgentLoop.Config config = execution.config();
        GoalExecutionPolicy goalPolicy = execution.goalPolicy();
        ModelClient executionClient = execution.executionClient();
        List<Message> history = runContext.history();
        var prepared = runContext.prepared();
        AtomicReference<AgentLoop> activeLoopRef = runContext.activeLoopRef();
        String workspace = prepared.workspace();
        Path resolvedWorkspace = prepared.resolvedWorkspace();
        ReviewMode review = prepared.review();
        ToolRegistry tools = prepared.tools();
        Consumer<List<Message>> checkpoint = messages -> {
            conversations.save(sessionId, messages);
            if (!review.active() && runStates != null) {
                runStates.updateDeferredTools(runId, tools.enabledDeferredTools());
            }
        };
        PermissionGate sessionGate = runContext.sessionGate();
        List<Path> extraRoots =
            prepared.workspaceValidator() == null || prepared.workspaceValidator().roots().size() <= 1 ? List.of()
                : prepared.workspaceValidator().roots().subList(1, prepared.workspaceValidator().roots().size());
        // 与会话数据库、快照保持一致，统一落在数据目录（默认项目下的 .pilot）
        JsonlTraceRecorder traceRecorder =
            new JsonlTraceRecorder(dataDir.file("traces", sessionId + ".jsonl"), objectMapper, sessionId, runId);
        ApprovalBroker sessionApprovals = wrapWithGuardian(sessionId, ApprovalBroker.forSession(approvals, sessionId),
            tools, runContext::activatedHistory, sink);
        AgentLoop loop = new AgentLoop(executionClient, tools, sessionGate, sessionApprovals, config,
            () -> handle.cancelled.get() || runStates != null && runStates.leaseLost(runId), () -> null, traceRecorder)
            .withReadOnlySession(prepared.planMode() || review.active()
                || preparation.effectivePermissionMode(sessionId) == PermissionMode.READ_ONLY)
            .withBoostMode(prepared.boostMode()).withSelfReview(properties.selfReviewEnabledValue())
            .withPendingMessages(() -> pollSteering(sessionId))
            .withObservationMessages(() -> pollObservation(sessionId))
            .withBlockAssembler(new com.pilot.core.block.assembly.AssistantBlockAssembler(runId))
            .withTaskContext(runContext.taskContextSource())
            .withCompactionStateOverlay(() -> compactionStateCollector.collect(sessionId, runId))
            .withCompletionClaim(() -> claimCompletion(sessionId, handle)).withRestoredPaths(snapshots::restoredPaths)
            .withQualityWorkspace(resolvedWorkspace)
            .withQualityTexts(snapshots::originalText, path -> WorkspaceTexts.read(resolvedWorkspace, path))
            .withLintGate(effectiveLintGate()).withScopedRules(paths -> {
                String scoped = com.pilot.server.agent.ProjectRuleLoader.scoped(resolvedWorkspace, paths,
                    com.pilot.core.prompt.PromptLibrary.standard());
                String peer = preparation.peerCoordinationBrief(sessionId);
                if (peer.isEmpty()) {
                    return scoped;
                }
                return scoped.isEmpty() ? peer : scoped + "\n\n" + peer;
            })
            .withIndependentCodeReviewer(review.active() || !properties.independentReviewEnabledValue() ? null
                : buildIndependentCodeReviewer(executionClient, resolvedWorkspace, handle, sessionId, runId,
                    report -> publish(sessionId, runId, new ModelRequestCompleted(report))))
            .withAdversarialReviewer(
                review.active() || (!properties.adversarialReviewEnabledValue() && !prepared.boostMode()) ? null
                    : new com.pilot.core.quality.AdversarialReasoningReviewer(executionClient, handle.cancelled::get))
            // 编辑后自动格式化/lint 之类交给 .pilot/settings.json，不再占用模型注意力
            .withHooks(hooksLoader.apply(toolFactory.resolve(workspace)))
            .withHookExecution(hookExecutionOverride != null ? hookExecutionOverride : toolFactory.executionSelection())
            .withHookTrustStore(resolveHookTrustStore())
            // 重启接管与分段续跑共用同一 journalGroupId，重复的写文件调用不重复落盘
            .withToolJournal(handle.journalGroupId,
                journals == null ? com.pilot.core.tool.runtime.ToolCallJournal.none()
                    : journals.forWorkspace(sessionId, prepared.workspaceValidator() == null
                        ? toolFactory.resolve(workspace) : prepared.workspaceValidator().root(), extraRoots));

        com.pilot.core.tool.runtime.ReadGuard readGuard = runContext.readGuard();
        if (retryBudgetSettings != null) {
            loop.withRetryBudget(new com.pilot.core.loop.RetryBudget(retryBudgetSettings));
        }
        if (readGuard != null) {
            loop.withContextShrinkListener(readGuard::invalidateDeliveredViews);
            if (continuation) {
                preparation.warmReadGuardFromHistory(readGuard, prepared.workspaceValidator(), history,
                    handle.previousCheckpointAt);
            }
        }
        runContext.configurePreflight().accept(loop);
        activeLoopRef.set(loop);

        com.pilot.core.model.PhaseRoutingModelClient phaseRouter =
            com.pilot.core.model.PhaseRoutingModelClient.unwrap(measuredMain);
        if (phaseRouter != null) {
            loop.withPhaseRouter(phaseRouter);
        }
        if (goalPolicy != null) {
            loop.withExecutionPolicy(goalPolicy);
        }
        loop.withParallelWorkerScope(() -> snapshots.attachToRun(runId));
        wireWorkflow(sessionId, runId, input, handle, execution, sessionApprovals, loop);
        loop.withWorktreeSubagentSupported(isWorktreeSubagentSupported(tools, resolvedWorkspace));
        if (!review.active()) {
            // 在 withToolJournal（注册 read_tool_output）与 wireWorkflow 之后刷新前缀工具快照，
            // 即使关闭工作流开关也确保压缩请求与主循环 tools 前缀逐字节对齐。
            recordPrefixSnapshot(sessionId, prepared);
        }
        RunArtifactValidationTracker artifactTracker =
            validations == null ? null : new RunArtifactValidationTracker(sessionId, runId, resolvedWorkspace,
                validations, snapshots, commandTasks);
        if (artifactTracker != null) {
            loop.withOutcomeListener(artifactTracker::onToolOutcome);
        }
        snapshots.bind(runId, toolFactory.resolve(workspace), extraRoots);
        AutoCloseable commandCompletionHook = attachCommandCompletionObserver(sessionId);
        try {
            // 工作区变了就在本步输入前补一份仓库快照（见 withRepositoryBrief），没变不重复注入；
            // 用户点名了技能时，指引作为独立 user 消息在用户输入之前注入（见 withSkillActivation）
            TaskControlService.TaskContract activeTask = taskControls.load(sessionId);
            String completionGoal = activeTask == null ? null : activeTask.originalGoal();
            String modelInput = (!continuation && contextMentions != null)
                ? contextMentions.resolve(sessionId, resolvedWorkspace, prepared.workspaceValidator(), input) : input;
            // 任务前持久记忆召回已改走 initialPhaseHint（RuntimePromptAssembler 瞬态尾部注入），不再拼接到持久用户消息，杜绝自激回声。
            if (handle.budgetCaps != null && handle.budgetCaps.dailyCostCapUsd() > 0.0
                && handle.todayPriorUsd >= handle.budgetCaps.dailyCostCapUsd()) {
                handle.budgetExceededReason =
                    String.format(java.util.Locale.ROOT, "今日累计费用 $%.4f 已达到每日上限 $%.4f，本次运行未发起模型请求。",
                        handle.todayPriorUsd, handle.budgetCaps.dailyCostCapUsd());
                sink.accept(new RunFailed(RunFailureCode.BUDGET_LIMITED, handle.budgetExceededReason, true));
                return TaskControlStatus.BUDGET_LIMITED.name();
            }
            int turnHistoryStart = runContext.activatedHistory().size();
            String effectiveEffort =
                handle.reasoningEffort != null ? handle.reasoningEffort : (prepared.boostMode() ? "high" : null);
            String finalModelInput = modelInput;
            AgentLoop.Result result = com.pilot.core.model.diagnostics.ModelRequestScope.withReasoningEffort(
                effectiveEffort,
                () -> continuation ? loop.resume(history, sink, checkpoint, completionGoal) : loop.run(finalModelInput,
                    attachments, imagePositions, runContext.activatedHistory(), sink, checkpoint));
            if (handle.cancelled.get()) {
                // 清理线程中断位，避免后续落库对话/快照与发布终态事件因中断异常中断。
                Thread.interrupted();
            }
            conversations.save(sessionId, result.conversation());
            runContext.logPreflightTelemetry().accept(result);
            log.info("Agent run {} completed: failureCode={}, messages={}, workspace={}", runId, result.failureCode(),
                result.conversation().size(), workspace == null ? properties.workspace() : workspace);
            // 失败/部分交付也要把已经跑过的检查记进证据账本；不能因为收尾是 TASK_INCOMPLETE
            // 就让用户看到「还没有任何校验证据」。只有取消/启动失败这类没有产物的终态跳过。
            if (!WireEnum.in(result.failureCode(), RunFailureCode.CANCELLED, RunFailureCode.START_FAILED)) {
                RunCompleted completed = lastCompleted.get();
                List<String> checks = completed == null ? result.checks() : completed.checks();
                validationRecorder.record(sessionId, runId, workspace, checks, result.failureCode() == null,
                    artifactTracker);
                if (result.failureCode() == null && !review.active() && !prepared.planMode()
                    && !result.changedFiles().isEmpty() && walkthroughs != null) {
                    try {
                        walkthroughs.autoPublishIfChanged(sessionId, runId);
                    } catch (RuntimeException e) {
                        log.debug("自动生成走查文档跳过：{}", e.getMessage());
                    }
                }
                if (result.failureCode() == null && !review.active() && !prepared.planMode()
                    && preparation.effectivePermissionMode(sessionId) != PermissionMode.READ_ONLY
                    && memoryDistiller != null) {
                    try {
                        String effectiveGoal =
                            (completionGoal != null && !completionGoal.isBlank()) ? completionGoal : input;
                        List<Message> conv = result.conversation();
                        int from = Math.min(turnHistoryStart, conv.size());
                        List<Message> turnSlice = from < conv.size() ? conv.subList(from, conv.size()) : conv;
                        memoryDistiller.distill(resolvedWorkspace, sessionId, effectiveGoal, turnSlice,
                            result.changedFiles(), checks);
                    } catch (RuntimeException e) {
                        log.debug("自动提炼持久记忆跳过：{}", e.getMessage());
                    }
                }
            }
            if (result.failureCode() == null) {
                TaskControlService.TaskContract task = taskControls.load(sessionId);
                return task == null ? TaskControlStatus.COMPLETED.name() : task.status();
            }
            if (handle.budgetExceededReason != null) {
                return TaskControlStatus.BUDGET_LIMITED.name();
            }
            if (handle.paused) {
                return TaskControlStatus.PAUSED.name();
            }
            // 部分交付不是失败：任务状态由 RunEnded 的 outcome 落到 AWAITING_REVIEW，
            // 外层只需要把这个码原样带回，让 runOnWorker 映射成可恢复的 run 状态。
            if (RunFailureCode.TASK_INCOMPLETE.is(result.failureCode())) {
                return result.failureCode();
            }
            // 步数触顶要单独返回，外层才会按未完成计划自动接下一轮。
            // 以前一律收成 FAILED，自动继续的判断永远进不去。
            if (preservedAsTaskStatus(result.failureCode())) {
                return result.failureCode();
            }
            if (WireEnum.in(result.failureCode(), RunFailureCode.CANCELLED, RunFailureCode.MAX_STEPS)) {
                return result.failureCode();
            }
            return TaskControlStatus.FAILED.name();
        } catch (RuntimeException e) {
            log.error("Agent run {} failed unexpectedly", runId, e);
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            taskControls.status(sessionId, TaskControlStatus.FAILED);
            finishSnapshots(runId);
            RunFailed failed = new RunFailed(RunFailureCode.INTERNAL_ERROR, "执行失败：" + reason, true);
            publish(sessionId, runId, failed);
            fireNotificationHook(sessionId, runId, loop, failed);
            return TaskControlStatus.FAILED.name();
        } finally {
            closeQuietly(commandCompletionHook);
            try {
                if (!review.active()) {
                    List<String> enabledDeferred = tools.enabledDeferredTools();
                    deferredTools.remember(sessionId, enabledDeferred);
                    if (runStates != null) {
                        runStates.updateDeferredTools(runId, enabledDeferred);
                    }
                    refreshPrefixTools(sessionId, tools.definitions());
                }
            } finally {
                try {
                    finishSnapshots(runId);
                } finally {
                    snapshots.clear();
                }
            }
        }
    }

    private void wireWorkflow(String sessionId, String runId, String input, RunHandle handle,
        ExecutionRunContext execution, ApprovalBroker sessionApprovals, AgentLoop loop) {
        if (workflowSettings == null || !workflowSettings.enabled()) {
            return;
        }
        PreparedRunContext runContext = execution.prepared();
        var prepared = runContext.prepared();
        if (prepared.review().active()) {
            return;
        }
        TaskControlService.TaskContract activeTask = taskControls.load(sessionId);
        String goal = activeTask != null && activeTask.originalGoal() != null && !activeTask.originalGoal().isBlank()
            ? activeTask.originalGoal() : input;
        com.pilot.core.flow.WorkflowGuard.PlanApprovalHandler approvalHandler =
            buildPlanApprovalHandler(sessionId, handle, execution, sessionApprovals);
        java.util.function.BiConsumer<String, String> planPublisher =
            (kind, markdown) -> preparation.publishInlinePlanArtifact(sessionId, runId, "实施计划", markdown);
        com.pilot.core.flow.WorkflowGuard guard =
            resolveWorkflowGuard(sessionId, goal, handle, runContext, approvalHandler, planPublisher)
                .withAllowBrowserAgent(prepared.browserMode())
                .withFastTrackSimpleEdit(workflowSettings::fastTrackSimpleEdit);
        handle.writesAllowed.set(guard::allowsWrites);
        preparation.registerWorkflowTools(prepared.tools(), guard, runContext.planSink(), () -> plans.load(sessionId));
        refreshPrefixTools(sessionId, prepared.tools().definitions());
        com.pilot.core.model.PhaseRoutingModelClient phaseRouter =
            com.pilot.core.model.PhaseRoutingModelClient.unwrap(execution.measuredMain());
        if (guard.phase() == com.pilot.core.flow.WorkflowGuard.Phase.IMPLEMENTING && !guard.isDirectExecution()
            && phaseRouter != null) {
            phaseRouter.switchToExecution("已获批或续跑进入实施阶段，切换至执行模型");
        }
        if (execution.goalPolicy() != null) {
            execution.goalPolicy().withAllowEditNudge(guard::allowsInvestigationEditNudge);
        }
        // 验证由模型通过普通工具发起并留下证据；运行时不替模型执行隐藏测试命令或否决交付。
        loop.withWorkflowGuard(guard);
    }

    private com.pilot.core.flow.WorkflowGuard.PlanApprovalHandler buildPlanApprovalHandler(String sessionId,
        RunHandle handle, ExecutionRunContext execution, ApprovalBroker sessionApprovals) {
        return (summary, planMarkdown, items) -> {
            String activeCallId = com.pilot.core.tool.ToolCallScope.callId();
            String callId =
                activeCallId != null && !activeCallId.isBlank() ? activeCallId : "plan_" + java.util.UUID.randomUUID();
            String label = summary == null || summary.isBlank() ? "编码前实施计划确认" : summary;
            Map<String, Object> args = Map.of("kind", "implementation_plan", "planMarkdown", planMarkdown);
            java.util.concurrent.CompletableFuture<Boolean> pending = sessionApprovals.register(sessionId, callId,
                com.pilot.core.message.ToolNames.REQUEST_PLAN_APPROVAL, label, args);
            execution.sink().accept(
                new ApprovalRequired(callId, com.pilot.core.message.ToolNames.REQUEST_PLAN_APPROVAL, label, args));
            boolean approved;
            try {
                approved = Boolean.TRUE.equals(pending.join());
            } catch (java.util.concurrent.CompletionException e) {
                approved = false;
            }
            String reason = sessionApprovals.takeRejectionReason(callId);
            execution.sink()
                .accept(new ApprovalResolved(callId,
                    approved ? com.pilot.core.event.ApprovalDecision.APPROVED
                        : com.pilot.core.event.ApprovalDecision.DENIED,
                    reason == null || reason.isBlank() ? null : reason));
            if (approved) {
                return com.pilot.core.flow.WorkflowGuard.PlanApprovalDecision.approve();
            }
            if (handle.cancelled.get()) {
                return com.pilot.core.flow.WorkflowGuard.PlanApprovalDecision.cancelled("运行已取消，计划审批中止且未修改文件。");
            }
            return com.pilot.core.flow.WorkflowGuard.PlanApprovalDecision.reject(reason);
        };
    }

    private com.pilot.core.flow.WorkflowGuard resolveWorkflowGuard(String sessionId, String goal, RunHandle handle,
        PreparedRunContext runContext, com.pilot.core.flow.WorkflowGuard.PlanApprovalHandler approvalHandler,
        java.util.function.BiConsumer<String, String> planPublisher) {
        var prepared = runContext.prepared();
        Path resolvedWorkspace = prepared.resolvedWorkspace();
        if (prepared.planMode()) {
            return com.pilot.core.flow.WorkflowGuard.startAt(com.pilot.core.flow.WorkflowGuard.Phase.PLAN_ONLY,
                com.pilot.core.flow.WorkflowGuard.RequestCategory.COMPLEX_CODING, resolvedWorkspace, sessionId, goal,
                approvalHandler, planPublisher);
        }
        if (preparation.effectivePermissionMode(sessionId) == PermissionMode.READ_ONLY
            && !(runContext.unattended() && runContext.executionTask().automation().fullAccess())) {
            return com.pilot.core.flow.WorkflowGuard.startAt(com.pilot.core.flow.WorkflowGuard.Phase.READ_ONLY_ANSWER,
                com.pilot.core.flow.WorkflowGuard.RequestCategory.RESEARCH, resolvedWorkspace, sessionId, goal,
                approvalHandler, planPublisher);
        }
        if (com.pilot.core.flow.GoalIntent.isExplicitReadOnly(goal)) {
            return com.pilot.core.flow.WorkflowGuard.startAt(com.pilot.core.flow.WorkflowGuard.Phase.READ_ONLY_ANSWER,
                com.pilot.core.flow.WorkflowGuard.RequestCategory.RESEARCH, resolvedWorkspace, sessionId, goal,
                approvalHandler, planPublisher);
        }
        boolean strictPlan = workflowSettings.planApprovalBeforeEdit()
            || com.pilot.core.flow.WorkflowGuard.requiresExplicitPlanApproval(goal);
        if (handle.continuation) {
            return com.pilot.core.flow.WorkflowGuard.restoreForContinuation(resolvedWorkspace, sessionId, goal,
                approvalHandler, planPublisher, strictPlan);
        }
        if (runContext.unattended() || handle.planApprovedFromPriorTurn) {
            return com.pilot.core.flow.WorkflowGuard.startAt(com.pilot.core.flow.WorkflowGuard.Phase.IMPLEMENTING,
                com.pilot.core.flow.WorkflowGuard.RequestCategory.COMPLEX_CODING, resolvedWorkspace, sessionId, goal,
                approvalHandler, planPublisher);
        }
        if (!strictPlan) {
            return com.pilot.core.flow.WorkflowGuard.directExecution(resolvedWorkspace, sessionId, goal,
                approvalHandler, planPublisher);
        }
        var guard = com.pilot.core.flow.WorkflowGuard.enforce(resolvedWorkspace, sessionId, goal, approvalHandler,
            planPublisher);
        var task = runContext.executionTask();
        if (task != null && task.constraints().isEmpty() && task.corrections().isEmpty() && task.acceptance().isEmpty()
            && !prepared.browserMode() && !prepared.teamworkMode() && !prepared.swarmMode()) {
            guard.withSingleFileEdits(() -> {
                PermissionMode mode = preparation.effectivePermissionMode(sessionId);
                return mode == PermissionMode.AUTO || mode == PermissionMode.AUTO_EDIT;
            });
        }
        return guard;
    }

    private AutoCloseable attachCommandCompletionObserver(String sessionId) {
        if (commandTasks == null) {
            return () -> {
            };
        }
        return commandTasks.addCompletionListener(event -> {
            if (event.task().background() && sessionId.equals(event.task().sessionId())) {
                enqueueObservation(sessionId, formatBackgroundCommandCompletion(event));
            }
        });
    }

    private static String formatBackgroundCommandCompletion(CommandTaskManager.CompletionEvent event) {
        CommandTaskManager.Task task = event.task();
        StringBuilder notice =
            new StringBuilder("[后台命令已完成] 任务ID: ").append(task.taskId()).append(" | 状态: ").append(task.status());
        if (task.exitCode() != null) {
            notice.append(" | 退出码: ").append(task.exitCode());
        }
        notice.append("\n命令: ").append(task.command());
        if (!event.tailOutput().isBlank()) {
            notice.append("\n尾部输出:\n").append(event.tailOutput().strip());
        }
        return notice.toString();
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception e) {
            log.debug("注销运行期后台命令监听跳过: {}", e.getMessage());
        }
    }

    private boolean enqueueObservation(String targetSessionId, String notice) {
        if (targetSessionId == null || targetSessionId.isBlank() || notice == null || notice.isBlank()) {
            return false;
        }
        sessionObservations
            .computeIfAbsent(targetSessionId, ignored -> new java.util.concurrent.ConcurrentLinkedQueue<>())
            .add(notice.strip());
        return true;
    }

    private String pollObservation(String sessionId) {
        java.util.Queue<String> queue = sessionObservations.get(sessionId);
        if (queue == null || queue.isEmpty()) {
            return "";
        }
        StringBuilder merged = new StringBuilder();
        String item;
        while ((item = queue.poll()) != null) {
            if (!merged.isEmpty()) {
                merged.append("\n\n");
            }
            merged.append(item);
        }
        return merged.toString();
    }

    private static boolean isPlanReviewReply(String input) {
        if (input == null || input.isBlank()) {
            return false;
        }
        String trimmed = input.strip();
        return isPlanApprovalReply(trimmed) || trimmed.startsWith("针对上述方案") || trimmed.startsWith("请按以下批注修订")
            || trimmed.startsWith("请结合以下针对具体步骤的修订意见") || trimmed.startsWith("请先不要修改文件");
    }

    private static boolean isPlanApprovalReply(String input) {
        if (input == null || input.isBlank()) {
            return false;
        }
        String trimmed = input.strip();
        if (trimmed.contains("？") || trimmed.contains("?") || trimmed.contains("别改") || trimmed.contains("不要改")
            || trimmed.contains("先不要修改") || trimmed.contains("暂不执行")) {
            return false;
        }
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        return trimmed.startsWith("方案已确认") || trimmed.startsWith("批准并按此执行") || trimmed.startsWith("确认计划")
            || trimmed.startsWith("同意计划") || trimmed.startsWith("按计划执行") || trimmed.startsWith("批准计划")
            || "lgtm".equals(lower) || "approve".equals(lower) || "approved".equals(lower);
    }

    private void finishSnapshots(String runId) {
        try {
            snapshots.finish();
        } catch (Throwable e) {
            log.warn("完成运行快照失败 {}", runId, e);
        }
    }

    private SpawnAgentTool.UsageSink childUsageSink(GoalExecutionPolicy goalPolicy, RunUsageAccumulator runUsage,
        String sessionId, String runId) {
        SpawnAgentTool.UsageSink taskChildUsage =
            goalPolicy == null ? SpawnAgentTool.UsageSink.none() : goalPolicy.subagentUsageSink();
        return new SpawnAgentTool.UsageSink() {
            @Override
            public void beforeRequest() {
                taskChildUsage.beforeRequest();
            }

            @Override
            public void afterRequest(long activeMillis, ModelUsage usage) {
                try {
                    taskChildUsage.afterRequest(activeMillis, usage);
                } finally {
                    synchronized (runUsage) {
                        RunUsageUpdated merged = runUsage.child(usage);
                        if (runUsage.shouldPublish(merged)) {
                            metrics.count("event." + merged.type().wireName());
                            publish(sessionId, runId, merged);
                        }
                    }
                }
            }
        };
    }

    /** 将运行事件转成任务状态和持久回执；预览片段不进入这条持久化链路。 */
    private Consumer<SessionEvent> runEventSink(String sessionId, String runId, RunHandle handle, PlanSink planSink,
        RunUsageAccumulator runUsage, AtomicReference<RunCompleted> lastCompleted,
        AtomicReference<AgentLoop> activeLoopRef) {
        return event -> {
            // 预览只给当前界面，不写会话历史：正文以落库事件为准，重连后不回放临时片段。
            if (event.type().ephemeral()) {
                sessions.preview(sessionId, runId, event);
                return;
            }
            if (event instanceof com.pilot.core.event.RunRetrying) {
                handle.sawRetryOrWakeup = true;
            } else if (event instanceof RunContinued continued && continued.reason().contains("休眠唤醒")) {
                handle.sawRetryOrWakeup = true;
            }
            if (event instanceof RunCompleted completed) {
                lastCompleted.set(completed);
            }
            if (event instanceof ApprovalRequired approval) {
                handle.pendingApprovals.add(approval.callId());
                if (handle.cancelled.get() || sessionQueue.hasSteering(sessionId)) {
                    approvals.resolve(approval.callId(), false);
                }
            } else if (event instanceof ApprovalResolved approval) {
                handle.pendingApprovals.remove(approval.callId());
            } else if (event instanceof ToolStarted started && AskUserTool.NAME.equals(started.name())) {
                handle.pendingQuestions.add(started.callId());
                if (handle.cancelled.get() || sessionQueue.hasSteering(sessionId)) {
                    cancelQuestion(started.callId());
                }
            } else if (event instanceof ToolCompleted completed) {
                handle.pendingQuestions.remove(completed.callId());
            }
            if (event instanceof RunUsageUpdated usage) {
                // 与子代理及逐请求报告共用发布顺序，防止较小的累计值迟到后覆盖最终费用。
                synchronized (runUsage) {
                    RunUsageUpdated merged = runUsage.main(usage);
                    if (runUsage.shouldPublish(merged)) {
                        deliverRunEvent(sessionId, runId, merged, null);
                    }
                }
                return;
            }
            SessionEvent delivered = event;
            if (event instanceof RunCancelled) {
                var stoppedTask = taskControls.load(sessionId);
                boolean budgetLimited = handle.budgetExceededReason != null;
                TaskControlStatus stopStatus = budgetLimited ? TaskControlStatus.BUDGET_LIMITED
                    : (handle.paused
                        || (handle.interruptedReason == null && stoppedTask != null && stoppedTask.automation() != null)
                            ? TaskControlStatus.PAUSED : TaskControlStatus.INTERRUPTED);
                taskControls.status(sessionId, stopStatus);
                taskControls.settleDirectRun(sessionId,
                    budgetLimited ? RunOutcome.BUDGET_LIMITED
                        : (handle.paused ? RunOutcome.PAUSED : RunOutcome.CANCELLED),
                    budgetLimited ? handle.budgetExceededReason
                        : (handle.interruptedReason == null ? "运行已停止" : handle.interruptedReason));
                if (budgetLimited) {
                    delivered = new RunFailed(RunFailureCode.BUDGET_LIMITED, handle.budgetExceededReason, true);
                } else if (handle.paused) {
                    delivered = new RunFailed(RunFailureCode.PAUSED, "任务已暂停，目标、约束、验收条件和排队消息已保留。", true);
                } else if (handle.interruptedReason != null) {
                    delivered = new RunFailed(RunFailureCode.INTERRUPTED, handle.interruptedReason, true);
                }
            } else if (event instanceof RunFailed failed) {
                if (isSettledModelFailure(failed.code())) {
                    handle.settledModelFailure = true;
                }
                // 网络类失败自然属于「可重连续跑」，不必先观察到重试事件：连接被直接切断时没有重试窗口
                if ((RunFailureCode.MODEL_ERROR.is(failed.code()) && failed.retryable() && handle.sawRetryOrWakeup)
                    || RunFailureCode.MODEL_NETWORK.is(failed.code())) {
                    handle.transientModelError = true;
                }
                taskControls.status(sessionId, failureTaskStatus(sessionId, failed.code()));
                taskControls.settleDirectRun(sessionId, RunOutcome.fromCode(failed.code()), failed.message());
            } else if (event instanceof RunEnded ended) {
                // 部分交付/阻塞/等用户：任务状态由 outcome 派生，不再走 FAILED。
                taskControls.status(sessionId, ended.outcome().taskStatus());
                taskControls.settleDirectRun(sessionId, ended.outcome(), ended.summary());
            } else if (event instanceof RunCompleted completed) {
                delivered = completedEvent(sessionId, planSink, completed);
            }
            deliverRunEvent(sessionId, runId, delivered, activeLoopRef.get());
        };
    }

    private void deliverRunEvent(String sessionId, String runId, SessionEvent delivered, AgentLoop activeLoop) {
        metrics.count("event." + delivered.type().wireName());
        if (delivered instanceof RunCompleted || delivered instanceof RunFailed || delivered instanceof RunCancelled
            || delivered instanceof RunEnded) {
            // 收到终止事件的客户端会立即请求本轮补丁，先保存完成态。
            finishSnapshots(runId);
        }
        // 事件落库同时推进可恢复检查点，重启后能说清「停在哪、下一步做什么」
        if (runStates != null) {
            runStates.onEvent(sessionId, runId, delivered);
        }
        publish(sessionId, runId, delivered);
        extensions.notifyInteractionHub(sessionId, runId, delivered);
        fireNotificationHook(sessionId, runId, activeLoop, delivered);
    }

    private void fireNotificationHook(String sessionId, String runId, AgentLoop loop, SessionEvent event) {
        if (loop == null || !loop.hasHooks(Hooks.Event.NOTIFICATION)) {
            return;
        }
        NotificationSpec notification = notificationFor(sessionId, runId, event);
        if (notification == null) {
            return;
        }
        try {
            notificationHookExecutor.submit(() -> {
                try {
                    // Notification 为旁路通知钩子：强制非交互执行、不回写事件流，失败/超时严格隔离。
                    loop.fireLifecycleHook(Hooks.Event.NOTIFICATION, notification.type(), notification.payload(), null,
                        true);
                } catch (RuntimeException e) {
                    log.warn("Notification 钩子执行失败 session={} run={} type={}: {}", sessionId, runId, notification.type(),
                        e.getMessage());
                }
            });
        } catch (RuntimeException submitError) {
            log.debug("Notification 钩子提交跳过 session={} run={} type={}: {}", sessionId, runId, notification.type(),
                submitError.getMessage());
        }
    }

    private record NotificationSpec(String type, Map<String, Object> payload) {
    }

    private static NotificationSpec notificationFor(String sessionId, String runId, SessionEvent event) {
        if (event instanceof ApprovalRequired approval) {
            Map<String,
                Object> payload =
                    baseNotificationPayload(
                        "approval_required", "需要审批 · " + approval.name(), approval.argsSummary().isBlank()
                            ? "等待批准调用工具 " + approval.name() : Texts.oneLine(approval.argsSummary(), 500),
                        sessionId, runId);
            payload.put("call_id", approval.callId());
            payload.put("approval_tool", approval.name());
            if (approval.agentId() != null && !approval.agentId().isBlank()) {
                payload.put("agent_id", approval.agentId());
            }
            if (approval.safetyTier() != null && !approval.safetyTier().isBlank()) {
                payload.put("safety_tier", approval.safetyTier());
            }
            return new NotificationSpec("approval_required", payload);
        }
        if (event instanceof ToolStarted started && AskUserTool.NAME.equals(started.name())) {
            Map<String, Object> payload =
                baseNotificationPayload("need_input", "需要输入", Texts.oneLine(started.summary(), 500), sessionId, runId);
            payload.put("call_id", started.callId());
            return new NotificationSpec("need_input", payload);
        }
        if (event instanceof RunCompleted completed) {
            Map<String, Object> payload = baseNotificationPayload("task_completed", "任务完成",
                Texts.oneLine(completed.summary(), 500), sessionId, runId);
            payload.put("changed_files", List.copyOf(completed.changedFiles()));
            payload.put("checks", List.copyOf(completed.checks()));
            payload.put("open_steps", List.copyOf(completed.openSteps()));
            return new NotificationSpec("task_completed", payload);
        }
        if (event instanceof RunFailed failed) {
            if (RunFailureCode.PAUSED.is(failed.code()) || RunFailureCode.CANCELLED.is(failed.code())) {
                return null;
            }
            Map<String, Object> payload =
                baseNotificationPayload("task_failed", "任务失败", Texts.oneLine(failed.message(), 500), sessionId, runId);
            payload.put("failure_code", Copies.text(failed.code()));
            payload.put("retryable", failed.retryable());
            return new NotificationSpec("task_failed", payload);
        }
        if (event instanceof RunEnded ended) {
            boolean done = ended.outcome() == RunOutcome.COMPLETED;
            String type = done ? "task_completed" : "task_attention";
            String title = done ? "任务完成" : "任务需要关注";
            Map<String, Object> payload =
                baseNotificationPayload(type, title, Texts.oneLine(ended.summary(), 500), sessionId, runId);
            payload.put("outcome", ended.outcome().name());
            payload.put("failure_code", Copies.text(ended.code()));
            payload.put("changed_files", List.copyOf(ended.changedFiles()));
            payload.put("checks", List.copyOf(ended.checks()));
            return new NotificationSpec(type, payload);
        }
        return null;
    }

    private static Map<String, Object> baseNotificationPayload(String type, String title, String message,
        String sessionId, String runId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("notification_type", type);
        payload.put("title", title);
        payload.put("message", message);
        payload.put("session_id", Copies.text(sessionId));
        payload.put("run_id", Copies.text(runId));
        return payload;
    }

    private void releaseWaiters(RunHandle handle, String browserCancelReason) {
        handle.pendingApprovals.forEach(callId -> approvals.resolve(callId, false));
        handle.pendingQuestions.forEach(this::cancelQuestion);
        extensions.cancelBrowserHandoffs(handle.sessionId, browserCancelReason);
    }

    private void cancelQuestion(String callId) {
        extensions.cancelQuestion(callId);
    }

    private String failureTaskStatus(String sessionId, String code) {
        if (RunFailureCode.MAX_STEPS.is(code) && isGoalBudgetManaged(sessionId)) {
            return TaskControlStatus.BUDGET_LIMITED.name();
        }
        if (RunFailureCode.TASK_INCOMPLETE.is(code)) {
            return TaskControlStatus.AWAITING_REVIEW.name();
        }
        return preservedAsTaskStatus(code) ? code : TaskControlStatus.INTERRUPTED.name();
    }

    private boolean isGoalBudgetManaged(String sessionId) {
        if (properties.goalModeEnabledValue()) {
            return true;
        }
        TaskControlService.TaskContract task = taskControls.load(sessionId);
        if (task == null) {
            return false;
        }
        return task.automation() != null || GoalMode.parse(task.originalGoal()).active()
            || (task.execution() != null && ExecutionMode.GOAL.is(task.execution().mode()));
    }

    private static boolean preservedAsTaskStatus(String code) {
        return WireEnum.parse(TaskControlStatus.class, code).filter(PRESERVED_FAILURE_STATUSES::contains).isPresent();
    }

    private RunCompleted completedEvent(String sessionId, PlanSink planSink, RunCompleted completed) {
        TaskControlService.TaskContract verified = taskControls.load(sessionId);
        boolean goalVerified =
            verified != null && verified.execution() != null && ExecutionMode.GOAL.is(verified.execution().mode())
                && ExecutionPhase.VERIFIED.is(verified.execution().phase());
        RunCompleted effective = completed;
        if (goalVerified) {
            planSink.update(List.of(), "目标已核验完成，清理执行计划");
            if (!completed.openSteps().isEmpty()) {
                effective = new RunCompleted(completed.summary(), completed.changedFiles(), completed.checks(),
                    completed.planTotal(), completed.planTotal(), List.of());
            }
        }
        // 显式未完成的计划保留为待复核；当完成门已判定只读或已验证交付时，RunCompleted.openSteps() 已清空，这里统一以它为单一真源。
        TaskControlService.TaskContract task = effective.openSteps().isEmpty() ? taskControls.finish(sessionId)
            : taskControls.status(sessionId, TaskControlStatus.AWAITING_REVIEW);
        RunCompleted delivered = effective;
        if (task != null && TaskControlStatus.AWAITING_REVIEW.is(task.status())) {
            ArrayList<String> open = new ArrayList<>(effective.openSteps());
            task.acceptance().stream().filter(item -> !item.checked()).forEach(item -> open.add("待验收：" + item.text()));
            delivered = new RunCompleted(effective.summary(), effective.changedFiles(), effective.checks(),
                effective.planDone() + (int)task.acceptance().stream().filter(item -> item.checked()).count(),
                effective.planTotal() + task.acceptance().size(), open);
        }
        return delivered;
    }

    private void recordPrefixSnapshot(String sessionId, AgentRunPreparation.PreparedRun prepared) {
        contextMaintenance.recordPrefixSnapshot(sessionId, prepared);
    }

    private void markPrefixWarm(String sessionId) {
        contextMaintenance.markPrefixWarm(sessionId);
    }

    private void refreshPrefixTools(String sessionId, List<ToolDefinition> definitions) {
        contextMaintenance.refreshPrefixTools(sessionId, definitions);
    }

    private static boolean isWarmCacheReport(RequestReport report) {
        return SessionContextMaintenance.isWarmCacheReport(report);
    }

    private void enforceBudgetCap(String runId, RunHandle handle, RunUsageAccumulator runUsage,
        BudgetSettings.Snapshot caps, double todayPriorUsd) {
        if (handle.budgetExceededReason != null || caps == null
            || (caps.runCostCapUsd() <= 0.0 && caps.dailyCostCapUsd() <= 0.0)) {
            return;
        }
        double runUsd = runUsage.usdCost();
        String reason = null;
        if (caps.runCostCapUsd() > 0.0 && runUsd > caps.runCostCapUsd()) {
            reason =
                String.format(java.util.Locale.ROOT, "单次运行费用 $%.4f 已超过上限 $%.4f，本次运行已中止。", runUsd, caps.runCostCapUsd());
        } else if (caps.dailyCostCapUsd() > 0.0 && (todayPriorUsd + runUsd) > caps.dailyCostCapUsd()) {
            reason = String.format(java.util.Locale.ROOT, "今日累计费用 $%.4f 已超过每日上限 $%.4f，本次运行已中止。", todayPriorUsd + runUsd,
                caps.dailyCostCapUsd());
        }
        if (reason == null) {
            return;
        }
        handle.budgetExceededReason = reason;
        log.warn("Run {} triggered cost budget cap: {}", runId, reason);
        boolean firstCancel;
        Thread worker;
        synchronized (handle) {
            handle.accepting = false;
            firstCancel = !handle.cancelled.getAndSet(true);
            worker = handle.workerThread;
        }
        if (worker != null && worker != Thread.currentThread()) {
            worker.interrupt();
            BoundedHttp.abortThread(worker);
            WireClient.abortThread(worker);
        }
        if (firstCancel) {
            releaseWaiters(handle, reason);
        }
    }

    private void publish(String sessionId, String runId, SessionEvent event) {
        int maxAttempts = isTerminalEvent(event) ? TERMINAL_RETRY_BACKOFF_MS.length + 1 : 1;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            try {
                sessions.publish(sessionId, runId, event);
                break;
            } catch (RuntimeException e) {
                if (attempt + 1 < maxAttempts && isSqliteBusy(e)) {
                    sleepRetryBackoff(TERMINAL_RETRY_BACKOFF_MS[attempt]);
                    continue;
                }
                log.warn("Dropped event {} for session {}", event.type().wireName(), sessionId, e);
                break;
            }
        }
        extensions.relayCoordinationEvent(sessionId, runId, event);
        if (event instanceof ApprovalRequired) {
            notifyDelegationSettledAsync(sessionId);
        }
    }

    private void notifyDelegationSettledAsync(String sessionId) {
        try {
            notificationHookExecutor.execute(() -> extensions.onSessionRunSettled(sessionId));
        } catch (RuntimeException e) {
            log.debug("异步派发会话 {} 委派收尾通知失败：{}", sessionId, e.getMessage());
        }
    }

    private static boolean isTerminalEvent(SessionEvent event) {
        return event instanceof RunCompleted || event instanceof RunFailed || event instanceof RunCancelled
            || event instanceof RunEnded;
    }

    private static boolean isSqliteBusy(Throwable error) {
        for (Throwable cursor = error; cursor != null; cursor = cursor.getCause()) {
            String message = cursor.getMessage();
            if (message != null && (message.contains("SQLITE_BUSY") || message.contains("SQLITE_LOCKED")
                || message.contains("database is locked") || message.contains("database table is locked"))) {
                return true;
            }
        }
        return false;
    }

    private static void sleepRetryBackoff(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @PostConstruct
    void logConfiguration() {
        ModelSettings.Snapshot snapshot = modelSettings.snapshot();
        if (!snapshot.hasApiKey() && snapshot.isLocalEndpoint()) {
            log.info("模型已配置（本机免密钥模式）：model={} endpoint={} workspace={}", snapshot.model(), snapshot.endpoint(),
                properties.workspace());
        } else if (!snapshot.hasApiKey()) {
            log.warn("模型 API Key 未配置，非免密钥端点请求可能会失败；" + "可在界面「模型设置」里填写，或设置环境变量 PILOT_MODEL_API_KEY");
        } else {
            log.info("模型已配置：model={} endpoint={} workspace={}", snapshot.model(), snapshot.endpoint(),
                properties.workspace());
        }
    }

    @PreDestroy
    void shutdown() {
        // 先按「服务重启」取消所有在跑的任务，再中断线程：模型请求被 interrupt 后会走取消分支，
        // 而不是被记成 MODEL_ERROR「模型调用失败」。进度仍会落盘，重启后可继续。
        for (RunHandle handle : runs.values()) {
            handle.interruptedReason = "Pilot 服务正在重启或关闭，本轮已中断；进度已保存，恢复后可继续执行。";
            Thread worker;
            synchronized (handle) {
                handle.cancelled.set(true);
                worker = handle.workerThread;
            }
            if (worker != null) {
                BoundedHttp.abortThread(worker);
                WireClient.abortThread(worker);
            }
            releaseWaiters(handle, null);
        }
        notificationHookExecutor.shutdownNow();
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                log.warn("AgentRunService worker pool did not terminate within 5s");
            }
        } catch (InterruptedException interruptError) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while waiting for AgentRunService worker shutdown", interruptError);
        } finally {
            preparation.closeFallbackServiceHarness();
        }
    }
}
