package com.pilot.server.pipeline;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.PipelineUpdated;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.session.SessionService;
import com.pilot.core.verify.VerificationFailureExtractor;
import com.pilot.kit.util.Checks;
import com.pilot.server.pipeline.PipelineApprovalGate.ApprovalOutcome;
import com.pilot.server.pipeline.PipelineLiveState.RunContext;
import com.pilot.server.work.products.WalkthroughService;
import com.pilot.server.work.products.WorkProductService;
import com.pilot.server.workspace.ChangeService;

import lombok.extern.slf4j.Slf4j;

/**
 * 沿着 {@link #execute} 看一条流水线怎样从审批走到出报告。
 * 各步骤按顺序跑，单步内部才会并行审查文件或反复测试和修正。
 */
@Service
@Slf4j
public class PipelineRunner {

    public static final String STATUS_PENDING = "PENDING"; // 等待执行
    public static final String STATUS_RUNNING = "RUNNING"; // 执行中
    public static final String STATUS_WAITING_APPROVAL = "WAITING_APPROVAL"; // 等待人工审批
    public static final String STATUS_COMPLETED = "COMPLETED"; // 执行通过
    public static final String STATUS_FAILED = "FAILED"; // 执行失败
    public static final String STATUS_CANCELLED = "CANCELLED"; // 已取消

    private static final CommandExecutor DEFAULT_EXECUTOR = PipelineRunner::runLocalCommand; // 默认本地受限命令执行器

    @FunctionalInterface
    public interface SubagentDispatcher {
        String dispatch(String role, String name, String task, boolean writeMode);
    }

    @FunctionalInterface
    public interface CommandExecutor {
        CommandOutcome run(Path workspace, String command);
    }

    public record CommandOutcome(int exitCode, String output) {
    }

    public record StepOutcome(String stepId, String kind, boolean passed, int attempts, String summary) {
    }

    public record PipelineReport(String name, boolean passed, List<StepOutcome> steps, String summary) {
    }

    public record StepSnapshot(int stepIndex, String stepId, String stepName, String stepType, String status,
        int attempt, long durationMs, String summary, String waitingApprovalCallId) {
    }

    public record RunSnapshot(String pipelineId, String pipelineName, String sessionId, String runId, String status,
        int currentStepIndex, int totalSteps, long startedAtEpochMs, long updatedAtEpochMs, long durationMs,
        String summary, String waitingApprovalCallId, List<StepSnapshot> steps) {
    }

    public record ExecutionRequest(PipelineDefinition definition, String sessionId, String runId, Path workspace,
        List<String> explicitFiles, String overrideCommand, Integer overrideRetries, SubagentDispatcher dispatcher) {
    }

    private final PipelineLiveState liveState = new PipelineLiveState(); // 页面重连时从这里查进度
    private final PipelineApprovalGate approvalGate = new PipelineApprovalGate(liveState); // 整条流水线、单步和高危命令分别确认
    private final PipelineReviewExecutor reviewExecutor; // 逐文件并行审查与子代理步骤执行器
    private WalkthroughService walkthroughs; // 可选走查文档生成服务
    private ApprovalBroker defaultApprovals; // 默认审批通道
    private SessionService sessions; // 未指定通知方式时发回原会话
    private Consumer<SessionEvent> defaultEvents; // 调用方没指定接收人时用这个
    private CommandExecutor commandExecutor = DEFAULT_EXECUTOR; // 当前生效命令执行器（支持单测替换）

    @Autowired
    public PipelineRunner(ChangeService changes) {
        this.reviewExecutor = new PipelineReviewExecutor(changes);
    }

    public PipelineRunner(ChangeService changes, ApprovalBroker approvals, Consumer<SessionEvent> events) {
        this.reviewExecutor = new PipelineReviewExecutor(changes);
        this.defaultApprovals = approvals;
        this.defaultEvents = events;
    }

    @Autowired(required = false)
    public void setWalkthroughs(WalkthroughService walkthroughs) {
        this.walkthroughs = walkthroughs;
    }

    @Autowired(required = false)
    public void setApprovalBroker(ApprovalBroker approvalBroker) {
        this.defaultApprovals = approvalBroker;
    }

    @Autowired(required = false)
    public void setSessions(SessionService sessions) {
        this.sessions = sessions;
    }

