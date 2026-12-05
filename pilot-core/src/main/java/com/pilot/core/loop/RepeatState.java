package com.pilot.core.loop;

import java.util.List;

/** 追踪同一工具调用与结果连续不变的次数，用于无进展提醒与中止。 */
final class RepeatState {
    private String lastSignature;
    private List<String> lastOutcomes = List.of();
    private int count;

    int record(String signature, List<ToolExecutor.Outcome> outcomes) {
        List<String> results = outcomes.stream().map(outcome -> normalizeOutcome(outcome.result())).toList();
        count = signature.equals(lastSignature) && results.equals(lastOutcomes) ? count + 1 : 1;
        lastSignature = signature;
        lastOutcomes = results;
        return count;
    }

    void reset() {
        lastSignature = null;
        lastOutcomes = List.of();
        count = 0;
    }

    private static String normalizeOutcome(String result) {
        if (result == null) {
            return "";
        }
        int hint = result.indexOf("\n\n[自纠偏提示]");
        return hint >= 0 ? result.substring(0, hint) : result;
    }
}
