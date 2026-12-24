package com.pilot.core.loop;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.pilot.core.lint.LintGate;
import com.pilot.core.verify.VerifyCoordinator;

/**
 * 收尾门验证与硬门禁规则：负责语法错误拦截、规范门禁、构建/测试/运行态验证催办以及高压上下文下的硬停兜底。
 */
class CompletionGateVerificationRules {

    private static final int MAX_VERIFY_PROMPTS = 2; // 构建/测试失败或漏验最多催 2 次，之后硬停
    private static final int MAX_SYNTAX_PROMPTS = 2; // 未修语法错最多催 2 次，之后硬停
    private static final int MAX_FIRST_UNVERIFIED_PROMPTS = 1; // 默认模式首次改码未测最多温和提醒 1 次

    private final CompletionGateState state; // 收尾门运行态账本
    private final LintGate lintGate; // 静态规范检查门禁
    private final VerifyCoordinator verifyCoordinator = VerifyCoordinator.createDefault(); // 增量测试推荐器
    private int verifyPrompts; // 已发出的验证催办次数
    private int syntaxPrompts; // 已发出的语法修复催办次数
    private int firstUnverifiedPrompts; // 已发出的首次未测轻量提醒次数

    // 绑定状态账本与规范门禁（未传 lintGate 时按禁用兜底）
    CompletionGateVerificationRules(CompletionGateState state, LintGate lintGate) {
        this.state = state;
        this.lintGate = lintGate == null ? LintGate.disabled() : lintGate;
    }

    /** 拦截仍存在未消除语法诊断错误的文件交付（默认与严格模式均生效，有界重试上限 2 次） */
    CompletionGate.Nudge checkSyntaxErrors(Path workspace) {
        // 先按磁盘最新状态复检，没语法错或只读会话直接放行
        DeliverySyntaxGuard syntaxGuard = state.getSyntaxGuard();
        if (state.isReadOnlySession() || !syntaxGuard.hasUnresolved(workspace)) {
            return null;
        }

        // 已经催满 2 次还没修好就直接硬停，防止无限空转
        String detail = syntaxGuard.formatSummary();
        if (syntaxPrompts >= MAX_SYNTAX_PROMPTS) {
            return new CompletionGate.Nudge("以下已改动文件仍存在未修复语法错误，已停止交付：\n" + detail,
                "达到语法修复提醒上限，仍存在未修复语法错误（" + String.join(", ", syntaxGuard.unresolvedPaths()) + "），已停止",
                MAX_SYNTAX_PROMPTS, MAX_SYNTAX_PROMPTS, CompletionGate.HaltKind.VERIFICATION_FAILED);
        }

        // 否则把具体报错喂回给模型，要求先修语法再补跑验证
        syntaxPrompts++;
        String prompt = "[交付门禁：存在未修复语法错误]\n以下已改动文件仍存在语法诊断错误，禁止直接交付：\n" + detail + "\n\n请立即：\n1. 先修复上述全部语法/缩进错误；\n"
            + "2. 运行与改动最相关的验证命令（构建、测试或语法检查）确认最新代码可通过；\n"
            + "3. 核对 `git diff` 并逐条对照用户需求，确认每项行为改动均已真实落地且补齐对应回归断言（不要仅依赖基线旧测试）。";
        return new CompletionGate.Nudge(prompt, "存在未修复语法诊断错误，已要求先修复并验证", syntaxPrompts, MAX_SYNTAX_PROMPTS);
    }

