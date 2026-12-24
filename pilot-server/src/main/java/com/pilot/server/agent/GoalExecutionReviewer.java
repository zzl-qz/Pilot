package com.pilot.server.agent;

import static com.pilot.server.agent.GoalExecutionSupport.detail;
import static com.pilot.server.agent.GoalExecutionSupport.isReviewerCitationMistake;
import static com.pilot.server.agent.GoalExecutionSupport.normalizeReviewKey;
import static com.pilot.server.agent.GoalExecutionSupport.reviewSchema;
import static com.pilot.server.agent.GoalExecutionSupport.sameRequirements;
import static com.pilot.server.agent.GoalExecutionSupport.sleepReviewBackoff;
import static com.pilot.server.agent.GoalExecutionSupport.string;
import static com.pilot.server.agent.GoalExecutionSupport.validDecisionShape;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.pilot.core.event.RunFailureCode;
import com.pilot.core.loop.ExecutionPolicy.Stop;
import com.pilot.core.loop.ModelRetryPolicy;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.util.Texts;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.util.Checks;
import com.pilot.server.run.ExecutionMode;
import com.pilot.server.run.ExecutionPhase;
import com.pilot.server.run.ReviewDecision;
import com.pilot.server.run.TaskControlService;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

/**
 * 模型说任务做完时，再请核验模型对照要求和证据检查一遍。
 * 没通过就给出下一步。反复卡在同一个问题时，可以尝试恢复到最近一次检查通过的版本。
 */
@Slf4j
class GoalExecutionReviewer {

    private static final int MAX_REVIEW_TRANSIENT_RETRIES = 2; // 核验器瞬态失败最大重试次数
    private static final int MAX_REVIEW_HISTORY = 12; // 核验历史窗口长度（用于震荡检测）

    private final GoalExecutionStateStore store; // 对照当前要求，保存核验结论和剩余工作
    private final GoalExecutionWorkspaceTracker workspace; // 判断取证后文件是否又变了
    private final GoalExecutionBudget budget; // 给核验请求预留的额度也记在这里
    private final GoalExecutionRevertGuard revertGuard; // 防撤销守卫
    private final GoalExecutionVerifierTracker verifierTracker; // 独立审计追踪器
    private final Supplier<GreenCheckpointManager> greenCheckpointsSupplier; // 需要时取回验证通过的版本
    private final Supplier<Set<String>> availableToolsSupplier; // 本轮可用工具集获取器
    private final BooleanSupplier researchOnlyGoal; // 当前是否为只读调研目标
    private final BooleanSupplier cancelled; // 外部取消信号
    private final ObjectMapper mapper; // JSON 序列化器
    private final PromptLibrary prompts; // 提示词模板库
    private final List<ReviewPoint> reviewHistory = new ArrayList<>(); // 近期核验轨迹
    private GreenCheckpointManager.RollbackOutcome activeRollbackNotice; // 当前生效的回滚提示上下文
    private String issuedGuidanceSignature = ""; // 最近一次已发出的续跑契约签名（防重复注入）

    @Getter
    @EqualsAndHashCode
    private static class ReviewPoint {
        private final String sourceVersion; // 核验时工作区源码版本
        private final String progress; // 进展指纹
        private final String gap; // 归一化缺口描述
        private final String nextAction; // 归一化下一步指令
        ReviewPoint(String sourceVersion, String progress, String gap, String nextAction) {
            this.sourceVersion = sourceVersion;
            this.progress = progress;
            this.gap = gap;
            this.nextAction = nextAction;
        }
    }

