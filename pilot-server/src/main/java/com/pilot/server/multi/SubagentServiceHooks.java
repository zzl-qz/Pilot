package com.pilot.server.multi;

import static com.pilot.server.multi.SubagentLiveState.emit;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.hook.HookTrustStore;
import com.pilot.core.hook.Hooks;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.multi.SubagentLiveState.ExecutionPlan;
import com.pilot.server.multi.SubagentLiveState.LiveAgent;
import com.pilot.server.multi.SubagentLiveState.RunSession;
import com.pilot.server.multi.SubagentService.RunContext;
import com.pilot.server.tool.WorkspaceToolFactory;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 子代理生命周期钩子协作者：负责组装载荷并触发 {@code SubagentStart} / {@code SubagentStop} 钩子，
 * 优先委托给父 {@link AgentLoop}，独立调用场景下按工作区钩子加载器降级执行。
 */
@Slf4j
class SubagentServiceHooks {

    private final WorkspaceToolFactory toolFactory; // 工作区路径解析与执行后端提供者
    private final Supplier<Function<Path, Hooks>> hooksLoaderProvider; // 动态读取钩子加载器（兼容测试接缝覆盖）
    private final Supplier<ExecutionBackends.Selection> hookExecutionOverrideProvider; // 动态读取钩子执行后端覆盖
    private volatile HookTrustStore hookTrustStore; // 可选钩子信任存储

    SubagentServiceHooks(WorkspaceToolFactory toolFactory, Supplier<Function<Path, Hooks>> hooksLoaderProvider,
        Supplier<ExecutionBackends.Selection> hookExecutionOverrideProvider) {
        this.toolFactory = Checks.isNotNull(toolFactory, "toolFactory 不能为空");
        this.hooksLoaderProvider = Checks.isNotNull(hooksLoaderProvider, "hooksLoaderProvider 不能为空");
        this.hookExecutionOverrideProvider =
            Checks.isNotNull(hookExecutionOverrideProvider, "hookExecutionOverrideProvider 不能为空");
    }

    void setHookTrustStore(HookTrustStore hookTrustStore) {
        this.hookTrustStore = hookTrustStore;
    }

    /** 开工前把实际目录和负责的文件告诉钩子，让它能分清新任务和续跑。 */
    Hooks.Result fireStartHook(RunContext ctx, RunSession runSession, ExecutionPlan plan) {
        // 分了独立工作树就用它的路径，父目录里的代码可能与这里不同。
        String effectiveWorkspace = plan.worktreePath() != null ? plan.worktreePath().toString() : ctx.workspace();
        Map<String, Object> payload = buildPayload(ctx, plan, effectiveWorkspace);
        payload.put("resuming", plan.resuming());
        payload.put("task", Texts.oneLine(plan.task(), 500));
        if (!plan.worktreeBranch().isEmpty()) {
            payload.put("worktree_branch", plan.worktreeBranch());
        }
        if (plan.worktreePath() != null) {
            payload.put("worktree_path", plan.worktreePath().toString());
        }
        // 只在分派了写入范围时传路径，避免把未指定误解成没有文件可改。
        if (!plan.ownedPaths().isEmpty()) {
            payload.put("owned_paths", List.copyOf(plan.ownedPaths()));
        }
        try {
            return fireHook(ctx, runSession, Hooks.Event.SUBAGENT_START, hookTarget(plan), payload, false);
        } catch (RuntimeException e) {
            log.warn("SubagentStart 钩子执行失败 agent={}: {}", plan.agentId(), e.getMessage());
            return Hooks.Result.NONE;
        }
    }

