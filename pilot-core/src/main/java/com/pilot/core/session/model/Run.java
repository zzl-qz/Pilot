package com.pilot.core.session.model;

import java.time.Instant;
import java.util.Objects;

import com.pilot.kit.util.Checks;

/** 一次运行的不可变快照；运行进度通过带相同 runId 的事件观察。 */
public record Run(String runId, String sessionId, Instant startedAt) {
    public Run {
        Checks.isTrue(!(runId == null || runId.isBlank()),
            () -> new IllegalArgumentException("runId must not be blank"));
        Checks.isTrue(!(sessionId == null || sessionId.isBlank()),
            () -> new IllegalArgumentException("sessionId must not be blank"));
        Objects.requireNonNull(startedAt, "startedAt must not be null");
    }
}
