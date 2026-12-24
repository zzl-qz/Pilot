package com.pilot.core.loop;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

import com.pilot.core.message.ToolCall;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

/**
 * 跨编辑验证失败防空转追踪器：识别“改代码 -> 跑同一批失败测试”的反复拉锯，
 * 仅编辑源码不清空失败连击，合格验证通过或用户 steering 时才重置；采用先温和引导、再策略重置、极端死循环熔断的分级机制。
 */
class VerificationLoopTracker {
    private static final int DEFAULT_SAME_SIGNATURE_NUDGE_1 =
        Integer.getInteger("pilot.loop.verify.same-signature-nudge-1", 2);
    private static final int DEFAULT_FAMILY_FAILURE_NUDGE_1 =
        Integer.getInteger("pilot.loop.verify.family-failure-nudge-1", 3);
    private static final int DEFAULT_TOTAL_FAILURE_NUDGE_1 =
        Integer.getInteger("pilot.loop.verify.total-failure-nudge-1", 4);
    private static final int DEFAULT_SAME_SIGNATURE_NUDGE_2 =
        Integer.getInteger("pilot.loop.verify.same-signature-nudge-2", 4);
    private static final int DEFAULT_FAMILY_FAILURE_NUDGE_2 =
        Integer.getInteger("pilot.loop.verify.family-failure-nudge-2", 6);
    private static final int DEFAULT_TOTAL_FAILURE_NUDGE_2 =
        Integer.getInteger("pilot.loop.verify.total-failure-nudge-2", 6);
    private static final int DEFAULT_SAME_SIGNATURE_ABORT =
        Integer.getInteger("pilot.loop.verify.same-signature-abort", 8);
    private static final int DEFAULT_FAMILY_FAILURE_ABORT =
        Integer.getInteger("pilot.loop.verify.family-failure-abort", 12);
    private static final int DEFAULT_TOTAL_FAILURE_ABORT =
        Integer.getInteger("pilot.loop.verify.total-failure-abort", 16);
    /** 跨文件深度编码时单次 LLM 推理可能耗时数十秒，运行级验证修复墙钟上限给足 30 分钟，避免正常推进被 10 分钟硬切误杀。 */
    static final long DEFAULT_TRACKER_MAX_WALL_CLOCK_MS =
        Long.getLong("pilot.loop.verify.max-wall-clock-ms", 30L * 60L * 1_000L);
    private static final long MILLIS_PER_SECOND = 1_000L;
    /** 连续修改同一文件未跑任何构建/测试验证的提醒档位，避免大文件分步编辑被过早打断。 */
    private static final int SAME_FILE_CHURN_NUDGE_1 = 5;
    private static final int SAME_FILE_CHURN_NUDGE_2 = 8;

    record Thresholds(int sameSignatureNudge1, int familyFailureNudge1, int totalFailureNudge1, int sameSignatureNudge2,
        int familyFailureNudge2, int totalFailureNudge2, int sameSignatureAbort, int familyFailureAbort,
        int totalFailureAbort) {
        Thresholds(int sameSignatureNudge1, int familyFailureNudge1, int sameSignatureNudge2, int familyFailureNudge2,
            int sameSignatureAbort, int familyFailureAbort, int totalFailureAbort) {
            this(sameSignatureNudge1, familyFailureNudge1,
                Math.max(familyFailureNudge1 + 1, DEFAULT_TOTAL_FAILURE_NUDGE_1), sameSignatureNudge2,
                familyFailureNudge2, Math.max(familyFailureNudge2, DEFAULT_TOTAL_FAILURE_NUDGE_2), sameSignatureAbort,
                familyFailureAbort, totalFailureAbort);
        }

        static Thresholds defaults() {
            return new Thresholds(DEFAULT_SAME_SIGNATURE_NUDGE_1, DEFAULT_FAMILY_FAILURE_NUDGE_1,
                DEFAULT_TOTAL_FAILURE_NUDGE_1, DEFAULT_SAME_SIGNATURE_NUDGE_2, DEFAULT_FAMILY_FAILURE_NUDGE_2,
                DEFAULT_TOTAL_FAILURE_NUDGE_2, DEFAULT_SAME_SIGNATURE_ABORT, DEFAULT_FAMILY_FAILURE_ABORT,
                DEFAULT_TOTAL_FAILURE_ABORT);
        }
    }

