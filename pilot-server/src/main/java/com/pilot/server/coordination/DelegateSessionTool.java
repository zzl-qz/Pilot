package com.pilot.server.coordination;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.pilot.core.coordination.CoordinationRefusedException;
import com.pilot.core.coordination.DelegationPatrolRecord;
import com.pilot.core.message.ToolNames;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolResult;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;
import com.pilot.server.coordination.CoordinationWatchdog.WatchdogStatus;
import com.pilot.server.coordination.SessionDelegationOrchestrator.CollectResult;
import com.pilot.server.coordination.SessionDelegationOrchestrator.DelegationReport;
import com.pilot.server.coordination.SessionDelegationOrchestrator.DelegationView;
import com.pilot.server.coordination.SessionDelegationOrchestrator.DispatchRequest;
import com.pilot.server.coordination.SessionDelegationOrchestrator.MergeResult;
import com.pilot.server.coordination.SessionDelegationOrchestrator.PatrolSummary;
import com.pilot.server.coordination.SessionDelegationOrchestrator.SteerResult;

/**
 * 主会话用 {@code delegate_session} 把工作交给另一个会话。
 * 派出后用委派编号追踪进度、调整要求、收回结果，隔离分支的改动需要另行合并。
 */
@ToolMeta(name = ToolNames.DELEGATE_SESSION, readOnly = false)
public class DelegateSessionTool extends BoundTool<DelegateSessionTool.Args> {

    private static final Set<String> READ_ONLY_ACTIONS = Set.of("status", "collect", "patrol"); // 只读动作集合
    private static final PromptLibrary PROMPTS = PromptLibrary.standard(); // 内置提示词模板库

    public record Args(
        @Param(
            desc = "操作类型：dispatch 派发任务到已有或新建真实可见会话 | status 查看当前主会话委派态势与看门狗健康指标"
                + " | collect 收集指定或全部子会话产出与变更清单 | steer 向执行会话发送实时纠偏指令 | cancel 取消委派并中止目标会话"
                + " | merge 安全合并已完成隔离 worktree 子会话分支到主工作区 | patrol 立即执行一次看门狗巡检",
            enumValues = {
                "dispatch", "status", "collect", "steer", "cancel", "merge", "patrol"}) String action,
        @Param(desc = "dispatch 时可选复用已有同作用域会话的 sessionId；留空则自动创建真实可见子会话", required = false) String worker_session_id,
        @Param(desc = "collect / steer / cancel / merge 时的委派 ID（collect 留空表示汇总全部子会话）",
            required = false) String delegation_id,
        @Param(desc = "dispatch 时的任务与子会话标题", required = false) String title,
        @Param(desc = "dispatch 时的清晰任务目标", required = false) String objective,
        @Param(desc = "dispatch 时的验收标准与测试要求", required = false) String acceptance_criteria,
        @Param(desc = "dispatch 新建子会话时是否创建独立 git worktree 隔离目录（默认 false）", required = false) Boolean isolated_worktree,
        @Param(desc = "dispatch 时是否在执行会话异常中断时允许看门狗有界自动重试（默认 true）", required = false) Boolean auto_retry,
        @Param(desc = "dispatch 时可选指定的技能名", required = false) String skill,
        @Param(desc = "dispatch 时可选指定的模型配置档 ID", required = false) String model_profile_id,
        @Param(desc = "steer 时发送给执行会话的实时纠偏指令", required = false) String message,
        @Param(desc = "cancel 时的取消原因说明", required = false) String reason){
    }

    private final SessionDelegationOrchestrator orchestrator; // 和页面共用同一套委派规则
    private final CoordinationWatchdog watchdog; // 可选主动看门狗实例
    private final String masterSessionId; // 由当前对话确定，模型不能另选发起方

    public DelegateSessionTool(SessionDelegationOrchestrator orchestrator, CoordinationWatchdog watchdog,
        String masterSessionId) {
        super(Args.class);
        this.orchestrator = Checks.isNotNull(orchestrator, "orchestrator 不能为空");
        this.watchdog = watchdog;
        this.masterSessionId = Checks.isNotNull(masterSessionId, "masterSessionId 不能为空");
    }

    @Override
    public String description() {
        return PROMPTS.render("tools/delegate_session", Map.of()).strip();
    }

    /** 只有明确列入只读列表的动作才能按只读处理，没传动作时不能默认放行。 */
    @Override
    public boolean readOnly(Map<String, Object> rawArgs) {
        if (rawArgs == null) {
            return false;
        }
        Object raw = rawArgs.get("action");
        if (raw == null) {
            return false;
        }
        return READ_ONLY_ACTIONS.contains(raw.toString().trim().toLowerCase(Locale.ROOT));
    }

    @Override
    public String execute(Args args) {
        return executeResult(args).text();
    }

