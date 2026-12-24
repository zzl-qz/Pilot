package com.pilot.server.agent;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Component;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.hook.HookTrustStore;
import com.pilot.core.hook.Hooks;
import com.pilot.core.loop.RetryBudget;
import com.pilot.core.message.Attachment;
import com.pilot.core.model.ModelClient;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.core.session.repository.RunRepository;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.CompletionGateSettings;
import com.pilot.server.config.WorkflowSettings;
import com.pilot.server.memory.SessionMemoryDistiller;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.observability.RunMetrics;
import com.pilot.server.permission.GuardianApprovalService;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.RunStarter;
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

import lombok.EqualsAndHashCode;

/**
 * 会话发起运行的入口。外部通过 {@link RunStarter} 提交请求，{@link AgentRunServiceLifecycle} 负责登记和启动。
 * 想跟一次请求从准备到结束的过程，看 {@link AgentRunServiceWorker}，实际调用模型的循环在 {@link AgentRunServiceExecutor}。
 */
@Component
@DependsOn("historyEditCoordinator")
public class AgentRunService extends AgentRunServiceQueueSupport implements RunStarter {

    private static final long DEFAULT_NETWORK_RECONNECT_DELAY_MS = 3_000L; // 默认网络重连冷却时长
    private static final long DEFAULT_INFRASTRUCTURE_RECOVERY_DELAY_MS = 5_000L; // 默认框架故障接手冷却时长

    private final AgentRunServiceState state; // 启动、执行和收尾时共用的任务记录与服务
    private final SessionContextMaintenance contextMaintenance; // 查上下文用量、压缩历史和生成输入建议
    private final AgentRunServiceQueueCoordinator queueCoordinator; // 管理待发消息和等目录空闲的会话
    private final AgentRunServiceLifecycle lifecycle; // 开始、暂停、继续或重做一轮任务

    long networkReconnectDelayMs =
        Long.getLong("pilot.retry.network-reconnect-delay-ms", DEFAULT_NETWORK_RECONNECT_DELAY_MS); // 测试接缝：网络重连冷却
    long infrastructureRecoveryDelayMs = Long.getLong("pilot.agent.infrastructure-recovery-delay-ms",
        DEFAULT_INFRASTRUCTURE_RECOVERY_DELAY_MS); // 测试接缝：框架异常冷却
    RetryBudget.Settings retryBudgetSettings; // 测试接缝：模型请求重试预算覆写
    Function<Path, Hooks> hooksLoader = Hooks::load; // 测试接缝：工作区钩子加载器覆写
    ExecutionBackends.Selection hookExecutionOverride; // 测试接缝：钩子执行后端覆写

    @Autowired
    public AgentRunService(SessionService sessions, ModelClient modelClient, WorkspaceToolFactory toolFactory,
        PermissionGate permissionGate, ApprovalBroker approvals, AgentProperties properties,
        ModelSettings modelSettings, RunSnapshotService snapshots, RunRegistry registry, RunRepository runRepository,
        ConversationRepository conversations, PlanRepository plans, ObjectMapper objectMapper, PilotDataDir dataDir,
        QueuedMessageRepository queuedMessages, RunMetrics metrics, TaskControlService taskControls,
        CommandTaskManager commandTasks, AgentRunPreparation preparation, DeferredToolRegistry deferredTools,
        RunStateTracker runStates, ToolCallJournalFactory journals, ValidationLedger validations) {
        // 重试间隔等到真正用时再取，这样测试可以在服务创建后换掉它们。
        AgentRunServiceState.TestSeams seams = new AgentRunServiceState.TestSeams(() -> this.networkReconnectDelayMs,
            () -> this.infrastructureRecoveryDelayMs, () -> this.retryBudgetSettings, () -> this.hooksLoader,
            () -> this.hookExecutionOverride, this::prepareHook);
        this.state = new AgentRunServiceState(sessions, modelClient, toolFactory, permissionGate, approvals, properties,
            modelSettings, snapshots, registry, runRepository, conversations, plans, objectMapper, dataDir,
            queuedMessages, metrics, taskControls, commandTasks, preparation, deferredTools, runStates, journals,
            validations, seams);
        // 发事件、做压缩和恢复任务都从同一处按会话查找当前运行。
        AgentRunServiceNotifications notifications = new AgentRunServiceNotifications(this.state);
        AgentRunServiceEvents events = new AgentRunServiceEvents(this.state, notifications);
        this.contextMaintenance = new SessionContextMaintenance(
            new SessionContextMaintenance.ContextDeps(sessions, conversations, registry, this.state.getSessionQueue()),
            new SessionContextMaintenance.ModelDeps(modelClient, properties, modelSettings), preparation, deferredTools,
            events::publish, this.state.getCompactionStateCollector());
        this.queueCoordinator = new AgentRunServiceQueueCoordinator(this.state, events);
        AgentRunServiceExecutionBuilder executionBuilder =
            new AgentRunServiceExecutionBuilder(this.state, events, this.contextMaintenance);
        AgentRunServiceExecutor executor = new AgentRunServiceExecutor(this.state, events, executionBuilder,
            this.queueCoordinator, this.contextMaintenance);
        AgentRunServiceRecovery recovery = new AgentRunServiceRecovery(this.state, events, this.queueCoordinator);
        AgentRunServiceWorker worker = new AgentRunServiceWorker(this.state, events, executionBuilder, executor,
            recovery, this.queueCoordinator);
        this.lifecycle =
            new AgentRunServiceLifecycle(this.state, worker, this.queueCoordinator, this.contextMaintenance);
        // 队列里的下一条消息和中断后的重试都走同一个启动入口。
        this.queueCoordinator.bindLauncher(this.lifecycle::launch);
        recovery.bindLauncher(this.lifecycle::launch);
    }