    record Decision(Action action, String guidance, String eventReason, String abortMessage) {
        enum Action {
            NONE, NUDGE, ABORT
        }

        static Decision none() {
            return new Decision(Action.NONE, "", "", "");
        }

        static Decision nudge(String guidance, String eventReason) {
            return new Decision(Action.NUDGE, guidance, eventReason, "");
        }

        static Decision abort(String abortMessage) {
            return new Decision(Action.ABORT, "", "", abortMessage);
        }

        boolean hasGuidance() {
            return action == Action.NUDGE && !guidance.isBlank();
        }

        boolean abort() {
            return action == Action.ABORT;
        }
    }

    private final Thresholds thresholds;
    private final ConvergenceGuard convergenceGuard;
    private final Map<String, Integer> sameFileEditsSinceVerify = new LinkedHashMap<>();
    private long editRevision;
    private int editsSinceLastFailure;
    private String lastCommandFamily = "";
    private int familyFailureStreak;
    private String lastFailureSignature = "";
    private int sameSignatureStreak;
    private int totalFailuresSincePass;
    private long cumulativeFailureWaitMs;
    private boolean nudge1Issued;
    private boolean nudge2Issued;
    private boolean worktreeSubagentSupported;
    private String lastFailedCommand = "";
    private String lastFailureHeadline = "";

    VerificationLoopTracker() {
        this(Thresholds.defaults());
    }

    VerificationLoopTracker(Thresholds thresholds) {
        this(thresholds, DEFAULT_TRACKER_MAX_WALL_CLOCK_MS, System::nanoTime);
    }

    VerificationLoopTracker(Thresholds thresholds, long maxWallClockMs, LongSupplier nanosSource) {
        this.thresholds = Checks.isNotNull(thresholds, "thresholds 不能为空");
        this.convergenceGuard = new ConvergenceGuard(
            new ConvergenceGuard.Config(thresholds.sameSignatureAbort(), thresholds.sameSignatureAbort(),
                ConvergenceGuard.Config.DEFAULT_MAX_CYCLE_LENGTH, ConvergenceGuard.Config.DEFAULT_WINDOW_SIZE,
                thresholds.totalFailureAbort(), Math.max(thresholds.totalFailureAbort() * 3, 24), maxWallClockMs),
            nanosSource);
        this.convergenceGuard.onCodeChanged("edit-0");
    }

    /** 声明当前运行是否支持隔离 Git Worktree 子代理，用于同签名连败时注入分支猜想建议。 */
    VerificationLoopTracker withWorktreeSubagentSupported(boolean supported) {
        this.worktreeSubagentSupported = supported;
        return this;
    }

    boolean isWorktreeSubagentSupported() {
        return worktreeSubagentSupported;
    }

    /** 返回当前尚未被通过验证清零的活跃失败命令与失败指纹，供上下文压缩 {@code <state_snapshot>} 确定性保留。 */
    CompactionStateSnapshot.VerificationSummary activeFailureSummary() {
        if (totalFailuresSincePass <= 0 && lastFailureSignature.isBlank() && lastFailedCommand.isBlank()) return null;
        StringBuilder fingerprint = new StringBuilder();
        if (!lastFailureSignature.isBlank()) fingerprint.append("sig=").append(lastFailureSignature);
        if (sameSignatureStreak > 1) appendSegment(fingerprint, " ", "(streak=" + sameSignatureStreak + ")");
        if (!lastFailureHeadline.isBlank()) appendSegment(fingerprint, " | ", lastFailureHeadline);
        return new CompactionStateSnapshot.VerificationSummary(lastFailedCommand, "FAILED", fingerprint.toString());
    }

    private static void appendSegment(StringBuilder target, String separator, String segment) {
        if (!target.isEmpty()) target.append(separator);
        target.append(segment);
    }

