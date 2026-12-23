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

    private static final int MAX_VERIFY_PROMPTS = 2;
    private static final int MAX_SYNTAX_PROMPTS = 2;
    private static final int MAX_FIRST_UNVERIFIED_PROMPTS = 1;

    private final CompletionGateState state;
    private final LintGate lintGate;
    private final VerifyCoordinator verifyCoordinator = VerifyCoordinator.createDefault();
    private int verifyPrompts;
    private int syntaxPrompts;
    private int firstUnverifiedPrompts;

    CompletionGateVerificationRules(CompletionGateState state, LintGate lintGate) {
        this.state = state;
        this.lintGate = lintGate == null ? LintGate.disabled() : lintGate;
    }

    /** 拦截仍存在未消除语法诊断错误的文件交付（默认与严格模式均生效，有界重试上限 2 次） */
    CompletionGate.Nudge checkSyntaxErrors(Path workspace) {
        DeliverySyntaxGuard syntaxGuard = state.getSyntaxGuard();
        if (state.isReadOnlySession() || !syntaxGuard.hasUnresolved(workspace)) {
            return null;
        }
        String detail = syntaxGuard.formatSummary();
        if (syntaxPrompts < MAX_SYNTAX_PROMPTS) {
            syntaxPrompts++;
            String prompt = "[交付门禁：存在未修复语法错误]\n以下已改动文件仍存在语法诊断错误，禁止直接交付：\n" + detail + "\n\n请立即：\n1. 先修复上述全部语法/缩进错误；\n"
                + "2. 运行与改动最相关的验证命令（构建、测试或语法检查）确认最新代码可通过；\n"
                + "3. 核对 `git diff` 并逐条对照用户需求，确认每项行为改动均已真实落地且补齐对应回归断言（不要仅依赖基线旧测试）。";
            return new CompletionGate.Nudge(prompt, "存在未修复语法诊断错误，已要求先修复并验证", syntaxPrompts, MAX_SYNTAX_PROMPTS);
        }
        return new CompletionGate.Nudge("以下已改动文件仍存在未修复语法错误，已停止交付：\n" + detail,
            "达到语法修复提醒上限，仍存在未修复语法错误（" + String.join(", ", syntaxGuard.unresolvedPaths()) + "），已停止",
            MAX_SYNTAX_PROMPTS, MAX_SYNTAX_PROMPTS, CompletionGate.HaltKind.VERIFICATION_FAILED);
    }

    /** 默认模式下的验证底线：红灯失败拦截、二次改码未复测拦截、首次完全未验轻量提醒 */
    CompletionGate.Nudge checkUnverifiedPostEditDelivery(Set<String> changedFiles, List<String> checks,
        Path workspace) {
        List<String> safeChecks = checks == null ? List.of() : checks;
        boolean hasSubstantiveCode =
            changedFiles != null && !changedFiles.isEmpty() && CompletionGateWorkspaceScanner.touchesCode(changedFiles);
        if (hasSubstantiveCode && !state.isReadOnlySession() && !state.isPureRoutineVcsRun()
            && state.hasCurrentVersionFailure(safeChecks)) {
            return blockDefaultModeRedFailure(changedFiles, safeChecks, workspace);
        }
        if (shouldBlockUnverifiedPostEdit(changedFiles, safeChecks, workspace)) {
            if (verifyPrompts < MAX_VERIFY_PROMPTS) {
                verifyPrompts++;
                return buildVerifyNudge(changedFiles, safeChecks, workspace, "最后一次源码修改后尚未重新验证，已要求运行验证并核对改动",
                    verifyPrompts, MAX_VERIFY_PROMPTS);
            }
            return new CompletionGate.Nudge("最后一次源码修改后仍未运行任何验证命令。停止并如实报告已完成改动及未验证限制。", "达到验证提醒上限，最后一次源码修改后仍未运行验证，已停止",
                MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_MISSING);
        }
        if (shouldRemindFirstUnverifiedEdit(changedFiles, safeChecks, workspace)) {
            firstUnverifiedPrompts++;
            return buildVerifyNudge(changedFiles, safeChecks, workspace, "首次代码改动尚未运行可用测试，给出一次轻量验证提醒",
                firstUnverifiedPrompts, MAX_FIRST_UNVERIFIED_PROMPTS);
        }
        return null;
    }

    CompletionGate.Nudge checkLint(CompletionGate.GateContext ctx) {
        if (!ctx.changed() || state.isPureRoutineVcsRun()) {
            return null;
        }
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

    CompletionGate.Nudge checkVerification(CompletionGate.GateContext ctx, boolean needsVerify) {
        boolean runtimeOrE2eFailed = state.hasRuntimeOrE2eFailure();
        boolean touchesCode = ctx.changed() && CompletionGateWorkspaceScanner.touchesCode(ctx.getChangedFiles());
        String reactorGap = !runtimeOrE2eFailed && !needsVerify && touchesCode && !state.isPureRoutineVcsRun()
            ? state.mavenReactorGap(ctx.getWorkspace(), ctx.getChangedFiles(), ctx.getChecks()) : null;
        if (!runtimeOrE2eFailed && reactorGap == null && (!touchesCode || !needsVerify
            || (state.isPureRoutineVcsRun() && !state.hasCurrentVersionFailure(ctx.getChecks())))) {
            return null;
        }
        if (reactorGap != null) {
            if (verifyPrompts < MAX_VERIFY_PROMPTS) {
                verifyPrompts++;
                return new CompletionGate.Nudge(reactorGap, "多模块 Maven 验证未联动编译上游模块，已要求补跑 -am 验证", verifyPrompts,
                    MAX_VERIFY_PROMPTS);
            }
            return new CompletionGate.Nudge(reactorGap, "达到验证提醒上限，多模块 Maven 验证仍未覆盖上游模块，已停止", MAX_VERIFY_PROMPTS,
                MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_MISSING);
        }
        // 收敛守卫已判定停滞、震荡环、零改动空转或超限时立即硬停，绝不继续催办进入死循环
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
        DeliverySyntaxGuard syntaxGuard = state.getSyntaxGuard();
        if (!state.isReadOnlySession() && syntaxGuard.hasUnresolved(workspace)) {
            return new CompletionGate.Nudge("当前代码仍存在未修复语法错误，已停止交付：\n" + syntaxGuard.formatSummary(),
                "上下文接近上限且仍存在未修复语法错误（" + String.join(", ", syntaxGuard.unresolvedPaths()) + "），已停止",
                MAX_SYNTAX_PROMPTS, MAX_SYNTAX_PROMPTS, CompletionGate.HaltKind.VERIFICATION_FAILED);
        }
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
        if (!pureVcsRun) {
            CompletionGate.Nudge lintHalt = assessLintUnderPressure(workspace, changedFiles);
            if (lintHalt != null) {
                return lintHalt;
            }
        }
        if (CompletionGateWorkspaceScanner.touchesCode(changedFiles) && state.needsVerification(checks)) {
            if (state.hasCurrentVersionFailure(checks)) {
                return new CompletionGate.Nudge("当前版本的构建或测试验证失败。停止并如实报告已完成项与验证失败原因。", "上下文接近上限且构建或测试验证仍失败，已停止",
                    MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_FAILED);
            }
            if (!pureVcsRun) {
                return new CompletionGate.Nudge("代码改动仍没有当前版本的通过验证。停止并如实报告已完成改动及验证阻碍。", "上下文接近上限且改动尚未验证，已停止",
                    MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_MISSING);
            }
        }
        if (!pureVcsRun && CompletionGateWorkspaceScanner.touchesCode(changedFiles)) {
            String reactorGap = state.mavenReactorGap(workspace, changedFiles, checks);
            if (reactorGap != null) {
                return new CompletionGate.Nudge(reactorGap, "上下文接近上限且多模块 Maven 验证未覆盖上游改动，已停止", MAX_VERIFY_PROMPTS,
                    MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_MISSING);
            }
        }
        return null;
    }

    private CompletionGate.Nudge assessLintUnderPressure(Path workspace, Set<String> changedFiles) {
        LintGate.LintAssessment lint = lintGate.assess(workspace, changedFiles, false);
        if (lint.kind() == LintGate.LintAssessment.Kind.BLOCKED) {
            if (lint.integrityViolation()) {
                return new CompletionGate.Nudge(lint.prompt(), lint.reason(), 1, 1,
                    CompletionGate.HaltKind.LINT_BLOCKED);
            }
            if (lintGate.stopsOnFailure()) {
                return new CompletionGate.Nudge(lint.prompt(), lint.reason(), 1, 1, CompletionGate.HaltKind.LINT_STOP);
            }
        }
        if ((lint.kind() == LintGate.LintAssessment.Kind.FINDINGS
            || lint.kind() == LintGate.LintAssessment.Kind.FAILED) && lintGate.stopsOnFailure()) {
            return new CompletionGate.Nudge(lint.prompt(), lint.reason(), 1, 1, CompletionGate.HaltKind.LINT_STOP);
        }
        return null;
    }

    private CompletionGate.Nudge blockDefaultModeRedFailure(Set<String> changedFiles, List<String> safeChecks,
        Path workspace) {
        ConvergenceGuard.Verdict activeVerdict = state.activeConvergenceVerdict();
        if (activeVerdict.shouldHalt()) {
            String detail = describeChecksForVerify(safeChecks);
            return new CompletionGate.Nudge(activeVerdict.summary() + "\n停止并如实报告已完成项与以下未解决失败：\n" + detail,
                activeVerdict.summary(), Math.min(verifyPrompts + 1, MAX_VERIFY_PROMPTS), MAX_VERIFY_PROMPTS,
                CompletionGate.HaltKind.VERIFICATION_FAILED);
        }
        if (!state.hasRuntimeOrE2eFailure() && !state.isCodeDirtySincePassingCheck()
            && state.sameAsBaseline(safeChecks)) {
            return new CompletionGate.Nudge("上一轮的构建或测试验证仍处于失败状态。停止并如实报告已完成改动与验证失败原因。", "构建或测试验证仍失败，已停止",
                MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_FAILED);
        }
        if (verifyPrompts < MAX_VERIFY_PROMPTS) {
            verifyPrompts++;
            return buildVerifyNudge(changedFiles, safeChecks, workspace, "当前代码版本存在未恢复的验证失败，已要求修复并重跑", verifyPrompts,
                MAX_VERIFY_PROMPTS);
        }
        return new CompletionGate.Nudge("当前版本的构建或测试验证仍处于失败状态。停止并如实报告已完成改动与验证失败原因。", "达到验证提醒上限，当前版本构建或测试仍失败，已停止",
            MAX_VERIFY_PROMPTS, MAX_VERIFY_PROMPTS, CompletionGate.HaltKind.VERIFICATION_FAILED);
    }

    private CompletionGate.Nudge buildVerifyNudge(Set<String> changedFiles, List<String> safeChecks, Path workspace,
        String reason, int attempt, int max) {
        String changedDesc = CompletionGateTextRules.bullets(changedFiles);
        String checkDesc = describeChecksForVerify(safeChecks);
        String prompt = renderVerifyPrompt(changedDesc, checkDesc, workspace, changedFiles);
        return new CompletionGate.Nudge(prompt, reason, attempt, max);
    }

    private String describeChecksForVerify(List<String> checks) {
        String base = checks.isEmpty() ? "（本轮没有跑过构建或测试）" : CompletionGateTextRules.bullets(checks);
        if (state.isCodeDirtySincePassingCheck() && CompletionGateState.hasPassingCheck(checks)) {
            base += "\n（注意：上述验证早于最近一次代码修改，请对最新代码重跑验证）";
        }
        if (state.isFailingCheckSinceLastCodeChange() && !state.getLastFailureDigest().isBlank()) {
            base += "\n\n" + state.getLastFailureDigest();
            int sameStreak = state.getConvergenceGuard().sameSignatureStreak();
            if (sameStreak >= 2) {
                base += "\n（停滞预警：同一错误签名已连续出现 " + sameStreak + " 次，请勿重复相同补丁，先重读根因并更换修复方案。）";
            }
        }
        if (state.hasRuntimeOrE2eFailure()) {
            base += "\n\n" + describeRuntimeOrE2eFailure();
        }
        return base;
    }

    private String describeRuntimeOrE2eNudgeReason() {
        if (state.hasBrowserRuntimeFailure() && state.hasE2eFailure()) {
            return "当前版本 E2E 验收失败且浏览器运行态存在报错，已要求修复并重验";
        }
        if (state.hasBrowserRuntimeFailure()) {
            return "当前版本浏览器运行态存在报错（控制台/页面异常/失败请求或布局未通过），已要求修复并重验";
        }
        return "当前版本 E2E 验收失败，已要求修复并重跑";
    }

    private String describeRuntimeOrE2eFailure() {
        StringBuilder out = new StringBuilder();
        if (state.hasBrowserRuntimeFailure()) {
            out.append("[浏览器运行态硬门禁拦截] 当前代码版本存在未解决的浏览器运行态问题：").append("consoleErrors=")
                .append(state.getBrowserConsoleErrors()).append(", pageErrors=").append(state.getBrowserPageErrors())
                .append(", failedRequests=").append(state.getBrowserFailedRequests()).append(", layoutPassed=")
                .append(state.isBrowserLayoutPassed());
        }
        if (state.hasE2eFailure()) {
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append("[E2E 验收硬门禁拦截] ");
            String digest = state.getE2eFailureDigest();
            out.append(digest.isBlank() ? "当前代码版本 E2E 验收未通过（签名：" + state.getE2eFailureSignature() + "）" : digest);
        }
        return out.toString();
    }

    private String renderVerifyPrompt(String changedDesc, String checkDesc, Path workspace, Set<String> changedFiles) {
        String prompt = LoopPromptCatalog
            .render("completion/verify", Map.of("changedFiles", changedDesc, "checks", checkDesc)).strip();
        String relatedTestsHint = VerifyCoordinator.formatIncrementalTestHint(verifyCoordinator
            .suggestIncrementalTests(workspace, changedFiles, VerifyCoordinator.DEFAULT_MAX_SUGGESTED_TESTS));
        return relatedTestsHint.isEmpty() ? prompt : prompt + "\n\n" + relatedTestsHint;
    }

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