    @Override
    AgentRunServiceQueueCoordinator queueCoordinator() {
        return queueCoordinator;
    }

    @Autowired(required = false)
    public void setGuardianApprovalService(GuardianApprovalService guardianApprovalService) {
        this.state.setGuardianApprovalService(guardianApprovalService);
    }

    @Autowired(required = false)
    public void setHookTrustStore(HookTrustStore hookTrustStore) {
        this.state.setHookTrustStore(hookTrustStore);
    }

    @Autowired(required = false)
    public void setContextMentions(ContextMentionResolver contextMentions) {
        this.state.setContextMentions(contextMentions);
    }

    @Autowired(required = false)
    public void setWalkthroughs(WalkthroughService walkthroughs) {
        this.state.setWalkthroughs(walkthroughs);
    }

    @Autowired(required = false)
    public void setMemoryDistiller(SessionMemoryDistiller memoryDistiller) {
        this.state.setMemoryDistiller(memoryDistiller);
    }

    @Autowired(required = false)
    public void setWorkflowSettings(WorkflowSettings workflowSettings) {
        this.state.setWorkflowSettings(workflowSettings);
    }

    @Autowired(required = false)
    public void setBudgetSettings(BudgetSettings budgetSettings) {
        this.state.setBudgetSettings(budgetSettings);
    }

    @Autowired(required = false)
    public void setUsageService(UsageService usageService) {
        this.state.setUsageService(usageService);
    }

    @Autowired(required = false)
    public void setExtensions(RunExtensions extensions) {
        this.state.setExtensions(extensions);
    }

    public void setCompletionGateSettings(CompletionGateSettings completionGateSettings) {
        this.state.setCompletionGateSettings(completionGateSettings);
    }

    @Autowired(required = false)
    public void setServiceHarness(ServiceHarness serviceHarness) {
        this.state.setServiceHarness(serviceHarness);
    }

    @Override
    public void start(String sessionId, String runId, String input) {
        lifecycle.launch(sessionId, runId, input, List.of(), List.of(), null, LaunchOptions.begin());
    }

    @Override
    public void start(String sessionId, String runId, String input, List<Attachment> attachments) {
        lifecycle.launch(sessionId, runId, input, attachments == null ? List.of() : attachments, List.of(), null,
            LaunchOptions.begin());
    }

    @Override
    public void start(String sessionId, String runId, String input, List<Attachment> attachments,
        TaskControlService.Requirements task) {
        lifecycle.launch(sessionId, runId, input, attachments, List.of(), task, LaunchOptions.begin());
    }

    @Override
    public void start(String sessionId, String runId, String input, List<Attachment> attachments,
        List<Integer> imagePositions, TaskControlService.Requirements task) {
        lifecycle.launch(sessionId, runId, input, attachments, imagePositions, task, LaunchOptions.begin());
    }

    @Override
    public void start(String sessionId, String runId, String input, List<Attachment> attachments,
        TaskControlService.Requirements task, String skill) {
        lifecycle.launch(sessionId, runId, input, attachments == null ? List.of() : attachments, List.of(), task,
            LaunchOptions.begin().skill(skill == null || skill.isBlank() ? null : skill.strip()));
    }

    @Override
    public void start(String sessionId, String runId, String input, List<Attachment> attachments,
        List<Integer> imagePositions, TaskControlService.Requirements task, String skill) {
        start(sessionId, runId, input, new StartOptions(attachments, imagePositions, task, skill, null));
    }

    /** 用户发起新一轮任务，先清掉上一轮的协商记录，再应用这次的选择。 */
    @Override
    public void start(String sessionId, String runId, String input, StartOptions options) {
        StartOptions opts = options == null ? new StartOptions(List.of(), List.of(), null, null, null, false) : options;
        if (state.getPreparation() != null) {
            state.getPreparation().resetNegotiationForSession(sessionId);
        }
        lifecycle.launch(sessionId, runId, input, opts.attachments(), opts.imagePositions(), opts.task(),
            LaunchOptions.begin().skill(opts.skill() == null || opts.skill().isBlank() ? null : opts.skill().strip())
                .planMode("plan".equalsIgnoreCase(opts.mode())).collaborative(opts.collaborative())
                .reasoningEffort(opts.reasoningEffort()).modelProfileId(opts.modelProfileId()).boost(opts.boost()));
    }

