package com.pilot.core.loop;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.pilot.core.flow.GoalIntent;
import com.pilot.core.lint.LintGate;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.quality.IndependentCodeReviewer;
import com.pilot.core.quality.TextChange;

import lombok.Getter;

/**
 * 收尾门：在模型声称完成时统一协调验证状态、计划进度、临时残留、质量证据与自审门禁。
 */
class CompletionGate {

    enum HaltKind {
        NONE, LINT_BLOCKED, LINT_STOP, VERIFICATION_FAILED, VERIFICATION_MISSING
    }

    record Nudge(String prompt, String reason, int attempt, int max, HaltKind haltKind) {
        Nudge(String prompt, String reason, int attempt, int max) {
            this(prompt, reason, attempt, max, HaltKind.NONE);
        }

        Nudge(String prompt, String reason, int attempt, int max, boolean halt) {
            this(prompt, reason, attempt, max, halt ? HaltKind.LINT_STOP : HaltKind.NONE);
        }

        boolean halt() {
            return haltKind != HaltKind.NONE;
        }
    }

    @Getter
    static class GateContext {

        private final Set<String> changedFiles;
        private final List<String> checks;
        private final List<PlanItem> plan;
        private final List<String> openSteps;
        private final Path workspace;
        private final ReviewScope review;

        GateContext(Set<String> changedFiles, List<String> checks, List<PlanItem> plan, List<String> openSteps,
            Path workspace, ReviewScope review) {
            this.changedFiles = changedFiles;
            this.checks = checks;
            this.plan = plan;
            this.openSteps = openSteps;
            this.workspace = workspace;
            this.review = review;
        }

        boolean changed() {
            return !changedFiles.isEmpty();
        }
    }

    @Getter
    static class ReviewScope {

        private final boolean independentReview;
        private final Map<String, TextChange> qualityChanges;
        private final IndependentCodeReviewer codeReviewer;
        private final String candidateAnswer;

        ReviewScope(boolean independentReview, Map<String, TextChange> qualityChanges,
            IndependentCodeReviewer codeReviewer, String candidateAnswer) {
            this.independentReview = independentReview;
            this.qualityChanges = qualityChanges;
            this.codeReviewer = codeReviewer;
            this.candidateAnswer = candidateAnswer;
        }
    }

    private final BooleanSupplier enabled;
    private final String goal;
    private final CompletionGateState state;
    private final CompletionGateVerificationRules verificationRules;
    private final CompletionGateDeliveryChecks deliveryChecks;

    CompletionGate(boolean enabled, String goal) {
        this(enabled, goal, LintGate.enabled());
    }

    CompletionGate(boolean enabled, String goal, LintGate lintGate) {
        this(enabled, goal, lintGate, false);
    }

    CompletionGate(boolean enabled, String goal, LintGate lintGate, boolean readOnlySession) {
        this(enabled, goal, lintGate, readOnlySession, true);
    }

    CompletionGate(boolean enabled, String goal, LintGate lintGate, boolean readOnlySession,
        boolean selfReviewEnabled) {
        this(() -> enabled, goal, lintGate, readOnlySession, selfReviewEnabled);
    }

    CompletionGate(BooleanSupplier enabled, String goal, LintGate lintGate, boolean readOnlySession,
        boolean selfReviewEnabled) {
        this(enabled, goal, lintGate, () -> readOnlySession, selfReviewEnabled);
    }

    CompletionGate(BooleanSupplier enabled, String goal, LintGate lintGate, BooleanSupplier readOnlySession,
        boolean selfReviewEnabled) {
        this.enabled = enabled == null ? () -> false : enabled;
        this.goal = goal;
        this.state = new CompletionGateState(goal, readOnlySession);
        this.verificationRules = new CompletionGateVerificationRules(state, lintGate);
        this.deliveryChecks = new CompletionGateDeliveryChecks(state, goal, selfReviewEnabled);
    }