    GoalExecutionReviewer(GoalExecutionStateStore store, GoalExecutionWorkspaceTracker workspace,
        GoalExecutionBudget budget, GoalExecutionRevertGuard revertGuard, GoalExecutionVerifierTracker verifierTracker,
        Supplier<GreenCheckpointManager> greenCheckpointsSupplier, Supplier<Set<String>> availableToolsSupplier,
        BooleanSupplier researchOnlyGoal, BooleanSupplier cancelled, ObjectMapper mapper, PromptLibrary prompts) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.workspace = Checks.isNotNull(workspace, "workspace 不能为空");
        this.budget = Checks.isNotNull(budget, "budget 不能为空");
        this.revertGuard = Checks.isNotNull(revertGuard, "revertGuard 不能为空");
        this.verifierTracker = Checks.isNotNull(verifierTracker, "verifierTracker 不能为空");
        this.greenCheckpointsSupplier = Checks.isNotNull(greenCheckpointsSupplier, "greenCheckpointsSupplier 不能为空");
        this.availableToolsSupplier = Checks.isNotNull(availableToolsSupplier, "availableToolsSupplier 不能为空");
        this.researchOnlyGoal = Checks.isNotNull(researchOnlyGoal, "researchOnlyGoal 不能为空");
        this.cancelled = Checks.isNotNull(cancelled, "cancelled 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.prompts = Checks.isNotNull(prompts, "prompts 不能为空");
    }

    /** 同一轮、同一个缺项只提醒一次，避免每次请求都把原话塞进去。 */
    String nextContinuationGuidance(TaskControlService.Execution state) {
        if (!ExecutionMode.GOAL.is(state.mode()) || state.nextAction().isBlank()
            || state.expectedObservation().isBlank()) {
            return null;
        }
        String signature = continuationSignature(state);
        if (signature.equals(issuedGuidanceSignature)) return null;
        issuedGuidanceSignature = signature;
        return continuationPrompt(state);
    }

    /** 一项项核对还有什么没做完。只有要求和证据能对上才允许结束。 */
    String reviewGoal(List<Message> history, TaskControlService.Execution beforeReview, List<Attachment> attachments) {
        activeRollbackNotice = null;
        store.updatePhase(beforeReview, ExecutionPhase.VERIFYING, beforeReview.gap());
        TaskControlService.TaskContract requirements = store.task();
        TaskControlService.Execution state = store.state();
        String beforeVersion = workspace.sourceVersion();
        if (shouldRequestIndependentVerifier(state, beforeVersion)) {
            return requestVerifierAudit(requirements, state, beforeVersion);
        }

        // 请模型核对本轮的证据。已有证据但引错编号时，可以给它一次更正机会。
        String reviewCtx = reviewContext(history, state);
        Map<String, Object> answer = reviewDecision(reviewCtx, attachments);
        // 核验期间用户可能又发来新要求，不能用上一份答案替新要求签字。
        if (!sameRequirements(requirements, store.task())) return "用户要求已变更，请重新核对目标。";
        answer = resolveCorrectedAnswer(reviewCtx, answer, attachments);
        if (!sameRequirements(requirements, store.task())) return "用户要求已变更，请重新核对目标。";
        state = store.state();
        String decision = string(answer, "decision");
        String currentVersion = workspace.sourceVersion();
        String coverageIssue = resolveCoverageIssue(decision, answer, state, currentVersion);

        // 模型说完成了，还得对照当前代码，看受影响的模块、页面或接口有没有实际测过。
        String progress = meaningfulProgress(state.evidence(), currentVersion);
        int idle = progress.equals(state.progress()) ? state.idleReviews() + 1 : 0;
        GateOutcome gated = applyCompletionGates(decision, answer, state, currentVersion, coverageIssue);

        // 几轮都没拿到新证据，或总在同两个问题之间打转时，看看能否退回上次验证通过的版本。
        RollbackCheck rollbackCheck = evaluateRollbackAndOscillation(gated, state, currentVersion, progress, idle);
        currentVersion = rollbackCheck.currentVersion;
        progress = rollbackCheck.progress;
        idle = rollbackCheck.idle;
        boolean stopForOscillation = gated.continueExecutable && rollbackCheck.oscillating;
        boolean stopForIdle = gated.continueExecutable && idle >= 2;
        if (stopForIdle && rollbackCheck.hasFailingChecks) {
            greenCheckpointsSupplier.get().recordFailedApproach(currentVersion,
                GoalExecutionEvidenceGate.buildFailureSignature(state, currentVersion, gated.gap),
                GoalExecutionEvidenceGate.buildFailedSummary(gated.gap, gated.nextAction, currentVersion));
        }

        // 核验结论都要保存，但决定停下时就别再多算一轮。
        TaskControlService.Usage usage =
            ReviewDecision.CONTINUE.is(gated.decision) && !stopForOscillation && !stopForIdle
                ? nextContinuationUsage(state.usage()) : state.usage();
        String phase = gated.complete ? ExecutionPhase.VERIFIED.name()
            : ReviewDecision.stops(gated.decision) ? gated.decision
                : (stopForOscillation || stopForIdle) ? ExecutionPhase.NO_PROGRESS.name()
                    : ExecutionPhase.EXECUTING.name();
        TaskControlService.Execution reviewed =
            store.stamp(state.withMode(ExecutionMode.GOAL.name(), state.reason(), state.criteria(), state.unknowns())
                .withPhase(phase, gated.gap)
                .withReview(idle, progress, gated.complete ? "" : gated.nextAction,
                    gated.complete ? "" : gated.expected)
                .withUsage(state.activeMillis(), usage));
        if (!store.commitForRequirements(requirements, reviewed)) return "用户要求已变更，请重新核对目标。";
        if (gated.complete) return null;
        return finishNonCompleteReview(gated, stopForOscillation, stopForIdle, reviewed);
    }

