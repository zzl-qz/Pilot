package com.pilot.core.coordination;

import java.time.Clock;
import java.time.Duration;

/**
 * 协调服务的运行时设置：收口在线状态来源、时钟、占用/交接/请求租约时长与静默停滞判定阈值
 */
public record CoordinationSettings(SessionPresence presence, Clock clock, Duration claimTtl, Duration handoffTtl,
    Duration requestTtl, Duration stallTimeout) {

    /** 兼容构造：沿用默认请求租约与停滞判定阈值 */
    public CoordinationSettings(SessionPresence presence, Clock clock, Duration claimTtl, Duration handoffTtl) {
        this(presence, clock, claimTtl, handoffTtl, SessionCoordinationService.DEFAULT_REQUEST_TTL,
            SessionCoordinationService.DEFAULT_STALL_TIMEOUT);
    }

    /** 缺省项全部兜底为系统时钟与协调服务默认时长 */
    public CoordinationSettings {
        presence = presence == null ? SessionPresence.NONE : presence;
        clock = clock == null ? Clock.systemUTC() : clock;
        claimTtl = claimTtl == null ? SessionCoordinationService.DEFAULT_CLAIM_TTL : claimTtl;
        handoffTtl = handoffTtl == null ? SessionCoordinationService.DEFAULT_HANDOFF_TTL : handoffTtl;
        requestTtl = requestTtl == null ? SessionCoordinationService.DEFAULT_REQUEST_TTL : requestTtl;
        stallTimeout = stallTimeout == null ? SessionCoordinationService.DEFAULT_STALL_TIMEOUT : stallTimeout;
    }

    /** 返回全默认配置（无在线态来源、UTC 时钟、默认租约与停滞阈值） */
    public static CoordinationSettings defaults() {
        return new CoordinationSettings(SessionPresence.NONE, Clock.systemUTC(),
            SessionCoordinationService.DEFAULT_CLAIM_TTL, SessionCoordinationService.DEFAULT_HANDOFF_TTL,
            SessionCoordinationService.DEFAULT_REQUEST_TTL, SessionCoordinationService.DEFAULT_STALL_TIMEOUT);
    }

    /** 基于指定在线状态来源构造默认配置 */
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
