package com.pilot.server.pipeline;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.ApprovalDecision;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.PipelineUpdated;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.session.SessionService;
import com.pilot.core.verify.VerificationFailureExtractor;
import com.pilot.kit.util.Checks;
import com.pilot.server.work.products.WalkthroughService;
import com.pilot.server.work.products.WorkProductService;
import com.pilot.server.workspace.ChangeService;

import lombok.extern.slf4j.Slf4j;

/** 多 Agent 审查与先测后修流水线执行引擎：支持运行前/步骤级/高危命令审批门禁与实时 {@link PipelineUpdated} 进度直播。 */
@Service
@Slf4j
public class PipelineRunner {
    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_WAITING_APPROVAL = "WAITING_APPROVAL";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_CANCELLED = "CANCELLED";

    private static final int MAX_PARALLEL_REVIEWERS = 4;
    private static final int MAX_FILES_PER_REVIEW = 12;
    private static final CommandExecutor DEFAULT_EXECUTOR = PipelineRunner::runLocalCommand;

    private static final Pattern BLOCKING_SEVERITY =
        Pattern.compile("(?i)(?:^|[\\s\\-*#\\[\\(|`>：:/])(P0|CRITICAL|BLOCKER)(?=$|[\\]\\)|:`：\\s,;，。/])");
    private static final Pattern NEGATION_BEFORE_SEVERITY =
        Pattern.compile("(?i)(?:(?:未发现|未见|无发现|没有发现|不存在|无任何|未检出)[^:：。；;!！\\[]{0,40}"
            + "|(?:无|没有|\\bno\\b|\\bzero\\b|\\b0\\b)(?:\\s|[/、,，或与和]|or|and|p[0-2]|critical|blocker){0,40})$");
    private static final Pattern ZERO_AFTER_SEVERITY = Pattern
        .compile("(?i)^[\\]\\)|*`]*\\s*(?:数量|count|缺陷|问题|issues?|findings?)?\\s*[:：=]?\\s*(?:0|none|n/?a|无|暂无|没有)"
            + "\\s*(?:个|项|处|条|issues?|findings?)?\\s*[.。;；]*$");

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

    private record FileReviewResult(String rendered, boolean blocking, boolean error) {
    }

    private record ApprovalSpec(String prompt, String safetyTier, String reversibilityNote,
        Map<String, Object> extraArgs) {
    }

    private record ApprovalOutcome(boolean approved, String reason) {
        String message(String prefix) {
            return reason == null || reason.isBlank() ? prefix : prefix + "：" + reason;
        }
    }

    private final ChangeService changes;
    private WalkthroughService walkthroughs;
    private ApprovalBroker defaultApprovals;
    private SessionService sessions;
    private Consumer<SessionEvent> defaultEvents;
    private CommandExecutor commandExecutor = DEFAULT_EXECUTOR;
    private final PipelineLiveState liveState = new PipelineLiveState();

    @Autowired
    public PipelineRunner(ChangeService changes) {
        this.changes = changes;
    }

