package com.pilot.core.loop;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import com.pilot.core.flow.WorkflowRecordStore;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Sha256;
import com.pilot.core.verify.ProjectTestDetector;
import com.pilot.core.verify.VerificationFailureExtractor;
import com.pilot.core.verify.VerifyCoordinator;

/**
 * 独立于执行者的编码后验证门禁：显式接线后由运行时探测并执行项目测试，
 * 结合收敛守卫控制有界自动修复，并将每轮验证记录落盘到 .pilot/workflows/<sessionId>/verification.md。
 */
public class IndependentVerificationGate {

    public static final int DEFAULT_MAX_RETRIES = 3;
    public static final int DEFAULT_SAME_FAILURE_LIMIT = 2;

    public record CommandExecution(int exitCode, String output, String nativeCheck) {
        public CommandExecution(int exitCode, String output) {
            this(exitCode, output, null);
        }

        static CommandExecution fromTool(ToolExecutor.Outcome result) {
            return IndependentVerificationReportFormatter.parseToolExecution(result);
        }
    }

    @FunctionalInterface
    public interface CommandRunner {
        CommandExecution run(Path workspace, String command);
    }

    public enum Status {
        PASS, RETRY_FIX, HALT_FAILED
    }

    public record Outcome(Status status, String reason, String guidance, String executedCheckLine, String reportSummary,
        String verificationPath, int attempt, int maxAttempts) {
        public Outcome(Status status, String reason, String guidance, String executedCheckLine, String reportSummary,
            String verificationPath) {
            this(status, reason, guidance, executedCheckLine, reportSummary, verificationPath, 0, DEFAULT_MAX_RETRIES);
        }

        static Outcome pass(String checkLine, String reportSummary, String verificationPath) {
            return new Outcome(Status.PASS, "", "", checkLine == null ? "" : checkLine,
                reportSummary == null ? "" : reportSummary, verificationPath == null ? "" : verificationPath, 0,
                DEFAULT_MAX_RETRIES);
        }
    }

    private final boolean enabled;
    private final Path workspace;
    private final String sessionId;
    private final String goal;
    private final int maxRetries;
    private final int sameFailureLimit;
    private final CommandRunner commandRunner;
    private final VerifyCoordinator verifyCoordinator = VerifyCoordinator.createDefault();
    private volatile BooleanSupplier cancelled = () -> false;

    private final List<WorkflowRecordStore.VerificationAttempt> attempts = new ArrayList<>();
    private final Map<String, String> passedSuites = new LinkedHashMap<>();
    private String lastReportSummary = "";
    private int fixAttempts;

    private final Map<String, ConvergenceGuard> convergenceGuards = new LinkedHashMap<>();
    private long codeRevision;
    private long maxWallClockMs = ConvergenceGuard.Config.DEFAULT_MAX_WALL_CLOCK_MS;
    private LongSupplier nanosSource = System::nanoTime;
    private String lastVerificationPath = "";
    private boolean lastPassNoSuite;
    private BiFunction<List<String>, List<String>, String> projectPolicy;
    private String previousPolicyGap = "";

    private IndependentVerificationGate(boolean enabled, Path workspace, String sessionId, String goal, int maxRetries,
        int sameFailureLimit, CommandRunner customRunner) {
        this.enabled = enabled;
        this.workspace = workspace;
        this.sessionId = sessionId == null ? "default" : sessionId;
        this.goal = goal == null ? "" : goal;
        this.maxRetries = Math.max(1, maxRetries);
        this.sameFailureLimit = Math.max(2, sameFailureLimit);
        this.commandRunner = customRunner;
    }

    public static IndependentVerificationGate disabled() {
        return new IndependentVerificationGate(false, null, "default", "", DEFAULT_MAX_RETRIES,
            DEFAULT_SAME_FAILURE_LIMIT, null);
    }

    public static IndependentVerificationGate create(Path workspace, String sessionId, String goal, int maxRetries,
        int sameFailureLimit, CommandRunner customRunner) {
        return new IndependentVerificationGate(true, workspace, sessionId, goal, maxRetries, sameFailureLimit,
            customRunner);
    }

