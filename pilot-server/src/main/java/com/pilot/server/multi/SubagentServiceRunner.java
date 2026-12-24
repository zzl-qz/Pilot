package com.pilot.server.multi;

import static com.pilot.server.multi.SubagentLiveState.acquireDepthSlot;
import static com.pilot.server.multi.SubagentLiveState.emit;
import static com.pilot.server.multi.SubagentPolicySupport.buildPrompt;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.pilot.core.event.SubagentStarted;
import com.pilot.core.hook.Hooks;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.multi.swarm.SwarmBoardService;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.tool.ToolResult;
import com.pilot.kit.util.Checks;
import com.pilot.server.multi.SubagentLiveState.ExecutionPlan;
import com.pilot.server.multi.SubagentLiveState.LiveAgent;
import com.pilot.server.multi.SubagentLiveState.RunSession;
import com.pilot.server.multi.SubagentLiveState.SlotCancelledException;
import com.pilot.server.multi.SubagentLiveState.SubagentOutcome;
import com.pilot.server.multi.SubagentService.RunContext;
import com.pilot.server.multi.SubagentServiceHooks.StopHookSummary;
import com.pilot.server.multi.SubagentServiceRuntimeBuilder.ChildRuntime;
import com.pilot.server.multi.SubagentServiceSettlement.ExecutionState;
import com.pilot.server.tool.WorkspaceToolFactory;

import lombok.extern.slf4j.Slf4j;

/**
 * 子代理执行调度器：负责触发启动钩子与否决回滚、前后台启动分发、获取按深度解耦的并发槽位、
 * 绑定父运行撤销快照与推理强度作用域，并驱动子 {@link AgentLoop} 执行与会话检查点落盘。
 */
@Slf4j
class SubagentServiceRunner {

    private final ConversationRepository conversations; // 可选对话历史仓储
    private final JdbcSubagentStore store; // 子代理元数据存储
    private final WorkspaceToolFactory toolFactory; // 快照作用域绑定入口
    private final SubagentServiceRegistry registry; // 在途状态、槽位与虚拟线程池注册表
    private final SubagentServiceWorktrees worktrees; // Worktree 否决清理协作者
    private final SubagentServiceHooks hooks; // SubagentStart / SubagentStop 钩子协作者
    private final SubagentServiceSettlement settlement; // 结算与资源清理协作者
    private final SubagentServiceRuntimeBuilder runtimeBuilder; // 子循环与工具装配器
    private final Supplier<SwarmBoardService> swarmBoardProvider; // 动态读取可选蜂群消息板

    SubagentServiceRunner(ConversationRepository conversations, JdbcSubagentStore store,
        WorkspaceToolFactory toolFactory, SubagentServiceRegistry registry, SubagentServiceWorktrees worktrees,
        SubagentServiceHooks hooks, SubagentServiceSettlement settlement,
        SubagentServiceRuntimeBuilder runtimeBuilder, Supplier<SwarmBoardService> swarmBoardProvider) {
        this.conversations = conversations;
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.toolFactory = Checks.isNotNull(toolFactory, "toolFactory 不能为空");
        this.registry = Checks.isNotNull(registry, "registry 不能为空");
        this.worktrees = Checks.isNotNull(worktrees, "worktrees 不能为空");
        this.hooks = Checks.isNotNull(hooks, "hooks 不能为空");
        this.settlement = Checks.isNotNull(settlement, "settlement 不能为空");
        this.runtimeBuilder = Checks.isNotNull(runtimeBuilder, "runtimeBuilder 不能为空");
        this.swarmBoardProvider = Checks.isNotNull(swarmBoardProvider, "swarmBoardProvider 不能为空");
    }

    /** 触发 SubagentStart 钩子并按前后台模式启动子代理。 */
    ToolResult launch(RunContext ctx, RunSession runSession, ExecutionPlan plan) {
        Hooks.Result startHook = hooks.fireStartHook(ctx, runSession, plan);
        if (startHook.blocked()) {
            return rollbackVetoedLaunch(ctx, runSession, plan, startHook.output());
        }
        String startContext = startHook.additionalContext();
        String rootSessionId = ctx.nesting().effectiveRootSessionId(ctx.parentSessionId());
        if (ctx.nesting().depth() == 0 && ctx.nesting().parentNotifier() != null) {
            registry.registerCoordinatorIfAbsent(rootSessionId, ctx.parentRunId(), ctx.nesting().parentNotifier());
        }
        LiveAgent live = new LiveAgent(plan.agentId(), ctx.parentSessionId(), rootSessionId, ctx.parentRunId(),
            plan.childSessionId(), plan.displayName());
        registry.registerLive(plan.agentId(), live);
        emit(runSession, ctx.events(),
            new SubagentStarted(plan.agentId(),
                plan.profile() == null ? plan.task() : plan.profile().prefixGoal(plan.task()), plan.displayName(),
                plan.childSessionId(), plan.role(), plan.mode(), plan.isolation(), plan.worktreeBranch(),
                plan.background(), plan.ownedPaths()));

        String inheritedEffort = ModelRequestScope.current().reasoningEffort();
        if (plan.background()) {
            try {
                registry.submitBackground(() -> executeInternal(ctx, runSession, plan, live, startContext,
                    inheritedEffort));
            } catch (RuntimeException submitFailure) {
                handleBackgroundSubmitFailure(ctx, runSession, plan, live, rootSessionId, submitFailure);
                throw submitFailure;
            }
            return ToolResult.text(formatBackgroundStartNote(plan));
        }
        SubagentOutcome outcome = executeInternal(ctx, runSession, plan, live, startContext, inheritedEffort);
        return outcome.toolResult();
    }