    public PipelineRunner(ChangeService changes, ApprovalBroker approvals, Consumer<SessionEvent> events) {
        this.changes = changes;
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
        this.commandExecutor = Checks.isNotNull(executor, () -> new IllegalArgumentException("executor 不能为空"));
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

    public PipelineReport execute(ExecutionRequest request, ApprovalBroker approvals, Consumer<SessionEvent> events) {
        PipelineDefinition definition = request.definition();
        ApprovalBroker effectiveApprovals = resolveApprovals(approvals, request.sessionId());
        Consumer<SessionEvent> effectiveEvents = resolveEvents(events, request.sessionId(), request.runId());
        PipelineLiveState.RunContext ctx =
            new PipelineLiveState.RunContext("pipe_" + UUID.randomUUID(), request, effectiveApprovals, effectiveEvents);
        if (definition.requireApproval()) {
            ApprovalOutcome preGate = requestApproval(ctx, 0, "运行前审批", "pipeline", 0, preRunApprovalSpec(definition));
            if (!preGate.approved()) {
                String cancelMsg = preGate.message("流水线运行前审批被拒绝，已取消执行");
                publishUpdate(ctx, ctx.pipelineEvent(STATUS_CANCELLED, 0, "运行前审批", "pipeline", elapsed(ctx.startedAtMs),
                    cancelMsg, ""), false);
                return new PipelineReport(definition.name(), false, List.of(),
                    "## 流水线 `" + definition.name() + "` 已取消\n\n" + cancelMsg);
            }
        }
        publishUpdate(ctx, ctx.pipelineEvent(STATUS_RUNNING, 0, "", "pipeline", 0L, "启动流水线：" + definition.name(), ""),
            false);
        return executeSteps(ctx, request);
    }

    private PipelineReport executeSteps(PipelineLiveState.RunContext ctx, ExecutionRequest request) {
        PipelineDefinition definition = ctx.definition;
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
        String finalStatus = allPassed ? STATUS_COMPLETED : STATUS_FAILED;
        String finalSummary = allPassed ? "流水线执行通过" : "流水线在第 " + lastStepIndex + " 步失败";
        publishUpdate(ctx,
            new PipelineUpdated(ctx.pipelineId, definition.name(), finalStatus, lastStepIndex,
                definition.steps().size(), lastStepName, lastStepType, finalStatus, lastAttempts,
                elapsed(ctx.startedAtMs), finalSummary, ""),
            false);
        return new PipelineReport(definition.name(), allPassed, List.copyOf(outcomes),
            formatReport(definition.name(), allPassed, outcomes));
    }

    private StepOutcome executeSingleStep(PipelineLiveState.RunContext ctx, ExecutionRequest request,
        PipelineDefinition.Step step, int stepIndex, long stepStartMs) {
        if (step.requireApproval()) {
            ApprovalOutcome gate = requestApproval(ctx, stepIndex, step.displayName(), step.kind(), 0,
                stepApprovalSpec(ctx.definition, step, stepIndex));
            if (!gate.approved()) {
                StepOutcome denied = new StepOutcome(step.id(), step.kind(), false, 0, gate.message("步骤审批被拒绝"));
                publishUpdate(ctx, ctx.stepEvent(STATUS_RUNNING, stepIndex, step, STATUS_FAILED, 0,
                    elapsed(stepStartMs), denied.summary()), true);
                return denied;
            }
        }
        publishUpdate(ctx,
            ctx.stepEvent(STATUS_RUNNING, stepIndex, step, STATUS_RUNNING, 1, 0L, "开始执行步骤：" + step.displayName()),
            true);
        StepOutcome outcome = switch (step.kind()) {
            case PipelineDefinition.KIND_PER_FILE_REVIEW ->
                runPerFileReview(step, request.workspace(), request.explicitFiles(), request.dispatcher());
            case PipelineDefinition.KIND_TEST_THEN_FIX -> runTestThenFix(ctx, step, stepIndex, stepStartMs, request);
            case PipelineDefinition.KIND_SUBAGENT -> runSubagentStep(step, request.dispatcher());
            case PipelineDefinition.KIND_COMMAND -> runCommandStep(ctx, step, stepIndex, request.overrideCommand());
            case PipelineDefinition.KIND_WALKTHROUGH -> runWalkthroughStep(step, request.sessionId(), request.runId());
            default -> new StepOutcome(step.id(), step.kind(), false, 1, "不支持的步骤类型：" + step.kind());
        };
        publishUpdate(ctx,
            ctx.stepEvent(STATUS_RUNNING, stepIndex, step, outcome.passed() ? STATUS_COMPLETED : STATUS_FAILED,
                outcome.attempts(), elapsed(stepStartMs), briefSummary(outcome.summary())),
            true);
        return outcome;
    }

    private ApprovalOutcome requestApproval(PipelineLiveState.RunContext ctx, int stepIndex, String stepName,
        String stepType, int attempt, ApprovalSpec spec) {
        if (ctx.approvals == null) {
            return new ApprovalOutcome(false, "未配置审批通道");
        }
        String callId = "pipe_" + UUID.randomUUID();
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("pipelineId", ctx.pipelineId);
        args.put("pipelineName", ctx.definition.name());
        args.put("stepIndex", stepIndex);
        args.put("stepName", stepName);
        args.put("safetyTier", spec.safetyTier());
        args.putAll(spec.extraArgs());
        Map<String, Object> immutableArgs = Map.copyOf(args);
        CompletableFuture<Boolean> decision =
            ctx.approvals.register(ctx.sessionId, callId, ToolNames.RUN_PIPELINE, spec.prompt(), immutableArgs);
        ctx.events.accept(new ApprovalRequired(callId, ToolNames.RUN_PIPELINE, spec.prompt(), immutableArgs, null,
            spec.safetyTier(), spec.reversibilityNote()));
        publishUpdate(ctx,
            new PipelineUpdated(ctx.pipelineId, ctx.definition.name(), STATUS_WAITING_APPROVAL, stepIndex,
                ctx.definition.steps().size(), stepName, stepType, STATUS_WAITING_APPROVAL, attempt,
                elapsed(ctx.startedAtMs), spec.prompt(), callId),
            stepIndex >= 1);
        boolean approved;
        try {
            approved = Boolean.TRUE.equals(decision.join());
        } catch (CompletionException e) {
            log.debug("流水线审批 {} 等待异常: {}", callId, e.getMessage());
            approved = false;
        }
        String reason = ctx.approvals.takeRejectionReason(callId);
        String cleanReason = reason == null ? "" : reason.strip();
        ctx.events.accept(new ApprovalResolved(callId, approved ? ApprovalDecision.APPROVED : ApprovalDecision.DENIED,
            cleanReason.isEmpty() ? null : cleanReason));
        return new ApprovalOutcome(approved, cleanReason);
    }

    private void publishUpdate(PipelineLiveState.RunContext ctx, PipelineUpdated event, boolean updateStep) {
        liveState.publishUpdate(ctx, event, updateStep);
    }

    private ApprovalBroker resolveApprovals(ApprovalBroker explicit, String sessionId) {
        ApprovalBroker base = explicit != null ? explicit : defaultApprovals;
        return base == null ? null : ApprovalBroker.forSession(base, sessionId);
    }

    private Consumer<SessionEvent> resolveEvents(Consumer<SessionEvent> explicit, String sessionId, String runId) {
        if (explicit != null) {
            return explicit;
        }
        if (defaultEvents != null) {
            return defaultEvents;
        }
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
        return event -> {
        };
    }

    private StepOutcome runPerFileReview(PipelineDefinition.Step step, Path workspace, List<String> explicitFiles,
        SubagentDispatcher dispatcher) {
        List<String> files = resolveTargetFiles(workspace, explicitFiles);
        if (files.isEmpty()) {
            return new StepOutcome(step.id(), step.kind(), true, 1, "未发现待审查的改动文件，跳过逐文件审查。");
        }
        List<String> bounded = files.size() > MAX_FILES_PER_REVIEW ? files.subList(0, MAX_FILES_PER_REVIEW) : files;
        String role = step.role().isEmpty() ? "reviewer" : step.role();
        Semaphore slots = new Semaphore(MAX_PARALLEL_REVIEWERS);
        List<FileReviewResult> results;
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<
                CompletableFuture<
                    FileReviewResult>> futures =
                        bounded.stream()
                            .map(file -> CompletableFuture
                                .supplyAsync(() -> reviewSingleFile(step, role, file, slots, dispatcher), pool))
                            .toList();
            results = futures.stream().map(CompletableFuture::join).toList();
        }
        long blockingCount = results.stream().filter(FileReviewResult::blocking).count();
        long errorCount = results.stream().filter(FileReviewResult::error).count();
        boolean passed = blockingCount == 0 && errorCount == 0;
        String truncatedNote = files.size() > MAX_FILES_PER_REVIEW
            ? "\n（共 " + files.size() + " 个改动文件，本轮并行审查前 " + MAX_FILES_PER_REVIEW + " 个）" : "";
        String statusNote = passed ? "" : "\n（审查未通过：阻断级问题文件 " + blockingCount + " 个，审查异常文件 " + errorCount + " 个）";
        return new StepOutcome(step.id(), step.kind(), passed, 1,
            "已并行派出 " + bounded.size() + " 位只读审查者完成逐文件审查" + truncatedNote + statusNote + "：\n\n"
                + String.join("\n\n", results.stream().map(FileReviewResult::rendered).toList()));
    }