    /** 策略只描述缺少的证据，不能直接将仓库内的任意策略文本作为命令执行 */
    public IndependentVerificationGate withProjectPolicy(BiFunction<List<String>, List<String>, String> policy) {
        this.projectPolicy = policy;
        return this;
    }

    synchronized Outcome checkProjectPolicy(Outcome tests, Set<String> changedFiles, List<String> currentChecks,
        boolean canRunChecks) {
        if (projectPolicy == null || tests.status() != Status.PASS) {
            return tests;
        }
        String gap = projectPolicy.apply(List.copyOf(changedFiles), currentChecks);
        if (gap.isBlank()) {
            previousPolicyGap = "";
            return tests;
        }
        boolean halt = !canRunChecks || gap.equals(previousPolicyGap);
        previousPolicyGap = gap;
        attempts.add(
            new WorkflowRecordStore.VerificationAttempt(attempts.size() + 1, "核对项目验证策略", -1, false, "POLICY", gap, ""));
        var policy = new ProjectTestDetector.DetectedTestSuite("policy", "", false, gap, workspace);
        lastVerificationPath = saveReport(policy, changedFiles, halt ? "VERIFICATION_FAILED" : "POLICY_PENDING");
        return IndependentVerificationReportFormatter.buildPolicyOutcome(gap, halt, lastVerificationPath);
    }

    public IndependentVerificationGate withCancellation(BooleanSupplier cancelled) {
        this.cancelled = cancelled == null ? () -> false : cancelled;
        return this;
    }

    /** 配置收敛守卫墙钟上限与时钟源（供确定性超时单测或自定义长跑预算使用） */
    public synchronized IndependentVerificationGate withConvergenceClock(long maxWallClockMs,
        LongSupplier nanosSource) {
        this.maxWallClockMs = Math.max(1L, maxWallClockMs);
        this.nanosSource = nanosSource == null ? System::nanoTime : nanosSource;
        this.convergenceGuards.clear();
        return this;
    }

    boolean usesCustomRunner() {
        return commandRunner != null;
    }

    public boolean enabled() {
        return enabled;
    }

    /** 代码改动后各项目原有的通过记录均过期，同时推进源码版本指纹（不清空震荡窗口） */
    public synchronized void onCodeChanged() {
        passedSuites.clear();
        lastReportSummary = "";
        codeRevision++;
        String fp = currentSourceFingerprint();
        for (ConvergenceGuard guard : convergenceGuards.values()) {
            guard.onCodeChanged(fp);
        }
    }

    /** 执行独立验证门禁：无代码改动直接放行；有代码改动则强制探测并真实运行项目测试 */
    public synchronized Outcome evaluate(Set<String> changedFiles, List<String> checks) {
        return evaluate(changedFiles, checks, false);
    }

    /** checks 在允许复用时只能包含上次改码之后且仍有效的测试 */
    public synchronized Outcome evaluate(Set<String> changedFiles, List<String> checks,
        boolean verifiedTestsAlreadyPassed) {
        return evaluate(changedFiles, checks, verifiedTestsAlreadyPassed, false, null);
    }

    synchronized Outcome evaluate(Set<String> changedFiles, List<String> checks, boolean verifiedTestsAlreadyPassed,
        boolean scopedEdit, CommandRunner guardedRunner) {
        lastPassNoSuite = false;
        if (!enabled || workspace == null || !VerificationCheck.touchesVerifiableCode(changedFiles)) {
            return Outcome.pass("", "", lastVerificationPath);
        }
        List<String> passingTests = verifiedTestsAlreadyPassed && checks != null
            ? checks.stream().filter(c -> VerificationCheck.passingKind(c) == VerificationCheck.Kind.TEST).toList()
            : List.of();
        var suites = ProjectTestDetector.detectAll(workspace, changedFiles, HostOs.isWindows());
        CommandRunner runner = commandRunner == null ? guardedRunner : commandRunner;
        if (scopedEdit && suites.size() == 1 && !suites.getFirst().hasExistingTests() && passingTests.isEmpty()) {
            return verifyScopedEdit(suites.getFirst(), changedFiles, runner);
        }
        return verifySuites(suites, changedFiles, passingTests, runner);
    }

    public synchronized boolean lastPassNoSuite() {
        return lastPassNoSuite;
    }