    private void handleBackgroundSubmitFailure(RunContext ctx, RunSession runSession, ExecutionPlan plan,
        LiveAgent live, String rootSessionId, RuntimeException submitFailure) {
        if (plan.sharedWriterAcquired()) {
            registry.releaseSharedWriter(rootSessionId, plan.agentId());
        }
        String reason = "后台子代理提交失败："
            + (submitFailure.getMessage() == null ? submitFailure.getClass().getSimpleName() : submitFailure.getMessage());
        String effectiveWorkspace = plan.worktreePath() != null ? plan.worktreePath().toString() : ctx.workspace();
        String wtPath = plan.worktreePath() == null ? "" : plan.worktreePath().toString();
        store.save(plan.initialRecord().withFinished("failed", "SUBMIT_FAILED", reason, List.of(), List.of(),
            effectiveWorkspace, wtPath, plan.worktreeBranch()));
        hooks.fireStopHook(ctx, runSession, plan, live,
            new StopHookSummary("failed", "SUBMIT_FAILED", reason, List.of(), List.of(), effectiveWorkspace, 0L));
        live.completion.complete(new SubagentOutcome("failed", List.of(), List.of(), ToolResult.text("ERROR: " + reason)));
        registry.removeLive(plan.agentId(), live);
    }

    private ToolResult rollbackVetoedLaunch(RunContext ctx, RunSession runSession, ExecutionPlan plan,
        String rawReason) {
        String reason = rawReason == null || rawReason.isBlank() ? "SubagentStart 钩子阻止了子代理启动" : rawReason.strip();
        String rootSessionId = ctx.nesting().effectiveRootSessionId(ctx.parentSessionId());
        if (plan.sharedWriterAcquired()) {
            registry.releaseSharedWriter(rootSessionId, plan.agentId());
        }
        if (!plan.resuming()) {
            runSession.runSpawns.decrementAndGet();
            worktrees.cleanupVetoedWorktree(plan, ctx);
            store.save(plan.initialRecord().withFinished("stopped", "HOOK_BLOCKED", reason, List.of(), List.of(),
                ctx.workspace(), "", ""));
        } else {
            String keepWtPath = plan.worktreePath() == null ? "" : plan.worktreePath().toString();
            String keepWorkspace = plan.worktreePath() != null ? keepWtPath : ctx.workspace();
            store.save(plan.initialRecord().withFinished("stopped", "HOOK_BLOCKED", reason,
                plan.initialRecord().changedFiles(), plan.initialRecord().checks(), keepWorkspace, keepWtPath,
                plan.worktreeBranch()));
        }
        return ToolResult.text("ERROR: SubagentStart 钩子阻止了子代理启动：" + reason);
    }

    private static String formatBackgroundStartNote(ExecutionPlan plan) {
        StringBuilder note = new StringBuilder();
        note.append("子代理已在后台启动。\n");
        note.append("agent_id: ").append(plan.agentId()).append('\n');
        if (!plan.displayName().isBlank()) {
            note.append("name: ").append(plan.displayName()).append('\n');
        }
        if (!plan.childSessionId().isEmpty()) {
            note.append("child_session_id: ").append(plan.childSessionId()).append('\n');
        }
        note.append("status: running\n");
        note.append("mode: ").append(plan.mode()).append(" | isolation: ").append(plan.isolation());
        if (!plan.worktreeBranch().isEmpty()) {
            note.append(" | worktree_branch: ").append(plan.worktreeBranch());
        }
        if (!plan.ownedPaths().isEmpty()) {
            note.append(" | owned_paths: ").append(plan.ownedPaths());
        }
        if (!plan.downgradeNote().isEmpty()) {
            note.append('\n').append(plan.downgradeNote());
        }
        note.append("\n可继续主线工作，用 send_agent_message 中途纠偏，并在收尾前用 wait_agents 回收结果或 close_agent 终止。");
        return note.toString();
    }

