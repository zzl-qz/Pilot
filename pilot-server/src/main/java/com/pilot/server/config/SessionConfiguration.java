package com.pilot.server.config;

import java.time.Clock;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.pilot.core.session.EventStreamLimits;
import com.pilot.core.session.PreviewLimits;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.kit.util.Checks;

/**
 * 会话服务与事件流限流、预览预算配置装配。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SessionConfiguration.EventStreamProperties.class)
public class SessionConfiguration {

    @Bean
    SessionService sessionService(SessionRepository repository, EventStreamLimits eventLimits,
        PreviewLimits previewLimits) {
        return new SessionService(Clock.systemUTC(), Checks.isNotNull(repository, "repository 不能为空"),
            Checks.isNotNull(eventLimits, "eventLimits 不能为空"),
            Checks.isNotNull(previewLimits, "previewLimits 不能为空"));
    }

    @Bean
    EventStreamLimits eventStreamLimits(EventStreamProperties properties) {
        return Checks.isNotNull(properties, "properties 不能为空").toEventStreamLimits();
    }

    @Bean
    PreviewLimits previewLimits(EventStreamProperties properties) {
        return Checks.isNotNull(properties, "properties 不能为空").toPreviewLimits();
    }

    /**
     * 事件流与实时预览预算绑定配置，沿用 Spring 构造器绑定与默认值校验语义。
     */
    @ConfigurationProperties(prefix = "pilot.events")
    public record EventStreamProperties(@DefaultValue("4096") int queueItems, @DefaultValue("8388608") long queueBytes,
        @DefaultValue("134217728") long totalBytes, @DefaultValue("256") int connections,
        @DefaultValue("32") int sessionConnections, @DefaultValue("256") int pageSize,
        @DefaultValue("30000") long queueWaitMs, @DefaultValue("30000") long sendTimeoutMs,
        @DefaultValue("300000") long replayTimeoutMs, @DefaultValue("262144") long referenceBytes,
        @DefaultValue("50") long mergeMs, @DefaultValue("8192") int mergeBytes,
        @DefaultValue("131072") int previewBytes, @DefaultValue("16777216") long totalPreviewBytes,
        @DefaultValue("256") int previewSessions) {

        EventStreamLimits toEventStreamLimits() {
            return new EventStreamLimits(queueItems, queueBytes, totalBytes, connections, sessionConnections, pageSize,
                queueWaitMs, sendTimeoutMs, replayTimeoutMs, referenceBytes);
        }

        PreviewLimits toPreviewLimits() {
            return new PreviewLimits(mergeMs, mergeBytes, previewBytes, totalPreviewBytes, previewSessions);
        }
    }
}