    /** 默认模式下的验证底线：红灯失败拦截、二次改码未复测拦截、首次完全未验轻量提醒 */
    CompletionGate.Nudge checkUnverifiedPostEditDelivery(Set<String> changedFiles, List<String> checks,
        Path workspace) {
        // 1. 当前代码版本已经是红灯（单测/构建/运行态失败）：优先级最高，绝不带红交付
        List<String> safeChecks = checks == null ? List.of() : checks;
        boolean hasSubstantiveCode =
            changedFiles != null && !changedFiles.isEmpty() && CompletionGateWorkspaceScanner.touchesCode(changedFiles);
        if (hasSubstantiveCode && !state.isReadOnlySession() && !state.isPureRoutineVcsRun()
            && state.hasCurrentVersionFailure(safeChecks)) {
            return blockDefaultModeRedFailure(changedFiles, safeChecks, workspace);
        }

        // 2. 之前测绿过但后来又改了源码却没复测：最多催 2 次，超过硬停防旧绿灯蒙混过关
        if (shouldBlockUnverifiedPostEdit(changedFiles, safeChecks, workspace)) {
            if (verifyPrompts < MAX_VERIFY_PROMPTS) {
                verifyPrompts++;
                return buildVerifyNudge(changedFiles, safeChecks, workspace, "最后一次源码修改后尚未重新验证，已要求运行验证并核对改动",
                    verifyPrompts, MAX_VERIFY_PROMPTS);
            }
            return new CompletionGate.Nudge("最后一次源码修改后仍未运行任何验证命令。停止并如实报告已完成改动及未验证限制。", "达到验证提醒上限，最后一次源码修改后仍未运行验证，已停止",
                MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_MISSING);
        }

        // 3. 首次改源码且完全没测过，项目又明显有测试入口时温和提醒 1 次（不硬停）
        if (shouldRemindFirstUnverifiedEdit(changedFiles, safeChecks, workspace)) {
            firstUnverifiedPrompts++;
            return buildVerifyNudge(changedFiles, safeChecks, workspace, "首次代码改动尚未运行可用测试，给出一次轻量验证提醒",
                firstUnverifiedPrompts, MAX_FIRST_UNVERIFIED_PROMPTS);
        }
        return null;
    }

    /** 执行规范门禁评估：区分阻断违规、工具缺失、待修复发现，并与功能验证进度协同避免来回打架 */
    CompletionGate.Nudge checkLint(CompletionGate.GateContext ctx) {
        if (!ctx.changed() || state.isPureRoutineVcsRun()) {
            return null;
        }
        // 功能还没验证过时暂不扣规范重试轮次，防止模型还没修完功能就被 lint 提前耗光额度
        boolean verified = state.isCurrentVersionVerified(ctx.getChecks());
        boolean countStyleRound = !lintGate.retriesOnFailure() || verified;
        LintGate.LintAssessment lint = lintGate.assess(ctx.getWorkspace(), ctx.getChangedFiles(), countStyleRound);
        LintGate.LintAssessment.Kind kind = lint.kind();
        if (kind == LintGate.LintAssessment.Kind.BLOCKED) {
            if (lint.integrityViolation()) {
                return new CompletionGate.Nudge(lint.prompt(), lint.reason(), 1, 1,
                    CompletionGate.HaltKind.LINT_BLOCKED);
            }
            return lintGate.stopsOnFailure()
                ? new CompletionGate.Nudge(lint.prompt(), lint.reason(), 1, 1, CompletionGate.HaltKind.LINT_STOP)
                : null;
        }
        if (kind == LintGate.LintAssessment.Kind.FAILED) {
            // 本机缺少 lint 工具或命令异常不属于代码规范错误；仅显式 STOP 策略才停止
            return lintGate.stopsOnFailure()
                ? new CompletionGate.Nudge(lint.prompt(), lint.reason(), 1, 1, CompletionGate.HaltKind.LINT_STOP)
                : null;
        }
        if (kind != LintGate.LintAssessment.Kind.FINDINGS) {
            return null;
        }
        if (lintGate.stopsOnFailure()) {
            return new CompletionGate.Nudge(lint.prompt(), lint.reason(), 1, 1, CompletionGate.HaltKind.LINT_STOP);
        }
        if (!lintGate.retriesOnFailure()) {
            return null;
        }
        if (verified) {
            return !lint.exhausted()
                ? new CompletionGate.Nudge(lint.prompt(), lint.reason(), 1, LintGate.SAME_FAILURE_LIMIT) : null;
        }
        if (!CompletionGateWorkspaceScanner.touchesCode(ctx.getChangedFiles()) || verifyPrompts >= MAX_VERIFY_PROMPTS) {
            return new CompletionGate.Nudge(lint.prompt() + "\n功能还没验证通过，不能放行。", "规范未过且功能未验证，不能放行", 1, 1,
                CompletionGate.HaltKind.LINT_STOP);
        }
        return null;
    }