    private SubagentOutcome executeInternal(RunContext ctx, RunSession runSession, ExecutionPlan plan, LiveAgent live,
        String startContext, String inheritedEffort) {
        // 后台独占线程与前台工具虚拟线程均需登记以支持打断，但绝不登记父运行自身线程以免连带打断父循环
        if (plan.background() || !ctx.parentWorkerThread().equals(Thread.currentThread())) {
            live.workerThread = Thread.currentThread();
        }
        ExecutionState state = new ExecutionState(ctx, plan);
        boolean writeSlot = "write".equals(plan.mode()) || "worktree".equals(plan.isolation());
        Semaphore depthSlots = registry.slotsFor(ctx.parentRunId(), ctx.nesting().depth(), writeSlot);
        try {
            live.currentStep = "等待并发槽位";
            acquireDepthSlot(depthSlots, live, ctx.parentCancelled());
            state.setSlotHeld(true);
            live.currentStep = "思考中";
            ChildRuntime runtime = runtimeBuilder.prepare(ctx, runSession, plan, live, state);
            AgentLoop.Result result = runChildLoop(plan, ctx, live, runtime, startContext, inheritedEffort);
            settlement.settleLoopResult(ctx, runSession, plan, state, runtime.getCancelled(), result);
        } catch (SlotCancelledException e) {
            settlement.handleCancelledExecution(ctx, runSession, plan, state, "CANCELLED", "子代理等待并发槽位时已取消。");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            settlement.handleCancelledExecution(ctx, runSession, plan, state, "INTERRUPTED", "子代理等待或执行时被中断。");
        } catch (RuntimeException e) {
            settlement.handleRuntimeFailure(ctx, runSession, plan, state, e);
        } finally {
            settlement.cleanupExecution(ctx, runSession, plan, live, state, depthSlots);
        }
        return live.completion.getNow(state.toOutcome());
    }

    private AgentLoop.Result runChildLoop(ExecutionPlan plan, RunContext ctx, LiveAgent live, ChildRuntime runtime,
        String startContext, String inheritedEffort) throws InterruptedException {
        List<Message> prior = loadPriorMessages(plan.childSessionId());
        SwarmBoardService swarmBoard = swarmBoardProvider.get();
        boolean swarmOn =
            ctx.nesting().swarmActive() || (swarmBoard != null && swarmBoard.hasActivity(runtime.getRootSessionId()));
        String prompt = buildPrompt(plan, swarmOn);
        if (startContext != null && !startContext.isBlank()) {
            prompt = "[SubagentStart]\n" + startContext.strip() + "\n\n" + prompt;
        }
        live.seedMessages(prior, prompt);
        Consumer<List<Message>> checkpoint = msgs -> {
            live.updateMessages(msgs);
            saveConversation(plan.childSessionId(), msgs);
        };
        AgentLoop.Result result = runWithSnapshotScope(ctx, runtime, prompt, prior, checkpoint, inheritedEffort);
        if (result != null && result.conversation() != null && !result.conversation().isEmpty()) {
            saveConversation(plan.childSessionId(), result.conversation());
        }
        // 步数/预算上限强制停下循环时，队列里残留的纠偏消息持久化到子会话，确保下次续跑读到
        List<Message> leftoverSteering = live.drainSteering();
        if (!leftoverSteering.isEmpty()) {
            List<Message> persisted = new ArrayList<>(loadPriorMessages(plan.childSessionId()));
            persisted.addAll(leftoverSteering);
            saveConversation(plan.childSessionId(), persisted);
        }
        return result;
    }

    private AgentLoop.Result runWithSnapshotScope(RunContext ctx, ChildRuntime runtime, String prompt,
        List<Message> prior, Consumer<List<Message>> checkpoint, String inheritedEffort) throws InterruptedException {
        // 非隔离写入子代理在主工作区落盘时须显式挂接父 run 撤销快照作用域，防止虚拟线程漏备份
        AutoCloseable snapshotScope =
            !runtime.isIsolatedSnapshots() ? toolFactory.attachSnapshotScope(ctx.snapshotRunId()) : () -> {
            };
        try (AutoCloseable attachedSnapshot = snapshotScope) {
            return ModelRequestScope.withReasoningEffort(
                inheritedEffort == null || inheritedEffort.isBlank() ? null : inheritedEffort,
                () -> runtime.getLoop().run(prompt, prior, runtime.getChildSink(), checkpoint));
        } catch (Exception scopeCloseError) {
            if (scopeCloseError instanceof RuntimeException runtimeError) {
                throw runtimeError;
            }
            if (scopeCloseError instanceof InterruptedException interruptedError) {
                throw interruptedError;
            }
            throw new IllegalStateException("子代理快照作用域关闭失败", scopeCloseError);
        }
    }

    private List<Message> loadPriorMessages(String childSessionId) {
        if (conversations == null || childSessionId == null || childSessionId.isBlank()) {
            return List.of();
        }
        return conversations.load(childSessionId);
    }

    private void saveConversation(String childSessionId, List<Message> messages) {
        if (conversations == null || childSessionId == null || childSessionId.isBlank() || messages == null) {
            return;
        }
        try {
            conversations.save(childSessionId, messages);
        } catch (RuntimeException e) {
            log.debug("保存子会话 {} 对话历史失败：{}", childSessionId, e.getMessage());
        }
    }
}