    CompletionGate withConvergenceGuard(ConvergenceGuard guard) {
        return withConvergenceGuards(guard, new ConvergenceGuard());
    }

    synchronized CompletionGate withConvergenceGuards(ConvergenceGuard unitGuard, ConvergenceGuard e2eGuard) {
        state.setConvergenceGuards(unitGuard, e2eGuard);
        return this;
    }

    synchronized CompletionGate withCommandVerificationAvailable(boolean available) {
        state.setCanVerifyWithCommand(available);
        return this;
    }

    synchronized CompletionGate withFileEditingAvailable(boolean available) {
        state.setCanEditFiles(available);
        return this;
    }

    synchronized CompletionGate withDiffInspectionAvailable(boolean available) {
        state.setCanInspectDiff(available);
        return this;
    }

    /** 记录文件编辑工具回执中的快速语法诊断状态；未报语法错时按磁盘复检确认是否真正修复 */
    synchronized void recordFileEditDiagnostics(Collection<String> changedPaths, String toolOutput,
        Path workspaceRoot) {
        state.getSyntaxGuard().recordFromToolResult(changedPaths, toolOutput, workspaceRoot);
    }

    synchronized void countToolCall() {
        state.countToolCall();
    }

    /** 标记本轮确实通过直接文件编辑工具改过可验证源码（区别于纯 Git 命令导致的暂存/检出工作区变化） */
    synchronized void markDirectCodeEdit() {
        state.markDirectCodeEdit();
    }

    synchronized void markDiffInspected() {
        markDiffInspected(false);
    }

    synchronized void markDiffInspected(boolean wideContext) {
        state.markDiffInspected(wideContext);
    }

    synchronized boolean isDiffInspectedOnCurrentCode() {
        return state.isDiffInspectedOnCurrentCode();
    }

    synchronized boolean isWideDiffInspectedOnCurrentCode() {
        return state.isWideDiffInspectedOnCurrentCode();
    }

    synchronized void recordExternalBlocker() {
        state.recordExternalBlocker();
    }

    synchronized void clearExternalBlocker() {
        state.clearExternalBlocker();
    }

    synchronized boolean hasExternalBlockerObserved() {
        return state.isExternalBlockerObserved();
    }

    synchronized boolean isReadOnlySession() {
        return state.isReadOnlySession();
    }

    /** 本轮是否已产生经当前版本验证通过的实质代码交付 */
    synchronized boolean isVerifiedDelivery(Set<String> changedFiles, List<String> checks) {
        return state.isVerifiedDelivery(changedFiles, checks);
    }

    void recordOutcome(Collection<String> changedPaths, List<String> outcomeChecks) {
        recordOutcome(changedPaths, outcomeChecks, false);
    }

    synchronized ToolExecutor.Outcome scopeCommandResult(ToolCall call, ToolExecutor.Outcome outcome) {
        return state.scopeCommandResult(call, outcome);
    }

    synchronized void recordOutcome(Collection<String> changedPaths, List<String> outcomeChecks,
        boolean nestedSandboxFailure) {
        state.recordOutcome(changedPaths, outcomeChecks, nestedSandboxFailure);
    }

    synchronized void recordVerificationFailure(String digest, String signature) {
        state.recordVerificationFailure(digest, signature);
    }

    synchronized void recordBrowserRuntimeHealth(int consoleErrors, int pageErrors, int failedRequests,
        boolean layoutPassed) {
        recordBrowserRuntimeHealth(consoleErrors, pageErrors, failedRequests, Boolean.valueOf(layoutPassed));
    }

    synchronized void recordBrowserRuntimeHealth(int consoleErrors, int pageErrors, int failedRequests,
        Boolean layoutPassed) {
        state.recordBrowserRuntimeHealth(consoleErrors, pageErrors, failedRequests, layoutPassed);
    }

    synchronized void recordE2eOutcome(boolean passed, String digest, String signature) {
        state.recordE2eOutcome(passed, digest, signature);
    }

    synchronized void recordTarget(ToolCall call) {
        state.recordTarget(call);
    }

