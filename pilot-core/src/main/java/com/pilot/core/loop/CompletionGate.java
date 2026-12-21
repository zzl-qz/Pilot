package com.pilot.core.loop;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.flow.GoalIntent;
import com.pilot.core.lint.LintGate;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.quality.IndependentCodeReviewer;
import com.pilot.core.quality.MavenReactorCoverage;
import com.pilot.core.quality.RefactorEvidenceGate;
import com.pilot.core.quality.TextChange;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;
import com.pilot.core.verify.VerifyCoordinator;

/** 收尾门：在模型声称完成时校验验证、计划、临时残留、证据与自审状态。 */
final class CompletionGate {
    private static final Logger LOGGER = LoggerFactory.getLogger(CompletionGate.class);
    private static final int MAX_VERIFY_PROMPTS = 2;
    private static final int MAX_SYNTAX_PROMPTS = 2;
    private static final int MAX_ASSERTION_GUARD_PROMPTS = 1;
    private static final int MAX_REVIEW_PROMPTS = 1;
    private static final int MAX_ACTION_PROMPTS = 1;
    private static final int MAX_EVIDENCE_PROMPTS = 1;
    private static final int MAX_SCRATCH_PROMPTS = 1;
    private static final int MAX_DEFERRED_PROMPTS = 2;
    private static final int MAX_SELF_BLOCK_PROMPTS = 1;
    private static final int MAX_UNSTARTED_DELIVERY_PROMPTS = 1;
    private static final int MAX_CARGO_WORKSPACE_PROMPTS = 1;
    private static final int MAX_REQUIREMENT_RECONCILE_PROMPTS = 1;
    private static final int MAX_FIRST_UNVERIFIED_PROMPTS = 1;
    private static final int DUPLICATE_MIN_FILES = 3;
    private static final int DUPLICATE_WINDOW_LINES = 8;
    private static final int DUPLICATE_MIN_WINDOW_CHARS = 100;
    private static final int MAX_DUPLICATE_CLUSTERS = 3;
    private static final List<String> PROJECT_TEST_MANIFESTS = List.of("pom.xml", "build.gradle", "build.gradle.kts",
        "package.json", "Cargo.toml", "go.mod", "pyproject.toml", "pytest.ini");
    private static final int RECONCILE_GOAL_MAX_CHARS = 1_200;
    private static final int MULTI_REQ_GOAL_MIN_LENGTH = 180;
    private static final int EXPLICIT_MULTI_ITEM_MIN_LENGTH = 260;
    private static final int EXPLICIT_MULTI_ITEM_MIN_BULLETS = 3;
    private static final int EXPLICIT_MULTI_ITEM_MIN_BREAKS = 2;
    private static final String CARGO_WORKSPACE_NUDGE_PROMPT =
        "检测到当前为 Cargo Workspace 且修改了成员 crate 代码，但目前仅运行了局部 -p crate 测试，尚未覆盖根目录 tests/ 与跨 crate 集成回归。"
            + "请运行 cargo test --workspace（或对应集成测试目标）确认全仓测试通过后再交付。";
    /** 识别带编号条款（如 1. / 2) / 一、）用于低成本判断多诉求任务。 */
    private static final Pattern NUMBERED_CLAUSE_MARKER =
        Pattern.compile("(?:^|[\\r\\n\\s(（])(?:[1-9]\\d?[.)）\\]、]|[一二三四五六七八九十]+、)");
    /** 识别显式编号条款（如 1. / 2、 / (1) / （2） / ① / ② / 一、），排除版本号或小数（如 1.2.3）。 */
    private static final Pattern EXPLICIT_NUMBERED_CLAUSE =
        Pattern.compile("(?:^|[\\r\\n\\s:：;；,，、])(?:[1-9]\\d?(?:\\.(?!\\d)|[)）\\]、])|[一二三四五六七八九十]+、)"
            + "|(?:^|[^A-Za-z0-9_])[(（][1-9]\\d?[)）]|[\\u2460-\\u2473]");
    /** 识别中英文常见多诉求并列连接词。 */
    private static final Pattern MULTI_CLAUSE_CONNECTOR = Pattern
        .compile("(?i)(?:同时|并且|以及|另外|此外|还要|并确保|\\b(?:additionally|furthermore|in\\s+addition|as\\s+well\\s+as)\\b)");
    /** 识别英文分句分号（两侧均为字母，避免代码字面量误匹配）。 */
    private static final Pattern CLAUSE_SEMICOLON = Pattern.compile("\\p{L};\\s+\\p{L}");
    /** 识别模型未调用工具却口头承诺“接下来继续执行”的半途停顿文案。 */
    private static final Pattern PROMISE_TO_CONTINUE = Pattern.compile(
        "(?i)(?:(?:我将|我会|我准备|下面我|接下来(?:我|会|将|继续)|随后(?:我|会|将)|下一步(?:我|会|将)).{0,24}(?:继续|修改|改动|实现|编写|补|运行|验证|测试|处理|完成|落地|排查)"
            + "|\\b(?:i will|i'll|i am going to|i'm going to|next,?\\s*i(?:'ll| will)|let me now)\\s+(?:now\\s+)?(?:continue|proceed|implement|edit|modify|update|write|fix|run|verify|test)\\b)");
    /** 识别“尚未修改文件/尚未运行测试”的半途状态说明（若同时明确声明阻塞或停止，则不得误触发续推）。 */
    private static final Pattern UNSTARTED_STATUS = Pattern.compile("(?:当前|目前|暂时)?(?:还|尚)没有(?:修改|改动|开始|运行|执行)");
    /** 识别明确声明“修复未完成/不能交付”等未完成交付状态（避免误匹配「无未完成项」）。 */
    private static final Pattern UNFINISHED_DECLARATION =
        Pattern.compile("(?i)(?:(?:修复|改动|修改|实现|任务|本轮|功能|代码|测试|验证)(?:仍|还|尚)?(?:未|没有|未能)(?:完成|修复|修改|实现|落地|通过)"
            + "|(?:当前|目前|暂时)?(?:还|尚)没有(?:修改|改动|开始|运行|执行)" + "|(?:不能|无法|暂不能|暂无法)交付"
            + "|\\b(?:not\\s+yet\\s+(?:fixed|implemented|modified|completed|done)|cannot\\s+deliver|unable\\s+to\\s+deliver|fix\\s+is\\s+incomplete|work\\s+is\\s+incomplete|left\\s+unimplemented)\\b)");
    private static final Pattern EXPLICIT_STOP_OR_BLOCK =
        Pattern.compile("(?i)(?:无法继续|不能继续|已阻塞|存在阻塞|外部阻塞|已停止|停止继续|不再继续|暂不修改|没有继续|没有完成修复|未完成修复|放弃修改"
            + "|\\b(?:cannot proceed|unable to proceed|blocked by|stopping here)\\b)");
    private static final Pattern EXTERNAL_ENV_BLOCKER_CLAIM =
        Pattern.compile("(?i)(?:缺少(?:外部)?(?:证书|凭据|密钥|token|权限|环境|账号|密码)|没有(?:网络|外网|浏览器|权限|凭据|账号)|无(?:网络|外网|浏览器|权限)"
            + "|外部(?:证书|凭据|依赖|服务|账号|权限)|权限(?:不足|受限|拒绝)|沙箱(?:限制|拒绝)|需要(?:人工|外部)(?:环境|介入|授权|凭据)"
            + "|\\b(?:missing\\s+(?:credentials?|certificates?|tokens?|api\\s+keys?|permissions?)"
            + "|no\\s+(?:network|internet|access|permission)|external\\s+(?:dependency|blocker|service|credentials?)|sandbox\\s+restriction)\\b)");
    private static final Pattern USER_CONFIRMATION_PROMPT = Pattern.compile(
        "(?i)(?:[?？]\\s*$|请确认|请告诉我|请提供|是否继续|请选择|需要你确认|请问|能否告知|请补充|please confirm|would you like|please clarify|could you clarify|please provide)");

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

    private final BooleanSupplier enabled;
    private final String goal;
    private final BooleanSupplier readOnlySession;
    private final boolean selfReviewEnabled;
    private final RefactorEvidenceGate evidenceGate;
    private final VerifyCoordinator verifyCoordinator = VerifyCoordinator.createDefault();
    /** 本轮开始前就已经失败、且之后没有变化的检查。 */
    private Set<String> baselineChecks = Set.of();
    private final LintGate lintGate;
    private final DeliverySyntaxGuard syntaxGuard = new DeliverySyntaxGuard();
    private final DeliveryDiffGuard diffGuard = new DeliveryDiffGuard();
    private int planPrompts;
    private int verifyPrompts;
    private int syntaxPrompts;
    private int assertionGuardPrompts;
    private int reviewPrompts;
    private int actionPrompts;
    private int evidencePrompts;
    private int scratchPrompts;
    private int deferredPrompts;
    private int selfBlockPrompts;
    private int unstartedDeliveryPrompts;
    private int cargoWorkspacePrompts;
    private int requirementReconcilePrompts;
    private int firstUnverifiedPrompts;
    /** 记录本轮是否观测到真实的权限/沙箱/缺失工具/网络等外部阻塞，区分“真实阻塞”与“无根据自我标阻塞”。 */
    private boolean externalBlockerObserved;
    private boolean independentCodeReviewed;
    /** 当前运行是否具备可执行验证命令的工具（如 run_command）；用于默认模式下拦截未验证的代码交付。 */
    private boolean canVerifyWithCommand;
    /** 当前运行是否具备写文件工具（直接单测默认 true，由 AgentLoop 按实际工具注册表注入）。 */
    private boolean canEditFiles = true;
    /** 当前运行是否具备查看 git diff 的工具（git_diff 或 run_command；直接单测默认 true，由 AgentLoop 按实际工具注册表注入）。 */
    private boolean canInspectDiff = true;
    /** 记录最近一次通过的构建/测试之后是否又改了代码，防止收尾重构改坏原有功能却漏跑验证。 */
    private boolean codeDirtySincePassingCheck;
    /** 记录最近一次源码修改后是否至少尝试执行过验证命令，防止 validation=skipped 被静默放行。 */
    private boolean verificationAttemptedSinceLastCodeChange;
    /** 按命令键追踪最近一次代码修改后的最新通过/失败状态，避免运行另一条无关命令掩盖前序失败测试。 */
    private final Map<String, Boolean> latestCheckPassedByCommand = new LinkedHashMap<>();
    /** 记录最近一次代码修改之后是否出现过失败的构建/测试，避免旧版本已修复的失败记录污染最新版本的分类。 */
    private boolean failingCheckSinceLastCodeChange;
    /** 按命令记录最后一次改码后的最新结果，供定向测试复用与项目规则核对。 */
    private final Map<String, String> currentChecks = new LinkedHashMap<>();
    private final Map<String, String> currentTests = new LinkedHashMap<>();
    private final Set<String> launchedOnCurrentCode = new LinkedHashSet<>();
    /** 标记本轮确实通过直接文件编辑工具改过可验证源码（区别于纯 Git 命令导致的暂存/检出工作区变化）。 */
    private boolean editedCodeDirectly;
    /** 独立验证门禁确认当前目录无标准工程测试配置并已软放行（若无失败检查，则不因“未跑测试”无限催办）。 */
    private boolean assessedWithoutTestSuite;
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

