// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.memory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.pilot.core.event.EventType;
import com.pilot.core.event.RunSteered;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.memory.PitfallCandidate.Category;
import com.pilot.core.message.ToolNames;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;

/**
 * 纯函数、确定性的失败→修复轨迹蒸馏器。
 *
 * <p>仅从单次运行的事件流中抽取「失败→后续成功」「{@code run.steered} 人工纠偏」「{@code [ENV_CONSTRAINT]} 环境约束」
 * 三类去重规则候选，绝不执行磁盘写入或自动修改任何用户规则文件。
 */
public final class PitfallDistiller {
    public static final String ENV_CONSTRAINT_MARKER = "[ENV_CONSTRAINT]";
    public static final int MAX_CANDIDATES = 8;

    private static final String EVENT_TOOL = "tool";
    private static final String EVENT_ENV_CONSTRAINT = "env.constraint";
    private static final Set<String> READ_ONLY_TOOLS = Set.of(ToolNames.READ_FILE, ToolNames.LIST_DIR,
        ToolNames.GLOB_FILES, ToolNames.SEARCH_TEXT, ToolNames.READ_SYMBOL, ToolNames.IMPACT_RADIUS,
        ToolNames.READ_TOOL_OUTPUT, ToolNames.SEARCH_HISTORY, ToolNames.SEARCH_MEMORY, ToolNames.UPDATE_PLAN);
    private static final Set<String> TRIVIAL_STEERING =
        Set.of("ok", "okay", "yes", "continue", "go", "好的", "好", "继续", "可以", "收到", "没问题", "谢谢");

    private PitfallDistiller() {
    }

    /** 归一化后的单条运行信号，用于解耦事件来源与蒸馏纯函数。 */
    public record RunSignal(String eventType, String toolName, String target, String detail, boolean isFailure) {
        /** 构造工具失败信号。示例：{@code RunSignal.toolFailure("edit_file", "App.java", "ERROR: 未找到匹配");} */
        public static RunSignal toolFailure(String toolName, String target, String detail) {
            return new RunSignal(EVENT_TOOL, safeText(toolName), safeText(target), safeText(detail), true);
        }

        /** 构造工具成功信号。示例：{@code RunSignal.toolSuccess("edit_file", "App.java", "已修改");} */
        public static RunSignal toolSuccess(String toolName, String target, String detail) {
            return new RunSignal(EVENT_TOOL, safeText(toolName), safeText(target), safeText(detail), false);
        }

        /** 构造人工纠偏信号。示例：{@code RunSignal.runSteered("不要修改公共接口签名，仅改内部实现");} */
        public static RunSignal runSteered(String userCorrection) {
            return new RunSignal(EventType.RUN_STEERED.wireName(), "", "", safeText(userCorrection), false);
        }

        /** 构造环境约束信号。示例：{@code RunSignal.envConstraint("run_command", "[ENV_CONSTRAINT] 沙箱禁用外网");} */
        public static RunSignal envConstraint(String toolName, String detail) {
            return new RunSignal(EVENT_ENV_CONSTRAINT, safeText(toolName), "", safeText(detail), true);
        }
    }

    /**
     * 直接从单次运行的 {@link SessionEvent} 列表蒸馏去重后的规则候选（纯函数，无副作用）。
     *
     * <p>示例：{@code List<PitfallCandidate> list = PitfallDistiller.distillEvents(events);}
     */
    public static List<PitfallCandidate> distillEvents(List<SessionEvent> events) {
        if (events == null || events.isEmpty()) {
            return List.of();
        }
        List<RunSignal> signals = convertEventsToSignals(events);
        return distillSignals(signals);
    }

    /**
     * 从结构化运行信号流蒸馏去重后的极短规则候选列表（纯函数，确定性排序）。
     *
     * <p>示例：{@code List<PitfallCandidate> list = PitfallDistiller.distillSignals(signals);}
     */
    public static List<PitfallCandidate> distillSignals(List<RunSignal> signals) {
        if (signals == null || signals.isEmpty()) {
            return List.of();
        }
        Map<String, PitfallCandidate> deduplicated = new LinkedHashMap<>();
        PendingFailure pending = null;
        for (RunSignal signal : signals) {
            if (signal == null) {
                continue;
            }
            pending = processSignal(signal, pending, deduplicated);
        }
        return deduplicated.values().stream().sorted(PitfallCandidate.DETERMINISTIC_ORDER).limit(MAX_CANDIDATES)
            .toList();
    }

