package com.pilot.core.coordination;

import java.util.List;

import com.pilot.kit.util.Copies;

/**
 * 协调看门狗发现的结构化风险告警：互等死锁（{@code DEADLOCK}）或等待目标疑似停滞/已终止（{@code STALLED_DEPENDENCY}）。
 */
public record CoordinationAlert(String kind, List<String> sessionIds, String summary) {
    public static final String DEADLOCK = "DEADLOCK";
    public static final String STALLED_DEPENDENCY = "STALLED_DEPENDENCY";

    public CoordinationAlert {
        kind = Copies.trimmed(kind);
        sessionIds = Copies.list(sessionIds);
        summary = Copies.trimmed(summary);
    }
}
