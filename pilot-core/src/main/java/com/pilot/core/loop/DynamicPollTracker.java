package com.pilot.core.loop;

import java.util.List;
import java.util.regex.Pattern;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;

/**
 * 后台动态状态轮询追踪器（command_status / command_logs / wait_agents）：
 * 剥离易变计时行后比较连续观察是否停滞，在有界窗口内提醒或暂停高频轮询
 */
class DynamicPollTracker {

    private static final int MIN_ABORT = 8; // 动态轮询连续无变化触发中止的最小阈值
    private static final Pattern VOLATILE_TIMING_LINES =
        Pattern.compile("(?m)^[ \\t]*(?:静默无输出:\\s*\\d+s|耗时\\s*[:：].*|已运行\\s*[:：].*)[ \\t]*\\R?");
    private static final Pattern INLINE_QUIET_SECONDS = Pattern.compile("已连续静默\\s*\\d+s");
    private static final Pattern BLANK_LINE_RUN = Pattern.compile("\\R{2,}");

    record Decision(boolean remind, boolean abort, int unchangedCount) {
        static final Decision NONE = new Decision(false, false, 0);
    }

    private final int remindAt; // 连续无变化达到该次数时发出提醒
    private final int abortAt; // 连续无变化达到该次数时触发暂停中止
    private String signature; // 最近一次动态轮询批次签名
    private String observation; // 归一化后的最近一次动态观察快照
    private int unchangedCount; // 相同观察连续出现次数
    private boolean awaiting; // 当前是否处于等待中的动态轮询序列

    DynamicPollTracker(int remindAt, int ordinaryAbortAt) {
        this.remindAt = remindAt;
        long expanded = Math.max(MIN_ABORT, ordinaryAbortAt * 2L);
        this.abortAt = (int)Math.min(Integer.MAX_VALUE, expanded);
    }

    boolean canObserveAgain(String nextSignature, List<ToolCall> calls) {
        return awaiting && nextSignature.equals(signature) && dynamicBatch(calls);
    }

    Decision observe(String currentSignature, List<ToolCall> calls, List<ToolExecutor.Outcome> outcomes) {
        if (!dynamicBatch(calls) || outcomes.size() != calls.size()) {
            reset();
            return Decision.NONE;
        }

        boolean stillAwaiting = true;
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < calls.size(); i++) {
            ToolCall call = calls.get(i);
            ToolExecutor.Outcome outcome = outcomes.get(i);
            stillAwaiting &= isAwaitingOutcome(call, outcome);
            current.append(call.name()).append(':').append(outcome.status()).append(':')
                .append(normalizeObservation(outcome.result())).append('\n');
        }
        if (!stillAwaiting) {
            reset();
            return Decision.NONE;
        }

        String currentObservation = current.toString();
        if (currentSignature.equals(signature) && currentObservation.equals(observation)) {
            unchangedCount++;
        } else {
            unchangedCount = 1;
        }
        signature = currentSignature;
        observation = currentObservation;
        awaiting = true;
        return new Decision(remindAt > 0 && unchangedCount == remindAt, unchangedCount >= abortAt, unchangedCount);
    }

    void reset() {
        signature = null;
        observation = null;
        unchangedCount = 0;
        awaiting = false;
    }

    static String normalizeObservation(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String stripped = VOLATILE_TIMING_LINES.matcher(raw).replaceAll("");
        stripped = INLINE_QUIET_SECONDS.matcher(stripped).replaceAll("已连续静默 <N>s");
        return BLANK_LINE_RUN.matcher(stripped).replaceAll("\n").strip();
    }

    private static boolean isAwaitingOutcome(ToolCall call, ToolExecutor.Outcome outcome) {
        if (outcome.status() == ToolExecutor.OutcomeStatus.RUNNING) {
            return true;
        }
        String text = outcome.result();
        if (text == null) {
            return false;
        }
        if (ToolNames.COMMAND_LOGS.equals(call.name())) {
            return text.contains("eof: false");
        }
        if (ToolNames.WAIT_AGENTS.equals(call.name())) {
            return text.contains("仍在运行") || text.contains("状态：running") || text.contains("状态: RUNNING");
        }
        return false;
    }

    private static boolean dynamicBatch(List<ToolCall> calls) {
        return !calls.isEmpty() && calls.stream().allMatch(call -> ToolNames.COMMAND_STATUS.equals(call.name())
            || ToolNames.COMMAND_LOGS.equals(call.name()) || ToolNames.WAIT_AGENTS.equals(call.name()));
    }
}
