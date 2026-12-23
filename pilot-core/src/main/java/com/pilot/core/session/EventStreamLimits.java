package com.pilot.core.session;

import com.pilot.kit.util.Checks;

/**
 * 会话事件流队列、连接数、分页与超时的有界预算配置
 */
public record EventStreamLimits(
        int queueItems,
        long queueBytes,
        long totalBytes,
        int subscribers,
        int subscribersPerSession,
        int pageSize,
        long queueWaitMillis,
        long sendMillis,
        long replayMillis,
        long referenceBytes) {

    public EventStreamLimits {
        Checks.isTrue(queueItems >= 1
                && queueBytes >= 1024
                && totalBytes >= queueBytes
                && subscribers >= 1
                && subscribersPerSession >= 1
                && pageSize >= 1
                && pageSize <= 512
                && queueWaitMillis >= 1
                && sendMillis >= 1
                && replayMillis >= 1
                && referenceBytes >= 512,
                "事件流预算无效");
    }

    public static EventStreamLimits defaults() {
        return new EventStreamLimits(4096, 8L * 1024 * 1024, 128L * 1024 * 1024, 256, 32, 256,
                30_000, 30_000, 300_000, 256 * 1024);
    }
}
