package com.pilot.core.session.model;

import com.pilot.kit.util.Checks;

import java.time.Instant;

/**
 * 一次运行的不可变快照（运行进度通过带相同 runId 的事件流观察）
 */
public record Run(String runId, String sessionId, Instant startedAt) {

    public Run {
        Checks.isNotBlank(runId, "runId 不能为空");
        Checks.isNotBlank(sessionId, "sessionId 不能为空");
        // 单测契约要求 startedAt 缺失时抛出 NullPointerException
        Checks.isNotNull(startedAt, () -> new NullPointerException("startedAt 不能为空"));
    }
}