    private FileReviewResult reviewSingleFile(PipelineDefinition.Step step, String role, String file, Semaphore slots,
        SubagentDispatcher dispatcher) {
        boolean acquired = false;
        try {
            slots.acquire();
            acquired = true;
            String task = "请仅对变更文件 `" + file + "` 进行独立代码审查。\n要求："
                + (step.prompt().isEmpty() ? "指出 P0/P1/P2 缺陷与边界风险，无问题直接回复 PASS。" : step.prompt())
                + "\n只返回精炼结论（不超过 15 行），不要贴整文件源码。";
            String reply = dispatcher.dispatch(role, "review:" + PipelineCommandExecutor.shortName(file), task, false);
            if (isErrorReply(reply)) {
                String msg = reply == null || reply.isBlank() ? "ERROR: 审查子代理返回空响应" : trimReply(reply);
                return new FileReviewResult("### `" + file + "`\n" + msg, false, true);
            }
            return new FileReviewResult("### `" + file + "`\n" + trimReply(reply), hasBlockingReviewFinding(reply),
                false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new FileReviewResult("### `" + file + "`\n[已中断]", false, true);
        } catch (RuntimeException e) {
            log.warn("逐文件审查 {} 失败: {}", file, e.getMessage());
            return new FileReviewResult("### `" + file + "`\nERROR: " + e.getMessage(), false, true);
        } finally {
            if (acquired) {
                slots.release();
            }
        }
    }

    static boolean isErrorReply(String reply) {
        return reply == null || reply.isBlank() || reply.strip().regionMatches(true, 0, "ERROR:", 0, 6);
    }

    static boolean hasBlockingReviewFinding(String reply) {
        if (reply == null || reply.isBlank()) {
            return false;
        }
        for (String rawLine : reply.split("\\R")) {
            String line = rawLine.strip();
            Matcher matcher = BLOCKING_SEVERITY.matcher(line);
            while (matcher.find()) {
                if (!NEGATION_BEFORE_SEVERITY.matcher(line.substring(0, matcher.start(1))).find()
                    && !ZERO_AFTER_SEVERITY.matcher(line.substring(matcher.end(1))).matches()) {
                    return true;
                }
            }
        }
        return false;
    }

    private StepOutcome runTestThenFix(PipelineLiveState.RunContext ctx, PipelineDefinition.Step step, int stepIndex,
        long stepStartMs, ExecutionRequest request) {
        String command = request.overrideCommand() != null && !request.overrideCommand().isBlank()
            ? request.overrideCommand().strip()
            : (!step.command().isEmpty() ? step.command() : detectDefaultVerifyCommand(ctx.workspace));
        if (command.isEmpty()) {
            return new StepOutcome(step.id(), step.kind(), false, 1,
                "未指定验证命令且未能从工作区自动识别构建工具（请传 command 参数，例如 `mvn test` 或 `npm test`）。");
        }
        int maxRetries = request.overrideRetries() != null && request.overrideRetries() > 0
            ? Math.min(request.overrideRetries(), 5) : step.maxRetries();
        int maxAttempts = maxRetries + 1;
        String lastSignature = "";
        int sameSigStreak = 0;
        StringBuilder summaryLog = new StringBuilder();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (attempt > 1) {
                publishUpdate(ctx, ctx.stepEvent(STATUS_RUNNING, stepIndex, step, STATUS_RUNNING, attempt,
                    elapsed(stepStartMs), "第 " + attempt + " 次重试验证命令：" + command), true);
            }
            CommandOutcome outcome = executeCommandWithGate(ctx, step, stepIndex, attempt, command);
            if (outcome.exitCode() == 0) {
                summaryLog.append("第 ").append(attempt).append(" 次执行 `").append(command).append("` 通过（exit 0）。");
                return new StepOutcome(step.id(), step.kind(), true, attempt, summaryLog.toString().strip());
            }
            VerificationFailureExtractor.FailureDigest digest =
                VerificationFailureExtractor.extractForExitCode(ctx.workspace, outcome.output(), outcome.exitCode());
            summaryLog.append("第 ").append(attempt).append(" 次执行 `").append(command).append("` 失败（exit ")
                .append(outcome.exitCode()).append("，signature=").append(digest.signature()).append("）。\n");
            if (!digest.signature().isEmpty() && digest.signature().equals(lastSignature)) {
                sameSigStreak++;
            } else {
                lastSignature = digest.signature();
                sameSigStreak = 1;
            }
            if (attempt >= maxAttempts) {
                summaryLog.append("已达最大自动修正重试上限（").append(maxRetries).append(" 次），停止重试。\n").append(digest.formatted());
                return new StepOutcome(step.id(), step.kind(), false, attempt, summaryLog.toString().strip());
            }
            if (sameSigStreak >= 2) {
                summaryLog.append("同一失败签名连续重复 2 次，触发停滞保护并停止盲目重试。\n").append(digest.formatted());
                return new StepOutcome(step.id(), step.kind(), false, attempt, summaryLog.toString().strip());
            }
            String fixRole = step.role().isEmpty() ? "worker" : step.role();
            String fixTask = "构建/测试命令 `" + command + "` 在第 " + attempt + " 次尝试失败。\n\n" + digest.formatted()
                + "\n\n额外要求：" + (step.prompt().isEmpty() ? "修复根因并保持最小必要改动。" : step.prompt());
            String fixReply = request.dispatcher().dispatch(fixRole, "autofix-" + attempt, fixTask, true);
            summaryLog.append("自动修正第 ").append(attempt).append(" 轮反馈：").append(trimReply(fixReply)).append('\n');
        }
        return new StepOutcome(step.id(), step.kind(), false, maxAttempts, summaryLog.toString().strip());
    }

