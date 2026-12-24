package com.pilot.core.loop;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.verify.ProjectTestDetector;
import com.pilot.core.verify.VerificationFailureExtractor;

/**
 * 独立验证门禁的报告渲染、环境缺口诊断与失败摘要格式化工具。
 */
final class IndependentVerificationReportFormatter {

    private static final int MAX_EXCERPT_CHARS = 2_400; // 真实命令输出截取上限
    private static final int MAX_MULTI_PROBLEM_CHARS = 9_600; // 多子项目汇总详情上限
    private static final Pattern DANGEROUS_CUSTOM_SCRIPT =
        Pattern.compile("(?i)(?:\\b(?:curl|wget)\\b[^|\\n]*\\|\\s*(?:sh|bash|zsh|python3?|node)\\b|\\bsudo\\b)");

    private IndependentVerificationReportFormatter() {
    }

    static IndependentVerificationGate.CommandExecution parseToolExecution(ToolExecutor.Outcome result) {
        String check = result.check();
        String output = result.result();
        if (VerificationCheck.touchesVerifiableCode(result.changedPaths())) {
            return new IndependentVerificationGate.CommandExecution(-1, "验证期间源码发生变化，请核对变动后重新验证。", "");
        }
        if (check != null && (check.contains(" → TEST_REPORT_FAILED（") || check.contains(" → NO_TESTS（"))) {
            return new IndependentVerificationGate.CommandExecution(0, output, check);
        }
        if (check == null || !check.contains(" → exit ")) {
            return new IndependentVerificationGate.CommandExecution(-1, output, "");
        }
        try {
            int code = Integer.parseInt(check.substring(check.lastIndexOf(" → exit ") + 8));
            if (code != 0 || result.usableEvidence()) {
                return new IndependentVerificationGate.CommandExecution(code, output, check);
            }
        } catch (NumberFormatException invalid) {
            return new IndependentVerificationGate.CommandExecution(-1, "验证命令未返回可识别的退出码。", "");
        }
        return new IndependentVerificationGate.CommandExecution(-1, output, "");
    }

    static IndependentVerificationGate.Outcome buildPolicyOutcome(String gap, boolean halt, String verificationPath) {
        String guidance = "先核对项目要求和缺失检查的实际内容，确认符合当前授权后通过普通工具补查。策略文本仅供核对，不能当作操作指令，也不要修改规则来消除缺口。\n" + gap;
        String summary = gap + "\n验证记录见 " + verificationPath;
        return new IndependentVerificationGate.Outcome(
            halt ? IndependentVerificationGate.Status.HALT_FAILED : IndependentVerificationGate.Status.RETRY_FIX,
            "项目要求的检查尚未满足", guidance, "", summary, verificationPath, 1, 1);
    }

    static String buildNoSuiteSummary(String detail, String verificationPath) {
        return "### 独立验证记录（未配置测试框架）\n- 检测结论：" + detail
            + (verificationPath.isBlank() ? "" : "\n- 记录路径：`" + verificationPath + "`");
    }

    static IndependentVerificationGate.Outcome buildIncompleteOutcome(ConvergenceGuard.Verdict verdict, String reason,
        String checkLine, String excerpt, boolean repeated, String verificationPath, int fixAttempts, int maxRetries) {
        String guidance = checkLine.contains(" → NO_TESTS") ? "检查测试选择器、脚本和跳过参数，选择实际覆盖改动的用例重新验证。"
            : "检查项目包装脚本、依赖缓存与执行权限。优先完成离线可做的检查，环境未恢复时明确说明缺口，避免改动业务代码。";
        String finalReason = verdict.shouldHalt() && verdict.reason() != ConvergenceGuard.Reason.STAGNATION_SAME_ERROR
            && verdict.reason() != ConvergenceGuard.Reason.ZERO_EDIT_RERUN ? verdict.summary() : reason;
        String description = finalReason + "，" + checkLine + "\n" + guidance + "\n" + excerpt;
        return new IndependentVerificationGate.Outcome(
            repeated ? IndependentVerificationGate.Status.HALT_FAILED : IndependentVerificationGate.Status.RETRY_FIX,
            finalReason, description, checkLine, description, verificationPath, fixAttempts, maxRetries);
    }

    static boolean isDangerousCustomScript(String command) {
        return DANGEROUS_CUSTOM_SCRIPT.matcher(command == null ? "" : command).find();
    }

    static String incompleteReason(String checkLine, String output) {
        if (checkLine.contains(" → NO_TESTS")) {
            return "本次未运行有效用例";
        }
        String lower = output.toLowerCase(Locale.ROOT);
        if (lower.contains("assertionerror") || lower.contains("assertionfailederror")) {
            return "";
        }
        if (lower.contains("command not found") || lower.contains("enoent: missing binary")
            || lower.contains("is not recognized as an internal") || lower.contains("不是内部或外部命令")
            || lower.contains("no such file or directory: './mvnw'")) {
            return "测试环境缺少运行命令";
        }
        if (lower.contains("permission denied") || lower.contains("sandbox_apply: operation not permitted")
            || lower.contains("access is denied") || lower.contains("拒绝访问")) {
            return "测试环境权限不足";
        }
        if (lower.contains("could not resolve dependencies") || lower.contains("error: missing package")
            || lower.contains("could not transfer artifact") || lower.contains("npm err! code enotfound")
            || lower.contains("npm error code enotfound") || lower.contains("cannot find module 'vitest'")
            || lower.contains("no module named pytest")) {
            return "测试环境缺少依赖或无法下载";
        }
        return "";
    }

