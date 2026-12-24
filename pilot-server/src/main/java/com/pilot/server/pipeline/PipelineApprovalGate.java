package com.pilot.server.pipeline;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import com.pilot.core.event.ApprovalDecision;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.PipelineUpdated;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.PermissionTier;
import com.pilot.kit.util.Checks;
import com.pilot.server.pipeline.PipelineLiveState.RunContext;
import com.pilot.server.pipeline.PipelineRunner.CommandExecutor;
import com.pilot.server.pipeline.PipelineRunner.CommandOutcome;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 整条流水线、特定步骤和高危命令可以分别要求确认。
 * 一次同意只对应当前的审批编号，后面的高危命令仍要另问。
 */
@Slf4j
class PipelineApprovalGate {

    @Getter
    static class ApprovalSpec {
        private final String prompt; // 审批提示文案
        private final String safetyTier; // 安全等级标识
        private final String reversibilityNote; // 可逆性与风险说明
        private final Map<String, Object> extraArgs; // 附加审批上下文参数

        ApprovalSpec(String prompt, String safetyTier, String reversibilityNote, Map<String, Object> extraArgs) {
            this.prompt = prompt;
            this.safetyTier = safetyTier;
            this.reversibilityNote = reversibilityNote;
            this.extraArgs = extraArgs == null ? Map.of() : Map.copyOf(extraArgs);
        }
    }

    @Getter
    static class ApprovalOutcome {
        private final boolean approved; // 是否批准通过
        private final String reason; // 拒绝原因（批准或未填写时为空串）

        ApprovalOutcome(boolean approved, String reason) {
            this.approved = approved;
            this.reason = reason == null ? "" : reason;
        }

        String message(String prefix) {
            return reason.isBlank() ? prefix : prefix + "：" + reason;
        }
    }

    private final PipelineLiveState liveState; // 实时快照与事件发布账本

    PipelineApprovalGate(PipelineLiveState liveState) {
        this.liveState = Checks.isNotNull(liveState, "liveState 不能为空");
    }

    /** 发起一次确认，等用户作出选择后用同一个编号通知界面。 */
    ApprovalOutcome requestApproval(RunContext ctx, int stepIndex, String stepName, String stepType, int attempt,
        ApprovalSpec spec) {
        if (ctx.getApprovals() == null) {
            return new ApprovalOutcome(false, "未配置审批通道");
        }
        String callId = "pipe_" + UUID.randomUUID();
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("pipelineId", ctx.getPipelineId());
        args.put("pipelineName", ctx.getDefinition().name());
        args.put("stepIndex", stepIndex);
        args.put("stepName", stepName);
        args.put("safetyTier", spec.getSafetyTier());
        args.putAll(spec.getExtraArgs());
        Map<String, Object> immutableArgs = Map.copyOf(args);

        // 先登记等待结果的位置再弹出审批，用户立即点确认也能收到。
        CompletableFuture<Boolean> decision = ctx.getApprovals().register(ctx.getSessionId(), callId,
            ToolNames.RUN_PIPELINE, spec.getPrompt(), immutableArgs);
        ctx.getEvents().accept(new ApprovalRequired(callId, ToolNames.RUN_PIPELINE, spec.getPrompt(), immutableArgs,
            null, spec.getSafetyTier(), spec.getReversibilityNote()));
        liveState.publishUpdate(ctx,
            new PipelineUpdated(ctx.getPipelineId(), ctx.getDefinition().name(), PipelineRunner.STATUS_WAITING_APPROVAL,
                stepIndex, ctx.getDefinition().steps().size(), stepName, stepType,
                PipelineRunner.STATUS_WAITING_APPROVAL, attempt, elapsed(ctx.getStartedAtMs()), spec.getPrompt(),
                callId),
            stepIndex >= 1);

        // 等待异常按拒绝处理，只有明确同意才允许往下走。
        boolean approved;
        try {
            approved = Boolean.TRUE.equals(decision.join());
        } catch (CompletionException e) {
            log.debug("流水线审批 {} 等待异常: {}", callId, e.getMessage());
            approved = false;
        }
        // 拒绝原因只取一次，界面和执行结果都用这份。
        String reason = ctx.getApprovals().takeRejectionReason(callId);
        String cleanReason = reason == null ? "" : reason.strip();
        ctx.getEvents().accept(new ApprovalResolved(callId,
            approved ? ApprovalDecision.APPROVED : ApprovalDecision.DENIED, cleanReason.isEmpty() ? null : cleanReason));
        return new ApprovalOutcome(approved, cleanReason);
    }