    /** 严格模式验证门禁：先后核对 Maven 跨模块覆盖、收敛守卫硬停、基线红灯与常规催办上限 */
    CompletionGate.Nudge checkVerification(CompletionGate.GateContext ctx, boolean needsVerify) {
        // 1. 先判断是否命中任意验证缺口（运行态/E2E 报错、Maven 上游未联动、或源码未验证）
        boolean runtimeOrE2eFailed = state.hasRuntimeOrE2eFailure();
        boolean touchesCode = ctx.changed() && CompletionGateWorkspaceScanner.touchesCode(ctx.getChangedFiles());
        String reactorGap = !runtimeOrE2eFailed && !needsVerify && touchesCode && !state.isPureRoutineVcsRun()
            ? state.mavenReactorGap(ctx.getWorkspace(), ctx.getChangedFiles(), ctx.getChecks()) : null;
        if (!runtimeOrE2eFailed && reactorGap == null && (!touchesCode || !needsVerify
            || (state.isPureRoutineVcsRun() && !state.hasCurrentVersionFailure(ctx.getChecks())))) {
            return null;
        }

        // 2. Maven 多模块漏编上游时优先催补 -am，达到上限直接硬停
        if (reactorGap != null) {
            if (verifyPrompts < MAX_VERIFY_PROMPTS) {
                verifyPrompts++;
                return new CompletionGate.Nudge(reactorGap, "多模块 Maven 验证未联动编译上游模块，已要求补跑 -am 验证", verifyPrompts,
                    MAX_VERIFY_PROMPTS);
            }
            return new CompletionGate.Nudge(reactorGap, "达到验证提醒上限，多模块 Maven 验证仍未覆盖上游模块，已停止", MAX_VERIFY_PROMPTS,
                MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_MISSING);
        }

        // 3. 收敛守卫已判定停滞、震荡环、零改动空转或超限时立即硬停，绝不继续催办进入死循环
        ConvergenceGuard.Verdict activeVerdict = state.activeConvergenceVerdict();
        if (state.hasCurrentVersionFailure(ctx.getChecks()) && activeVerdict.shouldHalt()) {
            String detail = describeChecksForVerify(ctx.getChecks());
            return new CompletionGate.Nudge(activeVerdict.summary() + "\n停止并如实报告已完成项与以下未解决失败：\n" + detail,
                activeVerdict.summary(), Math.min(verifyPrompts + 1, MAX_VERIFY_PROMPTS), MAX_VERIFY_PROMPTS,
                CompletionGate.HaltKind.VERIFICATION_FAILED);
        }
        // 续跑继承上一执行段的失败检查且本轮未修改代码：不再反复催促重跑，但绝不放行为已完成
        if (!runtimeOrE2eFailed && !state.isCodeDirtySincePassingCheck() && state.sameAsBaseline(ctx.getChecks())
            && state.hasCurrentVersionFailure(ctx.getChecks())) {
            return new CompletionGate.Nudge("上一轮的构建或测试验证仍处于失败状态。停止并如实报告已完成改动与验证失败原因。", "构建或测试验证仍失败，已停止",
                MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_FAILED);
        }

        // 4. 还在催办额度内时发带增量测试建议的验证催办；额度用尽则按失败类型硬停
        if (verifyPrompts < MAX_VERIFY_PROMPTS) {
            verifyPrompts++;
            String checkDesc = describeChecksForVerify(ctx.getChecks());
            String changedDesc = ctx.getChangedFiles().isEmpty() ? "（无仓库文件变更记录）"
                : CompletionGateTextRules.bullets(ctx.getChangedFiles());
            String prompt = renderVerifyPrompt(changedDesc, checkDesc, ctx.getWorkspace(), ctx.getChangedFiles());
            String reason = runtimeOrE2eFailed ? describeRuntimeOrE2eNudgeReason()
                : state.hasCurrentVersionFailure(ctx.getChecks()) ? "构建或测试验证失败，已要求修复并重跑"
                    : state.isCodeDirtySincePassingCheck() && CompletionGateState.hasPassingCheck(ctx.getChecks())
                        ? "最近一次代码整理后尚未重新验证，已要求重跑测试" : "改动未验证，已要求先跑构建或测试";
            return new CompletionGate.Nudge(prompt, reason, verifyPrompts, MAX_VERIFY_PROMPTS);
        }
        if (runtimeOrE2eFailed) {
            return new CompletionGate.Nudge(
                "当前版本的 E2E 或浏览器运行态仍存在未修复报错。停止并如实报告已完成项与以下失败详情：\n" + describeRuntimeOrE2eFailure(),
                "达到验证提醒上限，E2E 或浏览器运行态仍存在报错，已停止", MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS,
                CompletionGate.HaltKind.VERIFICATION_FAILED);
        }
        if (state.hasCurrentVersionFailure(ctx.getChecks())) {
            return new CompletionGate.Nudge("当前版本的构建或测试验证失败。停止并如实报告已完成项与验证失败原因。", "达到验证提醒上限，构建或测试验证仍失败，已停止",
                MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_FAILED);
        }
        return new CompletionGate.Nudge("代码改动仍没有当前版本的通过验证。停止并如实报告已完成改动及验证阻碍。", "达到验证提醒上限仍未验证，已停止", MAX_VERIFY_PROMPTS,
            MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_MISSING);
    }

