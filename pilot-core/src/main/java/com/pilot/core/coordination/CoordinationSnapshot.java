package com.pilot.core.coordination;

import java.util.List;

import com.pilot.kit.util.Copies;

/**
 * 协调状态的不可变快照：供查询接口返回与持久化落盘，仅包含协调数据本身
 */
public record CoordinationSnapshot(String projectId, List<CoordinationSessionView> sessions,
    List<CoordinationClaim> claims, List<CoordinationRequest> requests, List<CoordinationHandoff> handoffs,
    List<CoordinationAlert> alerts) {

    public CoordinationSnapshot(String projectId, List<CoordinationSessionView> sessions,
        List<CoordinationClaim> claims, List<CoordinationRequest> requests, List<CoordinationHandoff> handoffs) {
        this(projectId, sessions, claims, requests, handoffs, List.of());
    }

    /** 冻结所有协调子列表，避免快照读出后被外部改动 */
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
