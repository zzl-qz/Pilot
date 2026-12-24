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

    /** 三档分级阈值：1 档缩窄诊断、2 档强制换策略、3 档直接止损中止 */
    record Thresholds(int sameSignatureNudge1, int familyFailureNudge1, int totalFailureNudge1, int sameSignatureNudge2,
        int familyFailureNudge2, int totalFailureNudge2, int sameSignatureAbort, int familyFailureAbort,
        int totalFailureAbort) {
        /** 兼容旧调用的 7 参构造，按默认下限自动补齐两档总失败次数阈值 */
        Thresholds(int sameSignatureNudge1, int familyFailureNudge1, int sameSignatureNudge2, int familyFailureNudge2,
            int sameSignatureAbort, int familyFailureAbort, int totalFailureAbort) {
            this(sameSignatureNudge1, familyFailureNudge1,
                Math.max(familyFailureNudge1 + 1, DEFAULT_TOTAL_FAILURE_NUDGE_1), sameSignatureNudge2,
                familyFailureNudge2, Math.max(familyFailureNudge2, DEFAULT_TOTAL_FAILURE_NUDGE_2), sameSignatureAbort,
                familyFailureAbort, totalFailureAbort);
        }

        /** 读取系统属性覆写后的默认阈值配置 */
        static Thresholds defaults() {
            return new Thresholds(DEFAULT_SAME_SIGNATURE_NUDGE_1, DEFAULT_FAMILY_FAILURE_NUDGE_1,
                DEFAULT_TOTAL_FAILURE_NUDGE_1, DEFAULT_SAME_SIGNATURE_NUDGE_2, DEFAULT_FAMILY_FAILURE_NUDGE_2,
                DEFAULT_TOTAL_FAILURE_NUDGE_2, DEFAULT_SAME_SIGNATURE_ABORT, DEFAULT_FAMILY_FAILURE_ABORT,
                DEFAULT_TOTAL_FAILURE_ABORT);
        }
    }

    /** 单轮观测后的分级处置结果：无动作 / 注入纠偏提示 / 熔断中止 */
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

    private final Thresholds thresholds; // 三档引导与熔断阈值配置
    private final ConvergenceGuard convergenceGuard; // 底层收敛守卫（专抓震荡环、墙钟超时与总尝试超限）
    private final Map<String, Integer> sameFileEditsSinceVerify = new LinkedHashMap<>(); // 未跑验证前各文件连续改写次数
    private long editRevision; // 每次改动文件递增的版本号，作为守卫指纹
    private int editsSinceLastFailure; // 上次验证失败之后改过几次代码
    private String lastCommandFamily = ""; // 上次失败的归一化命令族
    private int familyFailureStreak; // 同命令族连续失败次数
    private String lastFailureSignature = ""; // 上次失败的归一化签名
    private int sameSignatureStreak; // 同一失败签名连续出现次数
    private int totalFailuresSincePass; // 自上次合格验证通过以来的累计失败次数
    private long cumulativeFailureWaitMs; // 连续失败链路累计消耗的命令耗时
    private boolean nudge1Issued; // 是否已发过 1 档缩窄诊断提醒
    private boolean nudge2Issued; // 是否已发过 2 档策略重置提醒
    private boolean worktreeSubagentSupported; // 当前环境是否支持隔离 Worktree 子代理做并行猜想
    private String lastFailedCommand = ""; // 最近一次失败的命令文本
    private String lastFailureHeadline = ""; // 最近一次失败摘要首行

    VerificationLoopTracker() {
        this(Thresholds.defaults());
    }

    VerificationLoopTracker(Thresholds thresholds) {
        this(thresholds, DEFAULT_TRACKER_MAX_WALL_CLOCK_MS, System::nanoTime);
    }

    /** 构造追踪器并按同一套中止阈值初始化底层 ConvergenceGuard */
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
        // 1. 清空命令族、失败签名、累计耗时与两档提醒状态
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

        // 2. 清空同文件反复改写计数，并通知底层收敛守卫本段已通过
        sameFileEditsSinceVerify.clear();
        convergenceGuard.recordPass();
    }

    /** 代码修改本身不清除验证失败连击，只记录期间发生过改动。 */
    void observeEdit() {
        editsSinceLastFailure++;
        editRevision++;
        convergenceGuard.onCodeChanged("edit-" + editRevision);
    }

    /** 记录本批内改写次数最高的单个文件及其累计改写次数 */
    private static class ChurnPeak {

        static final ChurnPeak NONE = new ChurnPeak("", 0);

        private final String path; // 改写最频繁的文件路径
        private final int count; // 该文件自上次验证以来的累计改写次数

        private ChurnPeak(String path, int count) {
            this.path = path;
            this.count = count;
        }
    }

    /** 观察一整批并行工具结果：优先响应中止与验证失败引导，其次检查同文件连续无验证改写 */
    Decision observeBatch(List<ToolCall> calls, List<ToolExecutor.Outcome> outcomes, long batchElapsedMs) {
        if (outcomes == null || outcomes.isEmpty()) return Decision.none();
        Decision pending = Decision.none();
        ChurnPeak churn = ChurnPeak.NONE;

        // 1. 逐条记录文件改写与验证结果；遇到中止立刻短路，普通引导保留最新一条
        for (int i = 0; i < outcomes.size(); i++) {
            ToolExecutor.Outcome outcome = outcomes.get(i);
            churn = recordChangedPaths(outcome, churn);
            ToolCall call = calls != null && i < calls.size() ? calls.get(i) : null;
            Decision decision = observeOutcome(call, outcome, batchElapsedMs);
            if (decision.abort()) return decision;
            if (decision.hasGuidance()) pending = decision;
        }

        // 2. 若本批没有触发验证失败引导，但同一文件已连续 5/8 次只改不测，发一次聚焦验证提醒
        if (!pending.hasGuidance() && !churn.path.isEmpty()
            && (churn.count == SAME_FILE_CHURN_NUDGE_1 || churn.count == SAME_FILE_CHURN_NUDGE_2)) {
            return Decision.nudge(buildSameFileChurnGuidance(churn.path, churn.count),
                "同一文件 " + churn.path + " 未验证连续改写 " + churn.count + " 次，提醒合并修改并立即验证");
        }
        return pending;
    }

    /** 累计单次工具结果涉及的改动文件改写次数，并刷新本批改写峰值 */
    private ChurnPeak recordChangedPaths(ToolExecutor.Outcome outcome, ChurnPeak current) {
        if (outcome.changedPaths().isEmpty()) return current;
        observeEdit();

        // 归一化路径后累加每个文件的未验证改写次数，追踪最高频文件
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

    /** 观察单条工具输出中的合格构建/测试检查：只要跑了验证就清同文件改写计数，按成败更新追踪态 */
    Decision observeOutcome(ToolCall call, ToolExecutor.Outcome outcome, long elapsedMs) {
        // 跳过无效、运行中、嵌套沙箱失败或变更追踪不完整的结果，防止噪声污染连击状态
        if (outcome == null || ToolResults.isSkipped(outcome.result())
            || ToolResults.isNestedSandboxFailure(outcome.result())
            || ToolResults.isChangeTrackingIncomplete(outcome.result())
            || outcome.status() == ToolExecutor.OutcomeStatus.RUNNING || outcome.checks().isEmpty()) {
            return Decision.none();
        }

        // 仅采信未过期的合格构建/测试命令；一旦跑了验证就清零同文件未验证改写计数
        List<String> qualifying =
            outcome.checks().stream().filter(Objects::nonNull).filter(check -> !check.contains("→ STALE"))
                .filter(check -> VerificationCheck.classifyCommand(check).qualifies()).toList();
        if (qualifying.isEmpty()) return Decision.none();
        sameFileEditsSinceVerify.clear();

        // 有任意失败就走分级失败处理；全部合格通过才清空连击历史
        String failingCheck = qualifying.stream().filter(VerificationCheck::isFailing).findFirst().orElse(null);
        if (failingCheck != null) return recordFailure(failingCheck, outcome, elapsedMs);
        if (qualifying.stream().allMatch(check -> VerificationCheck.passingKind(check).qualifies())) reset();
        return Decision.none();
    }

    /** 记录一次验证失败并执行三档判定：守卫震荡/超时中止 -> 阈值硬中止 -> 2 档策略重置 -> 1 档缩窄诊断 */
    private Decision recordFailure(String failingCheck, ToolExecutor.Outcome outcome, long elapsedMs) {
        // 1. 提取命令族、失败签名与首行摘要，并刷新三类失败连击计数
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

        // 2. 先过底层 ConvergenceGuard：震荡环、墙钟超时或全生命周期超限直接熔断（注意：不拿 ZERO_EDIT 误杀全量转单测复现）
        ConvergenceGuard.Verdict verdict =
            convergenceGuard.recordFailure(signature, "edit-" + editRevision, lastFailedCommand);
        if (verdict.reason() == ConvergenceGuard.Reason.OSCILLATION_CYCLE
            || verdict.reason() == ConvergenceGuard.Reason.WALL_CLOCK_EXCEEDED
            || verdict.reason() == ConvergenceGuard.Reason.MAX_ATTEMPTS_EXCEEDED) {
            String detail = lastFailureHeadline.isBlank() ? lastFailedCommand : lastFailureHeadline;
            return Decision.abort(verdict.summary() + (detail.isBlank() ? "" : "\n最近失败：" + Texts.oneLine(detail, 180)));
        }

        // 3. 按硬中止 -> 2 档策略重置 -> 1 档诊断引导从重到轻依次判定（触发 2 档时同步标已发 1 档）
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

    /** 生成 1 档温和诊断提示：建议缩窄到单测用例并通读报错，条件允许时附带 Worktree 分支猜想建议 */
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

    /** 拼装 Worktree 并行假设验证提示，引导在隔离分支上试错而不是把当前工作区越改越乱 */
    private String buildWorktreeHypothesisGuidance() {
        String signatureTag = lastFailureSignature.isBlank() ? "unknown" : lastFailureSignature;
        return "[Worktree 分支猜想建议] 同一失败签名（" + signatureTag + "）已连续失败 " + sameSignatureStreak
            + " 次，当前支持隔离 Worktree 子代理：\n"
            + "- 建议用 `spawn_agent(isolation=\"worktree\", ...)` 并行验证 2 个独立替代假设，避免在已污染的当前上下文中继续微调死循环；\n"
            + "- 仅合入实测通过的最小修复，未通过假设分支直接丢弃。";
    }

    /** 判断失败命令是否是 Maven 命令，用来决定 1 档缩窄提示里要不要给 -Dtest 示例 */
    private static boolean isMavenCommand(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        String lower = command.strip().toLowerCase(Locale.ROOT);
        return lower.startsWith("mvn ") || lower.contains(" mvn ") || lower.contains("mvnw");
    }

    /** 拼装同文件连续多次只改不测的提醒文案 */
    private static String buildSameFileChurnGuidance(String path, int count) {
        return "<system-update>\n[同文件反复改写提醒] 你已连续 " + count + " 次修改同一文件（" + path + "）且期间未运行任何构建/测试验证。请先停下来审视整体改动：\n"
            + "1. 若仍需修改，想清最终结构后合并为聚焦的一次编辑，再立即运行定向测试获取真实反馈；\n" + "2. 若核心测试已通过且需求已齐备，停止多余微调并运行最终验证收尾。\n</system-update>";
    }

    /** 生成 2 档策略重置提示：叫停局部微调，要求换思路或精准回退（严禁粗暴 checkout 清光进度） */
    private String buildStrategyResetGuidance(int editsBetween) {
        String worktreeHint = shouldSuggestWorktreeBranching(thresholds.sameSignatureNudge2())
            ? "\n" + buildWorktreeHypothesisGuidance() : "";
        return "<system-update>\n[策略重置要求] 连续 " + totalFailuresSincePass + " 次验证未通过（"
            + (editsBetween > 0 ? "含刚修改后的复测" : "同一问题反复复现") + "）：立即停止局部微调，对照已证伪假设重新核对原始日志与前提条件。\n"
            + "请切换实现/排查策略或仅精准回退误改（保留已验证正确的部分，不要用 git checkout -- 清空全部进度重来），若受环境/外部依赖阻塞则直接向用户汇报。" + worktreeHint
            + "\n</system-update>";
    }

    /** 生成 3 档熔断止损文案，汇总失败连击、耗时与最近失败首行 */
    private String buildAbortMessage() {
        long totalSeconds = cumulativeFailureWaitMs / MILLIS_PER_SECOND;
        String detail = lastFailureHeadline.isBlank() ? lastFailedCommand : lastFailureHeadline;
        return "同一调试链路连续 " + totalFailuresSincePass + " 次验证失败且始终未通过（同签名连击 " + sameSignatureStreak + " 次、累计命令耗时约 "
            + totalSeconds + "s），已自动止损以避免继续空转；当前进度与改动已保留。"
            + (detail.isBlank() ? "" : "\n最近失败：" + Texts.oneLine(detail, 180));
    }

    /** 提取命令族标识（统一斜杠、压平空白并小写），用于统计同类验证命令连败 */
    private static String normalizeCommandFamily(String checkLine) {
        String key = VerificationCheck.commandKey(checkLine);
        return key.replace('\\', '/').replaceAll("\\s+", " ").strip().toLowerCase(Locale.ROOT);
    }

    /** 提不出结构化错误签名时，对检查行做 SHA-256 截断当作兜底签名 */
    private static String normalizeFallbackSignature(String checkLine) {
        String normalized = checkLine == null ? "" : checkLine.replace('\\', '/').replaceAll("\\s+", " ").strip();
        return Sha256.hex(normalized).substring(0, 12);
    }

    /** 从失败摘要中跳过引导头，捞出第一行真正可读的报错标题 */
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
