package com.pilot.core.coordination;

import java.time.Instant;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.pilot.kit.util.Copies;

/**
 * 主动看门狗单次巡检记录，供巡检历史留痕、REST 状态接口与前端面板直接序列化展示。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DelegationPatrolRecord(Instant timestamp, long durationMs, int sweptClaimsAndRequests,
    int deadlocksDetected, int stalledSessionsDetected, int delegationsChecked, int nudgesSent,
    int autoRetriesTriggered, int masterWakeupsTriggered, String summary) {

    public DelegationPatrolRecord {
        Objects.requireNonNull(timestamp, "timestamp must not be null");
        durationMs = Math.max(0L, durationMs);
        sweptClaimsAndRequests = Math.max(0, sweptClaimsAndRequests);
        deadlocksDetected = Math.max(0, deadlocksDetected);
        stalledSessionsDetected = Math.max(0, stalledSessionsDetected);
        delegationsChecked = Math.max(0, delegationsChecked);
        nudgesSent = Math.max(0, nudgesSent);
        autoRetriesTriggered = Math.max(0, autoRetriesTriggered);
        masterWakeupsTriggered = Math.max(0, masterWakeupsTriggered);
        summary = SessionDelegation.truncate(Copies.trimmed(summary), SessionDelegation.MAX_SUMMARY_LENGTH);
    }
}
