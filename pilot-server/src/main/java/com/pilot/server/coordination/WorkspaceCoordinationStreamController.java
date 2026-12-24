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
 * 页面用一条 SSE 连接接收项目里各会话的动态。
 * 断线重连时按序号补发，旧消息已被清掉就通知页面重新拉取。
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

    /** 订阅当前工作区的消息，页面断线回来时从最后收到的序号继续。 */
    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public void events(@RequestParam String workspace, @RequestParam(name = "after", required = false) Long after,
        @RequestParam(name = "session", required = false) String session,
        @RequestHeader(name = "Last-Event-ID", required = false) Long lastEventId, HttpServletRequest request,
        HttpServletResponse response) throws IOException {
        // 先按入口目录找出整个项目的范围，后面只订阅这个范围内的变化。
        String key = new PathValidator(Path.of(workspace)).root().toString();
        ProjectCoordinationScope scope = scopes.scopeForWorkspace(key, sessions.list());
        String watcher = watcherOf(session, scope);
        presence.markOnline(watcher);

        // 页面明确指定了起点就用它，否则沿用浏览器重连时带来的最后一个事件号。
        long cursor = Math.max(0, after != null ? after : lastEventId != null ? lastEventId : 0L);
        AtomicReference<WorkspaceEventSubscription> subscription = new AtomicReference<>();
        AsyncEventStream stream =
            new AsyncEventStream(streams, request, response, streamBytes, Duration.ofMillis(streamTimeout), () -> {
                // 连接断开时同时取消订阅并清掉在线标记，避免后台还在给旧页面发消息。
                WorkspaceEventSubscription current = subscription.get();
                if (current != null) {
                    current.close();
                }
                presence.markOffline(watcher);
            }, () -> presence.markOnline(watcher));

        long earliest = events.earliestRetainedSequence();
        long latest = events.latestSequence();
        // 页面想接着看的下一条已经被清掉了，通知它重新拉取，免得中间少一段。
        if (cursor > 0 && cursor + 1 < earliest) {
            sendControl(stream, "workspace.reset",
                Map.of("earliestSequence", earliest, "latestSequence", latest, "reason", "cursor_expired"));
            stream.finish();
            return;
        }

        // 先告知页面订阅范围和可回放的序号，再开始补发事件。
        sendControl(stream, "workspace.ready", ready(scope, earliest, latest));
        try {
            WorkspaceEventSubscription handle = events.subscribe(scope, cursor, event -> {
                if (!stream.send(event.wireType(), Long.toString(event.sequence()), toJson(event))) {
                    stream.terminate("send_failed");
                    throw new IllegalStateException("工作区事件流已关闭");
                }
            });
            subscription.set(handle);
            // 订阅建立期间客户端就可能断开，关闭回调当时还拿不到这个订阅，需要在此补关。
            if (stream.isClosed()) {
                handle.close();
            }
        } catch (IllegalStateException failure) {
            // 订阅失败也要撤回在线标记，并让页面知道为什么收不到后续消息。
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

    /** 只为能找到、且项目归属不冲突的会话刷新在线状态。 */
    private String watcherOf(String session, ProjectCoordinationScope scope) {
        if (session == null || session.isBlank()) {
            return null;
        }
        // 两边都能确定项目时才比较，入口没有项目编号也能用于目录订阅。
        return sessions.find(session).map(found -> scopes.scopeForWorkspace(found.workspace(), sessions.list()))
            .filter(candidate -> scope.projectId() == null || candidate.projectId() == null
                || scope.projectId().equals(candidate.projectId()))
            .map(candidate -> session).orElse(null);
    }

    /** 新连接先拿到项目、目录和保留的事件范围，便于核对自己正在看哪个工作区。 */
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