    /** 供单测注入模拟命令执行器，避免依赖外部真实构建工具。 */
    void setCommandExecutorForTest(CommandExecutor executor) {
        this.commandExecutor = Checks.isNotNull(executor, "executor 不能为空");
    }

    public List<RunSnapshot> activeRuns(String sessionId) {
        return liveState.filterRuns(sessionId, true);
    }

    public List<RunSnapshot> recentRuns(String sessionId) {
        return liveState.filterRuns(sessionId, false);
    }

    public PipelineReport execute(ExecutionRequest request) {
        return execute(request, null, null);
    }

    /** 为这次执行单独分配编号和审批通道，方便同一会话多次运行同一模板。 */
    public PipelineReport execute(ExecutionRequest request, ApprovalBroker approvals, Consumer<SessionEvent> events) {
        Checks.isNotNull(request, "ExecutionRequest 不能为空");
        PipelineDefinition definition = Checks.isNotNull(request.definition(), "PipelineDefinition 不能为空");
        ApprovalBroker effectiveApprovals = resolveApprovals(approvals, request.sessionId());
        Consumer<SessionEvent> effectiveEvents = resolveEvents(events, request.sessionId(), request.runId());
        RunContext ctx = new RunContext("pipe_" + UUID.randomUUID(), request, effectiveApprovals, effectiveEvents);

        // 要求先确认的流水线，等用户同意后再发布开始消息。
        PipelineReport cancelledReport = checkPreRunApproval(ctx);
        if (cancelledReport != null) return cancelledReport;
        liveState.publishUpdate(ctx,
            ctx.pipelineEvent(STATUS_RUNNING, 0, "", "pipeline", 0L, "启动流水线：" + definition.name(), ""), false);
        return executeSteps(ctx, request);
    }

    /** 运行前就被拒绝时没有任何步骤执行，直接返回取消报告。 */
    private PipelineReport checkPreRunApproval(RunContext ctx) {
        PipelineDefinition definition = ctx.getDefinition();
        if (!definition.requireApproval()) return null;
        ApprovalOutcome preGate = approvalGate.requestApproval(ctx, 0, "运行前审批", "pipeline", 0,
            PipelineApprovalGate.preRunApprovalSpec(definition));
        if (preGate.isApproved()) return null;
        String cancelMsg = preGate.message("流水线运行前审批被拒绝，已取消执行");
        liveState.publishUpdate(ctx, ctx.pipelineEvent(STATUS_CANCELLED, 0, "运行前审批", "pipeline",
            elapsed(ctx.getStartedAtMs()), cancelMsg, ""), false);
        return new PipelineReport(definition.name(), false, List.of(),
            "## 流水线 `" + definition.name() + "` 已取消\n\n" + cancelMsg);
    }

    /** 按模板顺序执行，遇到第一个不通过的步骤就停。 */
    private PipelineReport executeSteps(RunContext ctx, ExecutionRequest request) {
        PipelineDefinition definition = ctx.getDefinition();
        List<StepOutcome> outcomes = new ArrayList<>();
        boolean allPassed = true;
        int lastStepIndex = 0;
        String lastStepName = "";
        String lastStepType = "pipeline";
        int lastAttempts = 0;
        for (int i = 0; i < definition.steps().size(); i++) {
            PipelineDefinition.Step step = definition.steps().get(i);
            int stepIndex = i + 1;
            long stepStartMs = System.currentTimeMillis();
            // 记录实际走到了哪一步，提前退出时报告也能指出停下的位置。
            lastStepIndex = stepIndex;
            lastStepName = step.displayName();
            lastStepType = step.kind();
            StepOutcome outcome = executeSingleStep(ctx, request, step, stepIndex, stepStartMs);
            lastAttempts = outcome.attempts();
            outcomes.add(outcome);
            if (!outcome.passed()) {
                allPassed = false;
                break;
            }
        }
        // 最后一条消息总结整次执行，保留最后一个步骤自己的耗时和说明。
        String finalStatus = allPassed ? STATUS_COMPLETED : STATUS_FAILED;
        String finalSummary = allPassed ? "流水线执行通过" : "流水线在第 " + lastStepIndex + " 步失败";
        liveState.publishUpdate(ctx,
            new PipelineUpdated(ctx.getPipelineId(), definition.name(), finalStatus, lastStepIndex,
                definition.steps().size(), lastStepName, lastStepType, finalStatus, lastAttempts,
                elapsed(ctx.getStartedAtMs()), finalSummary, ""),
            false);
        return new PipelineReport(definition.name(), allPassed, List.copyOf(outcomes),
            formatReport(definition.name(), allPassed, outcomes));
    }

