package com.pilot.server.multi;

import static com.pilot.server.multi.SubagentLiveState.awaitOne;
import static com.pilot.server.multi.SubagentLiveState.awaitQuietly;
import static com.pilot.server.multi.SubagentPolicySupport.abbreviate;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;

import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.multi.profile.AgentProfile;
import com.pilot.core.multi.swarm.SwarmBoardService;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.tool.ToolResult;
import com.pilot.kit.util.Checks;
import com.pilot.server.multi.JdbcSubagentStore.SubagentRecord;
import com.pilot.server.multi.SubagentLiveState.ExecutionPlan;
import com.pilot.server.multi.SubagentLiveState.LiveAgent;
import com.pilot.server.multi.SubagentLiveState.RunSession;
import com.pilot.server.multi.SubagentLiveState.SubagentOutcome;
import com.pilot.server.multi.SubagentService.RunContext;
import com.pilot.server.multi.SubagentService.SpawnRequest;
import com.pilot.server.multi.SubagentServiceWorktrees.WorkspaceAllocation;

import lombok.Getter;

/**
 * 子代理生命周期管理协作者：负责参数与策略校验、模型路由选择、持久化子会话创建、
 * 派生新子代理、向已有子代理发送纠偏/续跑消息、关闭中止以及按父会话级联清理。
 */
class SubagentServiceLifecycle {

    private final SessionService sessions; // 可选会话服务（创建与管理真实子会话）
    private final ConversationRepository conversations; // 可选对话历史仓储（用于继承父历史）
    private final JdbcSubagentStore store; // 子代理元数据存储
    private final SubagentServiceRegistry registry; // 在途子代理与运行配额注册表
    private final SubagentServiceWorktrees worktrees; // Worktree 分配与清理协作者
    private final SubagentServiceRunner runner; // 执行启动器
    private final Supplier<SwarmBoardService> swarmBoardProvider; // 动态读取可选蜂群消息板

    SubagentServiceLifecycle(SessionService sessions, ConversationRepository conversations, JdbcSubagentStore store,
        SubagentServiceRegistry registry, SubagentServiceWorktrees worktrees, SubagentServiceRunner runner,
        Supplier<SwarmBoardService> swarmBoardProvider) {
        this.sessions = sessions;
        this.conversations = conversations;
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.registry = Checks.isNotNull(registry, "registry 不能为空");
        this.worktrees = Checks.isNotNull(worktrees, "worktrees 不能为空");
        this.runner = Checks.isNotNull(runner, "runner 不能为空");
        this.swarmBoardProvider = Checks.isNotNull(swarmBoardProvider, "swarmBoardProvider 不能为空");
    }

    /** 查询同父会话下持久化子代理的模式（read / write），供 SpawnAgentTool.readOnly 预检 resume_agent_id。 */
    String findMode(String parentSessionId, String rawAgentId) {
        String agentId = SubagentSupport.text(rawAgentId);
        if (agentId.isEmpty() || parentSessionId == null || parentSessionId.isBlank()) {
            return "";
        }
        SubagentRecord record = store.find(agentId).orElse(null);
        if (record == null || !parentSessionId.equals(record.parentSessionId())) {
            return "";
        }
        return SubagentSupport.text(record.mode()).toLowerCase(Locale.ROOT);
    }

