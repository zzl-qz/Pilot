package com.pilot.core.event;

import com.pilot.kit.util.Checks;

import java.time.Instant;

/**
 * 事件信封：所有 SSE 推送与事件存储的统一包装单元（sequence 从 1 开始单调递增）
 */
public record EventEnvelope(
        long sequence,
        Instant timestamp,
        String type,
        String sessionId,
        String runId,
        SessionEvent payload,
        int version,
        String previewId,
        Long previewOffset) {

    public EventEnvelope(
            long sequence,
            Instant timestamp,
            String type,
            String sessionId,
            String runId,
            SessionEvent payload,
            int version) {
        this(sequence, timestamp, type, sessionId, runId, payload, version, null, null);
    }

    public EventEnvelope(
            long sequence,
            Instant timestamp,
            String type,
            String sessionId,
            String runId,
            SessionEvent payload) {
        this(sequence, timestamp, type, sessionId, runId, payload, 1);
    }

    // 强制校验信封必填元数据，且外层 type 必须和 payload 自报的协议名一致，防止发错事件类型
    public EventEnvelope {
        Checks.isTrue(sequence >= 1, "sequence 必须大于等于 1，实际为 " + sequence);
        Checks.isNotNull(timestamp, "timestamp 不能为空");
        Checks.isNotBlank(type, "type 不能为空");
        Checks.isNotBlank(sessionId, "sessionId 不能为空");
        Checks.isNotBlank(runId, "runId 不能为空");
        Checks.isNotNull(payload, "payload 不能为空");
        Checks.isTrue(version >= 1, "version 必须大于等于 1，实际为 " + version);
        Checks.isTrue(type.equals(payload.type().wireName()), "type 必须与 payload 的事件类型一致");
    }

    // 按 payload 自动填好 wireName 和默认版本号 v1
    public static EventEnvelope of(
            long sequence, Instant timestamp, String sessionId, String runId, SessionEvent payload) {
        Checks.isNotNull(payload, "payload 不能为空");
        return new EventEnvelope(sequence, timestamp, payload.type().wireName(), sessionId, runId, payload, 1);
    }
}