    /** 先问能否执行这一步，再按步骤类型处理，最后单独记录它的结果。 */
    private StepOutcome executeSingleStep(RunContext ctx, ExecutionRequest request, PipelineDefinition.Step step,
        int stepIndex, long stepStartMs) {
        // 拒绝时审批逻辑已经记下原因，不能再把状态改成运行中。
        StepOutcome denied = checkStepApproval(ctx, step, stepIndex, stepStartMs);
        if (denied != null) return denied;
        liveState.publishUpdate(ctx,
            ctx.stepEvent(STATUS_RUNNING, stepIndex, step, STATUS_RUNNING, 1, 0L, "开始执行步骤：" + step.displayName()),
            true);
        StepOutcome outcome = switch (step.kind()) {
            case PipelineDefinition.KIND_PER_FILE_REVIEW ->
                reviewExecutor.runPerFileReview(step, request.workspace(), request.explicitFiles(),
                    request.dispatcher());
            case PipelineDefinition.KIND_TEST_THEN_FIX -> runTestThenFix(ctx, step, stepIndex, stepStartMs, request);
            case PipelineDefinition.KIND_SUBAGENT -> reviewExecutor.runSubagentStep(step, request.dispatcher());
            case PipelineDefinition.KIND_COMMAND -> runCommandStep(ctx, step, stepIndex, request.overrideCommand());
            case PipelineDefinition.KIND_WALKTHROUGH -> runWalkthroughStep(step, request.sessionId(), request.runId());
            default -> new StepOutcome(step.id(), step.kind(), false, 1, "不支持的步骤类型：" + step.kind());
        };
        // 单步已经结束，整条流水线是否结束由外层根据后续步骤决定。
        liveState.publishUpdate(ctx,
            ctx.stepEvent(STATUS_RUNNING, stepIndex, step, outcome.passed() ? STATUS_COMPLETED : STATUS_FAILED,
                outcome.attempts(), elapsed(stepStartMs), briefSummary(outcome.summary())),
            true);
        return outcome;
    }

    /** 没获批准的步骤算失败，但没真正跑过，尝试次数记零。 */
    private StepOutcome checkStepApproval(RunContext ctx, PipelineDefinition.Step step, int stepIndex,
        long stepStartMs) {
        if (!step.requireApproval()) return null;
        ApprovalOutcome gate = approvalGate.requestApproval(ctx, stepIndex, step.displayName(), step.kind(), 0,
            PipelineApprovalGate.stepApprovalSpec(ctx.getDefinition(), step, stepIndex));
        if (gate.isApproved()) return null;
        StepOutcome denied = new StepOutcome(step.id(), step.kind(), false, 0, gate.message("步骤审批被拒绝"));
        liveState.publishUpdate(ctx, ctx.stepEvent(STATUS_RUNNING, stepIndex, step, STATUS_FAILED, 0,
            elapsed(stepStartMs), denied.summary()), true);
        return denied;
    }