    /** 派生新子代理（或兼容 resumeAgentId 续跑已有子代理）。 */
    ToolResult spawn(RunContext ctx, SpawnRequest req) {
        String task = req == null ? "" : SubagentSupport.text(req.task());
        if (task.isBlank()) {
            return ToolResult.text("ERROR: task 不能为空");
        }
        String resumeId = SubagentSupport.text(req.resumeAgentId());
        if (!resumeId.isEmpty()) {
            return sendMessage(ctx, resumeId, task, !req.background());
        }
        if (!ctx.nesting().canSpawnMore()) {
            return ToolResult.text("ERROR: 已达到子 Agent 最大派生深度上限（" + ctx.nesting().maxDepth() + " 层），禁止继续递归派生。");
        }

        String agentName = SubagentSupport.text(req.agent());
        AgentProfile profile = agentName.isEmpty() ? null : ctx.profiles().find(agentName).orElse(null);
        if (!agentName.isEmpty() && profile == null) {
            String available = ctx.profiles().nameListText();
            return ToolResult
                .text("ERROR: 引用的代理 " + agentName + " 不存在（可用：" + (available.isEmpty() ? "无" : available) + "）");
        }

        String explicitMode = SubagentSupport.text(req.mode()).toLowerCase(Locale.ROOT);
        if (!explicitMode.isEmpty() && !"read".equals(explicitMode) && !"write".equals(explicitMode)) {
            return ToolResult.text("ERROR: mode 只支持 read 或 write，收到：" + explicitMode);
        }
        String mode =
            !explicitMode.isEmpty() ? explicitMode : (profile != null && profile.writable() ? "write" : "read");
        if (profile != null && !profile.writable() && "write".equals(mode)) {
            return ToolResult.text("ERROR: 代理 " + agentName + " 配置为只读（writable=false），禁止以 write 模式运行");
        }
        if (ctx.planMode() && "write".equals(mode)) {
            return ToolResult.text("ERROR: 当前处于只读 Plan 模式，禁止派生可写子代理");
        }
        if ("write".equals(mode) && !ctx.nesting().writesAllowed().getAsBoolean()) {
            return ToolResult.text("ERROR: [工作流硬门禁] 当前尚未通过编码前计划审批，禁止派生可写子代理。");
        }

        String explicitIsolation = SubagentSupport.text(req.isolation()).toLowerCase(Locale.ROOT);
        if (!explicitIsolation.isEmpty() && !"none".equals(explicitIsolation)
            && !"worktree".equals(explicitIsolation)) {
            return ToolResult.text("ERROR: isolation 只支持 none 或 worktree，收到：" + explicitIsolation);
        }
        String isolation = "read".equals(mode) ? "none" : (!explicitIsolation.isEmpty() ? explicitIsolation
            : (profile != null && profile.wantsWorktree() ? "worktree" : "none"));

        ModelSelection modelSelection =
            resolveModel(ctx, SubagentSupport.text(req.model()), profile == null ? "" : profile.model());
        if (modelSelection.getError() != null) {
            return ToolResult.text("ERROR: " + modelSelection.getError());
        }

        RunSession runSession = registry.sessionFor(ctx.parentRunId());
        int spawnCount = runSession.runSpawns.incrementAndGet();
        if (spawnCount > ctx.budget().maxSpawnsPerRun()) {
            runSession.runSpawns.decrementAndGet();
            return ToolResult.text(
                "ERROR: 本轮子代理派生次数已达到 " + ctx.budget().maxSpawnsPerRun() + " 次；请先汇总已有子代理结论或复用于 send_agent_message。");
        }

        String agentId = "agent_" + UUID.randomUUID().toString().substring(0, 8);
        List<String> ownedPaths = req.ownedPaths();
        WorkspaceAllocation allocation = worktrees.allocateForSpawn(ctx, mode, isolation, agentId, ownedPaths);
        if (allocation.getError() != null) {
            runSession.runSpawns.decrementAndGet();
            return ToolResult.text("ERROR: " + allocation.getError());
        }

        String displayName = SubagentSupport.text(req.name()).isEmpty() ? agentName : SubagentSupport.text(req.name());
        String childWorkspace =
            allocation.getWorktreePath() != null ? allocation.getWorktreePath().toString() : ctx.workspace();
        String childSessionId = createChildSession(ctx, displayName, task, childWorkspace,
            "all".equals(SubagentSupport.text(req.forkTurns())));
        String now = Instant.now().toString();
        SubagentRecord initial = new SubagentRecord(agentId, ctx.parentSessionId(), childSessionId, ctx.parentRunId(),
            displayName, agentName, mode, allocation.getIsolation(), childWorkspace,
            allocation.getWorktreePath() == null ? "" : allocation.getWorktreePath().toString(),
            allocation.getWorktreeBranch(), task, "running", "", "", List.of(), List.of(), req.background(), now, now,
            null, ownedPaths);
        store.save(initial);

        ExecutionPlan plan = new ExecutionPlan(agentId, childSessionId, displayName, agentName, profile, mode,
            allocation.getIsolation(), allocation.getWorktreePath(), allocation.getWorktreeBranch(), task, false,
            req.background(), allocation.isSharedWriterAcquired(), modelSelection.getClient(), initial, ownedPaths,
            allocation.getDowngradeNote());
        return runner.launch(ctx, runSession, plan);
    }

