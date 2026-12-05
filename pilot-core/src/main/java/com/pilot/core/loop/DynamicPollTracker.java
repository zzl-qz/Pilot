package com.pilot.core.loop;

import java.util.List;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;

/**
 * 后台状态工具的重复参数代表“再次观察”，而不是静态重复读取：只有结果也连续不变时才计入停滞，
 * 且窗口有上限，避免模型无限轮询一个不会结束的任务。
 */
final class DynamicPollTracker {
    private static final int MIN_ABORT = 8;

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
            boolean callAwaiting =
                outcome.status() == ToolExecutor.OutcomeStatus.RUNNING || (ToolNames.COMMAND_LOGS.equals(call.name())
                    && outcome.result() != null && outcome.result().contains("eof: false"));
            stillAwaiting &= callAwaiting;
            current.append(call.name()).append(':').append(outcome.status()).append(':').append(outcome.result())
                .append('\n');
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

    private static boolean dynamicBatch(List<ToolCall> calls) {
        return !calls.isEmpty() && calls.stream().allMatch(
            call -> ToolNames.COMMAND_STATUS.equals(call.name()) || ToolNames.COMMAND_LOGS.equals(call.name()));
    }

    record Decision(boolean remind, boolean abort, int unchangedCount) {
        static final Decision NONE = new Decision(false, false, 0);
    }
}