    /** 任意合格验证真正通过或用户主动纠偏时清零，避免影响后续正常调试。 */
    void reset() {
        editsSinceLastFailure = 0;
        lastCommandFamily = "";
        familyFailureStreak = 0;
        lastFailureSignature = "";
        sameSignatureStreak = 0;
        totalFailuresSincePass = 0;
        cumulativeFailureWaitMs = 0L;
        nudge1Issued = false;
        nudge2Issued = false;
        lastFailedCommand = "";
        lastFailureHeadline = "";
        sameFileEditsSinceVerify.clear();
        convergenceGuard.recordPass();
    }

    /** 代码修改本身不清除验证失败连击，只记录期间发生过改动。 */
    void observeEdit() {
        editsSinceLastFailure++;
        editRevision++;
        convergenceGuard.onCodeChanged("edit-" + editRevision);
    }

    private static class ChurnPeak {

        static final ChurnPeak NONE = new ChurnPeak("", 0);

        private final String path;
        private final int count;

        private ChurnPeak(String path, int count) {
            this.path = path;
            this.count = count;
        }
    }

    Decision observeBatch(List<ToolCall> calls, List<ToolExecutor.Outcome> outcomes, long batchElapsedMs) {
        if (outcomes == null || outcomes.isEmpty()) return Decision.none();
        Decision pending = Decision.none();
        ChurnPeak churn = ChurnPeak.NONE;
        for (int i = 0; i < outcomes.size(); i++) {
            ToolExecutor.Outcome outcome = outcomes.get(i);
            churn = recordChangedPaths(outcome, churn);
            ToolCall call = calls != null && i < calls.size() ? calls.get(i) : null;
            Decision decision = observeOutcome(call, outcome, batchElapsedMs);
            if (decision.abort()) return decision;
            if (decision.hasGuidance()) pending = decision;
        }
        if (!pending.hasGuidance() && !churn.path.isEmpty()
            && (churn.count == SAME_FILE_CHURN_NUDGE_1 || churn.count == SAME_FILE_CHURN_NUDGE_2)) {
            return Decision.nudge(buildSameFileChurnGuidance(churn.path, churn.count),
                "同一文件 " + churn.path + " 未验证连续改写 " + churn.count + " 次，提醒合并修改并立即验证");
        }
        return pending;
    }

    private ChurnPeak recordChangedPaths(ToolExecutor.Outcome outcome, ChurnPeak current) {
        if (outcome.changedPaths().isEmpty()) return current;
        observeEdit();
        String peakPath = current.path;
        int peakCount = current.count;
        for (String raw : outcome.changedPaths()) {
            if (raw == null || raw.isBlank()) continue;
            String normalized = raw.strip().replace('\\', '/');
            int count = sameFileEditsSinceVerify.merge(normalized, 1, Integer::sum);
            if (count <= peakCount) continue;
            peakCount = count;
            peakPath = normalized;
        }
        return new ChurnPeak(peakPath, peakCount);
    }

    Decision observeOutcome(ToolCall call, ToolExecutor.Outcome outcome, long elapsedMs) {
        if (outcome == null || ToolResults.isSkipped(outcome.result())
            || ToolResults.isNestedSandboxFailure(outcome.result())
            || ToolResults.isChangeTrackingIncomplete(outcome.result())
            || outcome.status() == ToolExecutor.OutcomeStatus.RUNNING || outcome.checks().isEmpty()) {
            return Decision.none();
        }
        List<String> qualifying =
            outcome.checks().stream().filter(Objects::nonNull).filter(check -> !check.contains("→ STALE"))
                .filter(check -> VerificationCheck.classifyCommand(check).qualifies()).toList();
        if (qualifying.isEmpty()) return Decision.none();
        sameFileEditsSinceVerify.clear();
        String failingCheck = qualifying.stream().filter(VerificationCheck::isFailing).findFirst().orElse(null);
        if (failingCheck != null) return recordFailure(failingCheck, outcome, elapsedMs);
        if (qualifying.stream().allMatch(check -> VerificationCheck.passingKind(check).qualifies())) reset();
        return Decision.none();
    }