    /** 向已有子代理发消息：运行中投递实时纠偏，空闲/已完成则恢复持久化子会话与原 Worktree 继续执行。 */
    ToolResult sendMessage(RunContext ctx, String rawAgentId, String rawMessage, boolean wait) {
        String agentId = SubagentSupport.text(rawAgentId);
        String message = SubagentSupport.text(rawMessage);
        if (agentId.isEmpty()) {
            return ToolResult.text("ERROR: agent_id 不能为空");
        }
        if (message.isEmpty()) {
            return ToolResult.text("ERROR: message 不能为空");
        }
        ToolResult steered = trySteerLiveAgent(ctx, agentId, message, wait);
        if (steered != null) return steered;

        SubagentRecord existing = store.find(agentId).orElse(null);
        if (existing == null || !existing.parentSessionId().equals(ctx.parentSessionId())) {
            return ToolResult.text(
                "ERROR: 没有找到属于当前会话的子代理 " + agentId + registry.availableAgentsHint(ctx.parentSessionId()));
        }
        if (ctx.planMode() && "write".equals(existing.mode())) {
            return ToolResult.text("ERROR: 当前处于只读 Plan 模式，无法恢复可写子代理 " + agentId);
        }
        if ("write".equals(existing.mode()) && !ctx.nesting().writesAllowed().getAsBoolean()) {
            return ToolResult.text("ERROR: [工作流硬门禁] 当前尚未通过编码前计划审批，无法恢复可写子代理 " + agentId);
        }

        AgentProfile profile = existing.role().isEmpty() ? null : ctx.profiles().find(existing.role()).orElse(null);
        ModelSelection modelSelection = resolveModel(ctx, "", profile == null ? "" : profile.model());
        if (modelSelection.getError() != null) {
            return ToolResult.text("ERROR: " + modelSelection.getError());
        }

        WorkspaceAllocation allocation = worktrees.allocateForResume(ctx, existing, agentId);
        if (allocation.getError() != null) {
            return ToolResult.text("ERROR: " + allocation.getError());
        }

        String effectiveWorkspace =
            allocation.getWorktreePath() != null ? allocation.getWorktreePath().toString() : ctx.workspace();
        SubagentRecord updated = existing.withRunning(ctx.parentRunId(), message, effectiveWorkspace,
            allocation.getWorktreePath() == null ? "" : allocation.getWorktreePath().toString(),
            allocation.getWorktreeBranch(), !wait);
        store.save(updated);

        RunSession runSession = registry.sessionFor(ctx.parentRunId());
        ExecutionPlan plan = new ExecutionPlan(agentId, existing.childSessionId(), existing.name(), existing.role(),
            profile, existing.mode(), allocation.getIsolation(), allocation.getWorktreePath(),
            allocation.getWorktreeBranch(), message, true, !wait, allocation.isSharedWriterAcquired(),
            modelSelection.getClient(), updated, existing.ownedPaths(), allocation.getDowngradeNote());
        return runner.launch(ctx, runSession, plan);
    }

    /** 停止运行中的子代理或关闭空闲子代理；可选择是否同时丢弃其未合入的 Worktree 分支。 */
    ToolResult closeAgent(String parentSessionId, String rawAgentId, boolean discardWorktree) {
        String agentId = SubagentSupport.text(rawAgentId);
        if (agentId.isEmpty()) {
            return ToolResult.text("ERROR: agent_id 不能为空");
        }
        SubagentRecord record = store.find(agentId).orElse(null);
        if (record == null || !record.parentSessionId().equals(parentSessionId)) {
            return ToolResult
                .text("ERROR: 没有找到属于当前会话的子代理 " + agentId + registry.availableAgentsHint(parentSessionId));
        }

        LiveAgent live = registry.findLive(agentId);
        boolean wasRunning = live != null && !live.completion.isDone();
        if (!stopLiveIfPresent(live)) {
            return ToolResult.text("已请求中止子代理 " + agentId + "，仍在等待执行退出。独立工作区已保留，退出后可再次清理。");
        }
        record = store.find(agentId).orElse(record);

        String worktreeNote = worktrees.closeWorktree(record, discardWorktree);
        markStoppedIfRunning(parentSessionId, agentId, record);
        String prefix = wasRunning ? "已中止运行中的子代理 " + agentId : "已关闭子代理 " + agentId;
        return ToolResult.text(worktreeNote.isEmpty() ? prefix + "。" : prefix + "。" + worktreeNote);
    }

