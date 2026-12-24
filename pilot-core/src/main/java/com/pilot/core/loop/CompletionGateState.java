package com.pilot.core.loop;

import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

import com.pilot.core.flow.GoalIntent;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.MavenReactorCoverage;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;

import lombok.Getter;
import lombok.Setter;

/**
 * 收尾门运行态账本：统一维护当前代码版本、构建/测试结果、浏览器与 E2E 运行态健康、收敛守卫与工具能力标记。
 */
@Getter
class CompletionGateState {

    private final String goal;
    private final BooleanSupplier readOnlySession;
    private final DeliverySyntaxGuard syntaxGuard = new DeliverySyntaxGuard();

    private Set<String> baselineChecks = Set.of(); // 本轮开始前就已失败且之后无变化的检查
    private boolean externalBlockerObserved; // 是否观测到真实权限/沙箱/缺命令/网络等外部阻塞
    @Setter
    private boolean canVerifyWithCommand; // 是否具备可执行验证命令工具
    @Setter
    private boolean canEditFiles = true; // 是否具备写文件工具
    @Setter
    private boolean canInspectDiff = true; // 是否具备查看 git diff 工具
    private boolean codeDirtySincePassingCheck; // 最近一次通过构建/测试后是否再次改码
    private boolean verificationAttemptedSinceLastCodeChange; // 最近一次改码后是否至少尝试过验证命令
    private final Map<String, Boolean> latestCheckPassedByCommand = new LinkedHashMap<>();
    private boolean failingCheckSinceLastCodeChange; // 最近一次改码后是否存在失败的构建/测试
    private final Map<String, String> currentChecks = new LinkedHashMap<>();
    private final Map<String, String> currentTests = new LinkedHashMap<>();
    private final Set<String> launchedOnCurrentCode = new LinkedHashSet<>();
    private boolean editedCodeDirectly; // 是否通过直接文件编辑工具改过可验证源码
    private boolean assessedWithoutTestSuite; // 独立验证已确认无工程测试框架并软放行
    private String lastFailureDigest = "";
    private ConvergenceGuard convergenceGuard = defaultUnitConvergenceGuard();
    private ConvergenceGuard e2eConvergenceGuard = new ConvergenceGuard();
    private ConvergenceGuard.Verdict lastConvergenceVerdict = ConvergenceGuard.Verdict.ok(0, 0, 0L);
    private ConvergenceGuard.Verdict lastE2eConvergenceVerdict = ConvergenceGuard.Verdict.ok(0, 0, 0L);
    private long codeRevision;
    private boolean diffInspectedOnCurrentCode;
    private boolean wideDiffInspectedOnCurrentCode;
    private boolean browserHealthObservedOnCurrentCode;
    private int browserConsoleErrors;
    private int browserPageErrors;
    private int browserFailedRequests;
    private boolean browserLayoutPassed = true;
    private boolean e2eObservedOnCurrentCode;
    private boolean e2ePassedOnCurrentCode;
    private String e2eFailureDigest = "";
    private String e2eFailureSignature = "";
    private boolean observedAnyOutcome;
    private int toolCalls;
    private final Set<String> inspected = new LinkedHashSet<>();

    CompletionGateState(String goal, BooleanSupplier readOnlySession) {
        this.goal = goal;
        this.readOnlySession = readOnlySession == null ? () -> false : readOnlySession;
    }

    void setConvergenceGuards(ConvergenceGuard unitGuard, ConvergenceGuard e2eGuard) {
        this.convergenceGuard = unitGuard == null ? defaultUnitConvergenceGuard() : unitGuard;
        this.e2eConvergenceGuard = e2eGuard == null ? new ConvergenceGuard() : e2eGuard;
        this.lastConvergenceVerdict = ConvergenceGuard.Verdict.ok(0, 0, 0L);
        this.lastE2eConvergenceVerdict = ConvergenceGuard.Verdict.ok(0, 0, 0L);
    }

