package com.pilot.core.coordination;

import java.util.List;

import com.pilot.kit.util.Copies;

/**
 * 协调看门狗发现的结构化风险告警：互等死锁（DEADLOCK）或等待目标疑似停滞/已终止（STALLED_DEPENDENCY）
 */
public record CoordinationAlert(String kind, List<String> sessionIds, String summary) {

    public static final String DEADLOCK = "DEADLOCK"; // 互等死锁告警类型
    public static final String STALLED_DEPENDENCY = "STALLED_DEPENDENCY"; // 等待目标停滞或终止告警类型

    /** 规范化告警类型、文案并冻结涉及的会话列表 */
    public CoordinationAlert {
        kind = Copies.trimmed(kind);
        sessionIds = Copies.list(sessionIds);
        summary = Copies.trimmed(summary);
    }
}