    /** 上下文接近上限无法再追加普通催办轮次时的硬门禁兜底评估 */
    CompletionGate.Nudge evaluateUnderPressure(boolean strictEnabled, Set<String> changedFiles, List<String> checks,
        Path workspace) {
        // 1. 语法错误底线：上下文满了也不能把带语法错的代码糊弄交付，直接硬停
        DeliverySyntaxGuard syntaxGuard = state.getSyntaxGuard();
        if (!state.isReadOnlySession() && syntaxGuard.hasUnresolved(workspace)) {
            return new CompletionGate.Nudge("当前代码仍存在未修复语法错误，已停止交付：\n" + syntaxGuard.formatSummary(),
                "上下文接近上限且仍存在未修复语法错误（" + String.join(", ", syntaxGuard.unresolvedPaths()) + "），已停止",
                MAX_SYNTAX_PROMPTS, MAX_SYNTAX_PROMPTS, CompletionGate.HaltKind.VERIFICATION_FAILED);
        }

        // 2. 非严格模式高压兜底：只硬停明确的红灯失败和“二次改码未复测”
        if (!strictEnabled) {
            List<String> safeChecks = checks == null ? List.of() : checks;
            if (changedFiles != null && !changedFiles.isEmpty()
                && CompletionGateWorkspaceScanner.touchesCode(changedFiles) && !state.isReadOnlySession()
                && !state.isPureRoutineVcsRun() && state.hasCurrentVersionFailure(safeChecks)) {
                return new CompletionGate.Nudge("当前版本的构建或测试验证仍处于失败状态。停止并如实报告已完成改动与验证失败原因。", "上下文接近上限且当前版本构建或测试仍失败，已停止",
                    MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_FAILED);
            }
            if (shouldBlockUnverifiedPostEdit(changedFiles, safeChecks, workspace)) {
                return new CompletionGate.Nudge("最后一次源码修改后尚未运行任何验证命令。停止并如实报告已完成改动及未验证限制。", "上下文接近上限且最后一次源码修改后仍未验证，已停止",
                    MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_MISSING);
            }
            return null;
        }

        // 3. 严格模式高压兜底：依次硬停运行态/E2E 失败、STOP 级别 Lint 阻断、未验证改动以及 Maven 跨模块漏测
        if (state.hasRuntimeOrE2eFailure()) {
            String detail = describeRuntimeOrE2eFailure();
            ConvergenceGuard.Verdict activeVerdict = state.activeConvergenceVerdict();
            String reason =
                activeVerdict.shouldHalt() ? activeVerdict.summary() : "上下文接近上限且当前版本 E2E 或浏览器运行态存在未修复报错，已停止";
            return new CompletionGate.Nudge("当前版本的 E2E 或浏览器运行态存在未解决报错。停止并如实报告已完成项与以下失败详情：\n" + detail, reason,
                MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_FAILED);
        }
        if (changedFiles == null || changedFiles.isEmpty()) {
            return null;
        }
        boolean pureVcsRun = state.isPureRoutineVcsRun();
        CompletionGate.Nudge lintHalt = pureVcsRun ? null : assessLintUnderPressure(workspace, changedFiles);
        if (lintHalt != null) return lintHalt;
        if (!CompletionGateWorkspaceScanner.touchesCode(changedFiles)) return null;
        if (state.needsVerification(checks)) return haltUnverifiedUnderPressure(checks, pureVcsRun);
        if (pureVcsRun) return null;
        String reactorGap = state.mavenReactorGap(workspace, changedFiles, checks);
        return reactorGap == null ? null
            : new CompletionGate.Nudge(reactorGap, "上下文接近上限且多模块 Maven 验证未覆盖上游改动，已停止", MAX_VERIFY_PROMPTS,
                MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_MISSING);
    }

