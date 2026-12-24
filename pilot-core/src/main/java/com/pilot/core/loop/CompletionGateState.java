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

    private final String goal; // 原始用户目标
    private final BooleanSupplier readOnlySession; // 是否处于只读会话模式
    private final DeliverySyntaxGuard syntaxGuard = new DeliverySyntaxGuard(); // 当前版本未消除语法错误表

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
    private final Map<String, Boolean> latestCheckPassedByCommand = new LinkedHashMap<>(); // 同命令最近一次是否通过
    private boolean failingCheckSinceLastCodeChange; // 最近一次改码后是否存在失败的构建/测试
    private final Map<String, String> currentChecks = new LinkedHashMap<>(); // 当前代码版本按执行先后记录的检查行
    private final Map<String, String> currentTests = new LinkedHashMap<>(); // 当前代码版本已通过的测试命令映射
    private final Set<String> launchedOnCurrentCode = new LinkedHashSet<>(); // 在当前代码版本上启动的后台命令 taskId
    private boolean editedCodeDirectly; // 是否通过直接文件编辑工具改过可验证源码
    private boolean assessedWithoutTestSuite; // 独立验证已确认无工程测试框架并软放行
    private String lastFailureDigest = ""; // 最近一次构建/测试失败摘要
    private ConvergenceGuard convergenceGuard = defaultUnitConvergenceGuard(); // 单测/构建通道收敛守卫
    private ConvergenceGuard e2eConvergenceGuard = new ConvergenceGuard(); // E2E 与浏览器运行态独立收敛守卫
    private ConvergenceGuard.Verdict lastConvergenceVerdict = ConvergenceGuard.Verdict.ok(0, 0, 0L); // 单测通道最新熔断判定
    private ConvergenceGuard.Verdict lastE2eConvergenceVerdict = ConvergenceGuard.Verdict.ok(0, 0, 0L); // E2E 通道最新熔断判定
    private long codeRevision; // 每次改动可验证源码自增的版本号（用作收敛守卫指纹）
    private boolean diffInspectedOnCurrentCode; // 当前代码版本是否已看过 git diff
    private boolean wideDiffInspectedOnCurrentCode; // 当前代码版本是否已看过宽上下文 diff（-U15 等）
    private boolean browserHealthObservedOnCurrentCode; // 当前代码版本是否采样过浏览器运行态
    private int browserConsoleErrors; // 浏览器控制台错误数
    private int browserPageErrors; // 浏览器未捕获页面异常数
    private int browserFailedRequests; // 浏览器失败网络请求数
    private boolean browserLayoutPassed = true; // 浏览器布局自检是否通过
    private boolean e2eObservedOnCurrentCode; // 当前代码版本是否跑过 E2E
    private boolean e2ePassedOnCurrentCode; // 当前代码版本 E2E 是否通过
    private String e2eFailureDigest = ""; // E2E 失败摘要
    private String e2eFailureSignature = ""; // E2E 失败归一化签名
    private boolean observedAnyOutcome; // 本轮是否至少记录过一次工具/检查结果
    private int toolCalls; // 本轮非跳过工具调用计数
    private final Set<String> inspected = new LinkedHashSet<>(); // 只读调研阶段已查看过的路径集合

    // 初始化运行态账本
    CompletionGateState(String goal, BooleanSupplier readOnlySession) {
        this.goal = goal;
        this.readOnlySession = readOnlySession == null ? () -> false : readOnlySession;
    }

    // 替换单测与 E2E 两路收敛守卫，并把历史判定复位到初始正常态
    void setConvergenceGuards(ConvergenceGuard unitGuard, ConvergenceGuard e2eGuard) {
        this.convergenceGuard = unitGuard == null ? defaultUnitConvergenceGuard() : unitGuard;
        this.e2eConvergenceGuard = e2eGuard == null ? new ConvergenceGuard() : e2eGuard;
        this.lastConvergenceVerdict = ConvergenceGuard.Verdict.ok(0, 0, 0L);
        this.lastE2eConvergenceVerdict = ConvergenceGuard.Verdict.ok(0, 0, 0L);
    }

    // 按 VerificationLoopTracker 的默认阈值构造单测通道收敛守卫，确保两处止损口径一致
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

    // 标记当前版本已经查过 diff（看宽上下文时顺便把普通 diff 也标上）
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

    // 判定是否属于有实质源码改动且当前版本已验证通过的交付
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

    // 登记当前代码版本上刚起起来的后台命令 taskId，方便后面 command_status 验明正身
    private void trackLaunchedCommand(ToolCall call, ToolExecutor.Outcome outcome) {
        if (!ToolNames.RUN_COMMAND.equals(call.name()) || outcome.status() != ToolExecutor.OutcomeStatus.RUNNING) return;
        String id = ToolResults.commandTaskId(outcome.result());
        if (!id.isBlank()) launchedOnCurrentCode.add(id);
    }

    // 记录每步工具执行后的文件变更与验证结果，维护脏标记与红绿灯状态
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

    // 可验证源码一变动，立即作废旧验证/旧 diff/旧运行态，并递增 revision 通知两路收敛守卫
    private void invalidateVerificationForCodeChange() {
        // 1. 清空旧版本的构建、测试、后台任务与运行态/E2E 结果，标脏当前代码
        codeDirtySincePassingCheck = true;
        verificationAttemptedSinceLastCodeChange = false;
        failingCheckSinceLastCodeChange = false;
        currentTests.clear();
        launchedOnCurrentCode.clear();
        assessedWithoutTestSuite = false;
        latestCheckPassedByCommand.clear();
        clearCurrentRuntimeAndE2eState();

        // 2. 推进代码版本号、作废已看 diff 标记，并把新指纹同步给收敛守卫（不清空震荡窗口）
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

    // 维护当前代码版本的检查执行序与已通过测试表；若某条曾绿的测试重跑变红则重新标脏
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

    // 当前代码版本验证转绿：清脏标和失败摘要，并仅复位单测通道守卫
    private void markCurrentVersionPassed() {
        codeDirtySincePassingCheck = false;
        failingCheckSinceLastCodeChange = false;
        lastFailureDigest = "";
        // 普通单测/构建通过仅重置单测通道收敛守卫，绝不清零 E2E/浏览器通道的震荡历史
        convergenceGuard.recordPass();
        lastConvergenceVerdict = convergenceGuard.lastVerdict();
    }

    // 记录一次构建/测试失败摘要，并把签名喂给单测收敛守卫判定是否停滞或震荡
    void recordVerificationFailure(String digest, String signature) {
        if (digest == null || digest.isBlank()) {
            return;
        }
        lastFailureDigest = digest.strip();
        String sig = signature == null ? "" : signature.strip();
        String effectiveSig = sig.isEmpty() ? lastFailureDigest : sig;
        lastConvergenceVerdict = convergenceGuard.recordFailure(effectiveSig, currentSourceFingerprint());
    }

    // 记录浏览器控制台/页面/网络/布局健康度，并同步驱动 E2E 通道收敛守卫
    void recordBrowserRuntimeHealth(int consoleErrors, int pageErrors, int failedRequests, Boolean layoutPassed) {
        // 1. 刷新当前版本的浏览器运行态指标（layoutPassed 传 null 时保留上次布局结果）
        observedAnyOutcome = true;
        browserHealthObservedOnCurrentCode = true;
        browserConsoleErrors = Math.max(0, consoleErrors);
        browserPageErrors = Math.max(0, pageErrors);
        browserFailedRequests = Math.max(0, failedRequests);
        if (layoutPassed != null) {
            browserLayoutPassed = layoutPassed;
        }

        // 2. 只要有任意报错就记入 E2E 收敛守卫；全部健康且 E2E 也没挂时才算通过
        if (hasBrowserRuntimeFailure()) {
            String sig = "browser:console=" + browserConsoleErrors + ",page=" + browserPageErrors + ",net="
                + browserFailedRequests + ",layout=" + browserLayoutPassed;
            lastE2eConvergenceVerdict = e2eConvergenceGuard.recordFailure(sig, currentSourceFingerprint());
        } else if (!hasE2eFailure()) {
            e2eConvergenceGuard.recordPass();
            lastE2eConvergenceVerdict = e2eConvergenceGuard.lastVerdict();
        }
    }

    // 记录当前代码版本的 E2E 验收成败，并驱动 E2E 收敛守卫
    void recordE2eOutcome(boolean passed, String digest, String signature) {
        observedAnyOutcome = true;
        e2eObservedOnCurrentCode = true;
        e2ePassedOnCurrentCode = passed;
        // 通过时清空 E2E 失败摘要，且仅在浏览器运行态也健康时才复位 E2E 守卫
        if (passed) {
            e2eFailureDigest = "";
            e2eFailureSignature = "";
            if (!hasBrowserRuntimeFailure()) {
                e2eConvergenceGuard.recordPass();
                lastE2eConvergenceVerdict = e2eConvergenceGuard.lastVerdict();
            }
            return;
        }
        // 失败时兜底生成稳定签名喂给 E2E 守卫，防止同错死循环
        e2eFailureDigest = digest == null ? "" : digest.strip();
        String sig = signature == null ? "" : signature.strip();
        e2eFailureSignature = sig.isEmpty() ? (e2eFailureDigest.isEmpty() ? "e2e:failed" : e2eFailureDigest) : sig;
        lastE2eConvergenceVerdict = e2eConvergenceGuard.recordFailure(e2eFailureSignature, currentSourceFingerprint());
    }

    // 改码后把上一版本的浏览器与 E2E 观测结果全部清零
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

    // 提取工具参数里的 path，登记到已查路径集合里给只读自审用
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

    // 续跑恢复：从历史消息里重建工具调用次数和已查路径（跳过被 skip 的调用）
    void restoreFrom(List<Message> history) {
        if (history == null || history.isEmpty()) {
            return;
        }
        // 先建立 toolCallId -> 工具输出索引，方便后面判断哪次调用实际被跳过了
        Map<String, String> results = new HashMap<>();
        for (Message message : history) {
            if ("tool".equals(message.role()) && message.toolCallId() != null) {
                results.put(message.toolCallId(), message.content());
            }
        }
        // 再回放每条 assistant 的 toolCalls，只统计真正执行过的调用
        for (Message message : history) {
            if (!"assistant".equals(message.role())) continue;
            restoreAssistantCalls(message.toolCalls(), results);
        }
    }

    // 回放单条 assistant 消息下的有效工具调用
    private void restoreAssistantCalls(List<ToolCall> calls, Map<String, String> results) {
        for (ToolCall call : calls) {
            if (ToolResults.isSkipped(results.get(call.callId()))) continue;
            countToolCall();
            recordTarget(call);
        }
    }

    // 记录续跑起点继承下来的基线检查结果；若尚未有新结果且基线本身是红灯，顺手标失败
    void baseline(List<String> checks) {
        baselineChecks = Set.copyOf(checks == null ? List.of() : checks);
        if (!observedAnyOutcome && hasFailingCheck(baselineChecks)) {
            failingCheckSinceLastCodeChange = true;
        }
    }

    boolean sameAsBaseline(List<String> checks) {
        return !baselineChecks.isEmpty() && baselineChecks.equals(Set.copyOf(checks));
    }

    // 当前代码版本已过关的充要条件：有通过项 + 没再改脏 + 无构建测试/运行态失败 + 无未修语法错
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

    // 汇总两路守卫的当前有效判定：任一路已要求硬停则优先返回硬停判定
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

    // 返回当前干净版本下真正通过的测试列表；一旦改脏或出现任何失败立即清空返回
    List<String> currentPassingTests() {
        if (codeDirtySincePassingCheck || failingCheckSinceLastCodeChange || hasRuntimeOrE2eFailure()) {
            return List.of();
        }
        return List.copyOf(currentTests.values());
    }

    List<String> currentCheckLines() {
        return List.copyOf(currentChecks.values());
    }

    // 优先取当前版本检查表里的已通过测试，兜底再用外部传入的历史 checks
    List<String> preferredPassingTests(List<String> fallbackChecks) {
        List<String> source = !currentChecks.isEmpty() ? List.copyOf(currentChecks.values())
            : !currentTests.isEmpty() ? List.copyOf(currentTests.values()) : fallbackChecks;
        return source.stream().filter(line -> VerificationCheck.passingKind(line) == VerificationCheck.Kind.TEST)
            .toList();
    }

    // 确认项目没有测试框架时允许软放行，但前提是当前没有失败记录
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

    // 检查多模块 Maven 改了上游模块后，下游测试前有没有用 -am 或先 install 同步上游产物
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