    private boolean isCancelled() {
        return cancelled != null && cancelled.getAsBoolean();
    }

    private String currentSourceFingerprint() {
        return "rev-" + codeRevision;
    }

    private ConvergenceGuard guardFor(String command) {
        return convergenceGuards.computeIfAbsent(command, ignored -> {
            ConvergenceGuard guard = new ConvergenceGuard(
                ConvergenceGuard.Config.forGate(sameFailureLimit, maxRetries + 1, maxWallClockMs), nanosSource);
            guard.onCodeChanged(currentSourceFingerprint());
            return guard;
        });
    }

    private Outcome verifySuites(List<ProjectTestDetector.DetectedTestSuite> suites, Set<String> changedFiles,
        List<String> passingTests, CommandRunner runner) {
        List<String> executed = new ArrayList<>();
        List<Outcome> problems = new ArrayList<>();
        int nextAttempt = fixAttempts + 1;
        String[] lastCheck = {""};
        for (var suite : suites) {
            String label = VerificationCheck.scopedCommand(workspace, suite.workingDir(), suite.command());
            if (passedSuites.containsKey(label)) continue;
            if (VerificationCheck.coversTestScope(workspace, suite.workingDir(), suite.ecosystem(), suite.command(),
                passingTests)) {
                attempts.add(new WorkflowRecordStore.VerificationAttempt(attempts.size() + 1, label, 0, true, "",
                    "沿用当前版本同项目的定向测试，未执行全量命令", String.join("\n", passingTests)));
                passedSuites.put(label, "");
                continue;
            }
            if (isCancelled()) return new Outcome(Status.HALT_FAILED, "验证已取消", "", "", "", lastVerificationPath);
            Outcome immediate = verifySingleSuite(suite, suites.size(), label, changedFiles, passingTests, runner,
                nextAttempt, executed, problems, lastCheck);
            if (immediate != null) return immediate;
        }
        if (!problems.isEmpty()) return summarizeProblems(suites.getFirst(), changedFiles, problems);
        convergenceGuards.values().forEach(ConvergenceGuard::recordPass);
        lastVerificationPath = saveReport(suites.getFirst(), changedFiles, "PASSED");
        if (executed.isEmpty()) return Outcome.pass("", lastReportSummary, lastVerificationPath);
        lastReportSummary = IndependentVerificationReportFormatter.buildPassSummary(String.join("、", executed),
            executed.size() == 1 ? passedSuites.get(executed.getFirst()) : "", lastVerificationPath);
        return Outcome.pass(lastCheck[0], lastReportSummary, lastVerificationPath);
    }

    private Outcome verifySingleSuite(ProjectTestDetector.DetectedTestSuite suite, int totalSuites, String label,
        Set<String> changedFiles, List<String> passingTests, CommandRunner runner, int nextAttempt,
        List<String> executed, List<Outcome> problems, String[] lastCheck) {
        if (!suite.hasExistingTests() || !suite.hasCommand()) {
            return handleSuiteWithoutTests(suite, totalSuites, label, changedFiles, passingTests, nextAttempt,
                problems);
        }
        Outcome result = runDetectedTests(suite, changedFiles, label, runner, nextAttempt);
        lastCheck[0] = result.executedCheckLine();
        if (result.status() == Status.HALT_FAILED && lastCheck[0].isBlank()) {
            // 权限、执行器或版本异常时不再启动后续命令
            return result;
        }
        if (result.status() != Status.PASS) {
            problems.add(result);
            return null;
        }
        passedSuites.put(label, result.reportSummary());
        executed.add(label);
        return null;
    }

    private Outcome handleSuiteWithoutTests(ProjectTestDetector.DetectedTestSuite suite, int totalSuites, String label,
        Set<String> changedFiles, List<String> passingTests, int nextAttempt, List<Outcome> problems) {
        Outcome noSuiteOutcome = tryPassUnknownSuite(suite, totalSuites, label, changedFiles, passingTests);
        if (noSuiteOutcome != null) return noSuiteOutcome;
        if (passedSuites.containsKey(label)) return null;
        problems.add(handleMissingTests(suite, changedFiles, nextAttempt));
        return null;
    }

