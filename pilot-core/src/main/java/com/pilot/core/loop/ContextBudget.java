package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import com.pilot.core.event.ContextCompacted;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelUsage;
import com.pilot.kit.util.Checks;

/**
 * 上下文预算状态机：每次采样前按代价从低到高分四层收缩历史（占位符化 → 首尾截断 → 交接摘要 → 硬裁剪），
 * 解耦 token 预算与字符内存护栏，并通过滞回冷却、失败退避与快速回填熔断保护 KV 前缀缓存
 */
class ContextBudget {

    static final double MIN_TOKEN_SCALE = 0.72; // 端点 usage 动态校准系数下界
    static final double MAX_TOKEN_SCALE = 1.25; // 端点 usage 动态校准系数上界

    private static final double PRUNE_RATIO = 0.82; // 第一层旧输出占位符化与旧图降级起点
    private static final double TRUNCATE_RATIO = 0.87; // 第二层窗口内超长输出首尾截断起点
    private static final double PRE_COMPACT_RATIO = 0.90; // 第三层交接摘要触发起点
    private static final double FORCE_COMPACT_RATIO = 0.94; // 强制多轮压缩阈值
    private static final double HARD_PROTECT_RATIO = 0.95; // 绕过冷却防抖的硬窗保护线
    private static final double TARGET_RATIO = 0.60; // 摘要压缩目标水位
    private static final double DROP_RATIO = 0.96; // 第四层硬裁剪触发线
    private static final double DROP_TARGET_RATIO = 0.72; // 硬裁剪滞回目标水位
    private static final double CIRCUIT_RECOVERY_RATIO = 0.70; // 熔断后恢复自动压缩的低水位线
    private static final double COOLDOWN_STEP_RATIO = 0.16; // 批量清理后的滞回冷却步长
    private static final int PRUNE_KEEP_TOOL_IMAGES = 3; // 第一层清理保留的最近工具截图条数
    private static final int MAX_COMPACT_ROUNDS = 3; // 强制档单次最多连续压缩轮次
    private static final int MAX_CONSECUTIVE_COMPACT_FAILURES = 3; // 连续无收益摘要触发熔断次数
    private static final int RAPID_REFILL_WINDOW_APPLIES = 3; // 压缩后判定快速回填的采样步数窗口
    private static final int MAX_RAPID_REFILLS = 3; // 连续快速回填触发熔断次数
    private static final int MIN_PRUNE_GAP_APPLIES = 3; // 相邻两次第一层清理的最小步数间隔
    private static final long MIN_CALIBRATION_ESTIMATE_TOKENS = 1_000L; // 参与估算比例校准的最小估算 token

    /** 摘要压缩动作抽象，便于脱离 AgentLoop 独立验证退避与熔断策略 */
    @FunctionalInterface
    interface Compactor {
        ContextCompactor.Outcome compact(List<Message> messages, int charBudget, int tokenBudget);
    }

    private final Compactor compactor; // 第三层交接摘要执行器
    private int backoffUntilChars; // 上次无收益压缩后的字符退避水位
    private int backoffUntilTokens; // 上次无收益压缩后的 token 退避水位
    private int consecutiveCompactFailures; // 连续无收益摘要次数
    private int rapidRefillStreak; // 连续快速回填次数
    private int applyIndex; // 累计进入 apply 的采样步数
    private int lastSuccessfulCompactApply = -1; // 最近一次成功摘要对应的步数
    private boolean rapidRefillCounted; // 本轮成功压缩后的回填是否已计入一次
    private boolean compactCircuitOpen; // 摘要熔断开关（开启后仅走本地清理与硬裁剪）
    private int nextPruneChars; // 下一次允许第一层清理的字符冷却线
    private int nextPruneTokens; // 下一次允许第一层清理的 token 冷却线
    private int nextTruncateChars; // 下一次允许第二层截断的字符冷却线
    private int nextTruncateTokens; // 下一次允许第二层截断的 token 冷却线
    private int lastTokenBudget; // 上次生效的 token 预算（用于检测预算变化重置冷却）
    private int lastCharBudget; // 上次生效的字符预算
    private int lastPruneApply = -MIN_PRUNE_GAP_APPLIES; // 最近一次实际执行第一层清理的步数
    private double tokenScale = 1.0; // 本地 token 估算对真实端点 usage 的动态校准倍率
    private boolean tokenScaleCalibrated; // 是否已完成首次精确校准
    private boolean warmPrefixCache; // 端点是否已实测命中热前缀缓存

