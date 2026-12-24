package com.pilot.server.coordination;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.pilot.core.coordination.CoordinationScopeResolver;
import com.pilot.core.coordination.WorkspaceCoordinationEventBus;
import com.pilot.core.coordination.WorkspaceEventLimits;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.SessionRepository;

/**
 * 将会话里的变化转给工作区订阅者，能回放多少条、慢连接允许攒多少条都在这里配置。
 */
@Configuration
public class CoordinationEventsConfiguration {

    /** 为整个事件列表和每个订阅者分别设上限，避免慢连接积压太多消息。 */
    @Bean(destroyMethod = "close")
    public WorkspaceCoordinationEventBus workspaceCoordinationEvents(
        @Value("${pilot.workspace-events.max-events:2000}") int maxEvents,
        @Value("${pilot.workspace-events.max-bytes:4194304}") long maxBytes,
        @Value("${pilot.workspace-events.max-event-bytes:8192}") int maxEventBytes,
        @Value("${pilot.workspace-events.max-subscribers:256}") int maxSubscribers,
        @Value("${pilot.workspace-events.queue-items:512}") int queueItems,
        @Value("${pilot.workspace-events.replay-page-size:256}") int replayPageSize) {
        return new WorkspaceCoordinationEventBus(
            new WorkspaceEventLimits(maxEvents, maxBytes, maxEventBytes, maxSubscribers, queueItems, replayPageSize));
    }

    @Bean
    public CoordinationScopeResolver coordinationScopeResolver(ProjectRepository projects) {
        return new CoordinationScopeResolver(projects);
    }

    /** 构造事件中继并立即注册到会话服务，确保建会话与归档会话也能被实时感知。 */
    @Bean
    public CoordinationEventRelay coordinationEventRelay(WorkspaceCoordinationEventBus events, SessionService sessions,
        SessionRepository repository) {
        CoordinationEventRelay relay = new CoordinationEventRelay(events, repository);
        sessions.setActivityListener(relay);
        return relay;
    }
}