    private Outcome tryPassUnknownSuite(ProjectTestDetector.DetectedTestSuite suite, int totalSuites, String label,
        Set<String> changedFiles, List<String> passingTests) {
        if (!"unknown".equalsIgnoreCase(suite.ecosystem())) return null;
        if (!passingTests.isEmpty()) {
            attempts.add(new WorkflowRecordStore.VerificationAttempt(attempts.size() + 1, passingTests.getLast(), 0,
                true, "", "沿用本轮当前代码版本已通过的定向测试证据", String.join("\n", passingTests)));
            passedSuites.put(label, "");
            return null;
        }
        if (totalSuites != 1) return null;
        attempts.add(new WorkflowRecordStore.VerificationAttempt(attempts.size() + 1, "(无工程测试框架)", 0, true, "",
            "当前目录未检测到标准工程构建或测试配置，按只读记录放行", suite.detail()));
        convergenceGuards.values().forEach(ConvergenceGuard::recordPass);
        lastPassNoSuite = true;
        lastVerificationPath = saveReport(suite, changedFiles, "PASSED_NO_SUITE");
        lastReportSummary =
            IndependentVerificationReportFormatter.buildNoSuiteSummary(suite.detail(), lastVerificationPath);
        return Outcome.pass("", lastReportSummary, lastVerificationPath);
    }

    /** 保留各子项目的独立失败原因；同一批检查只消耗一轮修复预算 */
    private Outcome summarizeProblems(ProjectTestDetector.DetectedTestSuite suite, Set<String> changedFiles,
        List<Outcome> problems) {
        boolean halt = problems.stream().anyMatch(result -> result.status() == Status.HALT_FAILED);
        lastVerificationPath = saveReport(suite, changedFiles,
            halt ? "VERIFICATION_FAILED" : fixAttempts == 0 ? "INCOMPLETE" : "FIXING_ATTEMPT_" + fixAttempts);
        if (problems.size() == 1) {
            return problems.getFirst();
        }
        return IndependentVerificationReportFormatter.buildMultiProblemOutcome(problems, halt, lastVerificationPath,
            fixAttempts, maxRetries);
    }

    /** 明确限定的脚本小改不扩建工程；只核对语法时报告不得声称行为已验证 */
    private Outcome verifyScopedEdit(ProjectTestDetector.DetectedTestSuite suite, Set<String> changedFiles,
        CommandRunner runner) {
        if (changedFiles.size() != 1 || goal.matches("(?is).*(?:测试|用例|\\btests?\\b).*")) {
            return handleMissingTests(suite, changedFiles, fixAttempts + 1);
        }
        Path file = workspace.resolve(changedFiles.iterator().next()).toAbsolutePath().normalize();
        String name = file.getFileName().toString();
        if (!file.startsWith(workspace.toAbsolutePath().normalize()) || !name.matches("[\\p{L}\\p{N}_.-]+\\.[cm]?js")) {
            return handleMissingTests(suite, changedFiles, fixAttempts + 1);
        }
        if (isCancelled()) {
            return new Outcome(Status.HALT_FAILED, "验证已取消", "", "", "", lastVerificationPath);
        }
        String command = "node --check ./" + name;
        String label = VerificationCheck.scopedCommand(workspace, file.getParent(), command);
        if (passedSuites.containsKey(label)) {
            return Outcome.pass("", lastReportSummary, lastVerificationPath);
        }
        var syntax = new ProjectTestDetector.DetectedTestSuite("syntax", command, false, "仅检查脚本语法", file.getParent());
        Outcome check = runDetectedTests(syntax, changedFiles, label, runner, fixAttempts + 1);
        if (check.status() != Status.PASS) {
            return check;
        }
        passedSuites.put(label, check.reportSummary());
        lastVerificationPath = saveReport(syntax, changedFiles, "SYNTAX_ONLY");
        lastReportSummary = "脚本语法检查通过（" + label + "）。未发现可运行的项目测试，尚未验证实际运行行为。记录见 " + lastVerificationPath;
        return Outcome.pass(check.executedCheckLine(), lastReportSummary, lastVerificationPath);
    }

