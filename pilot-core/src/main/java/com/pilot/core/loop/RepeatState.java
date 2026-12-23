package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.List;

import lombok.EqualsAndHashCode;
import lombok.Getter;

/**
 * 重复工具调用追踪器：统计连续相同调用与结果或二元交替震荡（A-B-A-B）次数，支撑无进展提醒与熔断
 */
class RepeatState {

    private static final int MAX_WINDOW = 12; // 滑动历史窗口最大轮数

    /**
     * 单轮工具调用签名与归一化结果快照
     */
    @Getter
    @EqualsAndHashCode
    private static class Entry {

        private final String signature; // 本轮工具批次签名
        private final List<String> results; // 剥离自纠偏后缀后的结果列表

        private Entry(String signature, List<String> results) {
            this.signature = signature;
            this.results = results;
        }
    }

    private final List<Entry> history = new ArrayList<>(); // 最近调用滑动窗口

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
