package com.pilot.core.event;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 模型请求暂时失败后的重试通知事件（预算相关字段未知时为 null，remainingMs 为 -1 表示无上限）
 */
public record RunRetrying(
        int attempt,
        long delayMs,
        String reason,
        Long elapsedMs,
        Long remainingMs,
        Integer maxAttempts) implements SessionEvent {

    public RunRetrying {
        Checks.isTrue(attempt >= 1, "attempt 必须大于等于 1");
        Checks.isTrue(delayMs >= 0, "delayMs 不能为负数");
        reason = Copies.text(reason);
    }

    /**
     * 兼容不携带重试预算信息的历史调用
     */
    public RunRetrying(int attempt, long delayMs, String reason) {
        this(attempt, delayMs, reason, null, null, null);
    }

    @Override
    public EventType type() {
        return EventType.RUN_RETRYING;
    }
}