    private static ConvergenceGuard defaultUnitConvergenceGuard() {
        VerificationLoopTracker.Thresholds defaults = VerificationLoopTracker.Thresholds.defaults();
        return new ConvergenceGuard(new ConvergenceGuard.Config(defaults.sameSignatureAbort(),
            defaults.sameSignatureAbort(), ConvergenceGuard.Config.DEFAULT_MAX_CYCLE_LENGTH,
            ConvergenceGuard.Config.DEFAULT_WINDOW_SIZE, defaults.totalFailureAbort(),
            Math.max(defaults.totalFailureAbort() * 3, 24), VerificationLoopTracker.DEFAULT_TRACKER_MAX_WALL_CLOCK_MS));
    }

    void countToolCall() {
        toolCalls++;
    }

    void markDirectCodeEdit() {
        editedCodeDirectly = true;
    }

    void markDiffInspected(boolean wideContext) {
        diffInspectedOnCurrentCode = true;
        if (wideContext) {
            wideDiffInspectedOnCurrentCode = true;
        }
    }

    void recordExternalBlocker() {
        externalBlockerObserved = true;
    }

    void clearExternalBlocker() {
        externalBlockerObserved = false;
    }

    boolean isPureRoutineVcsRun() {
        return !editedCodeDirectly && VerificationCheck.isRoutineVcsTask(goal);
    }

    boolean isReadOnlySession() {
        return readOnlySession.getAsBoolean() || GoalIntent.isExplicitReadOnly(goal);
    }

    boolean isVerifiedDelivery(Set<String> changedFiles, List<String> checks) {
        if (changedFiles == null || changedFiles.isEmpty()) {
            return false;
        }
        List<String> substantive = changedFiles.stream()
            .filter(path -> path != null && !path.isBlank() && CompletionGateWorkspaceScanner.scratchToken(path) == null)
            .toList();
        if (substantive.isEmpty() || !CompletionGateWorkspaceScanner.touchesCode(substantive)) {
            return false;
        }
        return isCurrentVersionVerified(checks);
    }

    /** 轮询只报告进程当时测过的代码；启动后再改码，原进程终态仍可读但不能验证新版本 */
    ToolExecutor.Outcome scopeCommandResult(ToolCall call, ToolExecutor.Outcome outcome) {
        trackLaunchedCommand(call, outcome);
        if (!ToolNames.COMMAND_STATUS.equals(call.name()) || outcome.checks().isEmpty()
            || !outcome.changedPaths().isEmpty()) {
            return outcome;
        }
        Object id = call.args() == null ? null : call.args().get("taskId");
        if (id instanceof String taskId && launchedOnCurrentCode.contains(taskId)) return outcome;
        List<String> stale = outcome.checks().stream().map(VerificationCheck::commandKey)
            .map(command -> command + " → STALE（验证期间源码发生变化或启动版本未知）").toList();
        return new ToolExecutor.Outcome(call.name(), outcome.result() + "\n本次结果仅对应启动时的版本，请核对当前改动。",
            outcome.changedPaths(), stale, outcome.status(), outcome.images());
    }

    private void trackLaunchedCommand(ToolCall call, ToolExecutor.Outcome outcome) {
        if (!ToolNames.RUN_COMMAND.equals(call.name()) || outcome.status() != ToolExecutor.OutcomeStatus.RUNNING) return;
        String id = ToolResults.commandTaskId(outcome.result());
        if (!id.isBlank()) launchedOnCurrentCode.add(id);
    }