    private static List<RunSignal> convertEventsToSignals(List<SessionEvent> events) {
        Map<String, ToolStarted> startedByCall = new LinkedHashMap<>();
        List<RunSignal> signals = new ArrayList<>();
        for (SessionEvent event : events) {
            if (event instanceof ToolStarted started) {
                startedByCall.put(started.callId(), started);
            } else if (event instanceof ToolCompleted completed) {
                appendCompletedSignal(startedByCall.remove(completed.callId()), completed, signals);
            } else if (event instanceof RunSteered steered) {
                signals.add(RunSignal.runSteered(steered.input()));
            }
        }
        return signals;
    }

    private static void appendCompletedSignal(ToolStarted started, ToolCompleted completed, List<RunSignal> signals) {
        String toolName = started == null ? "" : safeText(started.name());
        String target = started == null ? "" : safeText(started.summary());
        String resultSummary = safeText(completed.resultSummary());
        boolean isFailed = isFailureSummary(resultSummary);
        signals.add(new RunSignal(EVENT_TOOL, toolName, target, resultSummary, isFailed));
    }

    private static PendingFailure processSignal(RunSignal signal, PendingFailure pending,
        Map<String, PitfallCandidate> deduplicated) {
        if (EventType.RUN_STEERED.wireName().equals(signal.eventType())) {
            recordSteeringCandidate(signal.detail(), deduplicated);
            return pending;
        }
        if (isEnvConstraintSignal(signal)) {
            recordEnvConstraintCandidate(signal, deduplicated);
            return pending;
        }
        return processToolSignal(signal, pending, deduplicated);
    }

    private static PendingFailure processToolSignal(RunSignal signal, PendingFailure pending,
        Map<String, PitfallCandidate> deduplicated) {
        if (READ_ONLY_TOOLS.contains(signal.toolName()) || isIgnoredResult(signal.detail())) {
            return pending;
        }
        if (signal.isFailure()) {
            return new PendingFailure(signal.toolName(), signal.target(), extractHeadline(signal.detail()), "");
        }
        if (pending == null) {
            return null;
        }
        return resolveRecovery(signal, pending, deduplicated);
    }

    private static PendingFailure resolveRecovery(RunSignal signal, PendingFailure pending,
        Map<String, PitfallCandidate> deduplicated) {
        boolean isSameTool = !pending.toolName().isEmpty() && pending.toolName().equals(signal.toolName());
        boolean isSameTarget =
            pending.target().isEmpty() || signal.target().isEmpty() || pending.target().equals(signal.target());
        if (isSameTool && isSameTarget) {
            recordRecoveryCandidate(pending, signal, deduplicated);
            return null;
        }
        if (ToolNames.FILE_EDITS.contains(signal.toolName())) {
            String fixStep = signal.target().isEmpty() ? signal.toolName() : signal.toolName() + " " + signal.target();
            return new PendingFailure(pending.toolName(), pending.target(), pending.errorHeadline(), fixStep);
        }
        if (isSameTool && !pending.fixStep().isEmpty()) {
            recordRecoveryCandidate(pending, signal, deduplicated);
            return null;
        }
        return pending;
    }

    private static void recordRecoveryCandidate(PendingFailure pending, RunSignal recovery,
        Map<String, PitfallCandidate> deduplicated) {
        String trigger = pending.toolName() + " 失败：" + pending.errorHeadline();
        String recoveryAction = buildRecoveryAction(pending, recovery);
        String rule = "遇到同类报错时优先" + recoveryAction + "再重试验证";
        upsertCandidate(deduplicated, new PitfallCandidate(Category.FAILURE_RECOVERY, trigger, rule, 1));
    }

    private static String buildRecoveryAction(PendingFailure pending, RunSignal recovery) {
        if (!pending.fixStep().isEmpty()) {
            return "经 " + Texts.oneLine(pending.fixStep(), 60) + " 修复";
        }
        if (!recovery.target().isEmpty()) {
            return "改用 " + Texts.oneLine(recovery.target(), 60);
        }
        return "核对目标原文与参数";
    }

