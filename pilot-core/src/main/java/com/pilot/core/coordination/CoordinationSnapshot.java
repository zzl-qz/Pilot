package com.pilot.core.coordination;

import java.util.List;

import com.pilot.kit.util.Copies;

/**
 * 协调状态的不可变快照：查询接口返回它，持久化也只落这一份。
 *
 * <p>只包含协调数据本身，不含沙箱改动、仲裁报告和事件正文。
 */
public record CoordinationSnapshot(String projectId, List<CoordinationSessionView> sessions,
    List<CoordinationClaim> claims, List<CoordinationRequest> requests, List<CoordinationHandoff> handoffs,
    List<CoordinationAlert> alerts) {

    public CoordinationSnapshot(String projectId, List<CoordinationSessionView> sessions,
        List<CoordinationClaim> claims, List<CoordinationRequest> requests, List<CoordinationHandoff> handoffs) {
        this(projectId, sessions, claims, requests, handoffs, List.of());
    }

    public CoordinationSnapshot {
        sessions = Copies.list(sessions);
        claims = Copies.list(claims);
        requests = Copies.list(requests);
        handoffs = Copies.list(handoffs);
        alerts = Copies.list(alerts);
    }

    public static CoordinationSnapshot empty() {
        return new CoordinationSnapshot(null, List.of(), List.of(), List.of(), List.of(), List.of());
    }
}
