package com.pilot.core.event;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 自动续跑事件：上一轮因步数或预算触顶结束，满足条件后自动衔接下一轮
 */
public record RunContinued(int attempt, int maxAttempts, String reason) implements SessionEvent {

    public RunContinued {
        Checks.isTrue(attempt >= 1 && maxAttempts >= 1, "attempt 与 maxAttempts 必须大于等于 1");
        reason = Copies.text(reason);
    }

    @Override
    public EventType type() {
        return EventType.RUN_CONTINUED;
    }
}