    /** 还没通过时，分清该等人、该停下，还是已经有明确的下一步。 */
    private String finishNonCompleteReview(GateOutcome gated, boolean stopForOscillation, boolean stopForIdle,
        TaskControlService.Execution reviewed) {
        // 等待唤醒和等用户补充是两种情况，恢复入口也不同。
        Checks.isTrue(!ReviewDecision.WAIT.is(gated.decision),
            () -> new Stop(RunFailureCode.WAITING, detail(gated.gap, gated.expected)));
        Checks.isTrue(!ReviewDecision.NEED_INPUT.is(gated.decision),
            () -> new Stop(RunFailureCode.NEED_INPUT, detail(gated.gap, gated.expected)));
        Checks.isTrue(!WireEnum.in(gated.decision, ReviewDecision.BLOCKED, ReviewDecision.IMPOSSIBLE),
            () -> new Stop(RunFailureCode.BLOCKED, detail(gated.gap, gated.expected)));
        // 能继续就得说清要做的动作及预期结果，还要排除已经反复试过的路线。
        Checks.isTrue(gated.continueExecutable,
            () -> new Stop(RunFailureCode.REVIEW_UNAVAILABLE, "核验器没有返回可执行的下一步，现有结果保持为未核验状态。"));
        Checks.isTrue(!stopForOscillation, () -> new Stop(RunFailureCode.NO_PROGRESS,
            formatNoProgressMessage("检测到核验缺口出现乒乓震荡循环（A -> B -> A），已熔断停止：" + gated.gap, reviewed)));
        Checks.isTrue(!stopForIdle, () -> new Stop(RunFailureCode.NO_PROGRESS,
            formatNoProgressMessage("同一目标缺口连续多轮没有新增有效证据：" + gated.gap, reviewed)));
        issuedGuidanceSignature = continuationSignature(reviewed);
        return continuationPrompt(reviewed);
    }

    private static class GateOutcome {
        final String decision, gap, nextAction, expected;
        final boolean complete, continueExecutable;

        GateOutcome(String decision, String gap, String nextAction, String expected, boolean complete) {
            this.decision = decision;
            this.gap = gap;
            this.nextAction = nextAction;
            this.expected = expected;
            this.complete = complete;
            this.continueExecutable =
                !complete && ReviewDecision.CONTINUE.is(decision) && !nextAction.isBlank() && !expected.isBlank();
        }
    }

    private static class RollbackCheck {
        final String currentVersion, progress;
        final int idle;
        final boolean oscillating, hasFailingChecks;