    /** 把主会话这次要求的操作交给对应入口，返回模型能够接着处理的结果。 */
    @Override
    public ToolResult executeResult(Args args) {
        String action = args == null || args.action() == null ? "" : args.action().trim().toLowerCase(Locale.ROOT);
        if (action.isEmpty()) {
            return ToolResult
                .text("ERROR: action 不能为空（可选：dispatch / status / collect / steer / cancel / merge / patrol）");
        }
        try {
            // 查询、纠正和合并针对的都是绑定当前工具的主会话名下的委派。
            return switch (action) {
                case "dispatch" -> ToolResult.text(handleDispatch(args));
                case "status" -> ToolResult.text(handleStatus());
                case "collect" -> ToolResult.text(handleCollect(args));
                case "steer" -> ToolResult.text(handleSteer(args));
                case "cancel" -> ToolResult.text(handleCancel(args));
                case "merge" -> ToolResult.text(handleMerge(args));
                case "patrol" -> ToolResult.text(handlePatrol());
                default -> ToolResult.text("ERROR: 不支持的 action=" + action);
            };
        } catch (CoordinationRefusedException e) {
            // 被规则拒绝时留下原因码，方便主会话判断该换做法还是先等条件满足。
            return ToolResult.text("REFUSED[" + e.code() + "]: " + e.getMessage());
        } catch (RuntimeException e) {
            String msg =
                e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
            return ToolResult.text("ERROR: 多会话委派操作失败：" + msg);
        }
    }

    /** 任务目标是必填项，执行会话可以指定现有的，也可以让服务新建。 */
    private String handleDispatch(Args args) {
        String objective = args.objective() == null ? "" : args.objective().strip();
        if (objective.isEmpty()) {
            return "ERROR: dispatch 必须提供 objective";
        }
        // 没特别说明就允许中断后重试，只有明确要求才单独建工作目录。
        DispatchRequest request = DispatchRequest.of(masterSessionId, args.worker_session_id(), args.title(), objective)
            .withCriteria(args.acceptance_criteria()).withOptions(Boolean.TRUE.equals(args.isolated_worktree()),
                args.auto_retry() == null || args.auto_retry(), args.skill(), args.model_profile_id());
        DelegationView view = orchestrator.dispatch(request);
        StringBuilder sb = new StringBuilder();
        sb.append("已派发多会话委派任务：\n");
        // 委派编号用于后续纠正和收集，执行会话编号用于找到实际对话。
        sb.append("- delegation_id: ").append(view.id()).append('\n');
        sb.append("- worker_session_id: ").append(view.workerSessionId());
        if (view.workerTitle() != null) {
            sb.append("（").append(view.workerTitle()).append('）');
        }
        sb.append('\n');
        sb.append("- 状态: ").append(view.status().name()).append(" | 工作区: ").append(view.workspace());
        if (view.worktreeIsolated()) {
            sb.append("（独立 worktree）");
        }
        sb.append('\n');
        sb.append("- 守护策略: autoRetry=").append(view.autoRetry()).append(" (maxRetries=").append(view.maxRetries())
            .append(", maxNudges=").append(view.maxNudges()).append(")\n");
        sb.append("提示：看门狗将自动监控执行会话并在完成/异常/停滞时自动唤醒本主会话，请勿轮询空转。");
        return sb.toString();
    }

    /** 先列本会话派出去的任务，再补上整个巡检服务的运行情况。 */
    private String handleStatus() {
        List<DelegationView> views = orchestrator.listMasterViews(masterSessionId);
        StringBuilder sb = new StringBuilder("主会话委派态势（master=").append(masterSessionId).append("）：\n");
        appendDelegationViews(sb, views);
        if (watchdog == null) return sb.toString().strip();
        WatchdogStatus ws = watchdog.status();
        sb.append("看门狗健康：enabled=").append(ws.enabled()).append(", intervalMs=").append(ws.intervalMs())
            .append(", stallTimeoutSeconds=").append(ws.stallTimeoutSeconds()).append(", totalPatrols=")
            .append(ws.totalPatrols()).append(", activeDelegations=").append(ws.activeDelegations())
            .append(", stalledDelegations=").append(ws.stalledDelegations()).append(", totalNudges=")
            .append(ws.totalNudges()).append(", totalAutoRetries=").append(ws.totalAutoRetries())
            .append(", totalMasterWakeups=").append(ws.totalMasterWakeups());
        return sb.toString().strip();
    }

    /** 逐条列出已用和允许的重试、催办次数，方便判断还会不会自动跟进。 */
    private static void appendDelegationViews(StringBuilder sb, List<DelegationView> views) {
        if (views.isEmpty()) {
            sb.append("- 当前无委派记录。\n");
            return;
        }
        for (DelegationView view : views) {
            sb.append("- [").append(view.id()).append("] 「").append(view.title()).append("」→ ")
                .append(view.workerSessionId()).append(" | 状态=").append(view.status().name()).append(" | 重试=")
                .append(view.retryCount()).append('/').append(view.maxRetries()).append(" | 催办=")
                .append(view.nudgeCount()).append('/').append(view.maxNudges());
            if (view.errorDetail() != null) sb.append(" | 说明=").append(view.errorDetail());
            sb.append('\n');
        }
    }