    private static void recordSteeringCandidate(String rawInput, Map<String, PitfallCandidate> deduplicated) {
        String cleaned = Texts.oneLine(SecretScrubber.scrub(rawInput), PitfallCandidate.MAX_RULE_CHARS);
        if (isTrivialSteering(cleaned)) {
            return;
        }
        PitfallCandidate candidate = new PitfallCandidate(Category.USER_STEERING, "人工纠偏（run.steered）", cleaned, 1);
        upsertCandidate(deduplicated, candidate);
    }

    private static void recordEnvConstraintCandidate(RunSignal signal, Map<String, PitfallCandidate> deduplicated) {
        String constraintLine = extractEnvConstraintLine(signal.detail());
        if (constraintLine.isBlank()) {
            return;
        }
        String scope = signal.toolName().isBlank() ? "运行环境受限" : signal.toolName() + " 命中环境约束";
        String rule = "遵循环境约束：" + constraintLine;
        upsertCandidate(deduplicated, new PitfallCandidate(Category.ENV_CONSTRAINT, scope, rule, 1));
    }

    private static void upsertCandidate(Map<String, PitfallCandidate> deduplicated, PitfallCandidate candidate) {
        if (candidate.triggerCondition().isBlank() || candidate.suggestedRule().isBlank()) {
            return;
        }
        String dedupKey = candidate.category().wireName() + "|" + normalizeFingerprint(candidate.triggerCondition())
            + "|" + normalizeFingerprint(candidate.suggestedRule());
        PitfallCandidate existing = deduplicated.get(dedupKey);
        deduplicated.put(dedupKey, existing == null ? candidate : existing.withAddedEvidence(1));
    }

    private static boolean isEnvConstraintSignal(RunSignal signal) {
        return EVENT_ENV_CONSTRAINT.equals(signal.eventType()) || signal.detail().contains(ENV_CONSTRAINT_MARKER);
    }

    private static String extractEnvConstraintLine(String detail) {
        for (String line : detail.lines().toList()) {
            int markerIndex = line.indexOf(ENV_CONSTRAINT_MARKER);
            if (markerIndex >= 0) {
                String stripped = line.substring(markerIndex + ENV_CONSTRAINT_MARKER.length()).strip();
                return stripped.isEmpty() ? line.strip() : stripped;
            }
        }
        return detail.strip();
    }

    private static boolean isTrivialSteering(String text) {
        return text.length() < 5 || text.endsWith("?") || text.endsWith("？")
            || TRIVIAL_STEERING.contains(text.toLowerCase(Locale.ROOT));
    }

    private static boolean isIgnoredResult(String detail) {
        return detail.contains("PERMISSION_DENIED") || detail.contains("已跳过") || detail.contains("SKIPPED");
    }

    private static boolean isFailureSummary(String summary) {
        String lower = summary.toLowerCase(Locale.ROOT);
        return lower.startsWith("error:") || lower.contains("\nerror:") || lower.contains("[sandbox_denied]")
            || lower.contains("失败") || lower.contains("failed") || hasNonZeroExitCode(lower);
    }

    private static boolean hasNonZeroExitCode(String lowerText) {
        int exitIndex = lowerText.indexOf("exit ");
        if (exitIndex >= 0 && exitIndex + 5 < lowerText.length()) {
            char digit = lowerText.charAt(exitIndex + 5);
            if (digit >= '1' && digit <= '9') {
                return true;
            }
        }
        int cnExit = lowerText.indexOf("退出码:");
        if (cnExit >= 0) {
            String rest = lowerText.substring(cnExit + 4).stripLeading();
            return !rest.isEmpty() && !rest.startsWith("0");
        }
        return false;
    }

    private static String extractHeadline(String detail) {
        for (String line : detail.lines().toList()) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) {
                return Texts.oneLine(SecretScrubber.scrub(trimmed), 70);
            }
        }
        return "工具执行失败";
    }

    private static String normalizeFingerprint(String text) {
        StringBuilder normalized = new StringBuilder(text.length());
        boolean inDigits = false;
        for (int i = 0; i < text.length(); i++) {
            char current = Character.toLowerCase(text.charAt(i));
            if (current >= '0' && current <= '9') {
                if (!inDigits) {
                    normalized.append('#');
                    inDigits = true;
                }
            } else {
                inDigits = false;
                normalized.append(Character.isWhitespace(current) ? ' ' : current);
            }
        }
        return normalized.toString().strip();
    }

    private static String safeText(String rawText) {
        return rawText == null ? "" : rawText.strip();
    }

    private record PendingFailure(String toolName, String target, String errorHeadline, String fixStep) {
    }
}