    private StepOutcome runSubagentStep(PipelineDefinition.Step step, SubagentDispatcher dispatcher) {
        String role = step.role().isEmpty() ? "explorer" : step.role();
        try {
            String reply = dispatcher.dispatch(role, step.id(), step.prompt(), "worker".equalsIgnoreCase(role));
            boolean error = isErrorReply(reply);
            boolean blocking = !error && "reviewer".equalsIgnoreCase(role) && hasBlockingReviewFinding(reply);
            return new StepOutcome(step.id(), step.kind(), !error && !blocking, 1, trimReply(reply));
        } catch (RuntimeException e) {
            log.warn("子代理步骤 {} 执行异常: {}", step.id(), e.getMessage());
            return new StepOutcome(step.id(), step.kind(), false, 1, "ERROR: " + e.getMessage());
        }
    }

    private StepOutcome runCommandStep(PipelineLiveState.RunContext ctx, PipelineDefinition.Step step, int stepIndex,
        String overrideCommand) {
        String command =
            overrideCommand != null && !overrideCommand.isBlank() ? overrideCommand.strip() : step.command();
        if (command.isEmpty()) {
            return new StepOutcome(step.id(), step.kind(), false, 1, "命令步骤缺少 command 配置");
        }
        CommandOutcome outcome = executeCommandWithGate(ctx, step, stepIndex, 1, command);
        if (outcome.exitCode() == 0) {
            return new StepOutcome(step.id(), step.kind(), true, 1, "命令 `" + command + "` 执行成功（exit 0）");
        }
        VerificationFailureExtractor.FailureDigest digest =
            VerificationFailureExtractor.extractForExitCode(ctx.workspace, outcome.output(), outcome.exitCode());
        return new StepOutcome(step.id(), step.kind(), false, 1, digest.formatted());
    }

