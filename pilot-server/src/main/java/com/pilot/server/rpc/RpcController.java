package com.pilot.server.rpc;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.project.Project;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.Session;
import com.pilot.core.session.SessionService;
import com.pilot.kit.schema.Param;
import com.pilot.kit.wire.PageResult;
import com.pilot.kit.wire.RpcDispatcher;
import com.pilot.server.store.StorageHealthService;

import tools.jackson.databind.ObjectMapper;

/**
 * 统一 JSON-RPC 2.0 协议入口（P5）：与既有 REST 端点并行共存，不改变任何旧 URL 与载荷形状。
 * 新客户端（Web / Mobile / TS / Python SDK）可直接调用 {@code POST /api/rpc} 并通过 {@code rpc.discover} 自省方法表。
 */
@RestController
@RequestMapping("/api/rpc")
@ConditionalOnProperty(name = "pilot.wire.rpc-enabled", havingValue = "true", matchIfMissing = true)
public class RpcController {
    public record SessionListParams(@Param(required = false, min = 0, desc = "分页偏移量，默认 0") Integer offset,
        @Param(required = false, min = 1, max = 200, clamp = true, desc = "每页条数（1-200，默认 50）") Integer limit,
        @Param(required = false, desc = "是否包含已归档会话，默认 false") boolean includeArchived) {
    }

    public record SessionGetParams(@Param(required = true, desc = "会话 ID") String sessionId) {
    }

    public record EmptyParams() {
    }

    public record SessionSummary(String sessionId, String title, String status, String workspace, String projectId,
        boolean archived, boolean pinned, boolean unread, String updatedAt) {
        static SessionSummary from(Session s) {
            return new SessionSummary(s.id(), s.title(), s.status().name(), s.workspace(), s.projectId(), s.archived(),
                s.pinned(), s.unread(), s.updatedAt() == null ? "" : s.updatedAt().toString());
        }
    }

    public record ProjectSummary(String id, String name, String primaryFolder, List<String> folders) {
        static ProjectSummary from(Project p) {
            return new ProjectSummary(p.id(), p.name(), p.primaryFolder(), p.folders());
        }
    }

    private final ObjectMapper mapper;
    private final RpcDispatcher dispatcher;

    public RpcController(ObjectMapper mapper, SessionService sessions, ProjectRepository projects,
        StorageHealthService storageHealth) {
        this.mapper = mapper;
        this.dispatcher = new RpcDispatcher()
            .register("sessions.list", "分页列出会话摘要", SessionListParams.class, params -> {
                List<SessionSummary> filtered = sessions.list().stream()
                    .filter(s -> params.includeArchived() || !s.archived()).map(SessionSummary::from).toList();
                return PageResult.slice(filtered, params.offset() == null ? 0 : params.offset(),
                    params.limit() == null ? 50 : params.limit(), 200);
            })
            .register("sessions.get", "按会话 ID 读取会话摘要", SessionGetParams.class,
                params -> SessionSummary.from(sessions.find(params.sessionId())
                    .orElseThrow(() -> new NoSuchElementException("会话不存在：" + params.sessionId()))))
            .register("projects.list", "列出全部项目", EmptyParams.class,
                ignored -> projects.list().stream().map(ProjectSummary::from).toList())
            .register("system.health", "查询服务端存储健康状态", EmptyParams.class, ignored -> storageHealth.snapshot());
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Object> handle(@RequestBody(required = false) String rawJson) {
        Object result = dispatcher.dispatchJson(mapper, rawJson);
        if (result == null) {
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.ok(result);
    }

    @GetMapping(path = "/methods", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> discover() {
        return dispatcher.describeMethods();
    }
}