    /** 流水线已经获批，遇到高危命令仍要单独征求同意。 */
    CommandOutcome executeCommandWithGate(RunContext ctx, PipelineDefinition.Step step, int stepIndex, int attempt,
        String command, CommandExecutor commandExecutor, boolean defaultExecutor) {
        // 空命令、换行和空字符一律拒绝，不给手动放行的入口。
        if (command == null || command.isBlank() || command.indexOf('\0') >= 0 || command.indexOf('\n') >= 0
            || command.indexOf('\r') >= 0) {
            return new CommandOutcome(126,
                "命令被安全策略拒绝：" + PipelineCommandExecutor.validateCommand(ctx.getWorkspace(), command));
        }
        String hazard = PipelineCommandExecutor.validateCommand(ctx.getWorkspace(), command);
        if (hazard == null) {
            return commandExecutor.run(ctx.getWorkspace(), command);
        }
        // 命令有风险却无法询问用户时，停在这里。
        if (ctx.getApprovals() == null) {
            return new CommandOutcome(126, "命令被安全策略拒绝：" + hazard);
        }
        ApprovalSpec spec = new ApprovalSpec("高危命令审批：" + command + "（风险：" + hazard + "）",
            PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE.name(),
            PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE.reversibilityNote(),
            Map.of("stage", "high_risk_command", "stepId", step.id(), "command", command, "hazard", hazard));
        ApprovalOutcome gate = requestApproval(ctx, stepIndex, step.displayName(), step.kind(), attempt, spec);
        if (!gate.isApproved()) {
            return new CommandOutcome(126, gate.message("用户拒绝执行高危命令（" + hazard + "）"));
        }
        // 先让界面退出等待状态，再执行用户刚刚确认的这条命令。
        liveState.publishUpdate(ctx, ctx.stepEvent(PipelineRunner.STATUS_RUNNING, stepIndex, step,
            PipelineRunner.STATUS_RUNNING, attempt, elapsed(ctx.getStartedAtMs()), "高危命令已批准，正在执行：" + command), true);
        return defaultExecutor
            ? PipelineCommandExecutor.runLocalCommand(ctx.getWorkspace(), command,
                () -> Thread.currentThread().isInterrupted(), PipelineCommandExecutor.COMMAND_TIMEOUT_SECONDS, true)
            : commandExecutor.run(ctx.getWorkspace(), command);
    }

    /** 整条流水线开始前先列出执行顺序，让用户知道这次会跑哪些步骤。 */
    static ApprovalSpec preRunApprovalSpec(PipelineDefinition definition) {
        String stepList = definition.steps().stream().map(PipelineDefinition.Step::displayName)
            .reduce((a, b) -> a + " → " + b).orElse("");
        return new ApprovalSpec(
            "确认执行流水线 `" + definition.name() + "`（共 " + definition.steps().size() + " 步：" + stepList + "）",
            PermissionTier.OUT_OF_SANDBOX_REVERSIBLE.name(), "流水线将依次执行上述步骤，可能修改工作区或运行命令，请确认后放行",
            Map.of("stage", "pre_run", "totalSteps", definition.steps().size()));
    }

    /** 优先显示该步骤自己写的确认内容，否则补上它在流水线里的位置。 */
    static ApprovalSpec stepApprovalSpec(PipelineDefinition def, PipelineDefinition.Step step, int stepIndex) {
        String prompt = step.approvalPrompt().isEmpty() ? "确认执行流水线 `" + def.name() + "` 第 " + stepIndex + "/"
            + def.steps().size() + " 步 `" + step.displayName() + "`（" + step.kind() + "）" : step.approvalPrompt();
        return new ApprovalSpec(prompt, PermissionTier.OUT_OF_SANDBOX_REVERSIBLE.name(),
            "步骤 `" + step.displayName() + "` 已配置人工审批卡点，批准后继续执行", Map.of("stage", "step", "stepId", step.id()));
    }

    private static long elapsed(long startMs) {
        return Math.max(0L, System.currentTimeMillis() - startMs);
    }
}