        RollbackCheck(String currentVersion, String progress, int idle, boolean oscillating, boolean hasFailingChecks) {
            this.currentVersion = currentVersion;
            this.progress = progress;
            this.idle = idle;
            this.oscillating = oscillating;
            this.hasFailingChecks = hasFailingChecks;
        }
    }

    private static String resolveCoverageIssue(String decision, Map<String, Object> answer,
        TaskControlService.Execution state, String currentVersion) {
        return ReviewDecision.COMPLETE.is(decision)
            ? GoalExecutionEvidenceGate.coverageIssue(answer, state, currentVersion) : null;
    }

    /** 有合格证据却引用错编号时给一次改正机会，真的缺检查就回去补做。 */
    private Map<String, Object> resolveCorrectedAnswer(String reviewCtx, Map<String, Object> initialAnswer,
        List<Attachment> attachments) {
        TaskControlService.Execution state = store.state();
        String currentVersion = workspace.sourceVersion();
        String coverageIssue = resolveCoverageIssue(string(initialAnswer, "decision"), initialAnswer, state, currentVersion);
        if (coverageIssue == null || !isReviewerCitationMistake(coverageIssue)
            || !GoalExecutionEvidenceGate.hasEligibleCoverageEvidence(state, currentVersion)
            || !budget.canRetryReviewer(state)) {
            return initialAnswer;
        }
        String correctionPrompt = reviewCtx + "\n\n【核验格式纠偏】你刚才提交的 COMPLETE coverage 无效：" + coverageIssue
            + "。请只引用上方账本中 eligible_for_coverage=true 的真实证据 id 并完整覆盖全部必需 criterion 索引后重新调用 submit_decision；若确实缺少实测证据则改判 CONTINUE。";
        return reviewDecision(correctionPrompt, attachments);
    }

    /** 即便核验模型给了通过，也要复查证据、代码版本和实际测试范围。 */
    private GateOutcome applyCompletionGates(String decision, Map<String, Object> answer,
        TaskControlService.Execution state, String currentVersion, String coverageIssue) {
        String gap = string(answer, "gap");
        String nextAction = string(answer, "next_action");
        String expected = string(answer, "expected_observation");
        if (!ReviewDecision.COMPLETE.is(decision)) return new GateOutcome(decision, gap, nextAction, expected, false);
        // 先看每条必需条件能不能找到它引用的证据。
        if (coverageIssue != null) {
            return new GateOutcome(ReviewDecision.CONTINUE.name(), "核验结论缺少可追溯的必需条件证据：" + coverageIssue,
                "补充与未覆盖条件直接相关的验证证据", "每个必需条件都能引用实际成功证据", false);
        }
        boolean codeChanged = workspace.hasVerifiableCodeChanges(state);
        if (codeChanged && !GoalExecutionEvidenceGate.passingCurrentCheck(state, currentVersion)) {
            return new GateOutcome(ReviewDecision.CONTINUE.name(), "代码改动缺少当前版本的成功验证", "运行最贴近改动的测试或构建",
                "当前源码版本对应的验证命令成功退出", false);
        }
        // 只测了下游模块时，实际用的可能还是没改过的上游依赖。
        String reactorGap = codeChanged ? GoalExecutionEvidenceGate.mavenReactorCoverageGap(workspace.root(), state,
            workspace.effectiveChangedPaths(state), currentVersion) : null;
        if (reactorGap != null) {
            return new GateOutcome(ReviewDecision.CONTINUE.name(), reactorGap,
                "使用包含 -am / --also-make 或完整 reactor 的 Maven 命令重跑下游模块测试", "下游模块基于当前工作区最新上游源码编译并测试通过", false);
        }
        if (!requiresUiWebApiRuntimeVerification(state)) {
            return new GateOutcome(decision, gap, nextAction, expected, true);
        }
        // 涉及网页或接口时，光构建通过还说明不了运行时的表现。
        String e2eGap = GoalExecutionEvidenceGate.uiWebApiVerificationGap(mapper, state,
            workspace.effectiveChangedPaths(state), currentVersion);
        if (e2eGap == null) return new GateOutcome(decision, gap, nextAction, expected, true);
        String browserNext = usesBrowserAgentOnly()
            ? "对当前版本执行真实浏览器运行时验证（调用 browser_agent 或 run_e2e_spec）或运行通过的 E2E/集成测试"
            : "对当前版本执行真实浏览器运行时验证（browser observe 或 inspect(layout=true)）或运行通过的 E2E 测试";
        return new GateOutcome(ReviewDecision.CONTINUE.name(), e2eGap, browserNext,
            "当前版本获得无布局/控制台/网络失败的浏览器运行时验证证据，或 E2E 测试通过", false);
    }