    synchronized void restoreFrom(List<Message> history) {
        state.restoreFrom(history);
    }

    Nudge evaluate(Set<String> changedFiles, List<String> checks, List<PlanItem> plan, List<String> openSteps) {
        return evaluate(changedFiles, checks, plan, openSteps, false);
    }

    Nudge evaluate(Set<String> changedFiles, List<String> checks, List<PlanItem> plan, List<String> openSteps,
        boolean independentReview) {
        return evaluate(changedFiles, checks, plan, openSteps, independentReview, Map.of());
    }

    Nudge evaluate(Set<String> changedFiles, List<String> checks, List<PlanItem> plan, List<String> openSteps,
        boolean independentReview, Map<String, TextChange> qualityChanges) {
        return evaluate(changedFiles, checks, plan, openSteps, independentReview, qualityChanges, null, null);
    }

    Nudge evaluate(Set<String> changedFiles, List<String> checks, List<PlanItem> plan, List<String> openSteps,
        boolean independentReview, Map<String, TextChange> qualityChanges, Path workspaceRoot,
        IndependentCodeReviewer codeReviewer) {
        return evaluate(changedFiles, checks, plan, openSteps, independentReview, qualityChanges, workspaceRoot,
            codeReviewer, "");
    }

    synchronized Nudge evaluate(Set<String> changedFiles, List<String> checks, List<PlanItem> plan,
        List<String> openSteps, boolean independentReview, Map<String, TextChange> qualityChanges, Path workspaceRoot,
        IndependentCodeReviewer codeReviewer, String candidateAnswer) {
        Path workspace =
            workspaceRoot != null ? workspaceRoot : codeReviewer == null ? null : codeReviewer.workspaceRoot();
        Nudge syntaxNudge = verificationRules.checkSyntaxErrors(workspace);
        if (syntaxNudge != null) {
            return syntaxNudge;
        }
        if (!enabled.getAsBoolean()) {
            return firstNudge(List.of(
                () -> verificationRules.checkUnverifiedPostEditDelivery(changedFiles, checks, workspace),
                () -> deliveryChecks.checkCargoWorkspaceCoverage(changedFiles, checks, workspace),
                () -> deliveryChecks.checkTestAssertionWeakening(changedFiles, workspace),
                () -> deliveryChecks.checkUngroundedSelfBlocking(changedFiles, plan, openSteps, independentReview,
                    candidateAnswer),
                () -> deliveryChecks.checkDeferredContinuation(changedFiles, openSteps, independentReview,
                    candidateAnswer),
                () -> deliveryChecks.checkUnstartedDelivery(changedFiles, openSteps, independentReview,
                    candidateAnswer),
                () -> deliveryChecks.checkRequirementDiffReconciliation(changedFiles, openSteps, workspace,
                    qualityChanges)));
        }
        return evaluateStrict(new GateContext(changedFiles, checks, plan, openSteps, workspace,
            new ReviewScope(independentReview, qualityChanges, codeReviewer, candidateAnswer)));
    }

    /** 上下文接近上限无法再追加普通催办轮次时的硬门禁兜底评估 */
    synchronized Nudge evaluateUnderPressure(Set<String> changedFiles, List<String> checks, Path workspaceRoot,
        IndependentCodeReviewer codeReviewer) {
        Path workspace =
            workspaceRoot != null ? workspaceRoot : codeReviewer == null ? null : codeReviewer.workspaceRoot();
        return verificationRules.evaluateUnderPressure(enabled.getAsBoolean(), changedFiles, checks, workspace);
    }

    synchronized void baseline(List<String> checks) {
        state.baseline(checks);
    }

    synchronized boolean hasBrowserRuntimeFailure() {
        return state.hasBrowserRuntimeFailure();
    }

    synchronized boolean hasE2eFailure() {
        return state.hasE2eFailure();
    }

    synchronized boolean hasRuntimeOrE2eFailure() {
        return state.hasRuntimeOrE2eFailure();
    }