    /** 正常结束、取消和异常处理都有机会走到这里，同一轮停止钩子只触发一次。 */
    void fireStopHook(RunContext ctx, RunSession runSession, ExecutionPlan plan, LiveAgent live,
        StopHookSummary summary) {
        if (!live.stopHookFired.compareAndSet(false, true)) {
            return;
        }
        Map<String, Object> payload = buildPayload(ctx, plan, summary.getWorkspace());
        payload.put("status", summary.getStatus());
        payload.put("stop_reason", summary.getStopReason());
        payload.put("duration_ms", summary.getDurationMs());
        payload.put("summary", Texts.oneLine(summary.getSummary(), 500));
        payload.put("changed_files", List.copyOf(summary.getChangedFiles()));
        payload.put("checks", List.copyOf(summary.getChecks()));
        // 取消/中断路径进入 finally 时线程中断位可能仍置位，暂存清除以防钩子子进程 waitFor 立刻抛出 InterruptedException
        boolean wasInterrupted = Thread.interrupted();
        try {
            fireHook(ctx, runSession, Hooks.Event.SUBAGENT_STOP, hookTarget(plan), payload, true);
        } catch (RuntimeException e) {
            log.warn("SubagentStop 钩子执行失败 agent={}: {}", plan.agentId(), e.getMessage());
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 统一给开始和结束钩子携带父子会话、运行编号和实际工作目录。 */
    private Map<String, Object> buildPayload(RunContext ctx, ExecutionPlan plan, String workspace) {
        String agentType = !plan.role().isBlank() ? plan.role() : plan.mode();
        Map<String, Object> payload = new LinkedHashMap<>();
        // 旧脚本读 session_id 时仍拿到父会话，子会话另有自己的字段。
        payload.put("session_id", ctx.parentSessionId());
        payload.put("parent_session_id", ctx.parentSessionId());
        payload.put("child_session_id", plan.childSessionId());
        payload.put("run_id", Copies.text(ctx.parentRunId()));
        payload.put("agent_id", plan.agentId());
        payload.put("agent_name", plan.displayName());
        payload.put("role", plan.role());
        payload.put("agent_type", agentType);
        payload.put("mode", plan.mode());
        payload.put("isolation", plan.isolation());
        payload.put("workspace", workspace);
        payload.put("subagent_workspace", workspace);
        payload.put("depth", ctx.nesting().depth() + 1);
        payload.put("background", plan.background());
        return payload;
    }

    /** 有父任务的执行环境就复用它的钩子配置，独立运行时再从工作区加载。 */
    private Hooks.Result fireHook(RunContext ctx, RunSession runSession, Hooks.Event event, String target,
        Map<String, Object> payload, boolean nonInteractive) {
        // 钩子的进度也发到父会话，发送失败不妨碍钩子本身执行。
        Consumer<SessionEvent> hookEvents = hookEvent -> {
            try {
                emit(runSession, ctx.events(), hookEvent);
            } catch (RuntimeException emitError) {
                log.debug("子代理 {} 钩子侧通道事件发射跳过: {}", event, emitError.getMessage());
            }
        };
        AgentLoop parentLoop = ctx.parentLoop().get();
        if (parentLoop != null) {
            if (!parentLoop.hasHooks(event)) {
                return Hooks.Result.NONE;
            }
            return parentLoop.fireLifecycleHook(event, target, payload, hookEvents, nonInteractive);
        }
        // 没有父循环可借用时，自己准备权限检查、审批和执行环境。
        Path workspacePath = toolFactory.resolve(ctx.workspace());
        Function<Path, Hooks> loader = hooksLoaderProvider.get();
        Hooks hooks = loader == null ? null : loader.apply(workspacePath);
        if (hooks == null || !hooks.hasHooks(event) || ctx.permissionGate() == null) {
            return Hooks.Result.NONE;
        }
        ApprovalBroker broker = ctx.approvals() == null ? ApprovalBroker.denyAll() : ctx.approvals();
        ExecutionBackends.Selection override = hookExecutionOverrideProvider.get();
        ExecutionBackends.Selection execution = override != null ? override : toolFactory.executionSelection();
        ToolExecutor executor = new ToolExecutor(new ToolRegistry(), ctx.permissionGate(), broker).withHooks(hooks)
            .withHookExecution(execution).withHookTrustStore(hookTrustStore);
        // 停止钩子要在父任务取消后也能执行，此时不再等用户交互。
        Supplier<String> guard = nonInteractive ? () -> "" : () -> ctx.parentCancelled().getAsBoolean() ? "父运行已取消" : "";
        return executor.runLifecycleHook(event, target, payload, hookEvents, guard, nonInteractive);
    }

    /** 优先用角色名匹配钩子，临时派出的任务没有角色时改用显示名或读写模式。 */
    private static String hookTarget(ExecutionPlan plan) {
        if (!plan.role().isBlank()) {
            return plan.role();
        }
        if (!plan.displayName().isBlank()) {
            return plan.displayName();
        }
        return !plan.mode().isBlank() ? plan.mode() : "subagent";
    }

    @Getter
    static class StopHookSummary {

        private final String status; // 子代理终态（done / partial / failed / stopped）
        private final String stopReason; // 停止原因码
        private final String summary; // 结算摘要文本
        private final List<String> changedFiles; // 改动文件清单
        private final List<String> checks; // 已执行验证项清单
        private final String workspace; // 子代理最终工作目录
        private final long durationMs; // 执行耗时（毫秒）

        StopHookSummary(String status, String stopReason, String summary, List<String> changedFiles,
            List<String> checks, String workspace, long durationMs) {
            this.status = status;
            this.stopReason = stopReason;
            this.summary = summary;
            this.changedFiles = changedFiles;
            this.checks = checks;
            this.workspace = workspace;
            this.durationMs = durationMs;
        }
    }
}
