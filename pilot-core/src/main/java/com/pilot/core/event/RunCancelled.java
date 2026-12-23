package com.pilot.core.event;

import com.pilot.kit.util.Checks;

/**
 * 用户取消运行的终态事件，与普通失败区分
 */
public record RunCancelled(String reason) implements SessionEvent {

    public RunCancelled {
        reason = Checks.isNotBlank(reason, "reason 不能为空");
    }

    @Override
    public EventType type() {
        return EventType.RUN_CANCELLED;
    }
}