    /** 先跑验证，失败才派人修。是否修好以重跑命令的结果为准。 */
    private StepOutcome runTestThenFix(RunContext ctx, PipelineDefinition.Step step, int stepIndex, long stepStartMs,
        ExecutionRequest request) {
        // 本次指定的命令优先，其次用模板配置，两处都没写才从项目推断。
        String command = request.overrideCommand() != null && !request.overrideCommand().isBlank()
            ? request.overrideCommand().strip()
            : (!step.command().isEmpty() ? step.command() : detectDefaultVerifyCommand(ctx.getWorkspace()));
        if (command.isEmpty()) {
            return new StepOutcome(step.id(), step.kind(), false, 1,
                "未指定验证命令且未能从工作区自动识别构建工具（请传 command 参数，例如 `mvn test` 或 `npm test`）。");
        }
        int maxRetries = request.overrideRetries() != null && request.overrideRetries() > 0
            ? Math.min(request.overrideRetries(), 5) : step.maxRetries();
        // 首次执行不占重试次数，允许修三次就最多跑四次验证。
        int maxAttempts = maxRetries + 1;
        String lastSignature = "";
        int sameSigStreak = 0;
        StringBuilder summaryLog = new StringBuilder();

        // 每次重试都重新走命令审批，前一次同意只针对当次执行。
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (attempt > 1) {
                liveState.publishUpdate(ctx, ctx.stepEvent(STATUS_RUNNING, stepIndex, step, STATUS_RUNNING, attempt,
                    elapsed(stepStartMs), "第 " + attempt + " 次重试验证命令：" + command), true);
            }
            CommandOutcome outcome = approvalGate.executeCommandWithGate(ctx, step, stepIndex, attempt, command,
                commandExecutor, commandExecutor == DEFAULT_EXECUTOR);
            if (outcome.exitCode() == 0) {
                summaryLog.append("第 ").append(attempt).append(" 次执行 `").append(command).append("` 通过（exit 0）。");
                return new StepOutcome(step.id(), step.kind(), true, attempt, summaryLog.toString().strip());
            }
            // 从失败日志里找出关键报错，既用来比较前后两次，也发给负责修复的模型。
            VerificationFailureExtractor.FailureDigest digest =
                VerificationFailureExtractor.extractForExitCode(ctx.getWorkspace(), outcome.output(),
                    outcome.exitCode());
            summaryLog.append("第 ").append(attempt).append(" 次执行 `").append(command).append("` 失败（exit ")
                .append(outcome.exitCode()).append("，signature=").append(digest.signature()).append("）。\n");
            if (!digest.signature().isEmpty() && digest.signature().equals(lastSignature)) {
                sameSigStreak++;
            } else {
                lastSignature = digest.signature();
                sameSigStreak = 1;
            }
            // 重试次数用完就别再改代码，否则改完也没机会验证。
            if (attempt >= maxAttempts) {
                summaryLog.append("已达最大自动修正重试上限（").append(maxRetries).append(" 次），停止重试。\n").append(digest.formatted());
                return new StepOutcome(step.id(), step.kind(), false, attempt, summaryLog.toString().strip());
            }
            // 两次都卡在同一个错误上，说明上次修改没解决它，留下日志让人判断。
            if (sameSigStreak >= 2) {
                summaryLog.append("同一失败签名连续重复 2 次，触发停滞保护并停止盲目重试。\n").append(digest.formatted());
                return new StepOutcome(step.id(), step.kind(), false, attempt, summaryLog.toString().strip());
            }
            // 把修改反馈记入报告，下一轮仍得用原命令重新验证。
            String fixRole = step.role().isEmpty() ? "worker" : step.role();
            String fixTask = "构建/测试命令 `" + command + "` 在第 " + attempt + " 次尝试失败。\n\n" + digest.formatted()
                + "\n\n额外要求：" + (step.prompt().isEmpty() ? "修复根因并保持最小必要改动。" : step.prompt());
            String fixReply = request.dispatcher().dispatch(fixRole, "autofix-" + attempt, fixTask, true);
            summaryLog.append("自动修正第 ").append(attempt).append(" 轮反馈：")
                .append(PipelineReviewExecutor.trimReply(fixReply)).append('\n');
        }
        return new StepOutcome(step.id(), step.kind(), false, maxAttempts, summaryLog.toString().strip());
    }

    /** 普通命令只跑一次，失败时把有用的报错摘出来交给用户。 */
    private StepOutcome runCommandStep(RunContext ctx, PipelineDefinition.Step step, int stepIndex,
        String overrideCommand) {
        String command =
            overrideCommand != null && !overrideCommand.isBlank() ? overrideCommand.strip() : step.command();
        if (command.isEmpty()) {
            return new StepOutcome(step.id(), step.kind(), false, 1, "命令步骤缺少 command 配置");
        }
        // 临时指定的命令也要经过同样的风险检查和审批。
        CommandOutcome outcome = approvalGate.executeCommandWithGate(ctx, step, stepIndex, 1, command, commandExecutor,
            commandExecutor == DEFAULT_EXECUTOR);
        if (outcome.exitCode() == 0) {
            return new StepOutcome(step.id(), step.kind(), true, 1, "命令 `" + command + "` 执行成功（exit 0）");
        }
        VerificationFailureExtractor.FailureDigest digest =
            VerificationFailureExtractor.extractForExitCode(ctx.getWorkspace(), outcome.output(), outcome.exitCode());
        return new StepOutcome(step.id(), step.kind(), false, 1, digest.formatted());
    }

    /** 没有开启走查文档功能时记为跳过，其他步骤照常执行。 */
    private StepOutcome runWalkthroughStep(PipelineDefinition.Step step, String sessionId, String runId) {
        if (walkthroughs == null) {
            return new StepOutcome(step.id(), step.kind(), true, 1, "未启用走查文档服务，已跳过。");
        }
        WorkProductService.Product doc = walkthroughs.generate(sessionId, runId);
        return new StepOutcome(step.id(), step.kind(), true, 1, "已生成走查文档产物 `" + doc.title() + "`（id=" + doc.id() + "）");
    }

    /** 审批请求要带上当前会话，避免在其他对话里弹出确认。 */
    private ApprovalBroker resolveApprovals(ApprovalBroker explicit, String sessionId) {
        ApprovalBroker base = explicit != null ? explicit : defaultApprovals;
        return base == null ? null : ApprovalBroker.forSession(base, sessionId);
    }

    /** 优先沿用调用方传来的进度通知方式。 */
    private Consumer<SessionEvent> resolveEvents(Consumer<SessionEvent> explicit, String sessionId, String runId) {
        if (explicit != null) {
            return explicit;
        }
        if (defaultEvents != null) {
            return defaultEvents;
        }
        // 没指定接收方时，尝试把消息发回这次运行所在的会话。
        if (sessions != null && sessionId != null && !sessionId.isBlank()) {
            String cleanSession = sessionId.strip();
            String cleanRun = runId == null ? "" : runId.strip();
            return event -> {
                try {
                    sessions.publish(cleanSession, cleanRun, event);
                } catch (RuntimeException e) {
                    log.debug("发布流水线事件 {} 失败: {}", event.type().wireName(), e.getMessage());
                }
            };
        }
        // 没有可通知的会话也能执行，调用方仍会拿到最终报告。
        return event -> {
        };
    }

    static boolean isErrorReply(String reply) {
        return PipelineReviewExecutor.isErrorReply(reply);
    }

    static boolean hasBlockingReviewFinding(String reply) {
        return PipelineReviewExecutor.hasBlockingReviewFinding(reply);
    }

    static String detectDefaultVerifyCommand(Path workspace) {
        return PipelineCommandExecutor.detectDefaultVerifyCommand(workspace);
    }

    static String validateCommand(Path workspace, String command) {
        return PipelineCommandExecutor.validateCommand(workspace, command);
    }

    static CommandOutcome runLocalCommand(Path workspace, String command) {
        return runLocalCommand(workspace, command, () -> Thread.currentThread().isInterrupted(),
            PipelineCommandExecutor.COMMAND_TIMEOUT_SECONDS);
    }

    static CommandOutcome runLocalCommand(Path workspace, String command, BooleanSupplier cancelled,
        long timeoutSeconds) {
        return PipelineCommandExecutor.runLocalCommand(workspace, command, cancelled, timeoutSeconds, false);
    }

    private static long elapsed(long startMs) {
        return Math.max(0L, System.currentTimeMillis() - startMs);
    }

    private static String briefSummary(String text) {
        String clean = text == null ? "" : text.strip();
        return clean.length() > 300 ? clean.substring(0, 300) + "…" : clean;
    }

    /** 只列实际走过的步骤，保留各自的尝试次数和失败原因。 */
    private static String formatReport(String name, boolean passed, List<StepOutcome> outcomes) {
        StringBuilder out = new StringBuilder();
        out.append("## 流水线 `").append(name).append("` 执行").append(passed ? "通过" : "未通过").append('\n');
        for (StepOutcome item : outcomes) {
            out.append("\n### 步骤 `").append(item.stepId()).append("`（").append(item.kind()).append(" · ")
                .append(item.passed() ? "PASS" : "FAIL").append(" · attempts=").append(item.attempts()).append("）\n")
                .append(item.summary()).append('\n');
        }
        return out.toString().strip();
    }
}