    private Outcome handleMissingTests(ProjectTestDetector.DetectedTestSuite detected, Set<String> changedFiles,
        int nextAttempt) {
        boolean exhausted = nextAttempt > maxRetries;
        if (!exhausted) {
            fixAttempts = nextAttempt;
        }
        attempts.add(new WorkflowRecordStore.VerificationAttempt(attempts.size() + 1,
            detected.hasCommand() ? detected.command() : "(未配置测试命令)", 1, false, "NO_TESTS", detected.detail(), ""));
        String finalStatus = exhausted ? "VERIFICATION_FAILED" : "WAITING_FOR_TESTS_" + fixAttempts;
        lastVerificationPath = saveReport(detected, changedFiles, finalStatus);
        if (exhausted) {
            String msg = "独立验证门禁阻断：已重试 " + maxRetries + " 次仍未检测到可执行测试（" + detected.detail() + "），验证记录已保存至 `"
                + lastVerificationPath + "`。";
            return new Outcome(Status.HALT_FAILED, msg, "", "", msg, lastVerificationPath, fixAttempts, maxRetries);
        }
        String guidance = IndependentVerificationReportFormatter.buildMissingTestsGuidance(detected, fixAttempts,
            maxRetries, incrementalTestHint(changedFiles));
        return new Outcome(Status.RETRY_FIX, "项目缺少有效测试，要求先补写测试再验证", guidance, "", "", lastVerificationPath, fixAttempts,
            maxRetries);
    }

    private Outcome runDetectedTests(ProjectTestDetector.DetectedTestSuite detected, Set<String> changedFiles,
        String command, CommandRunner runner, int nextAttempt) {
        Path runDir = detected.workingDir() == null ? workspace : detected.workingDir();
        if (IndependentVerificationReportFormatter.isDangerousCustomScript(detected.command())) {
            String denied = "独立验证命令包含高危远端管道执行或提权语法，已拒绝自动执行：" + detected.command();
            lastVerificationPath = saveReport(detected, changedFiles, "VERIFICATION_BLOCKED");
            return new Outcome(Status.HALT_FAILED, denied, "", "", denied, lastVerificationPath, fixAttempts,
                maxRetries);
        }
        Instant startedAt = Instant.now();
        CommandExecution execution = runner == null ? null : runner.run(runDir, detected.command());
        String rawOutput = execution == null || execution.output() == null ? "" : execution.output();
        String excerpt = IndependentVerificationReportFormatter.excerptOutput(rawOutput);
        if (execution == null || "".equals(execution.nativeCheck())) {
            String reason = "未取得有效验证结果，请检查执行权限、环境或命令状态";
            attempts.add(new WorkflowRecordStore.VerificationAttempt(attempts.size() + 1, command, -1, false,
                "INCOMPLETE", reason, excerpt));
            lastVerificationPath = saveReport(detected, changedFiles, "INCOMPLETE");
            String summary = reason + "。\n" + command + "\n" + excerpt + "\n记录见 " + lastVerificationPath;
            return new Outcome(Status.HALT_FAILED, reason, "", "", summary, lastVerificationPath);
        }
        int exitCode = execution.exitCode();
        String checkLine = execution.nativeCheck() == null ? VerifyCoordinator.testCheck(command, exitCode, rawOutput)
            : execution.nativeCheck();
        if (exitCode == 0 && checkLine.endsWith(" → exit 0")) {
            attempts.add(new WorkflowRecordStore.VerificationAttempt(attempts.size() + 1, command, 0, true, "",
                "syntax".equals(detected.ecosystem()) ? "脚本语法检查通过，未运行测试" : "测试命令通过", excerpt));
            ConvergenceGuard guard = convergenceGuards.get(command);
            if (guard != null) {
                guard.recordPass();
            }
            return Outcome.pass(checkLine, excerpt, "");
        }
        String incomplete = IndependentVerificationReportFormatter.incompleteReason(checkLine, rawOutput);
        if (!incomplete.isEmpty()) {
            return handleIncompleteCheck(detected, changedFiles, command, exitCode, checkLine, excerpt, incomplete);
        }
        return handleFailedCheck(detected, changedFiles, command, execution, checkLine, excerpt, nextAttempt,
            startedAt);
    }