    void recordOutcome(Collection<String> changedPaths, List<String> outcomeChecks, boolean nestedSandboxFailure) {
        observedAnyOutcome = true;
        boolean changed = changedPaths != null && !changedPaths.isEmpty();
        boolean codeChanged = changed && CompletionGateWorkspaceScanner.touchesCode(changedPaths);
        // 项目策略也能要求核对文档或配置；普通文档改动不撤销源码的测试结果
        if (changed) {
            currentChecks.clear();
        }
        if (codeChanged) {
            invalidateVerificationForCodeChange();
        }
        boolean passedNow = !nestedSandboxFailure && outcomeChecks != null && hasPassingCheck(outcomeChecks);
        if (!changed && !nestedSandboxFailure && outcomeChecks != null) {
            recordCurrentVersionChecks(outcomeChecks);
        }
        boolean failedNow = !nestedSandboxFailure && outcomeChecks != null && hasFailingCheck(outcomeChecks);
        if (!changed && !nestedSandboxFailure && (passedNow || failedNow)) {
            verificationAttemptedSinceLastCodeChange = true;
        }
        boolean unresolvedFailure =
            !nestedSandboxFailure && VerificationCheck.updateCommandStatuses(latestCheckPassedByCommand, outcomeChecks);
        if (failedNow || unresolvedFailure) {
            failingCheckSinceLastCodeChange = true;
        } else if (passedNow && !codeChanged) {
            markCurrentVersionPassed();
        }
    }

    private void invalidateVerificationForCodeChange() {
        codeDirtySincePassingCheck = true;
        verificationAttemptedSinceLastCodeChange = false;
        failingCheckSinceLastCodeChange = false;
        currentTests.clear();
        launchedOnCurrentCode.clear();
        assessedWithoutTestSuite = false;
        latestCheckPassedByCommand.clear();
        clearCurrentRuntimeAndE2eState();
        codeRevision++;
        diffInspectedOnCurrentCode = false;
        wideDiffInspectedOnCurrentCode = false;
        String fp = currentSourceFingerprint();
        convergenceGuard.onCodeChanged(fp);
        e2eConvergenceGuard.onCodeChanged(fp);
        lastConvergenceVerdict = ConvergenceGuard.Verdict.ok(convergenceGuard.totalAttempts(),
            convergenceGuard.sameSignatureStreak(), convergenceGuard.elapsedMillis());
        lastE2eConvergenceVerdict = ConvergenceGuard.Verdict.ok(e2eConvergenceGuard.totalAttempts(),
            e2eConvergenceGuard.sameSignatureStreak(), e2eConvergenceGuard.elapsedMillis());
    }

    private void recordCurrentVersionChecks(List<String> outcomeChecks) {
        for (String line : outcomeChecks) {
            String key = VerificationCheck.commandKey(line);
            if (key.isBlank()) {
                continue;
            }
            // 移除再插入，保证 currentChecks 按最近执行先后排序（便于判定 install 是否早于下游测试）
            currentChecks.remove(key);
            currentChecks.put(key, line);
            if (VerificationCheck.passingKind(line) == VerificationCheck.Kind.TEST) {
                currentTests.put(key, line);
            } else if (currentTests.remove(key) != null && currentTests.isEmpty()) {
                codeDirtySincePassingCheck = true;
            }
        }
    }

    private void markCurrentVersionPassed() {
        codeDirtySincePassingCheck = false;
        failingCheckSinceLastCodeChange = false;
        lastFailureDigest = "";
        // 普通单测/构建通过仅重置单测通道收敛守卫，绝不清零 E2E/浏览器通道的震荡历史
        convergenceGuard.recordPass();
        lastConvergenceVerdict = convergenceGuard.lastVerdict();
    }

    void recordVerificationFailure(String digest, String signature) {
        if (digest == null || digest.isBlank()) {
            return;
        }
        lastFailureDigest = digest.strip();
        String sig = signature == null ? "" : signature.strip();
        String effectiveSig = sig.isEmpty() ? lastFailureDigest : sig;
        lastConvergenceVerdict = convergenceGuard.recordFailure(effectiveSig, currentSourceFingerprint());
    }

