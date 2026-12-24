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

    public static final int DEFAULT_MAX_RETRIES = 3; // 默认最多允许自动修复重跑 3 次
    public static final int DEFAULT_SAME_FAILURE_LIMIT = 2; // 同一失败指纹连撞 2 次即熔断

    /** 单次验证命令的执行结果封装（退出码、原始输出与工具原生检查行） */
    public record CommandExecution(int exitCode, String output, String nativeCheck) {
        public CommandExecution(int exitCode, String output) {
            this(exitCode, output, null);
        }

        static CommandExecution fromTool(ToolExecutor.Outcome result) {
            return IndependentVerificationReportFormatter.parseToolExecution(result);
        }
    }

    /** 独立验证命令执行回调（默认走受控工具执行器，测试可注入桩） */
    @FunctionalInterface
    public interface CommandRunner {
        CommandExecution run(Path workspace, String command);
    }

    /** 门禁三态结论：通过 / 带指引自动修复重试 / 硬停失败 */
    public enum Status {
        PASS, RETRY_FIX, HALT_FAILED
    }

    /** 独立验证单轮输出，含状态、修复指引、已执行检查行与落盘报告路径 */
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

    private final boolean enabled; // 门禁总开关
    private final Path workspace; // 工作区根目录
    private final String sessionId; // 会话 ID，决定 verification.md 落盘子目录
    private final String goal; // 用户原始目标
    private final int maxRetries; // 最大自动修复重试次数
    private final int sameFailureLimit; // 同一失败指纹触发熔断的连击上限
    private final CommandRunner commandRunner; // 自定义命令执行器（为空时复用受控 guardedRunner）
    private final VerifyCoordinator verifyCoordinator = VerifyCoordinator.createDefault(); // 增量测试推荐器
    private volatile BooleanSupplier cancelled = () -> false; // 外部取消信号

    private final List<WorkflowRecordStore.VerificationAttempt> attempts = new ArrayList<>(); // 累计验证轮次流水，用于落盘
    private final Map<String, String> passedSuites = new LinkedHashMap<>(); // 当前代码版本已通过的项目测试命令 -> 摘要
    private String lastReportSummary = ""; // 最近一次通过报告摘要
    private int fixAttempts; // 已消耗的自动修复重试次数

    private final Map<String, ConvergenceGuard> convergenceGuards = new LinkedHashMap<>(); // 按命令隔离的收敛守卫表
    private long codeRevision; // 每次源码改动自增，作为收敛守卫源码指纹
    private long maxWallClockMs = ConvergenceGuard.Config.DEFAULT_MAX_WALL_CLOCK_MS; // 收敛守卫墙钟硬上限
    private LongSupplier nanosSource = System::nanoTime; // 可注入单调时钟源
    private String lastVerificationPath = ""; // 最近一次落盘的 verification.md 路径
    private boolean lastPassNoSuite; // 上一次通过是否属于“无标准测试框架”软放行
    private BiFunction<List<String>, List<String>, String> projectPolicy; // 可选的项目级补充核验策略
    private String previousPolicyGap = ""; // 上轮未消除的策略缺口（连续相同缺口直接硬停）

    // 统一收口构造并兜底重试与同错下限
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

    // 构造关闭态门禁（直接放行）
    public static IndependentVerificationGate disabled() {
        return new IndependentVerificationGate(false, null, "default", "", DEFAULT_MAX_RETRIES,
            DEFAULT_SAME_FAILURE_LIMIT, null);
    }

    // 构造启用态门禁并绑定工作区、重试预算和可选命令执行器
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

    // 测试通过后补充核对项目级验证策略；连续两轮报同一缺口或无法跑命令时直接硬停
    synchronized Outcome checkProjectPolicy(Outcome tests, Set<String> changedFiles, List<String> currentChecks,
        boolean canRunChecks) {
        if (projectPolicy == null || tests.status() != Status.PASS) {
            return tests;
        }
        // 策略无缺口时清空历史缺口记录并放行
        String gap = projectPolicy.apply(List.copyOf(changedFiles), currentChecks);
        if (gap.isBlank()) {
            previousPolicyGap = "";
            return tests;
        }
        // 无法执行命令或策略缺口与上轮完全一致说明原地打转，直接硬停并落盘记录
        boolean halt = !canRunChecks || gap.equals(previousPolicyGap);
        previousPolicyGap = gap;
        attempts.add(
            new WorkflowRecordStore.VerificationAttempt(attempts.size() + 1, "核对项目验证策略", -1, false, "POLICY", gap, ""));
        var policy = new ProjectTestDetector.DetectedTestSuite("policy", "", false, gap, workspace);
        lastVerificationPath = saveReport(policy, changedFiles, halt ? "VERIFICATION_FAILED" : "POLICY_PENDING");
        return IndependentVerificationReportFormatter.buildPolicyOutcome(gap, halt, lastVerificationPath);
    }

    // 绑定外部取消检测器，便于中途中断测试执行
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

    // 独立验证主入口：探测受影响项目测试套件，按单文件限定脚本或全套件分流执行
    synchronized Outcome evaluate(Set<String> changedFiles, List<String> checks, boolean verifiedTestsAlreadyPassed,
        boolean scopedEdit, CommandRunner guardedRunner) {
        lastPassNoSuite = false;
        if (!enabled || workspace == null || !VerificationCheck.touchesVerifiableCode(changedFiles)) {
            return Outcome.pass("", "", lastVerificationPath);
        }
        // 仅允许复用当前代码版本已通过的 TEST 级检查，再探测受影响项目套件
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

    // 为每条验证命令懒创建独立收敛守卫，避免不同子项目的失败记录互相串台
    private ConvergenceGuard guardFor(String command) {
        return convergenceGuards.computeIfAbsent(command, ignored -> {
            ConvergenceGuard guard = new ConvergenceGuard(
                ConvergenceGuard.Config.forGate(sameFailureLimit, maxRetries + 1, maxWallClockMs), nanosSource);
            guard.onCodeChanged(currentSourceFingerprint());
            return guard;
        });
    }

    // 顺序跑完所有受影响测试套件：可复用定向测试的直接跳过，失败集中汇总只扣一轮修复预算
    private Outcome verifySuites(List<ProjectTestDetector.DetectedTestSuite> suites, Set<String> changedFiles,
        List<String> passingTests, CommandRunner runner) {
        List<String> executed = new ArrayList<>();
        List<Outcome> problems = new ArrayList<>();
        int nextAttempt = fixAttempts + 1;
        String[] lastCheck = {""};
        // 1. 逐个套件检查：已绿或已被本轮定向测试覆盖的直接复用，其余真实跑一遍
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
        // 2. 任一套件出问题统一汇总；全部通过才重置守卫并落盘 PASSED 报告
        if (!problems.isEmpty()) return summarizeProblems(suites.getFirst(), changedFiles, problems);
        convergenceGuards.values().forEach(ConvergenceGuard::recordPass);
        lastVerificationPath = saveReport(suites.getFirst(), changedFiles, "PASSED");
        if (executed.isEmpty()) return Outcome.pass("", lastReportSummary, lastVerificationPath);
        lastReportSummary = IndependentVerificationReportFormatter.buildPassSummary(String.join("、", executed),
            executed.size() == 1 ? passedSuites.get(executed.getFirst()) : "", lastVerificationPath);
        return Outcome.pass(lastCheck[0], lastReportSummary, lastVerificationPath);
    }

    // 执行单个测试套件：无测试转无套件分支，权限/环境硬停立刻短路，普通失败记入 problems 汇总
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

    // 处理未探测到测试命令或用例的套件：先尝试按 unknown 无框架软放行，否则记为缺测试问题
    private Outcome handleSuiteWithoutTests(ProjectTestDetector.DetectedTestSuite suite, int totalSuites, String label,
        Set<String> changedFiles, List<String> passingTests, int nextAttempt, List<Outcome> problems) {
        Outcome noSuiteOutcome = tryPassUnknownSuite(suite, totalSuites, label, changedFiles, passingTests);
        if (noSuiteOutcome != null) return noSuiteOutcome;
        if (passedSuites.containsKey(label)) return null;
        problems.add(handleMissingTests(suite, changedFiles, nextAttempt));
        return null;
    }

    // 针对未识别工程生态（unknown）做软放行：有本轮定向测试直接沿用，单目录无测试框架则记 PASSED_NO_SUITE
    private Outcome tryPassUnknownSuite(ProjectTestDetector.DetectedTestSuite suite, int totalSuites, String label,
        Set<String> changedFiles, List<String> passingTests) {
        if (!"unknown".equalsIgnoreCase(suite.ecosystem())) return null;
        // 本轮已经跑过定向测试时直接采信，记入 passedSuites 供外层统一收口
        if (!passingTests.isEmpty()) {
            attempts.add(new WorkflowRecordStore.VerificationAttempt(attempts.size() + 1, passingTests.getLast(), 0,
                true, "", "沿用本轮当前代码版本已通过的定向测试证据", String.join("\n", passingTests)));
            passedSuites.put(label, "");
            return null;
        }
        // 仅当整个改动只涉及这一个 unknown 目录时允许无测试框架软放行，并打标 lastPassNoSuite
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
        // 仅对“单文件 .js/.cjs/.mjs 脚本且用户没提测试”走语法快检，同时校验防路径穿越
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
        // 用 node --check 只验语法并落盘 SYNTAX_ONLY，明确写清未测运行行为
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

    // 已知工程生态却找不到可执行测试时：预算内引导补写回归测试，超上限硬停
    private Outcome handleMissingTests(ProjectTestDetector.DetectedTestSuite detected, Set<String> changedFiles,
        int nextAttempt) {
        // 扣减重试额度并记录一条 NO_TESTS 流水落盘
        boolean exhausted = nextAttempt > maxRetries;
        if (!exhausted) {
            fixAttempts = nextAttempt;
        }
        attempts.add(new WorkflowRecordStore.VerificationAttempt(attempts.size() + 1,
            detected.hasCommand() ? detected.command() : "(未配置测试命令)", 1, false, "NO_TESTS", detected.detail(), ""));
        String finalStatus = exhausted ? "VERIFICATION_FAILED" : "WAITING_FOR_TESTS_" + fixAttempts;
        lastVerificationPath = saveReport(detected, changedFiles, finalStatus);
        // 用尽重试直接阻断；还有额度就附带增量测试提示让模型补测试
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

    // 真实执行探测出的测试命令：先拦高危脚本，再按通过/环境不完整/断言失败分流处理
    private Outcome runDetectedTests(ProjectTestDetector.DetectedTestSuite detected, Set<String> changedFiles,
        String command, CommandRunner runner, int nextAttempt) {
        // 1. 安全底线：拒绝自动执行带 curl|sh / sudo 等高危语法的仓库自定义脚本
        Path runDir = detected.workingDir() == null ? workspace : detected.workingDir();
        if (IndependentVerificationReportFormatter.isDangerousCustomScript(detected.command())) {
            String denied = "独立验证命令包含高危远端管道执行或提权语法，已拒绝自动执行：" + detected.command();
            lastVerificationPath = saveReport(detected, changedFiles, "VERIFICATION_BLOCKED");
            return new Outcome(Status.HALT_FAILED, denied, "", "", denied, lastVerificationPath, fixAttempts,
                maxRetries);
        }
        // 2. 运行命令并校验是否拿到有效结果（无执行器或验证期间源码被改动都会标空 nativeCheck 直接硬停）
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
        // 3. 退出码为 0 且检查行明确通过则放行；否则先判环境/无用例缺口，最后才当真实测试失败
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

    // 处理缺命令/缺依赖/无用例等“环境不完整”失败：同原因连续出现 2 次即硬停避免无谓改业务代码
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

    // 处理真实测试失败：提取结构化失败指纹喂给收敛守卫，未熔断且未超上限则带摘要进入下一轮自动修复
    private Outcome handleFailedCheck(ProjectTestDetector.DetectedTestSuite detected, Set<String> changedFiles,
        String command, CommandExecution execution, String checkLine, String excerpt, int nextAttempt,
        Instant startedAt) {
        // 1. 提取失败摘要与稳定指纹，喂入该命令对应的收敛守卫并记录流水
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

        // 2. 守卫熔断、同指纹连撞达标或重试次数耗尽时硬停；否则推进修复轮次返回诊断指引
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

    // 根据改动文件生成可选的增量测试命令提示
    private String incrementalTestHint(Set<String> changedFiles) {
        return VerifyCoordinator.formatIncrementalTestHint(verifyCoordinator.suggestIncrementalTests(workspace,
            changedFiles, VerifyCoordinator.DEFAULT_MAX_SUGGESTED_TESTS));
    }

    // 把当前会话的验证流水落盘到 .pilot/workflows/<sessionId>/verification.md
    private String saveReport(ProjectTestDetector.DetectedTestSuite detected, Set<String> changedFiles,
        String finalStatus) {
        return WorkflowRecordStore.saveVerification(workspace,
            new WorkflowRecordStore.VerificationDocument(sessionId, goal, detected.ecosystem(), detected.command(),
                detected.hasExistingTests(), changedFiles.stream().sorted().toList(), List.copyOf(attempts),
                finalStatus));
    }
}
