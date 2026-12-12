package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.List;

/** 追踪同一工具调用与结果连续不变或二元交替震荡（A-B-A-B）的次数，用于无进展提醒与中止。 */
final class RepeatState {
    private static final int MAX_WINDOW = 12;

    private record Entry(String signature, List<String> results) {
    }

    private final List<Entry> history = new ArrayList<>();

    int record(String signature, List<ToolExecutor.Outcome> outcomes) {
        List<String> results = outcomes.stream().map(outcome -> normalizeOutcome(outcome.result())).toList();
        history.add(new Entry(signature, results));
        if (history.size() > MAX_WINDOW) {
            history.removeFirst();
        }
        int consecutive = consecutiveTailCount();
        int oscillation = alternatingPairCount();
        return Math.max(consecutive, oscillation);
    }

    void reset() {
        history.clear();
    }

    private int consecutiveTailCount() {
        Entry last = history.getLast();
        int streak = 0;
        for (int i = history.size() - 1; i >= 0; i--) {
            if (!last.equals(history.get(i))) {
                break;
            }
            streak++;
        }
        return streak;
    }

    private int alternatingPairCount() {
        int n = history.size();
        if (n < 4) {
            return 0;
        }
        Entry b = history.get(n - 1);
        Entry a = history.get(n - 2);
        if (a.equals(b)) {
            return 0;
        }
        int cycles = 0;
        for (int idx = n - 2; idx >= 0; idx -= 2) {
            if (!a.equals(history.get(idx)) || !b.equals(history.get(idx + 1))) {
                break;
            }
            cycles++;
        }
        return cycles >= 2 ? cycles : 0;
    }

    private static String normalizeOutcome(String result) {
        if (result == null) {
            return "";
        }
        int hint = result.indexOf("\n\n[自纠偏提示]");
        return hint >= 0 ? result.substring(0, hint) : result;
    }
}
