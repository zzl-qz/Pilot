package com.pilot.core.memory;

import com.pilot.core.event.EventType;
import com.pilot.core.event.RunSteered;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.memory.PitfallCandidate.Category;
import com.pilot.core.message.ToolNames;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Copies;
import lombok.EqualsAndHashCode;
import lombok.Getter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 纯函数、确定性的失败→修复轨迹蒸馏器
 * <p>
 * 仅从单次运行的事件流中抽取「失败→后续成功」「run.steered 人工纠偏」「[ENV_CONSTRAINT] 环境约束」
 * 三类去重规则候选，绝不执行磁盘写入或自动修改任何用户规则文件。
 */
public final class PitfallDistiller {

    public static final String ENV_CONSTRAINT_MARKER = "[ENV_CONSTRAINT]"; // 环境约束标记前缀
    public static final int MAX_CANDIDATES = 8; // 单次蒸馏最多输出的候选条数

    private static final String EVENT_TOOL = "tool"; // 归一化后的工具调用信号类型
    private static final String EVENT_ENV_CONSTRAINT = "env.constraint"; // 归一化后的环境约束信号类型
    private static final Set<String> READ_ONLY_TOOLS = Set.of(ToolNames.READ_FILE, ToolNames.LIST_DIR,
            ToolNames.GLOB_FILES, ToolNames.SEARCH_TEXT, ToolNames.READ_SYMBOL, ToolNames.IMPACT_RADIUS,
            ToolNames.READ_TOOL_OUTPUT, ToolNames.SEARCH_HISTORY, ToolNames.SEARCH_MEMORY, ToolNames.UPDATE_PLAN);
    private static final Set<String> TRIVIAL_STEERING = Set.of("ok", "okay", "yes", "continue", "go", "好的", "好",
            "继续", "可以", "收到", "没问题", "谢谢");

    private PitfallDistiller() {
    }

    /**
     * 归一化后的单条运行信号，用于解耦事件来源与蒸馏纯函数
     */
    @Getter
    @EqualsAndHashCode
    public static class RunSignal {

        private final String eventType; // 信号事件类型
        private final String toolName; // 关联工具名
        private final String target; // 操作目标或命令摘要
        private final String detail; // 输出摘要或纠偏原文
        private final boolean failure; // 是否代表失败结果

        // 构造单条归一化运行信号
        public RunSignal(String eventType, String toolName, String target, String detail, boolean isFailure) {
            this.eventType = eventType;
            this.toolName = toolName;
            this.target = target;
            this.detail = detail;
            this.failure = isFailure;
        }

        /**
         * 构造工具失败信号
         */
        public static RunSignal toolFailure(String toolName, String target, String detail) {
            return new RunSignal(EVENT_TOOL, Copies.trimmed(toolName), Copies.trimmed(target),
                    Copies.trimmed(detail), true);
        }

        /**
         * 构造工具成功信号
         */
        public static RunSignal toolSuccess(String toolName, String target, String detail) {
            return new RunSignal(EVENT_TOOL, Copies.trimmed(toolName), Copies.trimmed(target),
                    Copies.trimmed(detail), false);
        }

        /**
         * 构造人工纠偏信号
         */
        public static RunSignal runSteered(String userCorrection) {
            return new RunSignal(EventType.RUN_STEERED.wireName(), "", "", Copies.trimmed(userCorrection), false);
        }

        /**
         * 构造环境约束信号
         */
        public static RunSignal envConstraint(String toolName, String detail) {
            return new RunSignal(EVENT_ENV_CONSTRAINT, Copies.trimmed(toolName), "", Copies.trimmed(detail), true);
        }

        public String eventType() {
            return eventType;
        }

        public String toolName() {
            return toolName;
        }

        public String target() {
            return target;
        }

        public String detail() {
            return detail;
        }
    }

    /**
     * 等待后续恢复步骤闭合的最近一次工具失败记录
     */
    @Getter
    private static class PendingFailure {
        private final String toolName; // 失败工具名
        private final String target; // 失败目标摘要
        private final String errorHeadline; // 脱敏后的首行报错摘要
        private final String fixStep; // 期间执行的编辑修复动作

        // 记录一次待闭合的工具失败现场（附带期间执行的修复编辑动作）
        PendingFailure(String toolName, String target, String errorHeadline, String fixStep) {
            this.toolName = toolName;
            this.target = target;
            this.errorHeadline = errorHeadline;
            this.fixStep = fixStep;
        }
    }

