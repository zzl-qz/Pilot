package com.pilot.server.coordination;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.coordination.CoordinationScopeResolver;
import com.pilot.core.coordination.ProjectCoordinationScope;
import com.pilot.core.coordination.WorkspaceCoordinationEvent;
import com.pilot.core.coordination.WorkspaceCoordinationEventBus;
import com.pilot.core.coordination.WorkspaceEventSubscription;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.session.events.AsyncEventStream;
import com.pilot.server.session.events.SseStreamTransport;

import tools.jackson.databind.ObjectMapper;

/**
 * 工作区协调事件流控制器（服务端到客户端单向 SSE 推送）。
 *
 * <p>按入口目录解析 {@link ProjectCoordinationScope} 过滤跨项目事件，支持 {@code Last-Event-ID}
 * 或 {@code after} 游标断线续传；连接背压、写超时与生命周期由 {@link AsyncEventStream} 统一管理。
 */
@RestController
@RequestMapping("/api/workspace")
public class WorkspaceCoordinationStreamController {

    private final SessionRepository sessions; // 会话仓储
    private final CoordinationScopeResolver scopes; // 协调作用域解析器
    private final WorkspaceCoordinationEventBus events; // 工作区协调事件总线
    private final SseStreamTransport streams; // SSE 异步传输层
    private final SessionPresenceRegistry presence; // 会话在线登记表
    private final ObjectMapper objectMapper; // JSON 序列化器

    @Value("${pilot.workspace-events.buffer-bytes:1048576}")
    private long streamBytes = 1024 * 1024; // 单流写缓冲字节上限
    @Value("${pilot.workspace-events.send-timeout-ms:30000}")
    private long streamTimeout = 30_000; // 单次推送超时（毫秒）

    public WorkspaceCoordinationStreamController(SessionRepository sessions, CoordinationScopeResolver scopes,
        WorkspaceCoordinationEventBus events, SseStreamTransport streams, SessionPresenceRegistry presence,
        ObjectMapper objectMapper) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.scopes = Checks.isNotNull(scopes, "scopes 不能为空");
        this.events = Checks.isNotNull(events, "events 不能为空");
        this.streams = Checks.isNotNull(streams, "streams 不能为空");
        this.presence = Checks.isNotNull(presence, "presence 不能为空");
        this.objectMapper = Checks.isNotNull(objectMapper, "objectMapper 不能为空");
    }

    /** 事件流的线上格式：序号用于去重与续传，字段与 {@link WorkspaceCoordinationEvent} 一致。 */
    public record WorkspaceEventFrame(String type, long sequence, String timestamp, String projectId, String sessionId,
        String directory, String subject, Map<String, String> details) {

        static WorkspaceEventFrame of(WorkspaceCoordinationEvent event) {
            return new WorkspaceEventFrame(event.wireType(), event.sequence(), event.timestamp().toString(),
                event.projectId(), event.sessionId(), event.directory(), event.subject(), event.details());
        }
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public void events(@RequestParam String workspace, @RequestParam(name = "after", required = false) Long after,
        @RequestParam(name = "session", required = false) String session,
        @RequestHeader(name = "Last-Event-ID", required = false) Long lastEventId, HttpServletRequest request,
        HttpServletResponse response) throws IOException {
        String key = new PathValidator(Path.of(workspace)).root().toString();
        ProjectCoordinationScope scope = scopes.scopeForWorkspace(key, sessions.list());
        String watcher = watcherOf(session, scope);
        presence.markOnline(watcher);

        long cursor = Math.max(0, after != null ? after : lastEventId != null ? lastEventId : 0L);
        AtomicReference<WorkspaceEventSubscription> subscription = new AtomicReference<>();
        AsyncEventStream stream =
            new AsyncEventStream(streams, request, response, streamBytes, Duration.ofMillis(streamTimeout), () -> {
                WorkspaceEventSubscription current = subscription.get();
                if (current != null) {
                    current.close();
                }
                presence.markOffline(watcher);
            }, () -> presence.markOnline(watcher));

        long earliest = events.earliestRetainedSequence();
        long latest = events.latestSequence();
        // 游标落出事件总线保留窗口时下发 reset 控制帧并关闭流，由前端全量重拉
        if (cursor > 0 && cursor + 1 < earliest) {
            sendControl(stream, "workspace.reset",
                Map.of("earliestSequence", earliest, "latestSequence", latest, "reason", "cursor_expired"));
            stream.finish();
            return;
        }

        sendControl(stream, "workspace.ready", ready(scope, earliest, latest));
        try {
            WorkspaceEventSubscription handle = events.subscribe(scope, cursor, event -> {
                if (!stream.send(event.wireType(), Long.toString(event.sequence()), toJson(event))) {
                    stream.terminate("send_failed");
                    throw new IllegalStateException("工作区事件流已关闭");
                }
            });
            subscription.set(handle);
            if (stream.isClosed()) {
                handle.close();
            }
        } catch (IllegalStateException failure) {
            presence.markOffline(watcher);
            sendControl(stream, "workspace.error",
                Map.of("message", failure.getMessage() == null ? "无法建立工作区事件订阅" : failure.getMessage()));
            stream.finish();
        }
    }

    /** 订阅与传输的实时指标，供看板排查连接与丢弃情况。 */
    @GetMapping("/events/metrics")
    public Map<String, Object> metrics() {
        return Map.of("events", events.metrics(), "transport", streams.metrics());
    }

    private String watcherOf(String session, ProjectCoordinationScope scope) {
        if (session == null || session.isBlank()) {
            return null;
        }
        // 仅在会话存在且归属同一项目作用域时登记在线，避免任意 sessionId 冒充在线
        return sessions.find(session).map(found -> scopes.scopeForWorkspace(found.workspace(), sessions.list()))
            .filter(candidate -> scope.projectId() == null || candidate.projectId() == null
                || scope.projectId().equals(candidate.projectId()))
            .map(candidate -> session).orElse(null);
    }

    private Map<String, Object> ready(ProjectCoordinationScope scope, long earliest, long latest) {
        Map<String, Object> ready = new LinkedHashMap<>();
        ready.put("projectId", scope.projectId() == null ? "" : scope.projectId());
        ready.put("directories", scope.directories().stream().map(Path::toString).toList());
        ready.put("earliestSequence", earliest);
        ready.put("latestSequence", latest);
        return ready;
    }

    private String toJson(WorkspaceCoordinationEvent event) {
        return objectMapper.writeValueAsString(WorkspaceEventFrame.of(event));
    }

    private boolean sendControl(AsyncEventStream stream, String type, Map<String, ?> payload) {
        return stream.send(type, null, objectMapper.writeValueAsString(Map.of("type", type, "payload", payload)));
    }
}
