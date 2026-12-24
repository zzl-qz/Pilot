package com.pilot.server.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.hook.HookTrustStore;
import com.pilot.core.hook.Hooks;
import com.pilot.core.lint.LintGate;
import com.pilot.core.loop.RetryBudget;
import com.pilot.core.message.Attachment;
import com.pilot.core.model.ModelClient;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.core.session.repository.RunRepository;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.CompletionGateSettings;
import com.pilot.server.config.WorkflowSettings;
import com.pilot.server.memory.SessionMemoryDistiller;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.observability.RunMetrics;
import com.pilot.server.permission.GuardianApprovalService;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.RunStateTracker;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.QueuedMessageRepository;
import com.pilot.server.store.ToolCallJournalFactory;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.usage.BudgetSettings;
import com.pilot.server.usage.UsageService;
import com.pilot.server.validation.ValidationLedger;
import com.pilot.server.work.products.WalkthroughService;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.ObjectMapper;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * {@link AgentRunService} 和工作线程共用的运行记录。按运行编号找正在做的事，按会话编号找队列和待处理通知。
 */
@Getter
@Slf4j
class AgentRunServiceState {

    private static final int MAX_REMEMBERED_SELECTIONS = 256; // 最近会话选择缓存上限

    private final SessionService sessions; // 会话与事件服务
    private final ModelClient modelClient; // 基础模型客户端
    private final WorkspaceToolFactory toolFactory; // 工作区路径与工具工厂
    private final PermissionGate permissionGate; // 基础权限门
    private final ApprovalBroker approvals; // 全局审批代理
    private final AgentProperties properties; // 代理核心配置
    private final ModelSettings modelSettings; // 可选模型与双模型路由配置
    private final RunSnapshotService snapshots; // 可选运行快照与撤销点服务
    private final RunRegistry registry; // 运行与工作区锁注册表
    private final RunRepository runRepository; // 运行记录仓储
    private final ConversationRepository conversations; // 会话记忆仓储
    private final PlanRepository plans; // 会话计划仓储
    private final ObjectMapper objectMapper; // JSON 序列化器
    private final PilotDataDir dataDir; // 可选本地数据目录
    private final RunMetrics metrics; // 运行指标统计器
    private final TaskControlService taskControls; // 任务契约控制服务
    private final CommandTaskManager commandTasks; // 可选后台命令任务管理器
    private final AgentRunPreparation preparation; // 从会话设置中取工作区和工具
    private final DeferredToolRegistry deferredTools; // 会话级延迟工具注册表
    private final RunStateTracker runStates; // 可选可恢复运行检查点跟踪器
    private final ToolCallJournalFactory journals; // 可选工具调用幂等账本工厂
    private final ValidationLedger validations; // 可选校验证据账本
    private final TestSeams testSeams; // 映射到 AgentRunService 包内测试接缝的读取入口

    private final RepositoryContext repositoryContext; // 仓库上下文快照构建器
    private final SessionQueue sessionQueue; // 会话级排队与引导队列
    private final CompactionStateCollector compactionStateCollector; // 压缩态信息采集器
    private final AutoContinuePolicy autoContinuePolicy; // 自动续跑策略
    private final RunValidationRecorder validationRecorder; // 运行收尾证据记录器

