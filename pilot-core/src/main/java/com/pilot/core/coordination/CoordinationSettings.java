package com.pilot.core.coordination;

import java.time.Clock;
import java.time.Duration;

/**
 * 协调服务的运行时设置：收口在线状态来源、时钟、占用/交接/请求租约时长与静默停滞判定阈值
 */
public record CoordinationSettings(SessionPresence presence, Clock clock, Duration claimTtl, Duration handoffTtl,
    Duration requestTtl, Duration stallTimeout) {

    public CoordinationSettings(SessionPresence presence, Clock clock, Duration claimTtl, Duration handoffTtl) {
        this(presence, clock, claimTtl, handoffTtl, SessionCoordinationService.DEFAULT_REQUEST_TTL,
            SessionCoordinationService.DEFAULT_STALL_TIMEOUT);
    }

    public CoordinationSettings {
        presence = presence == null ? SessionPresence.NONE : presence;
        clock = clock == null ? Clock.systemUTC() : clock;
        claimTtl = claimTtl == null ? SessionCoordinationService.DEFAULT_CLAIM_TTL : claimTtl;
        handoffTtl = handoffTtl == null ? SessionCoordinationService.DEFAULT_HANDOFF_TTL : handoffTtl;
        requestTtl = requestTtl == null ? SessionCoordinationService.DEFAULT_REQUEST_TTL : requestTtl;
        stallTimeout = stallTimeout == null ? SessionCoordinationService.DEFAULT_STALL_TIMEOUT : stallTimeout;
    }

    public static CoordinationSettings defaults() {
        return new CoordinationSettings(SessionPresence.NONE, Clock.systemUTC(),
            SessionCoordinationService.DEFAULT_CLAIM_TTL, SessionCoordinationService.DEFAULT_HANDOFF_TTL,
            SessionCoordinationService.DEFAULT_REQUEST_TTL, SessionCoordinationService.DEFAULT_STALL_TIMEOUT);
    }

    public static CoordinationSettings withPresence(SessionPresence presence) {
        return new CoordinationSettings(presence, Clock.systemUTC(), SessionCoordinationService.DEFAULT_CLAIM_TTL,
            SessionCoordinationService.DEFAULT_HANDOFF_TTL, SessionCoordinationService.DEFAULT_REQUEST_TTL,
            SessionCoordinationService.DEFAULT_STALL_TIMEOUT);
    }

    public CoordinationSettings withClock(Clock clock) {
        return new CoordinationSettings(presence, clock, claimTtl, handoffTtl, requestTtl, stallTimeout);
    }

    public CoordinationSettings withTtls(Duration claims, Duration handoffs) {
        return new CoordinationSettings(presence, clock, claims, handoffs, requestTtl, stallTimeout);
    }

    public CoordinationSettings withRequestTtl(Duration requests) {
        return new CoordinationSettings(presence, clock, claimTtl, handoffTtl, requests, stallTimeout);
    }

    public CoordinationSettings withStallTimeout(Duration timeout) {
        return new CoordinationSettings(presence, clock, claimTtl, handoffTtl, requestTtl, timeout);
    }
}
