package com.pilot.server.coordination;

import java.time.Clock;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.pilot.core.coordination.CoordinationScopeResolver;
import com.pilot.core.coordination.CoordinationSettings;
import com.pilot.core.coordination.CoordinationSnapshotStore;
import com.pilot.core.coordination.DelegationSnapshotStore;
import com.pilot.core.coordination.SessionCoordinationService;
import com.pilot.core.coordination.SessionDelegationService;
import com.pilot.core.coordination.WorkspaceEventPublisher;
import com.pilot.core.session.repository.SessionRepository;

/**
 * 多个会话在同一项目里可以互相请求协作、交接任务或派出子任务。这里给它们接上存储和事件通知。
 */
@Configuration
public class CoordinationProtocolConfiguration {

    /** 文件占用、交接、协作请求的超时单位各不相同，配置过小也不能让它们一创建就失效。 */
    @Bean
    public SessionCoordinationService sessionCoordinationService(SessionRepository sessions,
        CoordinationScopeResolver scopes, WorkspaceEventPublisher events, CoordinationSnapshotStore store,
        SessionPresenceRegistry presence, @Value("${pilot.coordination.claim-ttl-minutes:30}") long claimTtlMinutes,
        @Value("${pilot.coordination.handoff-ttl-hours:12}") long handoffTtlHours,
        @Value("${pilot.coordination.request-ttl-minutes:120}") long requestTtlMinutes,
        @Value("${pilot.coordination.stall-timeout-seconds:180}") long stallTimeoutSeconds) {
        CoordinationSettings settings = new CoordinationSettings(presence, Clock.systemUTC(),
            Duration.ofMinutes(Math.max(1, claimTtlMinutes)), Duration.ofHours(Math.max(1, handoffTtlHours)),
            Duration.ofMinutes(Math.max(1, requestTtlMinutes)), Duration.ofSeconds(Math.max(30, stallTimeoutSeconds)));
        return new SessionCoordinationService(sessions, scopes, events, store, settings);
    }

    @Bean
    public SessionDelegationService sessionDelegationService(SessionRepository sessions,
        CoordinationScopeResolver scopes, WorkspaceEventPublisher events, DelegationSnapshotStore store) {
        return new SessionDelegationService(sessions, scopes, events, store, Clock.systemUTC());
    }
}