    ContextBudget(Compactor compactor) {
        this.compactor = Checks.isNotNull(compactor, "摘要压缩器不能为空");
    }

    void setTokenScale(double scale) {
        if (Double.isFinite(scale) && scale > 0.0) {
            this.tokenScale = Math.clamp(scale, MIN_TOKEN_SCALE, MAX_TOKEN_SCALE);
        }
    }

    /** 标记端点是否已实测命中 KV 前缀缓存；命中时在 90% 预压线前保持严格只追加 */
    void setWarmPrefixCache(boolean warm) {
        this.warmPrefixCache = warm;
    }

    void resetTokenScale() {
        this.tokenScale = 1.0;
        this.tokenScaleCalibrated = false;
        this.warmPrefixCache = false;
    }

    /** 用端点返回的精确 inputTokens 动态校准本地估算比例，兼顾缓存保护与防超限 */
    void recordObservedUsage(long estimatedInputTokens, ModelUsage usage) {
        if (usage == null || !usage.exact() || usage.inputTokens() <= 0
            || estimatedInputTokens < MIN_CALIBRATION_ESTIMATE_TOKENS) {
            return;
        }
        double ratio =
            Math.clamp((double)usage.inputTokens() / (double)estimatedInputTokens, MIN_TOKEN_SCALE, MAX_TOKEN_SCALE);
        if (!tokenScaleCalibrated) {
            // 高估直接校准以保护缓存；异常偏高从 1.0 平滑上调，防单次代理计费抖动压垮保留窗
            tokenScale = ratio <= 1.0 ? ratio : Math.clamp(1.0 * 0.6 + ratio * 0.4, MIN_TOKEN_SCALE, MAX_TOKEN_SCALE);
            tokenScaleCalibrated = true;
            return;
        }
        double alpha = 0.35;
        tokenScale = Math.clamp(tokenScale * (1.0 - alpha) + ratio * alpha, MIN_TOKEN_SCALE, MAX_TOKEN_SCALE);
    }

    double tokenScale() {
        return tokenScale;
    }

    /** 单预算兼容入口（字符上限与 token 上限取同值） */
    boolean apply(List<Message> messages, int limit, Consumer<SessionEvent> events) {
        return apply(messages, limit, limit, 0, events, ContextCompactor.observedPrefix(messages));
    }

    boolean apply(List<Message> messages, int limit, Consumer<SessionEvent> events, int observedThrough) {
        return apply(messages, limit, limit, 0, events, observedThrough);
    }

    boolean apply(List<Message> messages, int tokenBudget, int charBudget, int fixedOverheadTokens,
        Consumer<SessionEvent> events, int observedThrough) {
        return apply(messages, tokenBudget, charBudget, fixedOverheadTokens, events, observedThrough, true);
    }

    /**
     * 双预算主入口：低水位与冷却期内严格保持只追加；达到阈值后按层级执行本地清理、摘要压缩或硬裁剪
     */
    boolean apply(List<Message> messages, int tokenBudget, int charBudget, int fixedOverheadTokens,
        Consumer<SessionEvent> events, int observedThrough, boolean preservePrefixForModelCompaction) {
        int boundary = Math.clamp(observedThrough, 1, messages.size());
        applyIndex++;
        int tokensLimit = Math.max(1, tokenBudget);
        int charsLimit = Math.max(1, charBudget);
        int overhead = Math.max(0, fixedOverheadTokens);
        resetCooldownIfBudgetChanged(tokensLimit, charsLimit);

        // 单步大输出直接越过预压线且计划走模型摘要时，若本地清理压不回安全线则保住热前缀直接交由摘要处理
        double preUsage = scaledUsage(messages, charsLimit, tokensLimit, overhead);
        boolean canModelCompact =
            preservePrefixForModelCompaction && !compactCircuitOpen && !inBackoff(messages, overhead);
        boolean deferLocalCleanupForWarmCache = warmPrefixCache && canModelCompact && preUsage < PRE_COMPACT_RATIO;
        boolean compactFirst = canModelCompact && preUsage >= PRE_COMPACT_RATIO
            && (warmPrefixCache || !localCleanupSuffices(messages, tokensLimit, charsLimit, overhead, boundary));
        if (!compactFirst && !deferLocalCleanupForWarmCache) {
            pruneAndTruncate(messages, tokensLimit, charsLimit, overhead, boundary);
        }

        double usage = scaledUsage(messages, charsLimit, tokensLimit, overhead);
        if (usage < PRE_COMPACT_RATIO) {
            updateLowPressureState(usage);
            dropIfOverBudget(messages, charsLimit, tokensLimit, overhead, boundary);
            return false;
        }
        recordRapidRefill();
        if (compactCircuitOpen || inBackoff(messages, overhead)) {
            if (compactFirst) {
                pruneAndTruncate(messages, tokensLimit, charsLimit, overhead, boundary);
            }
            dropIfOverBudget(messages, charsLimit, tokensLimit, overhead, boundary);
            return false;
        }

        // 摘要只替换已观察前缀，同步维护末尾未观察消息数供后续本地清理避让
        int pending = messages.size() - boundary;
        boolean reduced = runCompactionRounds(messages, tokensLimit, charsLimit, overhead, boundary, usage, events);
        boundary = messages.size() - pending;
        if (!reduced && compactFirst) {
            pruneAndTruncate(messages, tokensLimit, charsLimit, overhead, boundary);
        }
        updateCompactionOutcome(messages, overhead, reduced);
        dropIfOverBudget(messages, charsLimit, tokensLimit, overhead, boundary);
        return reduced;
    }