    private Decision recordFailure(String failingCheck, ToolExecutor.Outcome outcome, long elapsedMs) {
        String family = normalizeCommandFamily(failingCheck);
        String signature = !outcome.failureSignature().isBlank() ? outcome.failureSignature()
            : normalizeFallbackSignature(failingCheck);
        lastFailedCommand = VerificationCheck.commandKey(failingCheck);
        lastFailureHeadline = firstHeadline(outcome.failureDigest(), failingCheck);

        totalFailuresSincePass++;
        cumulativeFailureWaitMs += Math.max(0L, elapsedMs);
        if (!family.isEmpty() && family.equals(lastCommandFamily)) {
            familyFailureStreak++;
        } else {
            lastCommandFamily = family;
            familyFailureStreak = 1;
        }
        if (!signature.isEmpty() && signature.equals(lastFailureSignature)) {
            sameSignatureStreak++;
        } else {
            lastFailureSignature = signature;
            sameSignatureStreak = signature.isEmpty() ? 0 : 1;
        }
        int editsBetween = editsSinceLastFailure;
        editsSinceLastFailure = 0;

        ConvergenceGuard.Verdict verdict =
            convergenceGuard.recordFailure(signature, "edit-" + editRevision, lastFailedCommand);
        if (verdict.reason() == ConvergenceGuard.Reason.OSCILLATION_CYCLE
            || verdict.reason() == ConvergenceGuard.Reason.WALL_CLOCK_EXCEEDED
            || verdict.reason() == ConvergenceGuard.Reason.MAX_ATTEMPTS_EXCEEDED) {
            String detail = lastFailureHeadline.isBlank() ? lastFailedCommand : lastFailureHeadline;
            return Decision.abort(verdict.summary() + (detail.isBlank() ? "" : "\n最近失败：" + Texts.oneLine(detail, 180)));
        }

        if (sameSignatureStreak >= thresholds.sameSignatureAbort()
            || familyFailureStreak >= thresholds.familyFailureAbort()
            || totalFailuresSincePass >= thresholds.totalFailureAbort()) {
            return Decision.abort(buildAbortMessage());
        }
        if (!nudge2Issued && (sameSignatureStreak >= thresholds.sameSignatureNudge2()
            || familyFailureStreak >= thresholds.familyFailureNudge2()
            || totalFailuresSincePass >= thresholds.totalFailureNudge2())) {
            nudge1Issued = true;
            nudge2Issued = true;
            return Decision.nudge(buildStrategyResetGuidance(editsBetween),
                "连续 " + totalFailuresSincePass + " 次验证未通过，要求暂停微调并重审根因");
        }
        if (!nudge1Issued && (sameSignatureStreak >= thresholds.sameSignatureNudge1()
            || familyFailureStreak >= thresholds.familyFailureNudge1()
            || totalFailuresSincePass >= thresholds.totalFailureNudge1())) {
            nudge1Issued = true;
            int maxStreak = Math.max(Math.max(sameSignatureStreak, familyFailureStreak), totalFailuresSincePass);
            return Decision.nudge(buildDiagnosticGuidance(), "同类验证已连续失败 " + maxStreak + " 次，建议缩窄用例并通读根因");
        }
        return Decision.none();
    }

    private String buildDiagnosticGuidance() {
        String waitSec = String.valueOf(Math.max(1L, cumulativeFailureWaitMs / MILLIS_PER_SECOND));
        String narrowHint = isMavenCommand(lastFailedCommand) ? "单个失败用例（如 `-Dtest=Class#method`）" : "单个失败用例或定向检查脚本";
        String worktreeHint = shouldSuggestWorktreeBranching(thresholds.sameSignatureNudge1())
            ? "\n" + buildWorktreeHypothesisGuidance() : "";
        return "<system-update>\n[调试收敛提示] 同一验证已连续失败 " + Math.max(sameSignatureStreak, familyFailureStreak) + " 次（累计 "
            + totalFailuresSincePass + " 次，约 " + waitSec + "s）：请缩窄到" + narrowHint + "并先通读原始报错与断言。\n"
            + "勿盲目重复整套重跑或调大超时；确认根因后再做最小修改。" + worktreeHint + "\n</system-update>";
    }