    synchronized boolean hasCurrentE2ePass() {
        return state.hasCurrentE2ePass();
    }

    synchronized boolean hasCurrentBrowserHealthPass() {
        return state.hasCurrentBrowserHealthPass();
    }

    synchronized ConvergenceGuard.Verdict lastConvergenceVerdict() {
        return state.activeConvergenceVerdict();
    }

    synchronized boolean hasPassingTestForCurrentVersion(List<String> checks) {
        return state.hasPassingTestForCurrentVersion(checks);
    }

    synchronized List<String> currentPassingTests() {
        return state.currentPassingTests();
    }

    synchronized List<String> currentChecks() {
        return state.currentCheckLines();
    }

    synchronized void markAssessedWithoutTestSuite() {
        state.markAssessedWithoutTestSuite();
    }

    static List<String> detectCrossFileDuplicateBlocks(Path workspace, List<String> codeFiles,
        Map<String, TextChange> qualityChanges) {
        return CompletionGateWorkspaceScanner.detectCrossFileDuplicateBlocks(workspace, codeFiles, qualityChanges);
    }

    static boolean hasExplicitMultiItemGoal(String goal) {
        return CompletionGateTextRules.hasExplicitMultiItemGoal(goal);
    }

    static boolean hasMultiRequirementGoal(String goal) {
        return CompletionGateTextRules.hasMultiRequirementGoal(goal);
    }

    static boolean looksLikeDeferredContinuation(String text) {
        return CompletionGateTextRules.looksLikeDeferredContinuation(text);
    }

    static boolean looksLikeUnfinishedStatus(String text) {
        return CompletionGateTextRules.looksLikeUnfinishedStatus(text);
    }

    static String scratchToken(String rawPath) {
        return CompletionGateWorkspaceScanner.scratchToken(rawPath);
    }

    private Nudge evaluateStrict(GateContext ctx) {
        boolean readOnlyTask = state.isReadOnlySession();
        Nudge openPlan = deliveryChecks.checkOpenPlan(ctx, readOnlyTask);
        if (openPlan != null) {
            return openPlan;
        }
        // 只读任务没有改动，但纯调研目标且工具调用 >=2 次时同样要核对覆盖范围
        boolean researching =
            !ctx.changed() && state.getToolCalls() >= 2 && (readOnlyTask || GoalIntent.isResearchOnly(goal));
        Nudge noAction = deliveryChecks.checkNoAction(ctx, readOnlyTask, researching);
        if (noAction != null) {
            return noAction;
        }
        if (!ctx.changed() && !researching && !state.hasRuntimeOrE2eFailure()) {
            return null;
        }
        boolean needsVerify = state.needsVerification(ctx.getChecks());
        return firstNudge(List.of(() -> deliveryChecks.checkScratchFiles(ctx), () -> verificationRules.checkLint(ctx),
            () -> verificationRules.checkVerification(ctx, needsVerify),
            () -> deliveryChecks.checkCargoWorkspaceCoverage(ctx.getChangedFiles(), ctx.getChecks(),
                ctx.getWorkspace()),
            () -> deliveryChecks.checkTestAssertionWeakening(ctx.getChangedFiles(), ctx.getWorkspace()),
            () -> deliveryChecks.checkEvidence(ctx, readOnlyTask, needsVerify),
            () -> deliveryChecks.checkIndependentReview(ctx, needsVerify),
            () -> deliveryChecks.checkRequirementDiffReconciliation(ctx.getChangedFiles(), ctx.getOpenSteps(),
                ctx.getWorkspace(), ctx.getReview().getQualityChanges()),
            () -> deliveryChecks.checkSelfReview(ctx)));
    }

    private static Nudge firstNudge(List<Supplier<Nudge>> checks) {
        for (Supplier<Nudge> check : checks) {
            Nudge nudge = check.get();
            if (nudge != null) {
                return nudge;
            }
        }
        return null;
    }
}