    /** 高压模式下区分“验证失败”和“压根未验证”，生成对应硬停决定 */
    private CompletionGate.Nudge haltUnverifiedUnderPressure(List<String> checks, boolean pureVcsRun) {
        if (state.hasCurrentVersionFailure(checks)) {
            return new CompletionGate.Nudge("当前版本的构建或测试验证失败。停止并如实报告已完成项与验证失败原因。", "上下文接近上限且构建或测试验证仍失败，已停止",
                MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_FAILED);
        }
        if (pureVcsRun) return null;
        return new CompletionGate.Nudge("代码改动仍没有当前版本的通过验证。停止并如实报告已完成改动及验证阻碍。", "上下文接近上限且改动尚未验证，已停止",
            MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_MISSING);
    }

    /** 高压模式下只拦完整性阻断和显式 STOP 策略的 Lint 问题，不再触发重试轮次 */
    private CompletionGate.Nudge assessLintUnderPressure(Path workspace, Set<String> changedFiles) {
        LintGate.LintAssessment lint = lintGate.assess(workspace, changedFiles, false);
        if (lint.kind() == LintGate.LintAssessment.Kind.BLOCKED && lint.integrityViolation()) {
            return new CompletionGate.Nudge(lint.prompt(), lint.reason(), 1, 1, CompletionGate.HaltKind.LINT_BLOCKED);
        }
        boolean stoppable = lint.kind() == LintGate.LintAssessment.Kind.BLOCKED
            || lint.kind() == LintGate.LintAssessment.Kind.FINDINGS
            || lint.kind() == LintGate.LintAssessment.Kind.FAILED;
        if (!stoppable || !lintGate.stopsOnFailure()) return null;
        return new CompletionGate.Nudge(lint.prompt(), lint.reason(), 1, 1, CompletionGate.HaltKind.LINT_STOP);
    }

