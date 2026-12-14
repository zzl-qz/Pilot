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
final class CounterexampleTracker {
    final AdversarialReasoningReviewer.Experiment request;
    private final Set<String> pendingTasks = new LinkedHashSet<>();
    String source = "";
    String check = "";

    CounterexampleTracker(AdversarialReasoningReviewer.Experiment request) {
        this.request = request;
    }

    void observe(ToolCall call, ToolExecutor.Outcome outcome) {
        if (!outcome.changedPaths().isEmpty() || ToolResults.isChangeTrackingIncomplete(outcome.result())) {
            check = "";
            source = "";
            pendingTasks.clear();
            return;
        }
        if (ToolNames.RUN_COMMAND.equals(call.name()) && outcome.status() == ToolExecutor.OutcomeStatus.RUNNING) {
            String task = ToolResults.commandTaskId(outcome.result());
            if (!task.isEmpty()) {
                pendingTasks.add(task);
            }
            return;
        }
        if (call.callId() == null || call.callId().isBlank() || outcome.checks().isEmpty()
            || ToolResults.isNestedSandboxFailure(outcome.result())) {
            return;
        }
        String origin = sourceOf(call);
        if (origin.isEmpty()) {
            return;
        }
        for (String line : outcome.checks()) {
            if (VerificationCheck.commandKey(line).equals(VerificationCheck.commandKey(request.testCommand()))) {
                check = outcome.usableEvidence() || VerificationCheck.isFailing(line) ? line : "";
                source = origin + call.callId();
            }
        }
    }

    private String sourceOf(ToolCall call) {
        if (ToolNames.RUN_COMMAND.equals(call.name())) {
            return "主线复测 ";
        }
        if (ToolNames.COMMAND_STATUS.equals(call.name()) && ToolSupport.stringArg(call.args(), "ownerSessionId") == null
            && pendingTasks.remove(ToolSupport.stringArg(call.args(), "taskId"))) {
            return "主线复测 ";
        }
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