    /** 看是否在几个失败状态间来回切换，有能恢复的通过版本时先尝试退回去。 */
    private RollbackCheck evaluateRollbackAndOscillation(GateOutcome gated, TaskControlService.Execution state,
        String currentVersion, String progress, int idle) {
        if (!gated.continueExecutable) return new RollbackCheck(currentVersion, progress, idle, false, false);
        ReviewPoint reviewPoint =
            new ReviewPoint(currentVersion, progress, normalizeReviewKey(gated.gap), normalizeReviewKey(gated.nextAction));
        // 先和之前的记录比较，别把刚添加的这条拿来和自己比。
        boolean oscillating = isReviewOscillating(reviewPoint);
        recordReviewPoint(reviewPoint);
        boolean hasFailingChecks = GoalExecutionEvidenceGate.hasFailingCurrentChecks(mapper, state, currentVersion);
        boolean rollbackCandidate = (idle == 1 && (hasFailingChecks || oscillating)) || (oscillating && idle < 2);
        if (!rollbackCandidate) return new RollbackCheck(currentVersion, progress, idle, oscillating, hasFailingChecks);
        // 回退前记住失败的做法，下一轮才知道哪条路刚刚走不通。
        String errorSignature = GoalExecutionEvidenceGate.buildFailureSignature(state, currentVersion, gated.gap);
        String failedSummary = GoalExecutionEvidenceGate.buildFailedSummary(gated.gap, gated.nextAction, currentVersion);
        GreenCheckpointManager.RollbackOutcome rollback =
            greenCheckpointsSupplier.get().tryRollback(currentVersion, errorSignature, failedSummary);
        if (!rollback.rolledBack()) {
            return new RollbackCheck(currentVersion, progress, idle, oscillating, hasFailingChecks);
        }
        // 回退已经改变工作区，要重新取版本和有效进度。
        activeRollbackNotice = rollback;
        String nextVersion = workspace.sourceVersion();
        String nextProgress = meaningfulProgress(state.evidence(), nextVersion);
        revertGuard.onRollbackApplied(nextVersion);
        log.info("Goal 会话 {} 已触发 Green Checkpoint 自动回滚与换路：{}", store.session(), rollback.reason());
        return new RollbackCheck(nextVersion, nextProgress, Math.max(idle, 1), false, hasFailingChecks);
    }

    /** 改动范围、当前检查和剩余额度都合适时，再另请一个子任务独立复核。 */
    private boolean shouldRequestIndependentVerifier(TaskControlService.Execution state, String currentVersion) {
        Set<String> tools = availableToolsSupplier.get();
        boolean spawnAvailable = tools != null && tools.contains(ToolNames.SPAWN_AGENT);
        boolean checksPass = GoalExecutionEvidenceGate.passingCurrentCheck(state, currentVersion);
        String reactorGap = GoalExecutionEvidenceGate.mavenReactorCoverageGap(workspace.root(), state,
            workspace.effectiveChangedPaths(state), currentVersion);
        return verifierTracker.shouldRequest(state, currentVersion, spawnAvailable,
            workspace.effectiveSubstantiveCodePaths(state), budget.hasRemainingBudgetForVerifier(state), checksPass,
            reactorGap);
    }

    /** 结合实际改动和浏览器可用情况判断是否需要页面运行证据。 */
    private boolean requiresUiWebApiRuntimeVerification(TaskControlService.Execution state) {
        return GoalExecutionReviewPrompts.browserToolAvailable(availableToolsSupplier.get())
            && !GoalEvidence.isBrowserToolUnavailable(state.evidence())
            && GoalEvidence.touchesUiWebOrApiCode(workspace.effectiveChangedPaths(state), state.evidence());
    }