    private Outcome handleIncompleteCheck(ProjectTestDetector.DetectedTestSuite detected, Set<String> changedFiles,
        String command, int exitCode, String checkLine, String excerpt, String reason) {
        String fingerprint = reason + " " + command;
        ConvergenceGuard.Verdict verdict = guardFor(command).recordFailure(fingerprint, currentSourceFingerprint());
        boolean repeated = verdict.sameSignatureStreak() >= 2 || verdict.shouldHalt();
        attempts.add(new WorkflowRecordStore.VerificationAttempt(attempts.size() + 1, command, exitCode, false,
            fingerprint, reason, excerpt));
        lastVerificationPath = saveReport(detected, changedFiles, repeated ? "VERIFICATION_FAILED" : "INCOMPLETE");
        return IndependentVerificationReportFormatter.buildIncompleteOutcome(verdict, reason, checkLine, excerpt,
            repeated, lastVerificationPath, fixAttempts, maxRetries);
    }

    private Outcome handleFailedCheck(ProjectTestDetector.DetectedTestSuite detected, Set<String> changedFiles,
        String command, CommandExecution execution, String checkLine, String excerpt, int nextAttempt,
        Instant startedAt) {
        Path runDir = detected.workingDir() == null ? workspace : detected.workingDir();
        int exitCode = execution.exitCode();
        String rawOutput = execution.output();
        VerificationFailureExtractor.FailureDigest digest =
            VerificationFailureExtractor.extract(runDir, checkLine, rawOutput, startedAt);
        String fingerprint = digest.hasDetails() ? Sha256.hex(command + "\n" + digest.signature()).substring(0, 12)
            : IndependentVerificationReportFormatter.fallbackFingerprint(command, exitCode, excerpt);
        ConvergenceGuard.Verdict verdict = guardFor(command).recordFailure(fingerprint, currentSourceFingerprint());
        int sameFailureStreak = verdict.sameSignatureStreak();
        attempts.add(new WorkflowRecordStore.VerificationAttempt(attempts.size() + 1, command, exitCode, false,
            fingerprint, digest.hasDetails() ? digest.formatted() : "测试命令执行失败（exit " + exitCode + "）", excerpt));

        boolean fingerprintTripped = sameFailureStreak >= sameFailureLimit;
        boolean retriesExhausted = nextAttempt > maxRetries;
        if (verdict.shouldHalt() || fingerprintTripped || retriesExhausted) {
            lastVerificationPath = saveReport(detected, changedFiles, "VERIFICATION_FAILED");
            String stopReason = IndependentVerificationReportFormatter.resolveStopReason(verdict, fingerprint,
                sameFailureStreak, fingerprintTripped, maxRetries);
            String summary = IndependentVerificationReportFormatter.buildFailureSummary(command, exitCode, stopReason,
                excerpt, lastVerificationPath);
            return new Outcome(Status.HALT_FAILED, stopReason, "", checkLine, summary, lastVerificationPath,
                fixAttempts, maxRetries);
        }
        fixAttempts = nextAttempt;
        lastVerificationPath = saveReport(detected, changedFiles, "FIXING_ATTEMPT_" + fixAttempts);
        String guidance = IndependentVerificationReportFormatter.buildRetryGuidance(fixAttempts, maxRetries, checkLine,
            fingerprint, digest, excerpt, incrementalTestHint(changedFiles));
        return new Outcome(Status.RETRY_FIX, "独立验证失败（" + checkLine + "），进入第 " + fixAttempts + " 次自动修复", guidance,
            checkLine, "", lastVerificationPath, fixAttempts, maxRetries);
    }

    private String incrementalTestHint(Set<String> changedFiles) {
        return VerifyCoordinator.formatIncrementalTestHint(verifyCoordinator.suggestIncrementalTests(workspace,
            changedFiles, VerifyCoordinator.DEFAULT_MAX_SUGGESTED_TESTS));
    }

    private String saveReport(ProjectTestDetector.DetectedTestSuite detected, Set<String> changedFiles,
        String finalStatus) {
        return WorkflowRecordStore.saveVerification(workspace,
            new WorkflowRecordStore.VerificationDocument(sessionId, goal, detected.ecosystem(), detected.command(),
                detected.hasExistingTests(), changedFiles.stream().sorted().toList(), List.copyOf(attempts),
                finalStatus));
    }
}