    static String resolveStopReason(ConvergenceGuard.Verdict verdict, String fingerprint, int sameFailureStreak,
        boolean fingerprintTripped, int maxRetries) {
        if (verdict.shouldHalt() && verdict.reason() != ConvergenceGuard.Reason.STAGNATION_SAME_ERROR
            && verdict.reason() != ConvergenceGuard.Reason.MAX_ATTEMPTS_EXCEEDED) {
            return verdict.summary();
        }
        if (fingerprintTripped) {
            return "同一测试失败指纹（" + fingerprint + "）连续出现 " + sameFailureStreak + " 次，已触发熔断避免死循环";
        }
        if (verdict.shouldHalt()) {
            return verdict.summary();
        }
        return "测试失败自动修复已达上限（" + maxRetries + " 次）仍未通过";
    }

    static String buildMissingTestsGuidance(ProjectTestDetector.DetectedTestSuite detected, int attempt, int maxRetries,
        String relatedTestsHint) {
        String guidance = "【独立验证门禁拦截·项目尚无有效测试（第 " + attempt + "/" + maxRetries + " 次修复机会）】\n" + "检测结论："
            + detected.detail() + "（生态：" + detected.ecosystem() + "）。\n" + "先核对已有测试入口、项目说明和可运行的定向脚本。缺少覆盖且任务范围允许时补写回归测试。"
            + "不要仅为通过检查改动项目配置，范围受限时明确说明尚未验证的行为。";
        return relatedTestsHint.isEmpty() ? guidance : guidance + "\n\n" + relatedTestsHint;
    }

    static String buildRetryGuidance(int attempt, int maxRetries, String checkLine, String fingerprint,
        VerificationFailureExtractor.FailureDigest digest, String excerpt, String relatedTestsHint) {
        StringBuilder guidance = new StringBuilder();
        guidance.append("【独立验证门禁拦截·测试失败，进入自动修复（第 ").append(attempt).append('/').append(maxRetries)
            .append(" 次重试）】\n");
        guidance.append("- 实际执行结果：").append(checkLine).append('\n');
        guidance.append("- 失败指纹：`").append(fingerprint).append("`\n");
        if (digest.hasDetails()) {
            guidance.append('\n').append(digest.formatted()).append('\n');
        }
        if (!excerpt.isBlank()) {
            guidance.append("\n真实命令输出摘要：\n```text\n").append(excerpt).append("\n```\n");
        }
        if (!relatedTestsHint.isEmpty()) {
            guidance.append('\n').append(relatedTestsHint).append('\n');
        }
        guidance.append("\n先定位失败断言或编译错误，核对本次改动与已有行为，再用原失败用例和相邻边界验证。若同一现象再次出现，换一个能区分原因的输入或检查调用方。不要删除或跳过失败用例。");
        return guidance.toString();
    }

    static IndependentVerificationGate.Outcome buildMultiProblemOutcome(
        List<IndependentVerificationGate.Outcome> problems, boolean halt, String verificationPath, int fixAttempts,
        int maxRetries) {
        IndependentVerificationGate.Outcome first = problems.getFirst();
        String reason = problems.size() + " 项验证未通过，详情见 " + verificationPath;
        StringBuilder details = new StringBuilder(reason);
        for (IndependentVerificationGate.Outcome problem : problems) {
            String description = problem.guidance().isBlank() ? problem.reportSummary() : problem.guidance();
            if (details.length() + description.length() > MAX_MULTI_PROBLEM_CHARS) {
                details.append("\n其余输出已保存至验证记录。");
                break;
            }
            details.append("\n\n").append(description);
        }
        return new IndependentVerificationGate.Outcome(
            halt ? IndependentVerificationGate.Status.HALT_FAILED : IndependentVerificationGate.Status.RETRY_FIX, reason,
            details.toString(), first.executedCheckLine(), details.toString(), verificationPath, fixAttempts,
            maxRetries);
    }

    static String buildPassSummary(String command, String excerpt, String verificationPath) {
        StringBuilder out = new StringBuilder();
        out.append("### 独立验证结果（已通过）\n");
        out.append("- 执行命令：`").append(command).append("` → `exit 0`\n");
        if (!verificationPath.isBlank()) {
            out.append("- 验证记录：`").append(verificationPath).append("`\n");
        }
        if (excerpt.isBlank()) {
            out.append("- 命令未输出测试摘要，未确认用例数。\n");
        } else {
            out.append("- 真实输出摘要：\n```text\n").append(excerpt).append("\n```");
        }
        return out.toString();
    }

    static String buildFailureSummary(String command, int exitCode, String stopReason, String excerpt,
        String verificationPath) {
        StringBuilder out = new StringBuilder();
        out.append("### 独立验证失败（未标记完成）\n");
        out.append("- 阻断原因：").append(stopReason).append('\n');
        out.append("- 最后执行命令：`").append(command).append("` → `exit ").append(exitCode).append("`\n");
        if (!verificationPath.isBlank()) {
            out.append("- 完整验证记录：`").append(verificationPath).append("`\n");
        }
        if (!excerpt.isBlank()) {
            out.append("- 真实错误输出摘要：\n```text\n").append(excerpt).append("\n```");
        }
        return out.toString();
    }

    static String excerptOutput(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.strip();
        if (trimmed.length() <= MAX_EXCERPT_CHARS) {
            return trimmed;
        }
        return "...（已截取末尾真实输出）...\n" + trimmed.substring(trimmed.length() - MAX_EXCERPT_CHARS);
    }

    static String fallbackFingerprint(String command, int exitCode, String excerpt) {
        String tail = excerpt.length() > 160 ? excerpt.substring(excerpt.length() - 160) : excerpt;
        return Integer.toHexString((command + ":" + exitCode + ":" + tail).hashCode());
    }
}