    /**
     * 直接从单次运行的 SessionEvent 列表蒸馏去重后的规则候选（纯函数，无副作用）
     */
    public static List<PitfallCandidate> distillEvents(List<SessionEvent> events) {
        if (events == null || events.isEmpty()) {
            return List.of();
        }
        return distillSignals(convertEventsToSignals(events));
    }

    /**
     * 从结构化运行信号流蒸馏去重后的极短规则候选列表（纯函数，确定性排序）
     */
    public static List<PitfallCandidate> distillSignals(List<RunSignal> signals) {
        if (signals == null || signals.isEmpty()) {
            return List.of();
        }

        // 按时间顺序扫一遍信号流：人工纠偏与环境约束直接入池，工具失败则挂起等待后续成功修复闭合
        Map<String, PitfallCandidate> deduplicated = new LinkedHashMap<>();
        PendingFailure pending = null;
        for (RunSignal signal : signals) {
            if (signal == null) {
                continue;
            }
            pending = processSignal(signal, pending, deduplicated);
        }

        // 按证据次数和字典序稳定排序，并截断到单轮最大候选条数
        return deduplicated.values().stream()
                .sorted(PitfallCandidate.DETERMINISTIC_ORDER)
                .limit(MAX_CANDIDATES)
                .toList();
    }

    // 把原始 SessionEvent 列表配对转换成统一的 RunSignal 流（ToolStarted 与 ToolCompleted 按 callId 关联）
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

    // 把单次工具完成事件结合其开始摘要转成工具成功/失败信号
    private static void appendCompletedSignal(ToolStarted started, ToolCompleted completed, List<RunSignal> signals) {
        String toolName = started == null ? "" : Copies.trimmed(started.name());
        String target = started == null ? "" : Copies.trimmed(started.summary());
        String resultSummary = Copies.trimmed(completed.resultSummary());
        signals.add(new RunSignal(EVENT_TOOL, toolName, target, resultSummary, isFailureSummary(resultSummary)));
    }

    // 按信号类别分流：人工纠偏和环境约束直接记候选，普通工具走失败->修复状态机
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

    // 处理工具类信号：只读工具和权限跳过不干扰状态机，失败刷新挂起现场，成功尝试闭合之前的失败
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

    // 用一次工具成功事件推进挂起失败的状态：同工具同目标直接闭合，中间改了文件则记下修复步骤再等复跑通过
    private static PendingFailure resolveRecovery(RunSignal signal, PendingFailure pending,
            Map<String, PitfallCandidate> deduplicated) {
        boolean isSameTool = !pending.getToolName().isEmpty() && pending.getToolName().equals(signal.toolName());
        boolean isSameTarget = pending.getTarget().isEmpty()
                || signal.target().isEmpty()
                || pending.getTarget().equals(signal.target());

        // 1. 同工具同目标直接跑通（例如换了正确参数/路径），立即蒸馏出一条修复规则并清空挂起
        if (isSameTool && isSameTarget) {
            recordRecoveryCandidate(pending, signal, deduplicated);
            return null;
        }

        // 2. 中间执行了文件编辑：记下修复动作，继续等原来的命令/工具复跑通过
        if (ToolNames.FILE_EDITS.contains(signal.toolName())) {
            String fixStep = signal.target().isEmpty() ? signal.toolName() : signal.toolName() + " " + signal.target();
            return new PendingFailure(pending.getToolName(), pending.getTarget(), pending.getErrorHeadline(), fixStep);
        }

        // 有修改记录后，同一个工具终于跑通了，即使目标描述稍有变化也算这次修复生效
        if (isSameTool && !pending.getFixStep().isEmpty()) {
            recordRecoveryCandidate(pending, signal, deduplicated);
            return null;
        }
        return pending;
    }

    // 把之前为什么失败、后来怎样跑通放在一起，作为下次可参考的做法
    private static void recordRecoveryCandidate(PendingFailure pending, RunSignal recovery,
            Map<String, PitfallCandidate> deduplicated) {
        String trigger = pending.getToolName() + " 失败：" + pending.getErrorHeadline();
        String recoveryAction = buildRecoveryAction(pending, recovery);
        String rule = "遇到同类报错时优先" + recoveryAction + "再重试验证";
        upsertCandidate(deduplicated, new PitfallCandidate(Category.FAILURE_RECOVERY, trigger, rule, 1));
    }

