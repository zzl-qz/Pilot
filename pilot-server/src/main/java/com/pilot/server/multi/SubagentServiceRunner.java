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
        // 先让启动钩子检查这次派发，被拦住时还没对外发出启动事件。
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
        // 先登记任务再通知界面，收到启动事件后就能立刻发消息或取消。
        registry.registerLive(plan.agentId(), live);
        emit(runSession, ctx.events(),
            new SubagentStarted(plan.agentId(),
                plan.profile() == null ? plan.task() : plan.profile().prefixGoal(plan.task()), plan.displayName(),
                plan.childSessionId(), plan.role(), plan.mode(), plan.isolation(), plan.worktreeBranch(),
                plan.background(), plan.ownedPaths()));

        // 后台线程取不到当前线程的模型请求设置，切换线程前把推理强度带上。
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

    /** 线程池没接下任务，正常的结束清理就不会执行，这里要补齐失败记录。 */
    private void handleBackgroundSubmitFailure(RunContext ctx, RunSession runSession, ExecutionPlan plan,
        LiveAgent live, String rootSessionId, RuntimeException submitFailure) {
        // 实际还没开工，可以立即把主工作区的写入占用让出来。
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
        // 先让已经在等这个任务的人拿到失败原因，再移出运行列表。
        live.completion.complete(new SubagentOutcome("failed", List.of(), List.of(), ToolResult.text("ERROR: " + reason)));
        registry.removeLive(plan.agentId(), live);
    }

    /** 启动被钩子阻止时，按新派任务和续跑任务分别归还资源。 */
    private ToolResult rollbackVetoedLaunch(RunContext ctx, RunSession runSession, ExecutionPlan plan,
        String rawReason) {
        String reason = rawReason == null || rawReason.isBlank() ? "SubagentStart 钩子阻止了子代理启动" : rawReason.strip();
        String rootSessionId = ctx.nesting().effectiveRootSessionId(ctx.parentSessionId());
        if (plan.sharedWriterAcquired()) {
            registry.releaseSharedWriter(rootSessionId, plan.agentId());
        }
        // 新派的任务还没动过文件，退回次数并清走刚创建的工作树。
        if (!plan.resuming()) {
            runSession.runSpawns.decrementAndGet();
            worktrees.cleanupVetoedWorktree(plan, ctx);
            store.save(plan.initialRecord().withFinished("stopped", "HOOK_BLOCKED", reason, List.of(), List.of(),
                ctx.workspace(), "", ""));
        } else {
            // 续跑时原目录里可能有上轮改动，保留工作树和已有检查结果。
            String keepWtPath = plan.worktreePath() == null ? "" : plan.worktreePath().toString();
            String keepWorkspace = plan.worktreePath() != null ? keepWtPath : ctx.workspace();
            store.save(plan.initialRecord().withFinished("stopped", "HOOK_BLOCKED", reason,
                plan.initialRecord().changedFiles(), plan.initialRecord().checks(), keepWorkspace, keepWtPath,
                plan.worktreeBranch()));
        }
        return ToolResult.text("ERROR: SubagentStart 钩子阻止了子代理启动：" + reason);
    }

    /** 后台任务先返回编号和实际工作范围，父任务可据此继续分工。 */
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
        // 把分支和负责的路径列出来，方便父任务避开这些文件。
        if (!plan.worktreeBranch().isEmpty()) {
            note.append(" | worktree_branch: ").append(plan.worktreeBranch());
        }
        if (!plan.ownedPaths().isEmpty()) {
            note.append(" | owned_paths: ").append(plan.ownedPaths());
        }
        // 如果没能按要求隔离，在启动时就说明实际情况。
        if (!plan.downgradeNote().isEmpty()) {
            note.append('\n').append(plan.downgradeNote());
        }
        note.append("\n可继续主线工作，用 send_agent_message 中途纠偏，并在收尾前用 wait_agents 回收结果或 close_agent 终止。");
        return note.toString();
    }

    /** 前台和后台都从这里执行，排队时取消、运行失败和正常完成共用一套清理流程。 */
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
            // 先等到同层的并发名额，再分配工具和运行环境。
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
            // 即使在排队时就被打断，也要让等待方收到结束通知。
            settlement.cleanupExecution(ctx, runSession, plan, live, state, depthSlots);
        }
        return live.completion.getNow(state.toOutcome());
    }

    /** 给子任务接上已有对话，边运行边保存进度，方便中途查看和下次续跑。 */
    private AgentLoop.Result runChildLoop(ExecutionPlan plan, RunContext ctx, LiveAgent live, ChildRuntime runtime,
        String startContext, String inheritedEffort) throws InterruptedException {
        List<Message> prior = loadPriorMessages(plan.childSessionId());
        SwarmBoardService swarmBoard = swarmBoardProvider.get();
        boolean swarmOn =
            ctx.nesting().swarmActive() || (swarmBoard != null && swarmBoard.hasActivity(runtime.getRootSessionId()));
        String prompt = buildPrompt(plan, swarmOn);
        // 启动钩子可能给本轮补充了要求，放到任务正文前一起交给模型。
        if (startContext != null && !startContext.isBlank()) {
            prompt = "[SubagentStart]\n" + startContext.strip() + "\n\n" + prompt;
        }
        live.seedMessages(prior, prompt);
        // 先让控制台看见这一步，再把对话写回子会话。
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

    /** 只在本轮执行期间沿用父任务的撤销记录和推理强度设置。 */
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
            // 中断和运行异常留给外层分别处理，别把它们都报成快照关闭失败。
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

    /** 子会话历史保存失败只记日志，让子代理继续把本轮结果交给父任务。 */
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