    private CommandOutcome executeCommandWithGate(PipelineLiveState.RunContext ctx, PipelineDefinition.Step step,
        int stepIndex, int attempt, String command) {
        if (command == null || command.isBlank() || command.indexOf('\0') >= 0 || command.indexOf('\n') >= 0
            || command.indexOf('\r') >= 0) {
            return new CommandOutcome(126, "命令被安全策略拒绝：" + validateCommand(ctx.workspace, command));
        }
        String hazard = validateCommand(ctx.workspace, command);
        if (hazard == null) {
            return commandExecutor.run(ctx.workspace, command);
        }
        if (ctx.approvals == null) {
            return new CommandOutcome(126, "命令被安全策略拒绝：" + hazard);
        }
        ApprovalSpec spec = new ApprovalSpec("高危命令审批：" + command + "（风险：" + hazard + "）",
            PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE.name(),
            PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE.reversibilityNote(),
            Map.of("stage", "high_risk_command", "stepId", step.id(), "command", command, "hazard", hazard));
        ApprovalOutcome gate = requestApproval(ctx, stepIndex, step.displayName(), step.kind(), attempt, spec);
        if (!gate.approved()) {
            return new CommandOutcome(126, gate.message("用户拒绝执行高危命令（" + hazard + "）"));
        }
        publishUpdate(ctx, ctx.stepEvent(STATUS_RUNNING, stepIndex, step, STATUS_RUNNING, attempt,
            elapsed(ctx.startedAtMs), "高危命令已批准，正在执行：" + command), true);
        return commandExecutor == DEFAULT_EXECUTOR
            ? PipelineCommandExecutor.runLocalCommand(ctx.workspace, command,
                () -> Thread.currentThread().isInterrupted(), PipelineCommandExecutor.COMMAND_TIMEOUT_SECONDS, true)
            : commandExecutor.run(ctx.workspace, command);
    }

