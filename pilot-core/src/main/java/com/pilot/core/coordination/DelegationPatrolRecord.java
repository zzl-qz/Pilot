package com.pilot.core.coordination;

import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 主动看门狗单次巡检记录，供巡检历史留痕、REST 状态接口与前端面板序列化展示
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DelegationPatrolRecord(Instant timestamp, long durationMs, int sweptClaimsAndRequests,
    int deadlocksDetected, int stalledSessionsDetected, int delegationsChecked, int nudgesSent,
    int autoRetriesTriggered, int masterWakeupsTriggered, String summary) {

    /** 校验巡检时间非空，对各项计数做非负兜底并截断过长摘要 */
    public DelegationPatrolRecord {
        Checks.isNotNull(timestamp, "timestamp 不能为空");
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
