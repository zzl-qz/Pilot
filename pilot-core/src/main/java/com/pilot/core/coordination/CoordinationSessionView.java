package com.pilot.core.coordination;

import java.time.Instant;

/**
 * 协调范围内的单条会话视图：包含运行时在线状态、最近活动时间与看门狗静默停滞标记
 */
public record CoordinationSessionView(String sessionId, String title, String status, String workspace, boolean online,
    boolean archived, Instant lastActivityAt, boolean stalled) {

    public CoordinationSessionView(String sessionId, String title, String status, String workspace, boolean online,
        boolean archived) {
        this(sessionId, title, status, workspace, online, archived, null, false);
    }
}