    private boolean shouldSuggestWorktreeBranching(int minStreak) {
        return worktreeSubagentSupported && sameSignatureStreak >= Math.max(2, minStreak);
    }

    private String buildWorktreeHypothesisGuidance() {
        String signatureTag = lastFailureSignature.isBlank() ? "unknown" : lastFailureSignature;
        return "[Worktree 分支猜想建议] 同一失败签名（" + signatureTag + "）已连续失败 " + sameSignatureStreak
            + " 次，当前支持隔离 Worktree 子代理：\n"
            + "- 建议用 `spawn_agent(isolation=\"worktree\", ...)` 并行验证 2 个独立替代假设，避免在已污染的当前上下文中继续微调死循环；\n"
            + "- 仅合入实测通过的最小修复，未通过假设分支直接丢弃。";
    }

    private static boolean isMavenCommand(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        String lower = command.strip().toLowerCase(Locale.ROOT);
        return lower.startsWith("mvn ") || lower.contains(" mvn ") || lower.contains("mvnw");
    }

    private static String buildSameFileChurnGuidance(String path, int count) {
        return "<system-update>\n[同文件反复改写提醒] 你已连续 " + count + " 次修改同一文件（" + path + "）且期间未运行任何构建/测试验证。请先停下来审视整体改动：\n"
            + "1. 若仍需修改，想清最终结构后合并为聚焦的一次编辑，再立即运行定向测试获取真实反馈；\n" + "2. 若核心测试已通过且需求已齐备，停止多余微调并运行最终验证收尾。\n</system-update>";
    }

    private String buildStrategyResetGuidance(int editsBetween) {
        String worktreeHint = shouldSuggestWorktreeBranching(thresholds.sameSignatureNudge2())
            ? "\n" + buildWorktreeHypothesisGuidance() : "";
        return "<system-update>\n[策略重置要求] 连续 " + totalFailuresSincePass + " 次验证未通过（"
            + (editsBetween > 0 ? "含刚修改后的复测" : "同一问题反复复现") + "）：立即停止局部微调，对照已证伪假设重新核对原始日志与前提条件。\n"
            + "请切换实现/排查策略或仅精准回退误改（保留已验证正确的部分，不要用 git checkout -- 清空全部进度重来），若受环境/外部依赖阻塞则直接向用户汇报。" + worktreeHint
            + "\n</system-update>";
    }

    private String buildAbortMessage() {
        long totalSeconds = cumulativeFailureWaitMs / MILLIS_PER_SECOND;
        String detail = lastFailureHeadline.isBlank() ? lastFailedCommand : lastFailureHeadline;
        return "同一调试链路连续 " + totalFailuresSincePass + " 次验证失败且始终未通过（同签名连击 " + sameSignatureStreak + " 次、累计命令耗时约 "
            + totalSeconds + "s），已自动止损以避免继续空转；当前进度与改动已保留。"
            + (detail.isBlank() ? "" : "\n最近失败：" + Texts.oneLine(detail, 180));
    }

    private static String normalizeCommandFamily(String checkLine) {
        String key = VerificationCheck.commandKey(checkLine);
        return key.replace('\\', '/').replaceAll("\\s+", " ").strip().toLowerCase(Locale.ROOT);
    }

    private static String normalizeFallbackSignature(String checkLine) {
        String normalized = checkLine == null ? "" : checkLine.replace('\\', '/').replaceAll("\\s+", " ").strip();
        return Sha256.hex(normalized).substring(0, 12);
    }

    private static String firstHeadline(String failureDigest, String fallback) {
        if (failureDigest == null || failureDigest.isBlank()) return Texts.oneLine(fallback, 180);
        for (String line : failureDigest.lines().toList()) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("[结构化错误分析") || trimmed.startsWith("自修正指引")) continue;
            return trimmed;
        }
        return Texts.oneLine(fallback, 180);
    }
}