    @Override
    public boolean pause(String runId) {
        return lifecycle.pause(runId);
    }

    @Override
    public void resume(String sessionId, String runId) {
        lifecycle.resume(sessionId, runId);
    }

    @Override
    public boolean resumable(String sessionId) {
        return lifecycle.resumable(sessionId);
    }

    @Override
    public String resumableExecutionMode(String sessionId) {
        return lifecycle.resumableExecutionMode(sessionId);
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
    public void rewindToRun(String sessionId, String targetRunId) {
        lifecycle.rewindToRun(sessionId, targetRunId);
    }

    @Override
    public void forget(String sessionId) {
        lifecycle.forget(sessionId);
    }

    @Override
    public Optional<String> activeRun(String sessionId) {
        return state.getRegistry().activeRun(sessionId);
    }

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
        lifecycle.regenerate(sessionId, runId, input, targetRunId, attachments, imagePositions);
    }

    @Override
    public boolean cancel(String runId) {
        return lifecycle.cancel(runId);
    }

    // 测试接缝：准备阶段开始前调用，便于测试注入一次性框架层故障
    void prepareHook() {
    }

    @PostConstruct
    void logConfiguration() {
        lifecycle.logConfiguration();
    }

    @PreDestroy
    void shutdown() {
        lifecycle.shutdown();
    }

    /** 一次运行启动的模式与覆盖选项值对象。 */
    @EqualsAndHashCode
    static class LaunchOptions {

        private final boolean continuation; // 是否为续跑
        private final boolean regenerate; // 是否为重新生成
        private final String skill; // 显式指定的技能
        private final boolean planMode; // 是否处于只读规划模式
        private final boolean collaborative; // 是否同目录协同模式
        private final String journalGroupId; // 幂等账本组 ID
        private final Instant previousCheckpointAt; // 上一检查点时间
        private final String reasoningEffort; // 按轮推理力度覆写
        private final String modelProfileId; // 按轮模型预设覆写
        private final boolean boost; // 是否启用 /boost

        LaunchOptions(boolean continuation, boolean regenerate, String skill, boolean planMode, boolean collaborative,
            String journalGroupId, Instant previousCheckpointAt, String reasoningEffort, String modelProfileId,
            boolean boost) {
            this.continuation = continuation;
            this.regenerate = regenerate;
            this.skill = skill;
            this.planMode = planMode;
            this.collaborative = collaborative;
            this.journalGroupId = journalGroupId;
            this.previousCheckpointAt = previousCheckpointAt;
            this.reasoningEffort = reasoningEffort;
            this.modelProfileId = modelProfileId;
            this.boost = boost;
        }

        static LaunchOptions begin() {
            return new LaunchOptions(false, false, null, false, false, null, null, null, null, false);
        }

        /** 从检查点恢复时沿用之前的工具调用记录，避免已经写过的操作再做一次。 */
        static LaunchOptions resume(String skill, boolean planMode, String journalGroupId,
            Instant previousCheckpointAt) {
            return new LaunchOptions(true, false, skill, planMode, false, journalGroupId, previousCheckpointAt, null,
                null, false);
        }

        /** 自动分段还是同一个任务，模型、推理强度和协作方式都跟着上一段走。 */
        static LaunchOptions continuation(RunHandle handle) {
            return new LaunchOptions(true, false, handle.skill, handle.planMode, handle.collaborative,
                handle.journalGroupId, Instant.now(), handle.reasoningEffort, handle.modelProfileId, handle.boostMode);
        }

        boolean continuation() { return continuation; }
        boolean regenerate() { return regenerate; }
        String skill() { return skill; }
        boolean planMode() { return planMode; }
        boolean collaborative() { return collaborative; }
        String journalGroupId() { return journalGroupId; }
        Instant previousCheckpointAt() { return previousCheckpointAt; }
        String reasoningEffort() { return reasoningEffort; }
        String modelProfileId() { return modelProfileId; }
        boolean boost() { return boost; }

        LaunchOptions restoreSelection(String sessionId, RunSnapshotService.ConversationCheckpoint checkpoint) {
            return restoreSelectionDirect(sessionId, checkpoint == null ? null : checkpoint.selection());
        }

        /** 只还原本会话的模型选择，别把别的会话的设置带过来。 */
        LaunchOptions restoreSelectionDirect(String sessionId, RunSnapshotService.RunSelection selection) {
            if (selection == null || !sessionId.equals(selection.sessionId())) {
                return this;
            }
            return reasoningEffort(selection.reasoningEffort()).modelProfileId(selection.modelProfileId())
                .boost(selection.boost());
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

        /** 重新生成会重做上一轮回复，不能按中断续跑处理。 */
        LaunchOptions regeneration() {
            return new LaunchOptions(false, true, skill, planMode, collaborative, journalGroupId, previousCheckpointAt,
                reasoningEffort, modelProfileId, boost);
        }
    }
}