    /** 当前占用 / 预算，取字符与 token 两个口径里更高的比例 */
    static double usage(List<Message> messages, int charBudget, int tokenBudget) {
        return usage(messages, charBudget, tokenBudget, 0);
    }

    static double usage(List<Message> messages, int charBudget, int tokenBudget, int fixedOverheadTokens) {
        double byChars = ContextCompactor.totalChars(messages) / (double)Math.max(1, charBudget);
        double byTokens = (ContextCompactor.estimateTokens(messages) + Math.max(0, fixedOverheadTokens))
            / (double)Math.max(1, tokenBudget);
        return Math.max(byChars, byTokens);
    }

    private void resetCooldownIfBudgetChanged(int tokensLimit, int charsLimit) {
        if (lastTokenBudget == tokensLimit && lastCharBudget == charsLimit) {
            return;
        }
        nextPruneChars = 0;
        nextPruneTokens = 0;
        nextTruncateChars = 0;
        nextTruncateTokens = 0;
        lastTokenBudget = tokensLimit;
        lastCharBudget = charsLimit;
    }

    private void pruneAndTruncate(List<Message> messages, int tokensLimit, int charsLimit, int overhead, int boundary) {
        localCleanup(messages, tokensLimit, charsLimit, overhead, boundary, true);
    }

    /** 只读预演本地清理能否把水位压回预压线以下，不修改真实历史与滞回水位 */
    private boolean localCleanupSuffices(List<Message> messages, int tokensLimit, int charsLimit, int overhead,
        int boundary) {
        List<Message> probe = new ArrayList<>(messages);
        localCleanup(probe, tokensLimit, charsLimit, overhead, boundary, false);
        return scaledUsage(probe, charsLimit, tokensLimit, overhead) < PRE_COMPACT_RATIO;
    }

    private static class PruneStep {

        private final boolean pruned;
        private final int pruneCharsAt;
        private final int pruneTokensAt;
        private final int truncateCharsAt;
        private final int truncateTokensAt;

        private PruneStep(boolean pruned, int pruneCharsAt, int pruneTokensAt, int truncateCharsAt,
            int truncateTokensAt) {
            this.pruned = pruned;
            this.pruneCharsAt = pruneCharsAt;
            this.pruneTokensAt = pruneTokensAt;
            this.truncateCharsAt = truncateCharsAt;
            this.truncateTokensAt = truncateTokensAt;
        }
    }