    private boolean usesBrowserAgentOnly() {
        return GoalExecutionReviewPrompts.usesBrowserAgentOnly(availableToolsSupplier.get());
    }

    /** 把尚待独立核验的文件和期望结果留到下一轮，不能直接宣告完成。 */
    private String requestVerifierAudit(TaskControlService.TaskContract requirements,
        TaskControlService.Execution state, String currentVersion) {
        verifierTracker.markRequested();
        String gap = GoalExecutionVerifierTracker.VERIFIER_GAP_PREFIX + "：当前复杂代码改动尚未在最新源码版本执行独立新鲜上下文 verifier 审计";
        String nextAction = verifierTracker.buildNextAction(workspace.effectiveSubstantiveCodePaths(state));
        String expected = "独立只读 verifier 子代理先完成当前版本的逐条需求核对、同级兄弟入口排查与逻辑边界/props/key 审查，再按需补跑缺口定向测试并返回审计结论";
        String progress = meaningfulProgress(state.evidence(), currentVersion);
        TaskControlService.Execution reviewed =
            store.stamp(state.withMode(ExecutionMode.GOAL.name(), state.reason(), state.criteria(), state.unknowns())
                .withPhase(ExecutionPhase.EXECUTING.name(), gap).withReview(0, progress, nextAction, expected)
                .withUsage(state.activeMillis(), nextContinuationUsage(state.usage())));
        if (!store.commitForRequirements(requirements, reviewed)) return "用户要求已变更，请重新核对目标。";
        issuedGuidanceSignature = continuationSignature(reviewed);
        return continuationPrompt(reviewed);
    }

    /** 核验回复格式错误和网络请求失败分别重试，免得一次断网就浪费一次纠正格式的机会。 */
    private Map<String, Object> reviewDecision(String context, List<Attachment> attachments) {
        String toolName = "submit_decision";
        RuntimeException lastFailure = null;
        int malformedAttempts = 0;
        int transientRetries = 0;
        while (malformedAttempts < 2) {
            ReviewAttempt attempt = tryInvokeReviewOnce(context, attachments, toolName);
            if (attempt.args != null) return attempt.args;
            // 请求发成了但没拿到规范的答复，才算一次格式错误。
            if (attempt.failure == null) {
                malformedAttempts++;
                continue;
            }
            lastFailure = handleTransientReviewFailure(attempt.failure, ++transientRetries);
            if (lastFailure != null) break;
        }
        // 两类重试都没拿到结论时，留下失败原因供下次恢复。
        String reason = lastFailure == null ? "核验器重试后仍未返回有效结构" : Objects.toString(lastFailure.getMessage(), "未知错误");
        store.updatePhase(store.state(), ExecutionPhase.VERIFICATION_FAILED, reason);
        throw new Stop(RunFailureCode.VERIFICATION_FAILED, "收尾核验暂时不可用，现有结果保持为未核验状态：" + Texts.oneLine(reason, 180));
    }

    private static class ReviewAttempt {
        final Map<String, Object> args;
        final RuntimeException failure;
        ReviewAttempt(Map<String, Object> args, RuntimeException failure) {
            this.args = args;
            this.failure = failure;
        }
    }

    /** 主动停止的信号直接交回主循环，不能当成调用失败又重试一遍。 */
    private ReviewAttempt tryInvokeReviewOnce(String context, List<Attachment> attachments, String toolName) {
        try {
            return new ReviewAttempt(invokeReviewOnce(context, attachments, toolName), null);
        } catch (Stop stop) {
            throw stop;
        } catch (RuntimeException failure) {
            return new ReviewAttempt(null, failure);
        }
    }