    void recordBrowserRuntimeHealth(int consoleErrors, int pageErrors, int failedRequests, Boolean layoutPassed) {
        observedAnyOutcome = true;
        browserHealthObservedOnCurrentCode = true;
        browserConsoleErrors = Math.max(0, consoleErrors);
        browserPageErrors = Math.max(0, pageErrors);
        browserFailedRequests = Math.max(0, failedRequests);
        if (layoutPassed != null) {
            browserLayoutPassed = layoutPassed;
        }
        if (hasBrowserRuntimeFailure()) {
            String sig = "browser:console=" + browserConsoleErrors + ",page=" + browserPageErrors + ",net="
                + browserFailedRequests + ",layout=" + browserLayoutPassed;
            lastE2eConvergenceVerdict = e2eConvergenceGuard.recordFailure(sig, currentSourceFingerprint());
        } else if (!hasE2eFailure()) {
            e2eConvergenceGuard.recordPass();
            lastE2eConvergenceVerdict = e2eConvergenceGuard.lastVerdict();
        }
    }

    void recordE2eOutcome(boolean passed, String digest, String signature) {
        observedAnyOutcome = true;
        e2eObservedOnCurrentCode = true;
        e2ePassedOnCurrentCode = passed;
        if (passed) {
            e2eFailureDigest = "";
            e2eFailureSignature = "";
            if (!hasBrowserRuntimeFailure()) {
                e2eConvergenceGuard.recordPass();
                lastE2eConvergenceVerdict = e2eConvergenceGuard.lastVerdict();
            }
            return;
        }
        e2eFailureDigest = digest == null ? "" : digest.strip();
        String sig = signature == null ? "" : signature.strip();
        e2eFailureSignature = sig.isEmpty() ? (e2eFailureDigest.isEmpty() ? "e2e:failed" : e2eFailureDigest) : sig;
        lastE2eConvergenceVerdict = e2eConvergenceGuard.recordFailure(e2eFailureSignature, currentSourceFingerprint());
    }

    private void clearCurrentRuntimeAndE2eState() {
        browserHealthObservedOnCurrentCode = false;
        browserConsoleErrors = 0;
        browserPageErrors = 0;
        browserFailedRequests = 0;
        browserLayoutPassed = true;
        e2eObservedOnCurrentCode = false;
        e2ePassedOnCurrentCode = false;
        e2eFailureDigest = "";
        e2eFailureSignature = "";
    }

    private String currentSourceFingerprint() {
        return "rev-" + codeRevision;
    }

    void recordTarget(ToolCall call) {
        Object path = call.args() == null ? null : call.args().get("path");
        if (path == null) {
            return;
        }
        String text = String.valueOf(path).strip();
        if (!text.isEmpty()) {
            inspected.add(text);
        }
    }

    void restoreFrom(List<Message> history) {
        if (history == null || history.isEmpty()) {
            return;
        }
        Map<String, String> results = new HashMap<>();
        for (Message message : history) {
            if ("tool".equals(message.role()) && message.toolCallId() != null) {
                results.put(message.toolCallId(), message.content());
            }
        }
        for (Message message : history) {
            if (!"assistant".equals(message.role())) continue;
            restoreAssistantCalls(message.toolCalls(), results);
        }
    }

    private void restoreAssistantCalls(List<ToolCall> calls, Map<String, String> results) {
        for (ToolCall call : calls) {
            if (ToolResults.isSkipped(results.get(call.callId()))) continue;
            countToolCall();
            recordTarget(call);
        }
    }

    void baseline(List<String> checks) {
        baselineChecks = Set.copyOf(checks == null ? List.of() : checks);
        if (!observedAnyOutcome && hasFailingCheck(baselineChecks)) {
            failingCheckSinceLastCodeChange = true;
        }
    }

    boolean sameAsBaseline(List<String> checks) {
        return !baselineChecks.isEmpty() && baselineChecks.equals(Set.copyOf(checks));
    }