    private StepOutcome runWalkthroughStep(PipelineDefinition.Step step, String sessionId, String runId) {
        if (walkthroughs == null) {
            return new StepOutcome(step.id(), step.kind(), true, 1, "未启用走查文档服务，已跳过。");
        }
        WorkProductService.Product doc = walkthroughs.generate(sessionId, runId);
        return new StepOutcome(step.id(), step.kind(), true, 1, "已生成走查文档产物 `" + doc.title() + "`（id=" + doc.id() + "）");
    }

    private List<String> resolveTargetFiles(Path workspace, List<String> explicitFiles) {
        if (explicitFiles != null && !explicitFiles.isEmpty()) {
            return explicitFiles.stream().filter(f -> f != null && !f.isBlank()).map(String::strip).distinct().toList();
        }
        if (changes == null || workspace == null) {
            return List.of();
        }
        return changes.inspect(workspace).files().stream().filter(file -> !"D".equalsIgnoreCase(file.status()))
            .map(ChangeService.FileChange::path).distinct().toList();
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

    private static ApprovalSpec preRunApprovalSpec(PipelineDefinition definition) {
        String stepList = definition.steps().stream().map(PipelineDefinition.Step::displayName)
            .reduce((a, b) -> a + " → " + b).orElse("");
        return new ApprovalSpec(
            "确认执行流水线 `" + definition.name() + "`（共 " + definition.steps().size() + " 步：" + stepList + "）",
            PermissionTier.OUT_OF_SANDBOX_REVERSIBLE.name(), "流水线将依次执行上述步骤，可能修改工作区或运行命令，请确认后放行",
            Map.of("stage", "pre_run", "totalSteps", definition.steps().size()));
    }

    private static ApprovalSpec stepApprovalSpec(PipelineDefinition def, PipelineDefinition.Step step, int stepIndex) {
        String prompt = step.approvalPrompt().isEmpty() ? "确认执行流水线 `" + def.name() + "` 第 " + stepIndex + "/"
            + def.steps().size() + " 步 `" + step.displayName() + "`（" + step.kind() + "）" : step.approvalPrompt();
        return new ApprovalSpec(prompt, PermissionTier.OUT_OF_SANDBOX_REVERSIBLE.name(),
            "步骤 `" + step.displayName() + "` 已配置人工审批卡点，批准后继续执行", Map.of("stage", "step", "stepId", step.id()));
    }

    private static long elapsed(long startMs) {
        return Math.max(0L, System.currentTimeMillis() - startMs);
    }

    private static String briefSummary(String text) {
        String clean = text == null ? "" : text.strip();
        return clean.length() > 300 ? clean.substring(0, 300) + "…" : clean;
    }

    private static String trimReply(String reply) {
        String text = reply == null ? "" : reply.strip();
        return text.length() > 800 ? text.substring(0, 800) + "…" : text;
    }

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