    /** 默认模式遇到红灯失败时的处理：守卫熔断或继承旧基线红灯立即硬停，否则最多催修 2 次 */
    private CompletionGate.Nudge blockDefaultModeRedFailure(Set<String> changedFiles, List<String> safeChecks,
        Path workspace) {
        // 1. 收敛守卫已经亮红灯，说明在原地打转，直接硬停止损
        ConvergenceGuard.Verdict activeVerdict = state.activeConvergenceVerdict();
        if (activeVerdict.shouldHalt()) {
            String detail = describeChecksForVerify(safeChecks);
            return new CompletionGate.Nudge(activeVerdict.summary() + "\n停止并如实报告已完成项与以下未解决失败：\n" + detail,
                activeVerdict.summary(), Math.min(verifyPrompts + 1, MAX_VERIFY_PROMPTS), MAX_VERIFY_PROMPTS,
                CompletionGate.HaltKind.VERIFICATION_FAILED);
        }

        // 2. 续跑继承了旧红灯且没改码时不再白费轮次，直接硬停报告失败
        if (!state.hasRuntimeOrE2eFailure() && !state.isCodeDirtySincePassingCheck()
            && state.sameAsBaseline(safeChecks)) {
            return new CompletionGate.Nudge("上一轮的构建或测试验证仍处于失败状态。停止并如实报告已完成改动与验证失败原因。", "构建或测试验证仍失败，已停止",
                MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_FAILED);
        }

        // 3. 额度内催促修复并重跑，额度用光后硬停
        if (verifyPrompts < MAX_VERIFY_PROMPTS) {
            verifyPrompts++;
            return buildVerifyNudge(changedFiles, safeChecks, workspace, "当前代码版本存在未恢复的验证失败，已要求修复并重跑", verifyPrompts,
                MAX_VERIFY_PROMPTS);
        }
        return new CompletionGate.Nudge("当前版本的构建或测试验证仍处于失败状态。停止并如实报告已完成改动与验证失败原因。", "达到验证提醒上限，当前版本构建或测试仍失败，已停止",
            MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_FAILED);
    }

    /** 组装通用的验证催办 Nudge（把改动清单、失败摘要与增量测试建议打包进 prompt） */
    private CompletionGate.Nudge buildVerifyNudge(Set<String> changedFiles, List<String> safeChecks, Path workspace,
        String reason, int attempt, int max) {
        String changedDesc = CompletionGateTextRules.bullets(changedFiles);
        String checkDesc = describeChecksForVerify(safeChecks);
        String prompt = renderVerifyPrompt(changedDesc, checkDesc, workspace, changedFiles);
        return new CompletionGate.Nudge(prompt, reason, attempt, max);
    }

    /** 拼装给模型看的检查状态说明：含过期提醒、单测失败摘要与浏览器/E2E 报错 */
    private String describeChecksForVerify(List<String> checks) {
        String base = checks.isEmpty() ? "（本轮没有跑过构建或测试）" : CompletionGateTextRules.bullets(checks);
        if (state.isCodeDirtySincePassingCheck() && CompletionGateState.hasPassingCheck(checks)) {
            base += "\n（注意：上述验证早于最近一次代码修改，请对最新代码重跑验证）";
        }
        base += formatFailureDigestSection();
        if (state.hasRuntimeOrE2eFailure()) base += "\n\n" + describeRuntimeOrE2eFailure();
        return base;
    }

    /** 附带最近一次失败摘要；同一错误签名已连撞 >=2 次时追加换思路预警 */
    private String formatFailureDigestSection() {
        if (!state.isFailingCheckSinceLastCodeChange() || state.getLastFailureDigest().isBlank()) return "";
        String section = "\n\n" + state.getLastFailureDigest();
        int sameStreak = state.getConvergenceGuard().sameSignatureStreak();
        if (sameStreak < 2) return section;
        return section + "\n（停滞预警：同一错误签名已连续出现 " + sameStreak + " 次，请勿重复相同补丁，先重读根因并更换修复方案。）";
    }

    /** 按浏览器运行态与 E2E 实际失败组合生成简洁中文催办原因 */
    private String describeRuntimeOrE2eNudgeReason() {
        if (state.hasBrowserRuntimeFailure() && state.hasE2eFailure()) {
            return "当前版本 E2E 验收失败且浏览器运行态存在报错，已要求修复并重验";
        }
        if (state.hasBrowserRuntimeFailure()) {
            return "当前版本浏览器运行态存在报错（控制台/页面异常/失败请求或布局未通过），已要求修复并重验";
        }
        return "当前版本 E2E 验收失败，已要求修复并重跑";
    }