    boolean isCurrentVersionVerified(List<String> checks) {
        return hasPassingCheck(checks) && !codeDirtySincePassingCheck && !failingCheckSinceLastCodeChange
            && !hasRuntimeOrE2eFailure() && !syntaxGuard.hasTrackedErrors();
    }

    boolean hasBrowserRuntimeFailure() {
        return browserHealthObservedOnCurrentCode
            && (browserConsoleErrors > 0 || browserPageErrors > 0 || browserFailedRequests > 0 || !browserLayoutPassed);
    }

    boolean hasE2eFailure() {
        return e2eObservedOnCurrentCode && !e2ePassedOnCurrentCode;
    }

    boolean hasRuntimeOrE2eFailure() {
        return hasBrowserRuntimeFailure() || hasE2eFailure();
    }

    boolean hasCurrentE2ePass() {
        return e2eObservedOnCurrentCode && e2ePassedOnCurrentCode;
    }

    boolean hasCurrentBrowserHealthPass() {
        return browserHealthObservedOnCurrentCode && !hasBrowserRuntimeFailure();
    }

    ConvergenceGuard.Verdict activeConvergenceVerdict() {
        if (lastE2eConvergenceVerdict.shouldHalt()) {
            return lastE2eConvergenceVerdict;
        }
        if (lastConvergenceVerdict.shouldHalt()) {
            return lastConvergenceVerdict;
        }
        return hasRuntimeOrE2eFailure() ? lastE2eConvergenceVerdict : lastConvergenceVerdict;
    }

    boolean hasPassingTestForCurrentVersion(List<String> checks) {
        return checks != null && currentPassingTests().stream().anyMatch(checks::contains);
    }

    List<String> currentPassingTests() {
        if (codeDirtySincePassingCheck || failingCheckSinceLastCodeChange || hasRuntimeOrE2eFailure()) {
            return List.of();
        }
        return List.copyOf(currentTests.values());
    }

    List<String> currentCheckLines() {
        return List.copyOf(currentChecks.values());
    }

    List<String> preferredPassingTests(List<String> fallbackChecks) {
        List<String> source = !currentChecks.isEmpty() ? List.copyOf(currentChecks.values())
            : !currentTests.isEmpty() ? List.copyOf(currentTests.values()) : fallbackChecks;
        return source.stream().filter(line -> VerificationCheck.passingKind(line) == VerificationCheck.Kind.TEST)
            .toList();
    }

    void markAssessedWithoutTestSuite() {
        if (!failingCheckSinceLastCodeChange && !hasRuntimeOrE2eFailure()) {
            assessedWithoutTestSuite = true;
        }
    }

    boolean needsVerification(List<String> checks) {
        return !isCurrentVersionVerified(checks) && !(assessedWithoutTestSuite && !hasCurrentVersionFailure(checks));
    }

    boolean hasCurrentVersionFailure(List<String> checks) {
        return hasRuntimeOrE2eFailure() || (observedAnyOutcome ? failingCheckSinceLastCodeChange
            : (failingCheckSinceLastCodeChange || hasFailingCheck(checks)));
    }

    String mavenReactorGap(Path workspace, Set<String> changedFiles, List<String> fallbackChecks) {
        if (workspace == null || changedFiles == null || changedFiles.isEmpty()) {
            return null;
        }
        List<String> source = !currentChecks.isEmpty() ? List.copyOf(currentChecks.values())
            : fallbackChecks == null ? List.of() : fallbackChecks;
        List<String> passing = source.stream()
            .filter(line -> VerificationCheck.passingKind(line) != VerificationCheck.Kind.OTHER).toList();
        return MavenReactorCoverage.staleUpstreamGap(workspace, changedFiles, passing);
    }

    static boolean hasPassingCheck(List<String> checks) {
        return checks.stream().map(VerificationCheck::passingKind).anyMatch(VerificationCheck.Kind::qualifies);
    }

    static boolean hasFailingCheck(Collection<String> checks) {
        return checks.stream().anyMatch(VerificationCheck::isFailing);
    }
}