    /** 返回 null 表示已退避等待可继续重试；返回非 null 异常表示终止重试。 */
    private RuntimeException handleTransientReviewFailure(RuntimeException failure, int retryAttempt) {
        if (!ModelRetryPolicy.isTransient(failure) || retryAttempt > MAX_REVIEW_TRANSIENT_RETRIES
            || cancelled.getAsBoolean()) {
            return failure;
        }
        return sleepReviewBackoff(retryAttempt) ? null
            : new RuntimeException("核验器重试等待被中断", new InterruptedException());
    }

    /** 核验模型只能通过约定的工具给一次结论，普通文字不能用来决定任务完成。 */
    private Map<String, Object> invokeReviewOnce(String context, List<Attachment> attachments, String toolName) {
        List<Message> messages =
            List.of(Message.system(prompts.render("goal/review", Map.of())), Message.user(context, attachments));
        // 只有这次请求能用核验预留的额度，调用失败也要切回普通模式。
        budget.setReviewing(true);
        ModelResponse response;
        try {
            response = ModelRequestScope.within("review", null, false, () -> budget.budgetedClient()
                .chat(messages, List.of(new ToolDefinition(toolName, "提交结构化核验，不执行其他操作", reviewSchema()))));
        } finally {
            budget.setReviewing(false);
        }
        // 不能从好几份可能相互冲突的决定里挑一个来用。
        if (response.toolCalls() == null || response.toolCalls().size() != 1
            || !toolName.equals(response.toolCalls().getFirst().name())) {
            return null;
        }
        Map<String, Object> args = response.toolCalls().getFirst().args();
        return validDecisionShape(args) ? args : null;
    }

    private String reviewContext(List<Message> history, TaskControlService.Execution state) {
        return GoalExecutionReviewPrompts.reviewContext(store.taskPrompt(), mapper, state, workspace.sourceVersion(),
            history, availableToolsSupplier.get());
    }

    private String continuationPrompt(TaskControlService.Execution state) {
        return GoalExecutionReviewPrompts.continuationPrompt(mapper, prompts, store.task(), state,
            budget.requestBudget(), greenCheckpointsSupplier.get(), activeRollbackNotice,
            revertGuard.consumeContinuationAntiRevert(workspace.sourceVersion()));
    }

    private String meaningfulProgress(List<TaskControlService.Evidence> evidence, String currentVersion) {
        return GoalExecutionEvidenceGate.meaningfulProgress(mapper, evidence, currentVersion,
            researchOnlyGoal.getAsBoolean());
    }

    private String formatNoProgressMessage(String headline, TaskControlService.Execution reviewed) {
        return GoalExecutionReviewPrompts.formatNoProgressMessage(prompts, greenCheckpointsSupplier.get(), headline,
            reviewed);
    }

    /** 连续不变交给停滞计数处理，这里只找离开一个状态又回来的情况。 */
    private boolean isReviewOscillating(ReviewPoint next) {
        int size = reviewHistory.size();
        if (size < 2) return false;
        ReviewPoint last = reviewHistory.get(size - 1);
        if (last.equals(next) || last.getProgress().equals(next.getProgress())) return false;
        for (int i = 0; i < size - 1; i++) {
            ReviewPoint prior = reviewHistory.get(i);
            if (prior.equals(next) || prior.getProgress().equals(next.getProgress())) return true;
        }
        return false;
    }

    private void recordReviewPoint(ReviewPoint point) {
        reviewHistory.add(point);
        if (reviewHistory.size() > MAX_REVIEW_HISTORY) reviewHistory.removeFirst();
    }

    private static TaskControlService.Usage nextContinuationUsage(TaskControlService.Usage usage) {
        return new TaskControlService.Usage(usage.inputTokens(), usage.outputTokens(), usage.reasoningTokens(),
            usage.inputAllowance(), usage.outputAllowance(), usage.continuationRounds() + 1, usage.cache());
    }

    /** 连续几轮可能缺同一项，把轮次也算进去，下一轮仍能收到提醒。 */
    private static String continuationSignature(TaskControlService.Execution state) {
        return state.gap() + "\n" + state.nextAction() + "\n" + state.expectedObservation() + "\n"
            + state.usage().continuationRounds();
    }
}
