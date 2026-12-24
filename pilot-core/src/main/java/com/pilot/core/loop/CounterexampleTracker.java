package com.pilot.core.loop;

import java.util.LinkedHashSet;
import java.util.Set;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.AdversarialReasoningReviewer;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.ToolSupport;

/**
 * 一次只追踪一个对抗审查反例实验：核对请求发出后真实执行的结构化命令检查，防止纯文本回复替代实测。
 */
class CounterexampleTracker {
    final AdversarialReasoningReviewer.Experiment request; // 当前正在追踪的反例实验要求
    private final Set<String> pendingTasks = new LinkedHashSet<>(); // 主线后台启动、还在跑的命令 taskId
    String source = ""; // 命中复测的来源标签（含 callId，用于审计）
    String check = ""; // 最近一次命中的反例验证结果行

    CounterexampleTracker(AdversarialReasoningReviewer.Experiment request) {
        this.request = request;
    }

    /** 观察每一步工具执行：一旦代码又变了就清空旧证，只采信主线或只读 verifier 跑出的匹配命令 */
    void observe(ToolCall call, ToolExecutor.Outcome outcome) {
        // 只要期间改过文件或改动追踪不完整，之前的反例结果全部作废，必须重新测
        if (!outcome.changedPaths().isEmpty() || ToolResults.isChangeTrackingIncomplete(outcome.result())) {
            check = "";
            source = "";
            pendingTasks.clear();
            return;
        }

        // 后台启动的 run_command 先记下 taskId，等后面 command_status 拿到结果时再认领
        if (ToolNames.RUN_COMMAND.equals(call.name()) && outcome.status() == ToolExecutor.OutcomeStatus.RUNNING) {
            String task = ToolResults.commandTaskId(outcome.result());
            if (!task.isEmpty()) {
                pendingTasks.add(task);
            }
            return;
        }

        // 过滤无 callId、无检查项或嵌套沙箱失败的结果，避免拿无效输出充当实测证据
        if (call.callId() == null || call.callId().isBlank() || outcome.checks().isEmpty()
            || ToolResults.isNestedSandboxFailure(outcome.result())) {
            return;
        }
        String origin = sourceOf(call);
        if (origin.isEmpty()) {
            return;
        }

        // 比对结构化命令键：命中目标反例命令时记下可用通过证据或真实失败结果
        for (String line : outcome.checks()) {
            if (VerificationCheck.commandKey(line).equals(VerificationCheck.commandKey(request.testCommand()))) {
                check = outcome.usableEvidence() || VerificationCheck.isFailing(line) ? line : "";
                source = origin + call.callId();
            }
        }
    }

    /** 识别这次调用是否有资格提供反例证据：只认主线命令、主线待查任务、以及前景同步只读 verifier */
    private String sourceOf(ToolCall call) {
        if (ToolNames.RUN_COMMAND.equals(call.name())) {
            return "主线复测 ";
        }
        // 只认领当前会话自己挂起的后台任务，防串读其他会话的 command_status
        if (ToolNames.COMMAND_STATUS.equals(call.name()) && ToolSupport.stringArg(call.args(), "ownerSessionId") == null
            && pendingTasks.remove(ToolSupport.stringArg(call.args(), "taskId"))) {
            return "主线复测 ";
        }

        // verifier 必须是全新只读前台子代理，排除带写权限、隔离 worktree 或复用的代理，防止自导自演
        boolean verifier =
            ToolNames.SPAWN_AGENT.equals(call.name()) && "verifier".equals(ToolSupport.stringArg(call.args(), "agent"))
                && "read".equals(ToolSupport.stringArg(call.args(), "mode"))
                && !"all".equals(ToolSupport.stringArg(call.args(), "fork_turns"))
                && !"worktree".equals(ToolSupport.stringArg(call.args(), "isolation"))
                && !"true".equalsIgnoreCase(ToolSupport.stringArg(call.args(), "background"))
                && ToolSupport.stringArg(call.args(), "resumeAgentId") == null;
        return verifier ? "只读验证者复测 " : "";
    }
}