    private ToolResult trySteerLiveAgent(RunContext ctx, String agentId, String message, boolean wait) {
        LiveAgent live = registry.findLive(agentId);
        if (live == null || !live.parentSessionId.equals(ctx.parentSessionId())) return null;
        // 投递与循环收口抢同一把锁：成功则必被本轮消费，否则等待落盘后转入持久化恢复分支
        if (live.completion.isDone() || !live.offerSteering(Message.user(message))) {
            awaitQuietly(live, 30_000L);
            return null;
        }
        if (!wait) {
            return ToolResult.text("已向运行中的子代理 " + agentId + " 发送实时纠偏消息，将在下一步生效。可继续推进或调用 wait_agents 等待结果。");
        }
        SubagentOutcome outcome = awaitOne(live, ctx.parentCancelled(), 300);
        if (outcome == null) return ToolResult.text("ERROR: 等待子代理 " + agentId + " 响应超时或父运行已取消。");
        return outcome.toolResult();
    }

    private static boolean stopLiveIfPresent(LiveAgent live) {
        if (live == null) return true;
        live.cancel();
        awaitQuietly(live, 5_000L);
        return live.completion.isDone();
    }

    private void markStoppedIfRunning(String parentSessionId, String agentId, SubagentRecord record) {
        if (!"running".equals(record.status())) return;
        SubagentRecord stopped = record.withFinished("stopped", "CANCELLED",
            record.summary().isBlank() ? "子代理已手动中止。" : record.summary(), record.changedFiles(), record.checks(),
            record.workspace(), record.worktreePath(), record.worktreeBranch());
        store.save(stopped);
        SwarmBoardService swarmBoard = swarmBoardProvider.get();
        if (swarmBoard != null) {
            swarmBoard.releaseOwnedTasks(parentSessionId, agentId, "子代理 " + agentId + " 已手动关闭，任务已自动释放回 open");
        }
    }

    /** 删除父会话时联动中止并清理全部直接与嵌套子代理元数据。 */
    void deleteByParentSession(String parentSessionId) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return;
        }
        registry.removeCoordinator(parentSessionId);
        registry.cancelSessionAgents(parentSessionId, 3_000L);
        registry.clearSharedWriters(parentSessionId);
        List<SubagentRecord> directRecords = store.listByParentSession(parentSessionId);
        store.deleteByParentSession(parentSessionId);
        for (SubagentRecord child : directRecords) {
            if (child.childSessionId() != null && !child.childSessionId().isBlank()) {
                store.deleteByParentSession(child.childSessionId());
            }
        }
    }

    private ModelSelection resolveModel(RunContext ctx, String requestedModel, String profileModel) {
        String desired = !requestedModel.isEmpty() ? requestedModel : profileModel;
        if (!desired.isEmpty()) {
            ModelClient found = ctx.alternateModels().get(desired);
            if (found == null) {
                found = ctx.routedModels().apply(desired);
            }
            if (found == null) {
                String names = String.join("、", ctx.alternateModels().keySet());
                return new ModelSelection(null,
                    "模型 " + desired + " 未配置（可用：" + (names.isEmpty() ? "仅父模型" : names) + "）");
            }
            return new ModelSelection(found, null);
        }
        try {
            return new ModelSelection(
                SubagentSupport.resolveRoutedClient(ctx.defaultClient(), ctx.childRoute().get(), ctx.routedModels()),
                null);
        } catch (IllegalStateException e) {
            return new ModelSelection(null, e.getMessage());
        }
    }

    private String createChildSession(RunContext ctx, String displayName, String task, String childWorkspace,
        boolean inheritParentHistory) {
        if (sessions == null) {
            return "";
        }
        String parentProjectId = sessions.find(ctx.parentSessionId()).map(Session::projectId).orElse(null);
        String title =
            displayName != null && !displayName.isBlank() ? "子代理 · " + displayName : "子代理 · " + abbreviate(task, 24);
        Session child = sessions.createSession(title, childWorkspace, parentProjectId, false, ctx.parentSessionId());
        if (!inheritParentHistory || conversations == null) return child.id();
        List<Message> parentMessages = ctx.parentHistory().get();
        if (parentMessages != null && !parentMessages.isEmpty()) conversations.save(child.id(), parentMessages);
        return child.id();
    }

    @Getter
    private static class ModelSelection {

        private final ModelClient client; // 选中的模型客户端
        private final String error; // 路由失败说明（成功为 null）

        private ModelSelection(ModelClient client, String error) {
            this.client = client;
            this.error = error;
        }
    }
}