    /** 第一、二层本地清理：占位符化、旧图降级与超长输出首尾截断 */
    private void localCleanup(List<Message> messages, int tokensLimit, int charsLimit, int overhead, int boundary,
        boolean commit) {
        int charStep = Math.max(1, (int)(charsLimit * COOLDOWN_STEP_RATIO));
        int tokenStep = Math.max(1, (int)(tokensLimit * COOLDOWN_STEP_RATIO));
        PruneStep step = tryFirstLayerPrune(messages, tokensLimit, charsLimit, overhead, boundary, charStep, tokenStep);
        int truncateCharsAt = step.truncateCharsAt;
        int truncateTokensAt = step.truncateTokensAt;
        double usage = scaledUsage(messages, charsLimit, tokensLimit, overhead);
        int curChars = ContextCompactor.totalChars(messages);
        int curTokens = scaledTokens(messages, overhead);
        if (usage >= TRUNCATE_RATIO && (step.pruned || usage >= HARD_PROTECT_RATIO
            || curTokens >= truncateTokensAt || curChars >= truncateCharsAt)) {
            ContextCompactor.truncateLongToolOutputs(messages, boundary);
            truncateCharsAt = ContextCompactor.totalChars(messages) + charStep;
            truncateTokensAt = scaledTokens(messages, overhead) + tokenStep;
        }
        if (!commit) return;
        if (step.pruned) lastPruneApply = applyIndex;
        nextPruneChars = step.pruneCharsAt;
        nextPruneTokens = step.pruneTokensAt;
        nextTruncateChars = truncateCharsAt;
        nextTruncateTokens = truncateTokensAt;
    }

    private PruneStep tryFirstLayerPrune(List<Message> messages, int tokensLimit, int charsLimit, int overhead,
        int boundary, int charStep, int tokenStep) {
        double usage = scaledUsage(messages, charsLimit, tokensLimit, overhead);
        int curChars = ContextCompactor.totalChars(messages);
        int curTokens = scaledTokens(messages, overhead);
        boolean pruneGapElapsed = applyIndex - lastPruneApply >= MIN_PRUNE_GAP_APPLIES;
        boolean due = usage >= PRUNE_RATIO && (usage >= HARD_PROTECT_RATIO
            || (pruneGapElapsed && (curTokens >= nextPruneTokens || curChars >= nextPruneChars)));
        if (!due) return new PruneStep(false, nextPruneChars, nextPruneTokens, nextTruncateChars, nextTruncateTokens);
        int droppedToolImgs = ContextCompactor.dropStaleToolImages(messages, PRUNE_KEEP_TOOL_IMAGES, boundary);
        int droppedUserImgs =
            ContextCompactor.dropStaleUserImages(messages, ContextCompactor.MAX_PINNED_USER_IMAGES, boundary);
        int prunedOutputs =
            ContextCompactor.pruneToolOutputs(messages, unscaleTokens(tokensLimit), charsLimit, boundary);
        boolean pruned = droppedToolImgs > 0 || droppedUserImgs > 0 || prunedOutputs > 0;
        int pruneCharsAt = ContextCompactor.totalChars(messages) + charStep;
        int pruneTokensAt = scaledTokens(messages, overhead) + tokenStep;
        int truncateCharsAt = nextTruncateChars;
        int truncateTokensAt = nextTruncateTokens;
        if (pruned && scaledUsage(messages, charsLimit, tokensLimit, overhead) < TRUNCATE_RATIO) {
            // 同一冷却窗口内已改写前缀并压回安全线：同步推进第二层冷却线，避免数轮后二次击穿缓存
            truncateCharsAt = Math.max(truncateCharsAt, pruneCharsAt);
            truncateTokensAt = Math.max(truncateTokensAt, pruneTokensAt);
        }
        return new PruneStep(pruned, pruneCharsAt, pruneTokensAt, truncateCharsAt, truncateTokensAt);
    }

    private void updateLowPressureState(double usage) {
        backoffUntilChars = 0;
        backoffUntilTokens = 0;
        consecutiveCompactFailures = 0;
        if (usage < CIRCUIT_RECOVERY_RATIO) {
            compactCircuitOpen = false;
            rapidRefillStreak = 0;
            lastSuccessfulCompactApply = -1;
            rapidRefillCounted = false;
        } else if (lastSuccessfulCompactApply > 0
            && applyIndex - lastSuccessfulCompactApply > RAPID_REFILL_WINDOW_APPLIES) {
            rapidRefillStreak = 0;
            lastSuccessfulCompactApply = -1;
            rapidRefillCounted = false;
        }
    }

    private boolean inBackoff(List<Message> messages, int overhead) {
        // 上次摘要无收益后，在上下文再涨 5% 之前不再重复调用摘要模型
        int currentChars = ContextCompactor.totalChars(messages);
        int currentTokens = scaledTokens(messages, overhead);
        return (backoffUntilChars > 0 || backoffUntilTokens > 0) && currentChars < backoffUntilChars
            && currentTokens < backoffUntilTokens;
    }