    /**
     * @param goal    本轮原始任务，自审时回灌给模型对照；续跑没有原始输入时为 {@code null}
     * @param enabled 关闭后直接放行，不做任何催办
     */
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
        this.readOnlySession = readOnlySession == null ? () -> false : readOnlySession;
        this.selfReviewEnabled = selfReviewEnabled;
        this.evidenceGate = new RefactorEvidenceGate(goal);
        this.lintGate = lintGate == null ? LintGate.disabled() : lintGate;
    }

    CompletionGate withConvergenceGuard(ConvergenceGuard guard) {
        return withConvergenceGuards(guard, new ConvergenceGuard());
    }

    CompletionGate withConvergenceGuards(ConvergenceGuard unitGuard, ConvergenceGuard e2eGuard) {
        this.convergenceGuard = unitGuard == null ? defaultUnitConvergenceGuard() : unitGuard;
        this.e2eConvergenceGuard = e2eGuard == null ? new ConvergenceGuard() : e2eGuard;
        this.lastConvergenceVerdict = ConvergenceGuard.Verdict.ok(0, 0, 0L);
        this.lastE2eConvergenceVerdict = ConvergenceGuard.Verdict.ok(0, 0, 0L);
        return this;
    }

    private static ConvergenceGuard defaultUnitConvergenceGuard() {
        VerificationLoopTracker.Thresholds defaults = VerificationLoopTracker.Thresholds.defaults();
        return new ConvergenceGuard(new ConvergenceGuard.Config(defaults.sameSignatureAbort(),
            defaults.sameSignatureAbort(), ConvergenceGuard.Config.DEFAULT_MAX_CYCLE_LENGTH,
            ConvergenceGuard.Config.DEFAULT_WINDOW_SIZE, defaults.totalFailureAbort(),
            Math.max(defaults.totalFailureAbort() * 3, 24), VerificationLoopTracker.DEFAULT_TRACKER_MAX_WALL_CLOCK_MS));
    }

    CompletionGate withCommandVerificationAvailable(boolean available) {
        this.canVerifyWithCommand = available;
        return this;
    }

    CompletionGate withFileEditingAvailable(boolean available) {
        this.canEditFiles = available;
        return this;
    }

    CompletionGate withDiffInspectionAvailable(boolean available) {
        this.canInspectDiff = available;
        return this;
    }

    /** 记录文件编辑工具回执中的快速语法诊断状态；未报语法错时按磁盘复检确认是否真正修复。 */
    void recordFileEditDiagnostics(Collection<String> changedPaths, String toolOutput, Path workspaceRoot) {
        syntaxGuard.recordFromToolResult(changedPaths, toolOutput, workspaceRoot);
    }

    void countToolCall() {
        toolCalls++;
    }

    /** 标记本轮确实通过直接文件编辑工具改过可验证源码（区别于纯 Git 命令导致的暂存/检出工作区变化）。 */
    void markDirectCodeEdit() {
        editedCodeDirectly = true;
    }

    /** 标记当前代码版本已查看 git diff；{@code wideContext=true} 表示宽上下文（-U10+）或已覆盖全部修改文件。 */
    synchronized void markDiffInspected() {
        markDiffInspected(false);
    }

    synchronized void markDiffInspected(boolean wideContext) {
        diffInspectedOnCurrentCode = true;
        if (wideContext) {
            wideDiffInspectedOnCurrentCode = true;
        }
    }

    synchronized boolean isDiffInspectedOnCurrentCode() {
        return diffInspectedOnCurrentCode;
    }

    synchronized boolean isWideDiffInspectedOnCurrentCode() {
        return wideDiffInspectedOnCurrentCode;
    }

    /** 记录本轮观测到真实权限拒绝、沙箱限制、缺少命令或网络不可用等外部阻塞。 */
    synchronized void recordExternalBlocker() {
        externalBlockerObserved = true;
    }

    /** 用户中途 steering 后重置本轮外部阻塞状态，避免旧阻塞掩盖新目标。 */
    synchronized void clearExternalBlocker() {
        externalBlockerObserved = false;
    }

    synchronized boolean hasExternalBlockerObserved() {
        return externalBlockerObserved;
    }

    private boolean isPureRoutineVcsRun() {
        return !editedCodeDirectly && VerificationCheck.isRoutineVcsTask(goal);
    }

    boolean isReadOnlySession() {
        return readOnlySession.getAsBoolean() || GoalIntent.isExplicitReadOnly(goal);
    }

    /** 本轮是否已产生经当前版本验证通过的实质代码交付（过滤临时文件；纯文档/未验证改动不得绕过未完成计划）。 */
    boolean isVerifiedDelivery(Set<String> changedFiles, List<String> checks) {
        if (changedFiles == null || changedFiles.isEmpty()) {
            return false;
        }
        List<String> substantive = changedFiles.stream()
            .filter(path -> path != null && !path.isBlank() && scratchToken(path) == null).toList();
        if (substantive.isEmpty() || !touchesCode(substantive)) {
            return false;
        }
        return isCurrentVersionVerified(checks);
    }

    /** 追踪代码改动与验证的先后顺序：重构或修整代码后，此前旧版本的测试通过/失败记录都不能继续代表当前版本。 */
    void recordOutcome(Collection<String> changedPaths, List<String> outcomeChecks) {
        recordOutcome(changedPaths, outcomeChecks, false);
    }

    /** 轮询只报告进程当时测过的代码。启动后再改码，原进程的终态仍可读，但不能验证新版本。 */
    ToolExecutor.Outcome scopeCommandResult(ToolCall call, ToolExecutor.Outcome outcome) {
        if (ToolNames.RUN_COMMAND.equals(call.name()) && outcome.status() == ToolExecutor.OutcomeStatus.RUNNING) {
            String id = ToolResults.commandTaskId(outcome.result());
            if (!id.isBlank()) {
                launchedOnCurrentCode.add(id);
            }
        }
        if (!ToolNames.COMMAND_STATUS.equals(call.name()) || outcome.checks().isEmpty()
            || !outcome.changedPaths().isEmpty()) {
            return outcome;
        }
        Object id = call.args() == null ? null : call.args().get("taskId");
        if (id instanceof String taskId && launchedOnCurrentCode.contains(taskId)) {
            return outcome;
        }
        List<String> stale = outcome.checks().stream().map(VerificationCheck::commandKey)
            .map(command -> command + " → STALE（验证期间源码发生变化或启动版本未知）").toList();
        return new ToolExecutor.Outcome(call.name(), outcome.result() + "\n本次结果仅对应启动时的版本，请核对当前改动。",
            outcome.changedPaths(), stale, outcome.status(), outcome.images());
    }

    /**
     * 追踪代码改动与验证的先后顺序。
     *
     * @param nestedSandboxFailure 为 {@code true} 时表示本次失败由外层 OS 沙箱禁止嵌套子沙箱引起，
     *                             属于环境受限而非代码失败：不污染 {@code failingCheckSinceLastCodeChange}，
     *                             也绝不满足通过验证或清零 {@code codeDirtySincePassingCheck}。
     */
    synchronized void recordOutcome(Collection<String> changedPaths, List<String> outcomeChecks,
        boolean nestedSandboxFailure) {
        observedAnyOutcome = true;
        boolean changed = changedPaths != null && !changedPaths.isEmpty();
        boolean codeChanged = changed && touchesCode(changedPaths);
        // 项目策略也能要求核对文档或配置。普通文档改动不撤销源码的测试结果。
        if (changed) {
            currentChecks.clear();
        }
        if (codeChanged) {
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
        // 普通单测/构建通过仅重置单测通道收敛守卫，绝不清零 E2E/浏览器通道的震荡历史。
        convergenceGuard.recordPass();
        lastConvergenceVerdict = convergenceGuard.lastVerdict();
    }

    /** 记录结构化构建/测试失败摘要与归一化签名，供自修正催办精准定位与停滞/震荡熔断。 */
    synchronized void recordVerificationFailure(String digest, String signature) {
        if (digest == null || digest.isBlank()) {
            return;
        }
        lastFailureDigest = digest.strip();
        String sig = signature == null ? "" : signature.strip();
        String effectiveSig = sig.isEmpty() ? lastFailureDigest : sig;
        lastConvergenceVerdict = convergenceGuard.recordFailure(effectiveSig, currentSourceFingerprint());
    }

    /**
     * 记录当前代码版本的浏览器运行态健康快照；存在任何控制台报错、页面未捕获异常、失败网络请求或布局失败时，
     * 硬阻断收尾并纳入独立的 E2E/运行态 {@link ConvergenceGuard} 防死循环收敛监控。代码变更后自动失效旧记录。
     */
    synchronized void recordBrowserRuntimeHealth(int consoleErrors, int pageErrors, int failedRequests,
        boolean layoutPassed) {
        recordBrowserRuntimeHealth(consoleErrors, pageErrors, failedRequests, Boolean.valueOf(layoutPassed));
    }

    /**
     * 记录当前代码版本的浏览器运行态健康快照；{@code layoutPassed} 为 {@code null} 时表示本次动作未执行布局检查，
     * 保留当前代码版本已记录的布局通过/失败状态，避免未检布局动作洗白既有布局失败。
     */
    synchronized void recordBrowserRuntimeHealth(int consoleErrors, int pageErrors, int failedRequests,
        Boolean layoutPassed) {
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

    /**
     * 记录当前代码版本的 E2E 验收结果；失败时硬阻断收尾并纳入独立的 E2E/运行态 {@link ConvergenceGuard} 停滞/震荡熔断监控，
     * 代码变更后自动失效旧的通过或失败记录。
     */
    synchronized void recordE2eOutcome(boolean passed, String digest, String signature) {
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

    /** 记下这次调用碰过的路径，只读任务自审时说明「已经看过哪些」。 */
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

    /**
     * 续跑时从已持久化的对话恢复只读覆盖事实。工具调用本身已经发生过，不能因为
     * 新建了一个 AgentLoop 就把调研任务重新当成“没有检查过任何东西”。跳过调用不计入。
     */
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
            if (!"assistant".equals(message.role())) {
                continue;
            }
            for (ToolCall call : message.toolCalls()) {
                String result = results.get(call.callId());
                if (ToolResults.isSkipped(result)) {
                    continue;
                }
                countToolCall();
                recordTarget(call);
            }
        }
    }

    /**
     * 判断是否该在收尾前再催一轮。
     *
     * @param changedFiles 本轮改过的文件
     * @param checks       本轮跑过的验证命令摘要
     * @param plan         当前计划
     * @param openSteps    计划里还没完成的步骤
     * @return {@code null} 表示可以收尾
     */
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

    /**
     * @param qualityChanges 本轮写前文本与当前文本；为空时跳过质量门，保持旧调用方行为
     * @param workspaceRoot  工作区根目录；非空时支持跨文件克隆查重与已有常量关联推荐
     * @param codeReviewer   轻量独立语义代码审查器；仅在验证通过且改动达标时最多运行一次
     */
    Nudge evaluate(Set<String> changedFiles, List<String> checks, List<PlanItem> plan, List<String> openSteps,
        boolean independentReview, Map<String, TextChange> qualityChanges, Path workspaceRoot,
        IndependentCodeReviewer codeReviewer) {
        return evaluate(changedFiles, checks, plan, openSteps, independentReview, qualityChanges, workspaceRoot,
            codeReviewer, "");
    }

    private record GateContext(Set<String> changedFiles, List<String> checks, List<PlanItem> plan,
        List<String> openSteps, Path workspace, ReviewScope review) {
        boolean changed() {
            return !changedFiles.isEmpty();
        }
    }

    private record ReviewScope(boolean independentReview, Map<String, TextChange> qualityChanges,
        IndependentCodeReviewer codeReviewer, String candidateAnswer) {
    }

    Nudge evaluate(Set<String> changedFiles, List<String> checks, List<PlanItem> plan, List<String> openSteps,
        boolean independentReview, Map<String, TextChange> qualityChanges, Path workspaceRoot,
        IndependentCodeReviewer codeReviewer, String candidateAnswer) {
        Path workspace =
            workspaceRoot != null ? workspaceRoot : codeReviewer == null ? null : codeReviewer.workspaceRoot();
        Nudge syntaxNudge = checkSyntaxErrors(changedFiles, workspace);
        if (syntaxNudge != null) {
            return syntaxNudge;
        }
        if (!enabled.getAsBoolean()) {
            return firstNudge(List.of(() -> checkUnverifiedPostEditDelivery(changedFiles, checks, workspace),
                () -> checkCargoWorkspaceCoverage(changedFiles, checks, workspace),
                () -> checkTestAssertionWeakening(changedFiles, workspace),
                () -> checkUngroundedSelfBlocking(changedFiles, plan, openSteps, independentReview, candidateAnswer),
                () -> checkDeferredContinuation(changedFiles, openSteps, independentReview, candidateAnswer),
                () -> checkUnstartedDelivery(changedFiles, openSteps, independentReview, candidateAnswer),
                () -> checkRequirementDiffReconciliation(changedFiles, openSteps, workspace, qualityChanges)));
        }
        return evaluate(new GateContext(changedFiles, checks, plan, openSteps, workspace,
            new ReviewScope(independentReview, qualityChanges, codeReviewer, candidateAnswer)));
    }

    /** 拦截仍存在未消除语法诊断错误的文件交付（默认与严格模式均生效，有界重试上限 2 次，超限诚实标记未通过）。 */
    private synchronized Nudge checkSyntaxErrors(Set<String> changedFiles, Path workspace) {
        if (isReadOnlySession() || !syntaxGuard.hasUnresolved(workspace)) {
            return null;
        }
        String detail = syntaxGuard.formatSummary();
        if (syntaxPrompts < MAX_SYNTAX_PROMPTS) {
            syntaxPrompts++;
            String prompt = "[交付门禁：存在未修复语法错误]\n以下已改动文件仍存在语法诊断错误，禁止直接交付：\n" + detail + "\n\n请立即：\n1. 先修复上述全部语法/缩进错误；\n"
                + "2. 运行与改动最相关的验证命令（构建、测试或语法检查）确认最新代码可通过；\n"
                + "3. 核对 `git diff` 并逐条对照用户需求，确认每项行为改动均已真实落地且补齐对应回归断言（不要仅依赖基线旧测试）。";
            return new Nudge(prompt, "存在未修复语法诊断错误，已要求先修复并验证", syntaxPrompts, MAX_SYNTAX_PROMPTS);
        }
        return new Nudge("以下已改动文件仍存在未修复语法错误，已停止交付：\n" + detail,
            "达到语法修复提醒上限，仍存在未修复语法错误（" + String.join(", ", syntaxGuard.unresolvedPaths()) + "），已停止", MAX_SYNTAX_PROMPTS,
            MAX_SYNTAX_PROMPTS, HaltKind.VERIFICATION_FAILED);
    }

    /** 拦截既有测试文件中删除或明显放宽断言的改动，最多提醒一次（绝不死循环）。 */
    private synchronized Nudge checkTestAssertionWeakening(Set<String> changedFiles, Path workspace) {
        if (isReadOnlySession() || assertionGuardPrompts >= MAX_ASSERTION_GUARD_PROMPTS || workspace == null
            || changedFiles == null || changedFiles.isEmpty()) {
            return null;
        }
        List<DeliveryDiffGuard.Finding> findings = diffGuard.inspectWorkspace(workspace, changedFiles);
        if (findings.isEmpty()) {
            return null;
        }
        assertionGuardPrompts++;
        String summary = findings.stream().map(DeliveryDiffGuard.Finding::describe).collect(Collectors.joining("\n"));
        String prompt = "[交付门禁：检测到测试断言被删除或放宽]\n以下既有测试文件的 git diff 存在断言净减少或宽松匹配替换：\n" + summary
            + "\n\n请立即核对 `git diff`：\n1. 确认是否误删或放宽了原有回归断言（严禁靠删除/放宽断言让测试通过）；\n" + "2. 若为误删或过度放宽，请恢复原断言并修复实现代码后重跑测试；\n"
            + "3. 若确因需求变更需要调整断言，请核对全部用户诉求均已真实落地，并在最终回复中说明原因。";
        return new Nudge(prompt, "检测到既有测试断言净减少或被放宽，已要求核实", assertionGuardPrompts, MAX_ASSERTION_GUARD_PROMPTS);
    }

    /**
     * Cargo Workspace 修改了成员 crate 源码却仅运行局部 {@code -p/--package} 测试时，
     * 给出一次建设性续推提醒补跑 {@code cargo test --workspace} 或根集成测试（默认与严格模式均生效，最多 1 次绝不死循环）。
     */
    private synchronized Nudge checkCargoWorkspaceCoverage(Set<String> changedFiles, List<String> checks,
        Path workspace) {
        if (isReadOnlySession() || isPureRoutineVcsRun() || externalBlockerObserved
            || cargoWorkspacePrompts >= MAX_CARGO_WORKSPACE_PROMPTS || workspace == null || changedFiles == null
            || changedFiles.isEmpty()) {
            return null;
        }
        List<String> safeChecks = checks == null ? List.of() : checks;
        if (codeDirtySincePassingCheck || hasCurrentVersionFailure(safeChecks)) {
            return null;
        }
        List<String> source = !currentChecks.isEmpty() ? List.copyOf(currentChecks.values())
            : !currentTests.isEmpty() ? List.copyOf(currentTests.values()) : safeChecks;
        List<String> passingTests =
            source.stream().filter(line -> VerificationCheck.passingKind(line) == VerificationCheck.Kind.TEST).toList();
        if (!CargoWorkspaceCoverage.hasScopedMemberTestGap(workspace, changedFiles, passingTests)) {
            return null;
        }
        cargoWorkspacePrompts++;
        return new Nudge(CARGO_WORKSPACE_NUDGE_PROMPT, "Cargo Workspace 修改了成员 crate 但仅运行了局部测试，要求补跑全仓或根集成测试",
            cargoWorkspacePrompts, MAX_CARGO_WORKSPACE_PROMPTS);
    }

    /**
     * 默认模式下的验证底线：
     * 1) 有实质代码改动且当前版本存在未恢复的红灯验证失败（构建/测试/运行态报错），必须有界拦截修复；
     * 2) 本轮已跑通验证后又二次改码却未重跑验证，有界拦截（最多 2 次，超限诚实标未验证停止）；
     * 3) 首次完全未验且工作区存在可用测试命令时，给 1 次轻量非阻断提醒。
     */
    private synchronized Nudge checkUnverifiedPostEditDelivery(Set<String> changedFiles, List<String> checks,
        Path workspace) {
        List<String> safeChecks = checks == null ? List.of() : checks;
        boolean hasSubstantiveCode = changedFiles != null && !changedFiles.isEmpty() && touchesCode(changedFiles);
        if (hasSubstantiveCode && !isReadOnlySession() && !isPureRoutineVcsRun()
            && hasCurrentVersionFailure(safeChecks)) {
            return blockDefaultModeRedFailure(changedFiles, safeChecks, workspace);
        }
        if (shouldBlockUnverifiedPostEdit(changedFiles, safeChecks, workspace)) {
            if (verifyPrompts < MAX_VERIFY_PROMPTS) {
                verifyPrompts++;
                return buildVerifyNudge(changedFiles, safeChecks, workspace, "最后一次源码修改后尚未重新验证，已要求运行验证并核对改动",
                    verifyPrompts, MAX_VERIFY_PROMPTS);
            }
            return new Nudge("最后一次源码修改后仍未运行任何验证命令。停止并如实报告已完成改动及未验证限制。", "达到验证提醒上限，最后一次源码修改后仍未运行验证，已停止",
                MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, HaltKind.VERIFICATION_MISSING);
        }
        if (shouldRemindFirstUnverifiedEdit(changedFiles, safeChecks, workspace)) {
            firstUnverifiedPrompts++;
            return buildVerifyNudge(changedFiles, safeChecks, workspace, "首次代码改动尚未运行可用测试，给出一次轻量验证提醒",
                firstUnverifiedPrompts, MAX_FIRST_UNVERIFIED_PROMPTS);
        }
        return null;
    }

    private Nudge blockDefaultModeRedFailure(Set<String> changedFiles, List<String> safeChecks, Path workspace) {
        ConvergenceGuard.Verdict activeVerdict = activeConvergenceVerdict();
        if (activeVerdict.shouldHalt()) {
            String detail = describeChecksForVerify(safeChecks);
            return new Nudge(activeVerdict.summary() + "\n停止并如实报告已完成项与以下未解决失败：\n" + detail, activeVerdict.summary(),
                Math.min(verifyPrompts + 1, MAX_VERIFY_PROMPTS), MAX_VERIFY_PROMPTS, HaltKind.VERIFICATION_FAILED);
        }
        if (!hasRuntimeOrE2eFailure() && !codeDirtySincePassingCheck && sameAsBaseline(safeChecks)) {
            return new Nudge("上一轮的构建或测试验证仍处于失败状态。停止并如实报告已完成改动与验证失败原因。", "构建或测试验证仍失败，已停止", MAX_VERIFY_PROMPTS,
                MAX_VERIFY_PROMPTS, HaltKind.VERIFICATION_FAILED);
        }
        if (verifyPrompts < MAX_VERIFY_PROMPTS) {
            verifyPrompts++;
            return buildVerifyNudge(changedFiles, safeChecks, workspace, "当前代码版本存在未恢复的验证失败，已要求修复并重跑", verifyPrompts,
                MAX_VERIFY_PROMPTS);
        }
        return new Nudge("当前版本的构建或测试验证仍处于失败状态。停止并如实报告已完成改动与验证失败原因。", "达到验证提醒上限，当前版本构建或测试仍失败，已停止", MAX_VERIFY_PROMPTS,
            MAX_VERIFY_PROMPTS, HaltKind.VERIFICATION_FAILED);
    }

    private Nudge buildVerifyNudge(Set<String> changedFiles, List<String> safeChecks, Path workspace, String reason,
        int attempt, int max) {
        String changedDesc = bullets(changedFiles);
        String checkDesc = describeChecksForVerify(safeChecks);
        String prompt = LoopPromptCatalog
            .render("completion/verify", Map.of("changedFiles", changedDesc, "checks", checkDesc)).strip();
        String relatedTestsHint = VerifyCoordinator.formatIncrementalTestHint(verifyCoordinator
            .suggestIncrementalTests(workspace, changedFiles, VerifyCoordinator.DEFAULT_MAX_SUGGESTED_TESTS));
        if (!relatedTestsHint.isEmpty()) {
            prompt = prompt + "\n\n" + relatedTestsHint;
        }
        return new Nudge(prompt, reason, attempt, max);
    }

    private boolean shouldRemindFirstUnverifiedEdit(Set<String> changedFiles, List<String> safeChecks, Path workspace) {
        if (workspace == null || isReadOnlySession() || isPureRoutineVcsRun() || !canVerifyWithCommand
            || assessedWithoutTestSuite || externalBlockerObserved
            || firstUnverifiedPrompts >= MAX_FIRST_UNVERIFIED_PROMPTS) {
            return false;
        }
        if (changedFiles == null || changedFiles.isEmpty() || !touchesCode(changedFiles)
            || !touchesNonConfigSource(changedFiles)) {
            return false;
        }
        return !hasPassingCheck(safeChecks) && !verificationAttemptedSinceLastCodeChange
            && !hasCurrentVersionFailure(safeChecks) && hasAvailableTestCommand(workspace, changedFiles);
    }

    private static boolean touchesNonConfigSource(Set<String> changedFiles) {
        for (String path : changedFiles) {
            if (!VerificationCheck.isVerifiableFile(path)) {
                continue;
            }
            String lower = path.strip().toLowerCase(Locale.ROOT);
            if (!lower.endsWith(".yml") && !lower.endsWith(".yaml") && !lower.endsWith(".properties")
                && !lower.endsWith(".ini") && !lower.endsWith(".conf") && !lower.endsWith(".cfg")
                && !lower.endsWith(".env")) {
                return true;
            }
        }
        return false;
    }

    private boolean hasAvailableTestCommand(Path workspace, Set<String> changedFiles) {
        if (workspace == null) {
            return false;
        }
        if (!verifyCoordinator.suggestIncrementalTests(workspace, changedFiles, 1).isEmpty()) {
            return true;
        }
        for (String manifest : PROJECT_TEST_MANIFESTS) {
            if (Files.isRegularFile(workspace.resolve(manifest))) {
                return true;
            }
        }
        return false;
    }

    private boolean shouldBlockUnverifiedPostEdit(Set<String> changedFiles, List<String> checks, Path workspace) {
        if (workspace == null || isReadOnlySession() || isPureRoutineVcsRun() || !canVerifyWithCommand
            || assessedWithoutTestSuite) {
            return false;
        }
        if (changedFiles == null || changedFiles.isEmpty() || !touchesCode(changedFiles)) {
            return false;
        }
        List<String> safeChecks = checks == null ? List.of() : checks;
        return !isCurrentVersionVerified(safeChecks) && !verificationAttemptedSinceLastCodeChange
            && codeDirtySincePassingCheck && hasPassingCheck(safeChecks) && !sameAsBaseline(safeChecks);
    }

    /**
     * 默认模式下防范无根据的“自我标 blocked 并提前退出”（如未遇任何权限/沙箱/环境报错却将可写代码/测试步骤标为 blocked）：
     * 有界 1-shot 建设性续推一次；若模型确实遇到外部环境限制再次收尾则放行给 RunFinisher 诚实标 PARTIAL。
     */
    private synchronized Nudge checkUngroundedSelfBlocking(Set<String> changedFiles, List<PlanItem> plan,
        List<String> openSteps, boolean independentReview, String candidateAnswer) {
        if (isReadOnlySession() || independentReview || externalBlockerObserved
            || selfBlockPrompts >= MAX_SELF_BLOCK_PROMPTS || isUserConfirmationPrompt(candidateAnswer)) {
            return null;
        }
        List<String> blockedSteps =
            plan == null ? List.of() : plan.stream().filter(PlanItem::blocked).map(PlanItem::step).toList();
        boolean hasBlocked = !blockedSteps.isEmpty();
        boolean hasOpenWithPartialEdits =
            changedFiles != null && !changedFiles.isEmpty() && openSteps != null && !openSteps.isEmpty()
                && looksLikeUnfinishedOrDeferred(candidateAnswer) && !citesExternalEnvironmentBlocker(candidateAnswer);
        if (!hasBlocked && !hasOpenWithPartialEdits) {
            return null;
        }
        selfBlockPrompts++;
        unstartedDeliveryPrompts = MAX_UNSTARTED_DELIVERY_PROMPTS;
        if (hasBlocked) {
            String prompt = "当前计划中仍有标记为 blocked 的步骤：\n" + bullets(blockedSteps)
                + "\n但本轮工具执行并未遇到权限拒绝、沙箱限制或外部环境阻塞。请不要将仍可通过修改代码或运行测试解决的工作提前标为 blocked 后退出；"
                + "请直接继续完成剩余实现与验证，并调用 update_plan 同步更新计划状态。若确属无法绕过的外部条件限制，请在核实并说明具体外部阻塞点后再收尾。";
            return new Nudge(prompt, "未遇到外部阻塞却将计划步骤标为 blocked，继续完成剩余实现与验证", selfBlockPrompts, MAX_SELF_BLOCK_PROMPTS);
        }
        String prompt = "你已完成部分文件改动，但计划中仍有未完成步骤且本轮未遇到权限或外部环境阻塞：\n" + bullets(openSteps)
            + "\n请不要半途停止；请直接继续完成剩余实现与验证，并调用 update_plan 同步更新计划状态。";
        return new Nudge(prompt, "已有部分改动且未遇到外部阻塞，继续完成剩余计划步骤与验证", selfBlockPrompts, MAX_SELF_BLOCK_PROMPTS);
    }

    /**
     * 即便默认关闭严格收尾门禁，模型在有未完成计划或尚未改任何文件时仅输出“我会继续完成改动”却未调用工具，
     * 也不应被误判为已完成交付；自动续推促使其直接调用工具落地。
     */
    private synchronized Nudge checkDeferredContinuation(Set<String> changedFiles, List<String> openSteps,
        boolean independentReview, String candidateAnswer) {
        if (isReadOnlySession() || independentReview || externalBlockerObserved
            || deferredPrompts >= MAX_DEFERRED_PROMPTS || !looksLikeDeferredContinuation(candidateAnswer)) {
            return null;
        }
        boolean hasOpenPlan = openSteps != null && !openSteps.isEmpty();
        boolean unstartedAction = (changedFiles == null || changedFiles.isEmpty()) && GoalIntent.looksLikeAction(goal);
        if (!hasOpenPlan && !unstartedAction) {
            return null;
        }
        deferredPrompts++;
        unstartedDeliveryPrompts = MAX_UNSTARTED_DELIVERY_PROMPTS;
        String pendingNote = hasOpenPlan ? "\n当前仍有未完成计划步骤：\n" + bullets(openSteps) : "";
        return new Nudge(
            "你刚才只输出了进度说明或后续打算，没有调用任何工具执行改动。" + pendingNote
                + "\n请不要只口头承诺「接下来继续」，请立即直接调用工具（如文件编辑工具或 run_command）落地实现并完成验证；" + "若确有外部阻塞无法继续，请明确说明具体阻塞原因并停止承诺继续。",
            "模型仅输出了后续打算但未调用工具，自动继续执行", deferredPrompts, MAX_DEFERRED_PROMPTS);
    }

    /**
     * 默认模式下防范“零改动 + 未完成计划 / 声明未完成状态”的未动手退出：
     * 尊重显式只读会话、澄清提问与真实外部阻塞，其余场景建设性 1-shot 提醒落地实现与验证。
     */
    private synchronized Nudge checkUnstartedDelivery(Set<String> changedFiles, List<String> openSteps,
        boolean independentReview, String candidateAnswer) {
        if (isReadOnlySession() || independentReview || externalBlockerObserved
            || unstartedDeliveryPrompts >= MAX_UNSTARTED_DELIVERY_PROMPTS
            || (changedFiles != null && !changedFiles.isEmpty()) || isUserConfirmationPrompt(candidateAnswer)
            || citesExternalEnvironmentBlocker(candidateAnswer)) {
            return null;
        }
        boolean hasOpenPlan =
            canEditFiles && openSteps != null && !openSteps.isEmpty() && !GoalIntent.isResearchOnly(goal);
        boolean declaresUnfinished = looksLikeUnfinishedStatus(candidateAnswer);
        if (!hasOpenPlan && !declaresUnfinished) {
            return null;
        }
        unstartedDeliveryPrompts++;
        String pendingNote = hasOpenPlan ? "\n当前仍有未完成计划步骤：\n" + bullets(openSteps) : "";
        String prompt = "本轮尚未对工作区执行任何修改，且未遇到权限拒绝、沙箱限制或外部环境阻塞。" + pendingNote
            + "\n请不要停留在未完成状态直接结束：请直接调用工具落地具体修改并运行相关验证；若确实需要用户澄清或查证后确认无需修改，请给出明确问题或完整结论后再结束。";
        return new Nudge(prompt, "尚未执行任何修改且存在未完成计划或未完成声明，继续落地实现与验证", unstartedDeliveryPrompts,
            MAX_UNSTARTED_DELIVERY_PROMPTS);
    }

    /**
     * 轻量单次基于 Diff 的多诉求收尾核对（最多 1 次，非硬停）：
     * 仅对多文件或复杂多诉求代码改动生效，跳过单文件小修；
     * 当前版本已查看宽上下文 diff（{@code -U10+} 或覆盖全部修改文件）且无未完成计划、无新增跨文件重复块时直接 0 额外轮次放行；
     * 若检测到 ≥3 个文件新增了相同的 ≥8 行逻辑块，在首次核对中点名文件与行号建议抽取公共 helper。
     */
    private synchronized Nudge checkRequirementDiffReconciliation(Set<String> changedFiles, List<String> openSteps,
        Path workspace, Map<String, TextChange> qualityChanges) {
        if (!isReconciliationEligible(changedFiles, workspace)) {
            return null;
        }
        List<String> substantiveCodeFiles = substantiveCodeFiles(changedFiles);
        if (substantiveCodeFiles.isEmpty()) {
            return null;
        }
        List<String> safeOpenSteps = openSteps == null ? List.of() : openSteps;
        if (!requiresReconciliationForComplexity(substantiveCodeFiles.size(), safeOpenSteps)) {
            return null;
        }
        List<String> duplicateHints = detectCrossFileDuplicateBlocks(workspace, substantiveCodeFiles, qualityChanges);
        boolean hasOpenSteps = !safeOpenSteps.isEmpty();
        boolean missingDiff = !diffInspectedOnCurrentCode;
        boolean hasDuplicates = !duplicateHints.isEmpty();
        if (!hasOpenSteps && !missingDiff && !hasDuplicates
            && (wideDiffInspectedOnCurrentCode || !hasExplicitMultiItemGoal(goal))) {
            return null;
        }
        requirementReconcilePrompts++;
        return buildRequirementReconcileNudge(missingDiff, safeOpenSteps, duplicateHints);
    }

    private boolean isReconciliationEligible(Set<String> changedFiles, Path workspace) {
        return editedCodeDirectly && canInspectDiff && isGitWorkspace(workspace) && !isReadOnlySession()
            && !isPureRoutineVcsRun() && !externalBlockerObserved
            && requirementReconcilePrompts < MAX_REQUIREMENT_RECONCILE_PROMPTS && changedFiles != null
            && !changedFiles.isEmpty();
    }

    private static List<String> substantiveCodeFiles(Set<String> changedFiles) {
        return changedFiles.stream().filter(path -> path != null && !path.isBlank() && scratchToken(path) == null
            && VerificationCheck.touchesVerifiableCode(List.of(path))).toList();
    }

    private boolean requiresReconciliationForComplexity(int substantiveCodeCount, List<String> openSteps) {
        boolean hasUnnudgedOpenSteps = !openSteps.isEmpty() && planPrompts == 0;
        return substantiveCodeCount >= 2 || hasMultiRequirementGoal(goal) || hasUnnudgedOpenSteps;
    }

    private Nudge buildRequirementReconcileNudge(boolean missingDiff, List<String> openSteps,
        List<String> duplicateHints) {
        boolean hasOpenSteps = !openSteps.isEmpty();
        String goalText =
            goal == null || goal.isBlank() ? "（见持久任务上下文）" : capText(goal.strip(), RECONCILE_GOAL_MAX_CHARS);
        String dupSection = duplicateHints.isEmpty() ? ""
            : "\n\n[跨文件重复逻辑块提示]\n以下 ≥3 个修改文件新增了相同的 ≥8 行逻辑块，建议先抽取单一共享 helper/工具函数再逐处调用：\n" + bullets(duplicateHints);
        if (!missingDiff && !hasOpenSteps) {
            if (!duplicateHints.isEmpty() && (wideDiffInspectedOnCurrentCode || !hasExplicitMultiItemGoal(goal))) {
                String prompt = "[交付前跨文件重复逻辑收敛建议]" + dupSection
                    + "\n\n请评估并将上述重复逻辑抽取为单一公共 helper 后逐处接入，重跑对应验证后再交付；若各处确需独立演进而保留，请在最终回复中简述理由。";
                return new Nudge(prompt, "检测到 ≥3 个文件新增相同重复逻辑块，建议先抽公共 helper 再交付", requirementReconcilePrompts,
                    MAX_REQUIREMENT_RECONCILE_PROMPTS);
            }
            String prompt = "[交付前多诉求全量上下文核对]\n当前任务包含多条显式需求；默认的窄上下文 3 行 diff 与粗粒度计划很容易漏掉补丁块外紧邻的遗留分支、重复调用或同级控件。\n"
                + "\n原始用户目标：\n" + goalText + dupSection + "\n\n请执行以下一次性全量核对后再交付：\n"
                + "1. 重新逐条阅读原始用户目标中的每一条编号/独立子诉求，1-to-1 对照实现，确认没有遗漏或仅部分落地的条目；\n"
                + "2. 不要只依赖默认 3 行 diff：请使用 `git diff -U15` 或 `read_file` 查看每个被修改函数/模块周围的宽上下文，核查改动块之外是否存在未更新的遗留分支、重复调用或遗漏的同级控件；\n"
                + "3. 逐条核对精确行为语义（如隐藏与禁用的区别、成功/重试后的状态或 pending 重置、终态与非终态分支处理、边界/空值/重复输入）并确认测试已覆盖；\n"
                + "4. 若发现任何缺失或部分实现，请就地补齐并重新验证后再交付；若对照完整上下文确认全部条款均已准确实现，请直接简洁交付。";
            return new Nudge(prompt, "复杂多诉求任务在交付前执行一次性宽上下文逐条核对", requirementReconcilePrompts,
                MAX_REQUIREMENT_RECONCILE_PROMPTS);
        }
        StringBuilder missing = new StringBuilder();
        if (missingDiff) {
            missing.append("- 最后一次改码后尚未查看 git_diff\n");
        }
        if (hasOpenSteps) {
            missing.append("- 计划中仍有未完成步骤：\n").append(bullets(openSteps)).append('\n');
        }
        String prompt = "[交付前需求与 Diff 逐项核对]\n待补齐项：\n" + missing + "\n原始用户目标：\n" + goalText + dupSection
            + "\n\n请执行以下一次性核对后再交付：\n" + "1. 调用 `git_diff`（或 `run_command` 运行 `git diff -U15`）查看最新全部代码改动及周围宽上下文；\n"
            + "2. 对照原始目标逐条 1-to-1 核对每项需求、精确枚举/常量/字段名，以及是否遗漏紧邻旧分支、同级控件或破坏非终态/边界分支；\n"
            + "3. 如有遗漏、重复逻辑或偏差，就地补齐/抽取公共 helper 并重跑相关验证；确认全部覆盖后调用 `update_plan` 将已完成步骤标为 `completed` 再交付。";
        String reason = missingDiff && hasOpenSteps ? "最后一次改码后尚未查看 git_diff 且计划仍有未完成步骤，要求逐项核对"
            : missingDiff ? "最后一次改码后尚未查看 git_diff，要求对照原始目标逐项核对" : "计划仍有未完成步骤，要求对照 git_diff 与原始目标逐项核对";
        return new Nudge(prompt, reason, requirementReconcilePrompts, MAX_REQUIREMENT_RECONCILE_PROMPTS);
    }

    private record NumberedLine(int lineNumber, String normalized, String preview) {
    }

    private record DuplicateHit(String file, int startLine, String preview) {
    }

    /** 零 LLM 确定性查重：识别 ≥3 个修改文件中新增的 ≥8 行相同归一化逻辑块。 */
    static List<String> detectCrossFileDuplicateBlocks(Path workspace, List<String> codeFiles,
        Map<String, TextChange> qualityChanges) {
        if (codeFiles == null || codeFiles.size() < DUPLICATE_MIN_FILES) {
            return List.of();
        }
        Map<String, List<DuplicateHit>> buckets = new LinkedHashMap<>();
        for (String path : codeFiles) {
            List<NumberedLine> added = extractAddedSubstantiveLines(workspace, path, qualityChanges);
            if (added.size() < DUPLICATE_WINDOW_LINES) {
                continue;
            }
            Set<String> seenInFile = new HashSet<>();
            for (int i = 0; i + DUPLICATE_WINDOW_LINES <= added.size(); i++) {
                StringBuilder window = new StringBuilder();
                int chars = 0;
                for (int k = 0; k < DUPLICATE_WINDOW_LINES; k++) {
                    String norm = added.get(i + k).normalized();
                    window.append(norm).append('\n');
                    chars += norm.length();
                }
                if (chars < DUPLICATE_MIN_WINDOW_CHARS) {
                    continue;
                }
                String key = Sha256.hex(window.toString());
                if (seenInFile.add(key)) {
                    NumberedLine first = added.get(i);
                    buckets.computeIfAbsent(key, ignored -> new ArrayList<>())
                        .add(new DuplicateHit(path, first.lineNumber(), first.preview()));
                }
            }
        }
        List<String> findings = new ArrayList<>();
        Set<String> reportedFileSets = new HashSet<>();
        for (List<DuplicateHit> hits : buckets.values()) {
            if (hits.size() < DUPLICATE_MIN_FILES) {
                continue;
            }
            String fileSetKey = hits.stream().map(DuplicateHit::file).sorted().collect(Collectors.joining("|"));
            if (!reportedFileSets.add(fileSetKey)) {
                continue;
            }
            String locations = hits.stream().map(h -> h.file() + ":L" + h.startLine()).collect(Collectors.joining("、"));
            findings.add(locations + "（约 " + DUPLICATE_WINDOW_LINES + "+ 行相同逻辑，起始：` "
                + Texts.oneLine(hits.getFirst().preview(), 60) + " `）");
            if (findings.size() >= MAX_DUPLICATE_CLUSTERS) {
                break;
            }
        }
        return findings;
    }

    private static List<NumberedLine> extractAddedSubstantiveLines(Path workspace, String path,
        Map<String, TextChange> qualityChanges) {
        TextChange change = findTextChange(qualityChanges, path);
        String afterText = change != null ? change.after() : readWorkspaceFile(workspace, path);
        if (afterText == null || afterText.isBlank()) {
            return List.of();
        }
        String beforeText = change == null ? null : change.before();
        Set<String> priorLines = new HashSet<>();
        if (beforeText != null && !beforeText.isEmpty()) {
            for (String line : beforeText.split("\\R", -1)) {
                String norm = normalizeCodeLine(line);
                if (!norm.isEmpty()) {
                    priorLines.add(norm);
                }
            }
        }
        String[] afterLines = afterText.split("\\R", -1);
        List<NumberedLine> result = new ArrayList<>();
        for (int i = 0; i < afterLines.length; i++) {
            String raw = afterLines[i];
            String norm = normalizeCodeLine(raw);
            if (norm.isEmpty() || (!priorLines.isEmpty() && priorLines.contains(norm))) {
                continue;
            }
            result.add(new NumberedLine(i + 1, norm, raw.strip()));
        }
        return result;
    }

    private static TextChange findTextChange(Map<String, TextChange> qualityChanges, String path) {
        if (qualityChanges == null || qualityChanges.isEmpty() || path == null) {
            return null;
        }
        TextChange direct = qualityChanges.get(path);
        if (direct != null) {
            return direct;
        }
        String normalized = path.replace('\\', '/').strip();
        for (Map.Entry<String, TextChange> entry : qualityChanges.entrySet()) {
            if (entry.getKey() != null && normalized.equals(entry.getKey().replace('\\', '/').strip())) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static String readWorkspaceFile(Path workspace, String relPath) {
        if (workspace == null || relPath == null || relPath.isBlank()) {
            return null;
        }
        Path root = workspace.toAbsolutePath().normalize();
        Path target = root.resolve(relPath).normalize();
        if (!target.startsWith(root) || !Files.isRegularFile(target)) {
            return null;
        }
        try {
            if (Files.size(target) > 512 * 1024) {
                return null;
            }
            return Files.readString(target);
        } catch (IOException e) {
            LOGGER.debug("跨文件查重读取文件失败 {}: {}", relPath, e.getMessage());
            return null;
        }
    }

    private static String normalizeCodeLine(String line) {
        if (line == null) {
            return "";
        }
        String trimmed = line.strip();
        if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")
            || trimmed.startsWith("#") || trimmed.startsWith("import ") || trimmed.startsWith("package ")
            || trimmed.startsWith("from ")) {
            return "";
        }
        String collapsed = trimmed.replaceAll("\\s+", " ");
        if (collapsed.matches("[{}\\[\\]();,]+")) {
            return "";
        }
        return collapsed;
    }

    /**
     * 判断目标是否属于包含多条显式需求条款的复杂任务（而非单句或简短双文件改动）：
     * 含至少 2 个显式编号条款（1./2.、1、/2、、(1)/(2)、①/②、一、/二、），或至少 3 条无序列表项，
     * 或正文不少于 260 字符且存在多处分句断点（；/;/换行）。
     */
    static boolean hasExplicitMultiItemGoal(String goal) {
        if (goal == null || goal.isBlank()) {
            return false;
        }
        String text = goal.strip();
        var numbered = EXPLICIT_NUMBERED_CLAUSE.matcher(text);
        if (numbered.find() && numbered.find()) {
            return true;
        }
        if (countBulletLines(text) >= EXPLICIT_MULTI_ITEM_MIN_BULLETS) {
            return true;
        }
        return text.length() >= EXPLICIT_MULTI_ITEM_MIN_LENGTH
            && countClauseBreaks(text) >= EXPLICIT_MULTI_ITEM_MIN_BREAKS;
    }

    static boolean hasMultiRequirementGoal(String goal) {
        if (goal == null || goal.isBlank()) {
            return false;
        }
        if (hasExplicitMultiItemGoal(goal)) {
            return true;
        }
        String text = goal.strip();
        if (text.length() >= MULTI_REQ_GOAL_MIN_LENGTH || text.indexOf('；') >= 0
            || CLAUSE_SEMICOLON.matcher(text).find() || MULTI_CLAUSE_CONNECTOR.matcher(text).find()) {
            return true;
        }
        var numbered = NUMBERED_CLAUSE_MARKER.matcher(text);
        if (numbered.find() && numbered.find()) {
            return true;
        }
        return countBulletLines(text) >= 2;
    }

    private static int countBulletLines(String text) {
        int bulletLines = 0;
        for (String line : text.lines().toList()) {
            String trimmed = line.stripLeading();
            if (trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("• ")
                || trimmed.startsWith("· ")) {
                bulletLines++;
            }
        }
        return bulletLines;
    }

    private static int countClauseBreaks(String text) {
        int nonBlankLines = 0;
        int semicolons = 0;
        for (String line : text.lines().toList()) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            nonBlankLines++;
            int len = trimmed.length();
            for (int i = 0; i < len; i++) {
                char ch = trimmed.charAt(i);
                if (ch == '；' || (ch == ';' && (i + 1 >= len || Character.isWhitespace(trimmed.charAt(i + 1))))) {
                    semicolons++;
                }
            }
        }
        return Math.max(0, nonBlankLines - 1) + semicolons;
    }

    private static String capText(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "…（已截断）";
    }

    private static boolean isGitWorkspace(Path workspace) {
        if (workspace == null) {
            return true;
        }
        Path current = workspace.toAbsolutePath().normalize();
        while (current != null) {
            if (Files.exists(current.resolve(".git"))) {
                return true;
            }
            current = current.getParent();
        }
        return false;
    }

    static boolean looksLikeDeferredContinuation(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String trimmed = text.strip();
        if (isUserConfirmationPrompt(trimmed)) {
            return false;
        }
        if (PROMISE_TO_CONTINUE.matcher(trimmed).find()) {
            return true;
        }
        return UNSTARTED_STATUS.matcher(trimmed).find() && !EXPLICIT_STOP_OR_BLOCK.matcher(trimmed).find();
    }

    private static boolean looksLikeUnfinishedOrDeferred(String text) {
        return looksLikeDeferredContinuation(text) || looksLikeUnfinishedStatus(text);
    }

    static boolean looksLikeUnfinishedStatus(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String trimmed = text.strip();
        return !isUserConfirmationPrompt(trimmed) && UNFINISHED_DECLARATION.matcher(trimmed).find();
    }

    private static boolean isUserConfirmationPrompt(String text) {
        return text != null && !text.isBlank() && USER_CONFIRMATION_PROMPT.matcher(text.strip()).find();
    }

    private static boolean citesExternalEnvironmentBlocker(String text) {
        return text != null && !text.isBlank()
            && (EXTERNAL_ENV_BLOCKER_CLAIM.matcher(text).find() || RuntimeGuidance.isExternalBlockerText(text));
    }

    /**
     * 上下文接近上限无法再追加普通催办轮次时的硬门禁兜底评估：
     * 允许跳过计划补勾、自审、临时文件等非阻断软催办，但绝不放过篡改 lint 配置/抑制注释、显式 STOP lint、
     * 或当前版本尚未通过验证（含测试失败、E2E 失败或浏览器运行态报错）的代码改动。
     */
    synchronized Nudge evaluateUnderPressure(Set<String> changedFiles, List<String> checks, Path workspaceRoot,
        IndependentCodeReviewer codeReviewer) {
        Path workspace =
            workspaceRoot != null ? workspaceRoot : codeReviewer == null ? null : codeReviewer.workspaceRoot();
        if (!isReadOnlySession() && syntaxGuard.hasUnresolved(workspace)) {
            return new Nudge("当前代码仍存在未修复语法错误，已停止交付：\n" + syntaxGuard.formatSummary(),
                "上下文接近上限且仍存在未修复语法错误（" + String.join(", ", syntaxGuard.unresolvedPaths()) + "），已停止", MAX_SYNTAX_PROMPTS,
                MAX_SYNTAX_PROMPTS, HaltKind.VERIFICATION_FAILED);
        }
        if (!enabled.getAsBoolean()) {
            List<String> safeChecks = checks == null ? List.of() : checks;
            if (changedFiles != null && !changedFiles.isEmpty() && touchesCode(changedFiles) && !isReadOnlySession()
                && !isPureRoutineVcsRun() && hasCurrentVersionFailure(safeChecks)) {
                return new Nudge("当前版本的构建或测试验证仍处于失败状态。停止并如实报告已完成改动与验证失败原因。", "上下文接近上限且当前版本构建或测试仍失败，已停止",
                    MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, HaltKind.VERIFICATION_FAILED);
            }
            if (shouldBlockUnverifiedPostEdit(changedFiles, safeChecks, workspace)) {
                return new Nudge("最后一次源码修改后尚未运行任何验证命令。停止并如实报告已完成改动及未验证限制。", "上下文接近上限且最后一次源码修改后仍未验证，已停止",
                    MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, HaltKind.VERIFICATION_MISSING);
            }
            return null;
        }
        if (hasRuntimeOrE2eFailure()) {
            String detail = describeRuntimeOrE2eFailure();
            ConvergenceGuard.Verdict activeVerdict = activeConvergenceVerdict();
            String reason =
                activeVerdict.shouldHalt() ? activeVerdict.summary() : "上下文接近上限且当前版本 E2E 或浏览器运行态存在未修复报错，已停止";
            return new Nudge("当前版本的 E2E 或浏览器运行态存在未解决报错。停止并如实报告已完成项与以下失败详情：\n" + detail, reason, MAX_VERIFY_PROMPTS,
                MAX_VERIFY_PROMPTS, HaltKind.VERIFICATION_FAILED);
        }
        if (changedFiles == null || changedFiles.isEmpty()) {
            return null;
        }
        boolean pureVcsRun = isPureRoutineVcsRun();
        if (!pureVcsRun) {
            LintGate.LintAssessment lint = lintGate.assess(workspace, changedFiles, false);
            if (lint.kind() == LintGate.LintAssessment.Kind.BLOCKED) {
                if (lint.integrityViolation()) {
                    return new Nudge(lint.prompt(), lint.reason(), 1, 1, HaltKind.LINT_BLOCKED);
                }
                if (lintGate.stopsOnFailure()) {
                    return new Nudge(lint.prompt(), lint.reason(), 1, 1, HaltKind.LINT_STOP);
                }
            }
            if ((lint.kind() == LintGate.LintAssessment.Kind.FINDINGS
                || lint.kind() == LintGate.LintAssessment.Kind.FAILED) && lintGate.stopsOnFailure()) {
                return new Nudge(lint.prompt(), lint.reason(), 1, 1, HaltKind.LINT_STOP);
            }
        }
        if (touchesCode(changedFiles) && needsVerification(checks)) {
            if (hasCurrentVersionFailure(checks)) {
                return new Nudge("当前版本的构建或测试验证失败。停止并如实报告已完成项与验证失败原因。", "上下文接近上限且构建或测试验证仍失败，已停止", MAX_VERIFY_PROMPTS,
                    MAX_VERIFY_PROMPTS, HaltKind.VERIFICATION_FAILED);
            }
            if (!pureVcsRun) {
                return new Nudge("代码改动仍没有当前版本的通过验证。停止并如实报告已完成改动及验证阻碍。", "上下文接近上限且改动尚未验证，已停止", MAX_VERIFY_PROMPTS,
                    MAX_VERIFY_PROMPTS, HaltKind.VERIFICATION_MISSING);
            }
        }
        if (!pureVcsRun && touchesCode(changedFiles)) {
            String reactorGap = mavenReactorGap(workspace, changedFiles, checks);
            if (reactorGap != null) {
                return new Nudge(reactorGap, "上下文接近上限且多模块 Maven 验证未覆盖上游改动，已停止", MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS,
                    HaltKind.VERIFICATION_MISSING);
            }
        }
        return null;
    }

    private synchronized Nudge evaluate(GateContext ctx) {
        boolean readOnlyTask = isReadOnlySession();
        Nudge openPlan = checkOpenPlan(ctx, readOnlyTask);
        if (openPlan != null) {
            return openPlan;
        }
        // 只读任务没有改动，但「目标属纯调研、工具却只用了两三次」同样要核对覆盖范围
        boolean researching = !ctx.changed() && toolCalls >= 2 && (readOnlyTask || GoalIntent.isResearchOnly(goal));
        Nudge noAction = checkNoAction(ctx, readOnlyTask, researching);
        if (noAction != null) {
            return noAction;
        }
        if (!ctx.changed() && !researching && !hasRuntimeOrE2eFailure()) {
            return null;
        }
        boolean needsVerify = needsVerification(ctx.checks());
        return firstNudge(
            List.of(() -> checkScratchFiles(ctx), () -> checkLint(ctx), () -> checkVerification(ctx, needsVerify),
                () -> checkCargoWorkspaceCoverage(ctx.changedFiles(), ctx.checks(), ctx.workspace()),
                () -> checkTestAssertionWeakening(ctx.changedFiles(), ctx.workspace()),
                () -> checkEvidence(ctx, readOnlyTask, needsVerify), () -> checkIndependentReview(ctx, needsVerify),
                () -> checkRequirementDiffReconciliation(ctx.changedFiles(), ctx.openSteps(), ctx.workspace(),
                    ctx.review().qualityChanges()),
                () -> checkSelfReview(ctx)));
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

    private Nudge checkOpenPlan(GateContext ctx, boolean readOnlyTask) {
        if (readOnlyTask || ctx.review().independentReview() || ctx.openSteps().isEmpty() || planPrompts >= 2) {
            return null;
        }
        planPrompts++;
        return new Nudge("原始用户目标：" + (goal == null ? "见持久任务上下文" : goal) + "\n计划进度："
            + ctx.plan().stream().filter(PlanItem::done).count() + "/" + ctx.plan().size() + "\n仍未完成的计划：\n"
            + bullets(ctx.openSteps()) + "\n若上述步骤已实际完成且具备验证证据，请直接调用 update_plan 将对应项标记为 completed（同步计划状态，避免面板与实际进度脱节）；"
            + "若尚有可执行工作，请继续完成后再调用 update_plan 更新。不要删除或缩小要求来通过完成检查；"
            + "确实无法执行的步骤标 blocked 并写明原因，用户同意跳过的标 skipped；不要假装完成。", "计划仍有未完成项，继续执行并核对原始目标", planPrompts, 2);
    }

    private Nudge checkNoAction(GateContext ctx, boolean readOnlyTask, boolean researching) {
        // 实现类目标却一个文件都没改就想收尾，先温和提醒一次；若模型确认用户意在提问或无需改动而再次收尾，则尊重结论放行。
        // 具备独立目标核验（Goal 模式）时，是否满足目标条件交由 GoalExecutionPolicy 按 criteria 核验，不按动词启发式强制改仓库文件。
        if (readOnlyTask || externalBlockerObserved || ctx.review().independentReview() || ctx.changed() || researching
            || isPureRoutineVcsRun() || !GoalIntent.looksLikeAction(goal)) {
            return null;
        }
        if (actionPrompts < MAX_ACTION_PROMPTS) {
            actionPrompts++;
            String prompt =
                LoopPromptCatalog.render("completion/act", Map.of("goal", Texts.oneLine(goal, 500))).strip();
            return new Nudge(prompt, "实现类目标尚无任何改动，已要求直接动手", actionPrompts, MAX_ACTION_PROMPTS);
        }
        return null;
    }

    private Nudge checkScratchFiles(GateContext ctx) {
        if (!ctx.changed() || scratchPrompts >= MAX_SCRATCH_PROMPTS) {
            return null;
        }
        List<String> scratchFiles = remainingScratchFiles(ctx.changedFiles(), ctx.workspace());
        if (scratchFiles.isEmpty()) {
            return null;
        }
        scratchPrompts++;
        String prompt =
            "本轮改动中仍残留以下临时/备份文件：\n" + bullets(scratchFiles) + "\n若它们仅用于中途暂存或验证，请先删除清理并确认工作区干净后再交付；若确为任务要求的产物，请说明用途。";
        return new Nudge(prompt, "工作区残留本轮产生的临时文件，已要求清理", scratchPrompts, MAX_SCRATCH_PROMPTS);
    }

    private Nudge checkLint(GateContext ctx) {
        if (!ctx.changed() || isPureRoutineVcsRun()) {
            return null;
        }
        boolean verified = isCurrentVersionVerified(ctx.checks());
        boolean countStyleRound = !lintGate.retriesOnFailure() || verified;
        LintGate.LintAssessment lint = lintGate.assess(ctx.workspace(), ctx.changedFiles(), countStyleRound);
        LintGate.LintAssessment.Kind kind = lint.kind();
        if (kind == LintGate.LintAssessment.Kind.BLOCKED) {
            if (lint.integrityViolation()) {
                return new Nudge(lint.prompt(), lint.reason(), 1, 1, HaltKind.LINT_BLOCKED);
            }
            return lintGate.stopsOnFailure() ? new Nudge(lint.prompt(), lint.reason(), 1, 1, HaltKind.LINT_STOP) : null;
        }
        if (kind == LintGate.LintAssessment.Kind.FAILED) {
            // 本机缺少 lint 工具或命令异常不属于代码规范错误；仅显式 STOP 策略才停止，默认不硬阻断交付。
            return lintGate.stopsOnFailure() ? new Nudge(lint.prompt(), lint.reason(), 1, 1, HaltKind.LINT_STOP) : null;
        }
        if (kind != LintGate.LintAssessment.Kind.FINDINGS) {
            return null;
        }
        if (lintGate.stopsOnFailure()) {
            return new Nudge(lint.prompt(), lint.reason(), 1, 1, HaltKind.LINT_STOP);
        }
        if (!lintGate.retriesOnFailure()) {
            return null;
        }
        if (verified) {
            if (!lint.exhausted()) {
                return new Nudge(lint.prompt(), lint.reason(), 1, LintGate.SAME_FAILURE_LIMIT);
            }
            return null;
        }
        if (!touchesCode(ctx.changedFiles()) || verifyPrompts >= MAX_VERIFY_PROMPTS) {
            return new Nudge(lint.prompt() + "\n功能还没验证通过，不能放行。", "规范未过且功能未验证，不能放行", 1, 1, HaltKind.LINT_STOP);
        }
        return null;
    }

    private Nudge checkVerification(GateContext ctx, boolean needsVerify) {
        boolean runtimeOrE2eFailed = hasRuntimeOrE2eFailure();
        String reactorGap = !runtimeOrE2eFailed && !needsVerify && ctx.changed() && touchesCode(ctx.changedFiles())
            && !isPureRoutineVcsRun() ? mavenReactorGap(ctx.workspace(), ctx.changedFiles(), ctx.checks()) : null;
        if (!runtimeOrE2eFailed && reactorGap == null && (!ctx.changed() || !touchesCode(ctx.changedFiles())
            || !needsVerify || (isPureRoutineVcsRun() && !hasCurrentVersionFailure(ctx.checks())))) {
            return null;
        }
        if (reactorGap != null) {
            if (verifyPrompts < MAX_VERIFY_PROMPTS) {
                verifyPrompts++;
                return new Nudge(reactorGap, "多模块 Maven 验证未联动编译上游模块，已要求补跑 -am 验证", verifyPrompts, MAX_VERIFY_PROMPTS);
            }
            return new Nudge(reactorGap, "达到验证提醒上限，多模块 Maven 验证仍未覆盖上游模块，已停止", MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS,
                HaltKind.VERIFICATION_MISSING);
        }
        // 收敛守卫已判定停滞、震荡环、零改动空转或超限时立即硬停，绝不继续催办进入死循环。
        ConvergenceGuard.Verdict activeVerdict = activeConvergenceVerdict();
        if (hasCurrentVersionFailure(ctx.checks()) && activeVerdict.shouldHalt()) {
            String detail = describeChecksForVerify(ctx.checks());
            return new Nudge(activeVerdict.summary() + "\n停止并如实报告已完成项与以下未解决失败：\n" + detail, activeVerdict.summary(),
                Math.min(verifyPrompts + 1, MAX_VERIFY_PROMPTS), MAX_VERIFY_PROMPTS, HaltKind.VERIFICATION_FAILED);
        }
        // 续跑继承上一执行段的失败检查且本轮未修改代码：不再反复催促重跑，但绝不能将失败基线放行为已完成。
        if (!runtimeOrE2eFailed && !codeDirtySincePassingCheck && sameAsBaseline(ctx.checks())
            && hasCurrentVersionFailure(ctx.checks())) {
            return new Nudge("上一轮的构建或测试验证仍处于失败状态。停止并如实报告已完成改动与验证失败原因。", "构建或测试验证仍失败，已停止", MAX_VERIFY_PROMPTS,
                MAX_VERIFY_PROMPTS, HaltKind.VERIFICATION_FAILED);
        }
        if (verifyPrompts < MAX_VERIFY_PROMPTS) {
            verifyPrompts++;
            String checkDesc = describeChecksForVerify(ctx.checks());
            String changedDesc = ctx.changedFiles().isEmpty() ? "（无仓库文件变更记录）" : bullets(ctx.changedFiles());
            String prompt = LoopPromptCatalog
                .render("completion/verify", Map.of("changedFiles", changedDesc, "checks", checkDesc)).strip();
            String relatedTestsHint =
                VerifyCoordinator.formatIncrementalTestHint(verifyCoordinator.suggestIncrementalTests(ctx.workspace(),
                    ctx.changedFiles(), VerifyCoordinator.DEFAULT_MAX_SUGGESTED_TESTS));
            if (!relatedTestsHint.isEmpty()) {
                prompt = prompt + "\n\n" + relatedTestsHint;
            }
            String reason = runtimeOrE2eFailed ? describeRuntimeOrE2eNudgeReason()
                : hasCurrentVersionFailure(ctx.checks()) ? "构建或测试验证失败，已要求修复并重跑"
                    : codeDirtySincePassingCheck && hasPassingCheck(ctx.checks()) ? "最近一次代码整理后尚未重新验证，已要求重跑测试"
                        : "改动未验证，已要求先跑构建或测试";
            return new Nudge(prompt, reason, verifyPrompts, MAX_VERIFY_PROMPTS);
        }
        if (runtimeOrE2eFailed) {
            return new Nudge("当前版本的 E2E 或浏览器运行态仍存在未修复报错。停止并如实报告已完成项与以下失败详情：\n" + describeRuntimeOrE2eFailure(),
                "达到验证提醒上限，E2E 或浏览器运行态仍存在报错，已停止", MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, HaltKind.VERIFICATION_FAILED);
        }
        if (hasCurrentVersionFailure(ctx.checks())) {
            return new Nudge("当前版本的构建或测试验证失败。停止并如实报告已完成项与验证失败原因。", "达到验证提醒上限，构建或测试验证仍失败，已停止", MAX_VERIFY_PROMPTS,
                MAX_VERIFY_PROMPTS, HaltKind.VERIFICATION_FAILED);
        }
        return new Nudge("代码改动仍没有当前版本的通过验证。停止并如实报告已完成改动及验证阻碍。", "达到验证提醒上限仍未验证，已停止", MAX_VERIFY_PROMPTS,
            MAX_VERIFY_PROMPTS, HaltKind.VERIFICATION_MISSING);
    }

    private String mavenReactorGap(Path workspace, Set<String> changedFiles, List<String> fallbackChecks) {
        if (workspace == null || changedFiles == null || changedFiles.isEmpty()) {
            return null;
        }
        List<String> source = !currentChecks.isEmpty() ? List.copyOf(currentChecks.values())
            : fallbackChecks == null ? List.of() : fallbackChecks;
        List<String> passing = source.stream()
            .filter(line -> VerificationCheck.passingKind(line) != VerificationCheck.Kind.OTHER).toList();
        return MavenReactorCoverage.staleUpstreamGap(workspace, changedFiles, passing);
    }

    private String describeChecksForVerify(List<String> checks) {
        String base = checks.isEmpty() ? "（本轮没有跑过构建或测试）" : bullets(checks);
        if (codeDirtySincePassingCheck && hasPassingCheck(checks)) {
            base += "\n（注意：上述验证早于最近一次代码修改，请对最新代码重跑验证）";
        }
        if (failingCheckSinceLastCodeChange && !lastFailureDigest.isBlank()) {
            base += "\n\n" + lastFailureDigest;
            int sameStreak = convergenceGuard.sameSignatureStreak();
            if (sameStreak >= 2) {
                base += "\n（停滞预警：同一错误签名已连续出现 " + sameStreak + " 次，请勿重复相同补丁，先重读根因并更换修复方案。）";
            }
        }
        if (hasRuntimeOrE2eFailure()) {
            base += "\n\n" + describeRuntimeOrE2eFailure();
        }
        return base;
    }

    private String describeRuntimeOrE2eNudgeReason() {
        if (hasBrowserRuntimeFailure() && hasE2eFailure()) {
            return "当前版本 E2E 验收失败且浏览器运行态存在报错，已要求修复并重验";
        }
        if (hasBrowserRuntimeFailure()) {
            return "当前版本浏览器运行态存在报错（控制台/页面异常/失败请求或布局未通过），已要求修复并重验";
        }
        return "当前版本 E2E 验收失败，已要求修复并重跑";
    }

    private String describeRuntimeOrE2eFailure() {
        StringBuilder out = new StringBuilder();
        if (hasBrowserRuntimeFailure()) {
            out.append("[浏览器运行态硬门禁拦截] 当前代码版本存在未解决的浏览器运行态问题：").append("consoleErrors=").append(browserConsoleErrors)
                .append(", pageErrors=").append(browserPageErrors).append(", failedRequests=")
                .append(browserFailedRequests).append(", layoutPassed=").append(browserLayoutPassed);
        }
        if (hasE2eFailure()) {
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append("[E2E 验收硬门禁拦截] ");
            out.append(
                e2eFailureDigest.isBlank() ? "当前代码版本 E2E 验收未通过（签名：" + e2eFailureSignature + "）" : e2eFailureDigest);
        }
        return out.toString();
    }

    private Nudge checkEvidence(GateContext ctx, boolean readOnlyTask, boolean needsVerify) {
        if (readOnlyTask || isPureRoutineVcsRun() || evidencePrompts >= MAX_EVIDENCE_PROMPTS) {
            return null;
        }
        String evidenceIssue = evidenceGate.evaluate(ctx.workspace(), ctx.changedFiles(), ctx.review().qualityChanges(),
            !needsVerify, ctx.review().candidateAnswer());
        if (evidenceIssue == null || evidenceIssue.isBlank()) {
            return null;
        }
        evidencePrompts++;
        return new Nudge(evidenceIssue, "重构/性能/边界硬证据不足，已要求补齐可核验证据", evidencePrompts, MAX_EVIDENCE_PROMPTS);
    }

    private Nudge checkIndependentReview(GateContext ctx, boolean needsVerify) {
        ReviewScope review = ctx.review();
        if (review.independentReview() || !ctx.changed() || review.codeReviewer() == null || independentCodeReviewed
            || isPureRoutineVcsRun()) {
            return null;
        }
        independentCodeReviewed = true;
        IndependentCodeReviewer.ReviewOutcome outcome =
            review.codeReviewer().reviewDetailed(goal, review.qualityChanges());
        if (outcome.verdict() == IndependentCodeReviewer.Verdict.REFACTOR_REQUIRED && outcome.guidance() != null
            && !outcome.guidance().isBlank()) {
            reviewPrompts = MAX_REVIEW_PROMPTS;
            requirementReconcilePrompts = MAX_REQUIREMENT_RECONCILE_PROMPTS;
            return new Nudge(outcome.guidance(), "独立代码精简审查发现可安全收敛的重复逻辑或魔法值", 1, 1);
        }
        if (outcome.verdict() == IndependentCodeReviewer.Verdict.FAILED) {
            LOGGER.warn("Independent code review failed ({}); falling back to self-review", outcome.errorDetail());
            return null;
        }
        // 仅当独立审查真实返回 PASSED 且测试已通过、计划无剩余步骤时，才免去冗余自审；审查失败绝不跳过自审。
        if (outcome.verdict() == IndependentCodeReviewer.Verdict.PASSED && !needsVerify && ctx.openSteps().isEmpty()) {
            reviewPrompts = MAX_REVIEW_PROMPTS;
            requirementReconcilePrompts = MAX_REQUIREMENT_RECONCILE_PROMPTS;
        }
        return null;
    }

    private Nudge checkSelfReview(GateContext ctx) {
        if (!selfReviewEnabled || ctx.review().independentReview() || reviewPrompts >= MAX_REVIEW_PROMPTS
            || isPureRoutineVcsRun()) {
            return null;
        }
        reviewPrompts++;
        String goalText = goal == null ? "（续跑，无原始输入）" : Texts.oneLine(goal, 500);
        String prompt;
        if (ctx.changed()) {
            int done = (int)ctx.plan().stream().filter(PlanItem::done).count();
            prompt = LoopPromptCatalog.render("completion/review",
                Map.of("goal", goalText, "toolCalls", String.valueOf(toolCalls), "changedFiles",
                    bullets(ctx.changedFiles()), "planProgress",
                    ctx.plan().isEmpty() ? "（本轮没有维护计划）" : done + "/" + ctx.plan().size() + " 已完成", "openSteps",
                    ctx.openSteps().isEmpty() ? "（无）" : bullets(ctx.openSteps()), "checks",
                    ctx.checks().isEmpty() ? "（未执行验证）" : bullets(ctx.checks()), "constraints", ""));
        } else {
            prompt = LoopPromptCatalog.render("completion/review-readonly", Map.of("goal", goalText, "toolCalls",
                String.valueOf(toolCalls), "inspected", inspected.isEmpty() ? "（未记录具体路径）" : bullets(inspected)));
        }
        return new Nudge(prompt.strip(), "收尾前自审：核对目标与结论是否真的覆盖完整", reviewPrompts, MAX_REVIEW_PROMPTS);
    }

    private static String bullets(Collection<String> values) {
        return values.stream().map(value -> "- " + value).collect(Collectors.joining("\n"));
    }

    /** 改动里是否包含代码文件；纯文档、元信息、非代码资源与临时暂存文件不强制跑构建。 */
    private static boolean touchesCode(Collection<String> changedFiles) {
        return VerificationCheck.touchesVerifiableCode(changedFiles);
    }

    private List<String> remainingScratchFiles(Set<String> changedFiles, Path workspace) {
        String lowerGoal = goal == null ? "" : goal.toLowerCase(Locale.ROOT);
        Path root = workspace == null ? null : workspace.toAbsolutePath().normalize();
        return changedFiles.stream().filter(path -> {
            String token = scratchToken(path);
            if (token == null || (!lowerGoal.isEmpty() && lowerGoal.contains(token))) {
                return false;
            }
            if (root == null) {
                return true;
            }
            Path resolved = root.resolve(path).normalize();
            return resolved.startsWith(root) && Files.exists(resolved);
        }).sorted().toList();
    }

    static String scratchToken(String rawPath) {
        return VerificationCheck.scratchToken(rawPath);
    }

    void baseline(List<String> checks) {
        baselineChecks = Set.copyOf(checks == null ? List.of() : checks);
        if (!observedAnyOutcome && hasFailingCheck(baselineChecks)) {
            failingCheckSinceLastCodeChange = true;
        }
    }

    private boolean sameAsBaseline(List<String> checks) {
        return !baselineChecks.isEmpty() && baselineChecks.equals(Set.copyOf(checks));
    }

    private boolean isCurrentVersionVerified(List<String> checks) {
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

    ConvergenceGuard.Verdict lastConvergenceVerdict() {
        return activeConvergenceVerdict();
    }

    private ConvergenceGuard.Verdict activeConvergenceVerdict() {
        if (lastE2eConvergenceVerdict.shouldHalt()) {
            return lastE2eConvergenceVerdict;
        }
        if (lastConvergenceVerdict.shouldHalt()) {
            return lastConvergenceVerdict;
        }
        return hasRuntimeOrE2eFailure() ? lastE2eConvergenceVerdict : lastConvergenceVerdict;
    }

    /** 当前代码版本在最后一次源码改动后是否已真实跑通至少一条测试命令，且无未恢复的失败检查。 */
    boolean hasPassingTestForCurrentVersion(List<String> checks) {
        return checks != null && currentPassingTests().stream().anyMatch(checks::contains);
    }

    List<String> currentPassingTests() {
        if (codeDirtySincePassingCheck || failingCheckSinceLastCodeChange || hasRuntimeOrE2eFailure()) {
            return List.of();
        }
        return List.copyOf(currentTests.values());
    }

    List<String> currentChecks() {
        return List.copyOf(currentChecks.values());
    }

    /** 独立验证已确认当前目录无工程测试框架并允许收尾（仍受任何真实失败检查约束）。 */
    void markAssessedWithoutTestSuite() {
        if (!failingCheckSinceLastCodeChange && !hasRuntimeOrE2eFailure()) {
            assessedWithoutTestSuite = true;
        }
    }

    private boolean needsVerification(List<String> checks) {
        return !isCurrentVersionVerified(checks) && !(assessedWithoutTestSuite && !hasCurrentVersionFailure(checks));
    }

    private static boolean hasPassingCheck(List<String> checks) {
        return checks.stream().map(VerificationCheck::passingKind).anyMatch(VerificationCheck.Kind::qualifies);
    }

    private boolean hasCurrentVersionFailure(List<String> checks) {
        return hasRuntimeOrE2eFailure() || (observedAnyOutcome ? failingCheckSinceLastCodeChange
            : (failingCheckSinceLastCodeChange || hasFailingCheck(checks)));
    }

    private static boolean hasFailingCheck(Collection<String> checks) {
        return checks.stream().anyMatch(VerificationCheck::isFailing);
    }
}