    private final ConcurrentMap<String, RunHandle> runs = new ConcurrentHashMap<>(); // 活跃运行句柄表
    private final ConcurrentMap<String, Boolean> lastRunWasPlanMode = new ConcurrentHashMap<>(); // 会话上次是否规划模式
    private final ConcurrentMap<String, Queue<String>> sessionObservations = new ConcurrentHashMap<>(); // 非中断异步观察队列
    private final Set<String> workspaceWaiters = ConcurrentHashMap.newKeySet(); // 等待工作区写锁释放的会话集合
    private final Map<String, RunSnapshotService.RunSelection> lastSessionSelections =
        Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, RunSnapshotService.RunSelection> eldest) {
                return size() > MAX_REMEMBERED_SELECTIONS;
            }
        }); // 会话最近一次显式推理/预设/Boost 选择兜底缓存
    private final ExecutorService executor =
        Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("pilot-agent-run-", 0).factory()); // 运行工作虚拟线程池
    private final ExecutorService notificationHookExecutor = Executors.newVirtualThreadPerTaskExecutor(); // 旁路通知钩子线程池

    @Setter
    private volatile ServiceHarness serviceHarness; // 可选受管本地服务管理器
    private volatile RunExtensions extensions = RunExtensions.empty(); // 按需取得已启用的扩展服务
    @Setter
    private volatile WalkthroughService walkthroughs; // 可选走查文档服务
    @Setter
    private volatile SessionMemoryDistiller memoryDistiller; // 可选持久记忆提炼服务
    @Setter
    private volatile WorkflowSettings workflowSettings; // 可选工作流守卫配置
    @Setter
    private volatile BudgetSettings budgetSettings; // 可选成本预算配置
    @Setter
    private volatile UsageService usageService; // 可选用量费用查询服务
    @Setter
    private volatile ContextMentionResolver contextMentions; // 可选 @mention 上下文解析器
    @Setter
    private volatile HookTrustStore hookTrustStore; // 可选工作区钩子信任存储
    @Setter
    private volatile GuardianApprovalService guardianApprovalService; // 可选守护审批包装服务

    AgentRunServiceState(SessionService sessions, ModelClient modelClient, WorkspaceToolFactory toolFactory,
        PermissionGate permissionGate, ApprovalBroker approvals, AgentProperties properties,
        ModelSettings modelSettings, RunSnapshotService snapshots, RunRegistry registry, RunRepository runRepository,
        ConversationRepository conversations, PlanRepository plans, ObjectMapper objectMapper, PilotDataDir dataDir,
        QueuedMessageRepository queuedMessages, RunMetrics metrics, TaskControlService taskControls,
        CommandTaskManager commandTasks, AgentRunPreparation preparation, DeferredToolRegistry deferredTools,
        RunStateTracker runStates, ToolCallJournalFactory journals, ValidationLedger validations, TestSeams testSeams) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.modelClient = Checks.isNotNull(modelClient, "modelClient 不能为空");
        this.toolFactory = Checks.isNotNull(toolFactory, "toolFactory 不能为空");
        this.permissionGate = Checks.isNotNull(permissionGate, "permissionGate 不能为空");
        this.approvals = Checks.isNotNull(approvals, "approvals 不能为空");
        this.properties = Checks.isNotNull(properties, "properties 不能为空");
        this.modelSettings = modelSettings;
        this.snapshots = snapshots;
        this.registry = Checks.isNotNull(registry, "registry 不能为空");
        this.runRepository = Checks.isNotNull(runRepository, "runRepository 不能为空");
        this.conversations = Checks.isNotNull(conversations, "conversations 不能为空");
        this.plans = Checks.isNotNull(plans, "plans 不能为空");
        this.objectMapper = Checks.isNotNull(objectMapper, "objectMapper 不能为空");
        this.dataDir = dataDir;
        this.metrics = Checks.isNotNull(metrics, "metrics 不能为空");
        this.taskControls = Checks.isNotNull(taskControls, "taskControls 不能为空");
        this.commandTasks = commandTasks;
        this.preparation = preparation;
        this.deferredTools = Checks.isNotNull(deferredTools, "deferredTools 不能为空");
        this.runStates = runStates;
        this.journals = journals;
        this.validations = validations;
        this.testSeams = Checks.isNotNull(testSeams, "testSeams 不能为空");
        // 每个会话的排队消息都要能在服务重启后找回来。
        QueuedMessageRepository checkedQueued = Checks.isNotNull(queuedMessages, "queuedMessages 不能为空");
        this.validationRecorder = new RunValidationRecorder(validations, snapshots, toolFactory, taskControls,
            () -> this.extensions.verificationPolicies());
        this.repositoryContext = new RepositoryContext(properties, toolFactory,
            new RepositoryBriefCache(dataDir == null ? null : dataDir.file("repository-briefs")),
            this::effectiveLintGateEnabled);
        this.sessionQueue = new SessionQueue(checkedQueued, id -> registry.activeRun(id).isPresent());
        this.compactionStateCollector =
            new CompactionStateCollector(this::activeServiceHarness, taskControls, plans, snapshots);
        this.autoContinuePolicy = new AutoContinuePolicy(plans, taskControls, runStates, conversations, properties);
    }

    void setExtensions(RunExtensions extensions) {
        this.extensions = extensions == null ? RunExtensions.empty() : extensions;
    }

    void setCompletionGateSettings(CompletionGateSettings settings) {
        this.extensions.setCompletionGateSettings(settings);
    }

    /** 没有单独配置时，在同一个数据目录下找用户信任过的脚本。 */
    HookTrustStore resolveHookTrustStore() {
        HookTrustStore configured = hookTrustStore;
        if (configured != null) {
            return configured;
        }
        return dataDir == null ? null : new HookTrustStore(dataDir.file("hook-trust.json"));
    }

    boolean effectiveLintGateEnabled() {
        CompletionGateSettings gateSettings = extensions.completionGateSettings();
        return gateSettings == null ? properties.lintGateEnabledValue() : gateSettings.lintGateEnabled();
    }

    LintGate effectiveLintGate() {
        CompletionGateSettings gateSettings = extensions.completionGateSettings();
        return gateSettings == null ? properties.lintGate() : gateSettings.effectiveLintGate();
    }

    Path sessionWorkspace(String sessionId) {
        return toolFactory.resolve(sessions.find(sessionId).map(Session::workspace).orElse(null));
    }

    /** 工作区冲突检查要覆盖额外打开的目录，不能只看主目录。 */
    List<Path> sessionWorkspaces(String sessionId) {
        if (preparation != null) {
            return preparation.sessionWorkspaces(sessionId, extensions.worktrees());
        }
        return List.of(sessionWorkspace(sessionId));
    }

    /** 从子目录向上找，工作树里的 .git 可能是个文件。 */
    static boolean hasGitMetadata(Path dir) {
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

    ServiceHarness activeServiceHarness() {
        ServiceHarness injected = this.serviceHarness;
        return injected != null ? injected : (preparation == null ? null : preparation.serviceHarness());
    }

    void stopManagedServicesForSession(String sessionId) {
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

    /** 后台通知先放到目标会话自己的队列里，不当成用户的新指令。 */
    boolean enqueueObservation(String targetSessionId, String notice) {
        if (targetSessionId == null || targetSessionId.isBlank() || notice == null || notice.isBlank()) {
            return false;
        }
        sessionObservations.computeIfAbsent(targetSessionId, ignored -> new ConcurrentLinkedQueue<>())
            .add(notice.strip());
        return true;
    }

    /** 把这段时间积攒的通知一次交给模型，同一条只取一次。 */
    String pollObservation(String sessionId) {
        Queue<String> queue = sessionObservations.get(sessionId);
        if (queue == null || queue.isEmpty()) {
            return "";
        }
        StringBuilder merged = new StringBuilder();
        String item;
        // 取一条就从队列删一条，避免整体清空时误删刚到的消息。
        while ((item = queue.poll()) != null) {
            if (!merged.isEmpty()) {
                merged.append("\n\n");
            }
            merged.append(item);
        }
        return merged.toString();
    }

    /** 停止或改口时，等审批、等回答和等浏览器接管的地方都要醒过来。 */
    void releaseWaiters(RunHandle handle, String browserCancelReason) {
        handle.pendingApprovals.forEach(callId -> approvals.resolve(callId, false));
        handle.pendingQuestions.forEach(this::cancelQuestion);
        extensions.cancelBrowserHandoffs(handle.sessionId, browserCancelReason);
    }

    void cancelQuestion(String callId) {
        extensions.cancelQuestion(callId);
    }

    void finishSnapshots(String runId) {
        if (snapshots == null) {
            return;
        }
        try {
            snapshots.finish();
        } catch (Throwable e) {
            log.warn("完成运行快照失败 {}", runId, e);
        }
    }

    void captureResult(String sessionId, String runId) {
        try {
            taskControls.snapshotResult(sessionId, runId);
        } catch (RuntimeException e) {
            log.warn("保存运行 {} 的结果快照失败", runId, e);
        }
    }

    /** 队列启动下一条、异常后重试，都从同一个入口发起运行。 */
    @FunctionalInterface
    interface RunLauncher {
        void launch(String sessionId, String runId, String input, List<Attachment> attachments,
            List<Integer> imagePositions, TaskControlService.Requirements requirements,
            AgentRunService.LaunchOptions options);
    }

    /** 映射 {@link AgentRunService} 包内测试接缝，确保运行期动态读取测试覆写值。 */
    @Getter
    static class TestSeams {

        private final LongSupplier networkReconnectDelayMs; // 网络重连冷却时长读取器
        private final LongSupplier infrastructureRecoveryDelayMs; // 框架故障恢复冷却时长读取器
        private final Supplier<RetryBudget.Settings> retryBudgetSettings; // 模型请求重试预算覆写读取器
        private final Supplier<Function<Path, Hooks>> hooksLoader; // 钩子加载器覆写读取器
        private final Supplier<ExecutionBackends.Selection> hookExecutionOverride; // 钩子执行后端覆写读取器
        private final Runnable prepareHook; // 准备阶段测试钩子回调

        TestSeams(LongSupplier networkReconnectDelayMs, LongSupplier infrastructureRecoveryDelayMs,
            Supplier<RetryBudget.Settings> retryBudgetSettings, Supplier<Function<Path, Hooks>> hooksLoader,
            Supplier<ExecutionBackends.Selection> hookExecutionOverride, Runnable prepareHook) {
            this.networkReconnectDelayMs = Checks.isNotNull(networkReconnectDelayMs, "networkReconnectDelayMs 不能为空");
            this.infrastructureRecoveryDelayMs =
                Checks.isNotNull(infrastructureRecoveryDelayMs, "infrastructureRecoveryDelayMs 不能为空");
            this.retryBudgetSettings = Checks.isNotNull(retryBudgetSettings, "retryBudgetSettings 不能为空");
            this.hooksLoader = Checks.isNotNull(hooksLoader, "hooksLoader 不能为空");
            this.hookExecutionOverride = Checks.isNotNull(hookExecutionOverride, "hookExecutionOverride 不能为空");
            this.prepareHook = Checks.isNotNull(prepareHook, "prepareHook 不能为空");
        }
    }
}