    /** 格式化浏览器运行态与 E2E 失败详情，拼成可回灌给模型的硬门禁拦截段落 */
    private String describeRuntimeOrE2eFailure() {
        StringBuilder out = new StringBuilder();
        // 先拼浏览器控制台/页面/网络/布局四项硬指标
        if (state.hasBrowserRuntimeFailure()) {
            out.append("[浏览器运行态硬门禁拦截] 当前代码版本存在未解决的浏览器运行态问题：").append("consoleErrors=")
                .append(state.getBrowserConsoleErrors()).append(", pageErrors=").append(state.getBrowserPageErrors())
                .append(", failedRequests=").append(state.getBrowserFailedRequests()).append(", layoutPassed=")
                .append(state.isBrowserLayoutPassed());
        }

        // 再追加 E2E 失败摘要（无摘要时退回显示归一化失败签名）
        if (!state.hasE2eFailure()) return out.toString();
        if (!out.isEmpty()) out.append('\n');
        out.append("[E2E 验收硬门禁拦截] ");
        String digest = state.getE2eFailureDigest();
        out.append(digest.isBlank() ? "当前代码版本 E2E 验收未通过（签名：" + state.getE2eFailureSignature() + "）" : digest);
        return out.toString();
    }

    /** 渲染 completion/verify 模板，并在命中关联测试时附上增量测试命令建议 */
    private String renderVerifyPrompt(String changedDesc, String checkDesc, Path workspace, Set<String> changedFiles) {
        String prompt = LoopPromptCatalog
            .render("completion/verify", Map.of("changedFiles", changedDesc, "checks", checkDesc)).strip();
        String relatedTestsHint = VerifyCoordinator.formatIncrementalTestHint(verifyCoordinator
            .suggestIncrementalTests(workspace, changedFiles, VerifyCoordinator.DEFAULT_MAX_SUGGESTED_TESTS));
        return relatedTestsHint.isEmpty() ? prompt : prompt + "\n\n" + relatedTestsHint;
    }

    /** 判断是否该发出默认模式“首次改码未测试”的轻量提醒（纯配置文件或无测试工程不打扰） */
    private boolean shouldRemindFirstUnverifiedEdit(Set<String> changedFiles, List<String> safeChecks, Path workspace) {
        if (workspace == null || state.isReadOnlySession() || state.isPureRoutineVcsRun()
            || !state.isCanVerifyWithCommand() || state.isAssessedWithoutTestSuite()
            || state.isExternalBlockerObserved() || firstUnverifiedPrompts >= MAX_FIRST_UNVERIFIED_PROMPTS) {
            return false;
        }
        if (changedFiles == null || changedFiles.isEmpty() || !CompletionGateWorkspaceScanner.touchesCode(changedFiles)
            || !CompletionGateWorkspaceScanner.touchesNonConfigSource(changedFiles)) {
            return false;
        }
        return !CompletionGateState.hasPassingCheck(safeChecks) && !state.isVerificationAttemptedSinceLastCodeChange()
            && !state.hasCurrentVersionFailure(safeChecks)
            && CompletionGateWorkspaceScanner.hasAvailableTestCommand(verifyCoordinator, workspace, changedFiles);
    }

    /** 判断是否命中“之前测绿过，但最后一次改码后彻底没再验证”的高危退化场景 */
    private boolean shouldBlockUnverifiedPostEdit(Set<String> changedFiles, List<String> checks, Path workspace) {
        if (workspace == null || state.isReadOnlySession() || state.isPureRoutineVcsRun()
            || !state.isCanVerifyWithCommand() || state.isAssessedWithoutTestSuite()) {
            return false;
        }
        if (changedFiles == null || changedFiles.isEmpty()
            || !CompletionGateWorkspaceScanner.touchesCode(changedFiles)) {
            return false;
        }
        List<String> safeChecks = checks == null ? List.of() : checks;
        return !state.isCurrentVersionVerified(safeChecks) && !state.isVerificationAttemptedSinceLastCodeChange()
            && state.isCodeDirtySincePassingCheck() && CompletionGateState.hasPassingCheck(safeChecks)
            && !state.sameAsBaseline(safeChecks);
    }
}