    // 拼装可读的修复动作描述：优先引用中间的文件编辑动作，其次引用成功调用的目标摘要
    private static String buildRecoveryAction(PendingFailure pending, RunSignal recovery) {
        if (!pending.getFixStep().isEmpty()) {
            return "经 " + Texts.oneLine(pending.getFixStep(), 60) + " 修复";
        }
        if (!recovery.target().isEmpty()) {
            return "改用 " + Texts.oneLine(recovery.target(), 60);
        }
        return "核对目标原文与参数";
    }

    // 过滤寒暄/提问后，把有实质纠偏内容的用户插话记为 USER_STEERING 候选
    private static void recordSteeringCandidate(String rawInput, Map<String, PitfallCandidate> deduplicated) {
        String cleaned = Texts.oneLine(SecretScrubber.scrub(rawInput), PitfallCandidate.MAX_RULE_CHARS);
        if (isTrivialSteering(cleaned)) {
            return;
        }
        upsertCandidate(deduplicated, new PitfallCandidate(Category.USER_STEERING, "人工纠偏（run.steered）", cleaned, 1));
    }

    // 从带 [ENV_CONSTRAINT] 标记的输出里摘出约束说明，记为 ENV_CONSTRAINT 候选
    private static void recordEnvConstraintCandidate(RunSignal signal, Map<String, PitfallCandidate> deduplicated) {
        String constraintLine = extractEnvConstraintLine(signal.detail());
        if (constraintLine.isBlank()) {
            return;
        }
        String scope = signal.toolName().isBlank() ? "运行环境受限" : signal.toolName() + " 命中环境约束";
        String rule = "遵循环境约束：" + constraintLine;
        upsertCandidate(deduplicated, new PitfallCandidate(Category.ENV_CONSTRAINT, scope, rule, 1));
    }

    // 按归一化指纹去重合并候选，同类规则重复命中时只累加 evidenceCount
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

    // 提取包含 [ENV_CONSTRAINT] 的那一行有效约束正文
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

    // 过滤“好的/继续”这类无信息量短句以及纯提问，避免污染规则候选
    private static boolean isTrivialSteering(String text) {
        return text.length() < 5 || text.endsWith("?") || text.endsWith("？")
                || TRIVIAL_STEERING.contains(text.toLowerCase(Locale.ROOT));
    }

    private static boolean isIgnoredResult(String detail) {
        return detail.contains("PERMISSION_DENIED") || detail.contains("已跳过") || detail.contains("SKIPPED");
    }

    // 根据报错前缀、沙箱拒绝标记和非零退出码粗判工具结果是否失败
    private static boolean isFailureSummary(String summary) {
        String lower = summary.toLowerCase(Locale.ROOT);
        return lower.startsWith("error:") || lower.contains("\nerror:") || lower.contains("[sandbox_denied]")
                || lower.contains("失败") || lower.contains("failed") || hasNonZeroExitCode(lower);
    }

    // 识别英文 "exit <非0>" 或中文 "退出码: <非0>" 两种退出码写法
    private static boolean hasNonZeroExitCode(String lowerText) {
        int exitIndex = lowerText.indexOf("exit ");
        char exitDigit = exitIndex >= 0 && exitIndex + 5 < lowerText.length() ? lowerText.charAt(exitIndex + 5) : 0;
        if (exitDigit >= '1' && exitDigit <= '9') return true;
        int cnExit = lowerText.indexOf("退出码:");
        if (cnExit >= 0) {
            String rest = lowerText.substring(cnExit + 4).stripLeading();
            return !rest.isEmpty() && !rest.startsWith("0");
        }
        return false;
    }

    // 摘取工具输出的第一行非空报错并做脱敏截断，用作规则触发条件
    private static String extractHeadline(String detail) {
        for (String line : detail.lines().toList()) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) {
                return Texts.oneLine(SecretScrubber.scrub(trimmed), 70);
            }
        }
        return "工具执行失败";
    }

    // 折叠连续数字与空白，使不同行号的同类报错合并为同一证据指纹
    private static String normalizeFingerprint(String text) {
        // 把任意连续数字折叠成单个 #，空白压成单空格，避免行号/端口不同导致同类报错无法合并
        StringBuilder normalized = new StringBuilder(text.length());
        boolean inDigits = false;
        for (int i = 0; i < text.length(); i++) {
            char current = Character.toLowerCase(text.charAt(i));
            if (current < '0' || current > '9') {
                inDigits = false;
                normalized.append(Character.isWhitespace(current) ? ' ' : current);
                continue;
            }
            if (!inDigits) {
                normalized.append('#');
                inDigits = true;
            }
        }
        return normalized.toString().strip();
    }
}