    /** 收回执行会话的最新产出，连同实际改了什么、做过什么验证一起报告。 */
    private String handleCollect(Args args) {
        CollectResult result = orchestrator.collect(masterSessionId, args.delegation_id());
        if (result.items().isEmpty()) {
            return "当前没有可收集的子会话委派记录。";
        }
        StringBuilder sb = new StringBuilder("多会话委派收集结果（共 ").append(result.items().size()).append(" 项）：\n");
        for (DelegationReport report : result.items()) {
            DelegationView v = report.delegation();
            sb.append("### [").append(v.id()).append("] ").append(v.title()).append(" (worker=")
                .append(v.workerSessionId()).append(")\n");
            // 委派进度、会话是否还在跑、验证是否通过是三件不同的事。
            sb.append("- 委派状态: ").append(v.status().name()).append(" | 会话状态: ").append(report.workerStatus())
                .append(" | 验证: ").append(report.verificationStatus()).append(" | 重试: ").append(v.retryCount())
                .append('/').append(v.maxRetries()).append(" | 催办: ").append(v.nudgeCount()).append('/')
                .append(v.maxNudges()).append('\n');
            if (!report.latestReplySummary().isEmpty()) {
                sb.append("- 最新产出摘要: ").append(report.latestReplySummary()).append('\n');
            }
            // 变更文件和执行过的检查单独列出，便于逐项对照验收条件。
            if (report.changedFileCount() > 0) {
                sb.append("- 变更文件（").append(report.changedFileCount()).append("）: ")
                    .append(String.join(", ", report.changedFiles())).append('\n');
            }
            if (!report.checks().isEmpty()) {
                sb.append("- 已执行校验: ").append(String.join("; ", report.checks())).append('\n');
            }
            if (v.errorDetail() != null) {
                sb.append("- 异常/说明: ").append(v.errorDetail()).append('\n');
            }
        }
        return sb.toString().strip();
    }

    /** 把纠正内容发给指定委派，返回是否送达，不能只凭发过消息就算对方收到。 */
    private String handleSteer(Args args) {
        String id = args.delegation_id() == null ? "" : args.delegation_id().strip();
        String message = args.message() == null ? "" : args.message().strip();
        if (id.isEmpty() || message.isEmpty()) {
            return "ERROR: steer 必须同时提供 delegation_id 与 message";
        }
        SteerResult res = orchestrator.steer(masterSessionId, id, message);
        return "已向委派 " + res.delegation().id() + "（会话 " + res.delegation().workerSessionId() + "）投递纠偏指令（delivered="
            + res.delivered() + "，当前状态=" + res.delegation().status().name() + "）。";
    }

    /** 用委派编号请求取消，交给服务查出应该停止的会话。 */
    private String handleCancel(Args args) {
        String id = args.delegation_id() == null ? "" : args.delegation_id().strip();
        if (id.isEmpty()) {
            return "ERROR: cancel 必须提供 delegation_id";
        }
        DelegationView cancelled = orchestrator.cancel(masterSessionId, id, args.reason());
        return "已取消委派 " + cancelled.id() + "（执行会话 " + cancelled.workerSessionId() + " 已请求中止并释放文件占用，状态="
            + cancelled.status().name() + "）。";
    }

    /** 请求合并指定委派的独立分支，把成功或冲突详情带回主会话。 */
    private String handleMerge(Args args) {
        String id = args.delegation_id() == null ? "" : args.delegation_id().strip();
        if (id.isEmpty()) {
            return "ERROR: merge 必须提供 delegation_id";
        }
        MergeResult res = orchestrator.merge(masterSessionId, id);
        StringBuilder sb = new StringBuilder();
        // 成功时保留分支方向，方便核对是哪份改动合进了哪里。
        if (res.merged()) {
            sb.append("已安全合并子会话 worktree 分支：\n");
            sb.append("- 分支: ").append(res.branch()).append(" → ").append(res.targetBranch()).append('\n');
            sb.append("- 摘要: ").append(res.summary());
        } else {
            sb.append("CONFLICT: 合并子会话 worktree 分支存在冲突，已自动执行 git merge --abort 恢复主工作区干净状态：\n");
            sb.append("- 分支: ").append(res.branch()).append(" → ").append(res.targetBranch()).append('\n');
            // 冲突时列出具体文件，让主会话能针对这些位置继续处理。
            sb.append("- 冲突文件: ").append(String.join(", ", res.conflictFiles())).append('\n');
            sb.append("- 说明: ").append(res.summary());
        }
        return sb.toString();
    }

    /** 没有定时巡检服务时仍可手动检查委派，完整巡检还会清理过期的协调记录。 */
    private String handlePatrol() {
        if (watchdog == null) {
            PatrolSummary summary =
                orchestrator.patrolDelegations(SessionDelegationOrchestrator.DEFAULT_STALL_TIMEOUT, true);
            return "巡检完成：检查委派 " + summary.delegationsChecked() + " 项，催办 " + summary.nudgesSent() + " 次，重试 "
                + summary.autoRetriesTriggered() + " 次，唤醒主会话 " + summary.masterWakeupsTriggered() + " 次。";
        }
        DelegationPatrolRecord rec = watchdog.patrolNow();
        return rec.summary() + "（耗时 " + rec.durationMs() + "ms，时间 " + rec.timestamp() + "）";
    }
}