    private boolean runCompactionRounds(List<Message> messages, int tokensLimit, int charsLimit, int overhead,
        int boundary, double usage, Consumer<SessionEvent> events) {
        int rounds = usage >= FORCE_COMPACT_RATIO ? MAX_COMPACT_ROUNDS : 1;
        int targetChars = Math.max(1, (int)(charsLimit * TARGET_RATIO));
        int targetCalibrated = Math.max(1, (int)(tokensLimit * TARGET_RATIO) - scaledTokens(List.of(), overhead));
        int targetTokens = Math.max(1, unscaleTokens(targetCalibrated));
        boolean reduced = false;
        int end = boundary;
        for (int round = 0; round < rounds; round++) {
            int before = messages.size();
            ContextCompactor.Outcome outcome = compactor.compact(messages.subList(0, end), targetChars, targetTokens);
            end -= before - messages.size();
            if (!outcome.compacted()) {
                break;
            }
            reduced = true;
            events.accept(new ContextCompacted(outcome.coveredMessages(), outcome.charactersBefore(),
                outcome.charactersAfter(), outcome.summary()));
            if (scaledUsage(messages, charsLimit, tokensLimit, overhead) < PRE_COMPACT_RATIO) {
                break;
            }
        }
        return reduced;
    }

    private void updateCompactionOutcome(List<Message> messages, int overhead, boolean reduced) {
        if (reduced) {
            backoffUntilChars = 0;
            backoffUntilTokens = 0;
            consecutiveCompactFailures = 0;
            lastSuccessfulCompactApply = applyIndex;
            rapidRefillCounted = false;
            return;
        }
        int totalChars = ContextCompactor.totalChars(messages);
        int totalTokens = scaledTokens(messages, overhead);
        backoffUntilChars = (int)(totalChars * 1.05) + 1;
        backoffUntilTokens = (int)(totalTokens * 1.05) + 1;
        consecutiveCompactFailures++;
        if (consecutiveCompactFailures >= MAX_CONSECUTIVE_COMPACT_FAILURES) {
            compactCircuitOpen = true;
        }
    }

    private void recordRapidRefill() {
        if (lastSuccessfulCompactApply < 0 || rapidRefillCounted) {
            return;
        }
        int distance = applyIndex - lastSuccessfulCompactApply;
        rapidRefillCounted = true;
        if (distance <= RAPID_REFILL_WINDOW_APPLIES) {
            rapidRefillStreak++;
            if (rapidRefillStreak >= MAX_RAPID_REFILLS) {
                compactCircuitOpen = true;
            }
            return;
        }
        rapidRefillStreak = 0;
        lastSuccessfulCompactApply = -1;
    }

    private int scaledTokens(List<Message> messages, int overhead) {
        long raw = (long)ContextCompactor.estimateTokens(messages) + Math.max(0, overhead);
        if (raw <= 0) {
            return 0;
        }
        return (int)Math.max(1L, Math.min(Integer.MAX_VALUE, Math.round(raw * tokenScale)));
    }

    private int unscaleTokens(int calibratedTokens) {
        if (calibratedTokens <= 0) {
            return 0;
        }
        return (int)Math.max(1L, Math.min(Integer.MAX_VALUE, Math.round(calibratedTokens / tokenScale)));
    }

    private double scaledUsage(List<Message> messages, int charBudget, int tokenBudget, int fixedOverheadTokens) {
        double byChars = ContextCompactor.totalChars(messages) / (double)Math.max(1, charBudget);
        double byTokens = scaledTokens(messages, fixedOverheadTokens) / (double)Math.max(1, tokenBudget);
        return Math.max(byChars, byTokens);
    }

    private void dropIfOverBudget(List<Message> messages, int charBudget, int tokenBudget, int fixedOverheadTokens,
        int boundary) {
        if (scaledUsage(messages, charBudget, tokenBudget, fixedOverheadTokens) < DROP_RATIO) return;
        List<Message> tail = messages.subList(boundary, messages.size());
        int tailChars = ContextCompactor.totalChars(tail);
        int tailTokens = scaledTokens(tail, fixedOverheadTokens);
        int targetChars = Math.max(1, (int)(charBudget * DROP_TARGET_RATIO) - tailChars);
        int targetCalibrated = Math.max(1, (int)(tokenBudget * DROP_TARGET_RATIO) - tailTokens);
        int targetTokens = Math.max(1, unscaleTokens(targetCalibrated));
        ContextCompactor.dropOldestGroups(messages.subList(0, boundary), targetChars, targetTokens);
    }
}
