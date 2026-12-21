package com.pilot.core.loop;

import java.util.List;
import java.util.regex.Pattern;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;

/**
 * 后台状态工具（{@code command_status} / {@code command_logs} / {@code wait_agents}）的重复参数代表“再次观察”，
 * 而不是静态重复读取：只有剥离易变计时行后的观察结果连续不变时才计入停滞，
 * 且窗口有上限，避免模型无限轮询一个不会结束的任务。
 */
final class DynamicPollTracker {
    private static final int MIN_ABORT = 8;
    private static final Pattern VOLATILE_TIMING_LINES =
        Pattern.compile("(?m)^[ \\t]*(?:静默无输出:\\s*\\d+s|耗时\\s*[:：].*|已运行\\s*[:：].*)[ \\t]*\\R?");
    private static final Pattern INLINE_QUIET_SECONDS = Pattern.compile("已连续静默\\s*\\d+s");
    private static final Pattern BLANK_LINE_RUN = Pattern.compile("\\R{2,}");

    private final int remindAt;
    private final int abortAt;
    private String signature;
    private String observation;
    private int unchangedCount;
    private boolean awaiting;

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
            boolean callAwaiting = isAwaitingOutcome(call, outcome);
            stillAwaiting &= callAwaiting;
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

    static String normalizeObservation(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String stripped = VOLATILE_TIMING_LINES.matcher(raw).replaceAll("");
        stripped = INLINE_QUIET_SECONDS.matcher(stripped).replaceAll("已连续静默 <N>s");
        return BLANK_LINE_RUN.matcher(stripped).replaceAll("\n").strip();
    }

    private static boolean dynamicBatch(List<ToolCall> calls) {
        return !calls.isEmpty() && calls.stream().allMatch(call -> ToolNames.COMMAND_STATUS.equals(call.name())
            || ToolNames.COMMAND_LOGS.equals(call.name()) || ToolNames.WAIT_AGENTS.equals(call.name()));
    }

    record Decision(boolean remind, boolean abort, int unchangedCount) {
        static final Decision NONE = new Decision(false, false, 0);
    }
}
