package com.pilot.server.rpc;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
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
import com.pilot.kit.schema.TsEmitter;
import com.pilot.kit.wire.PageResult;
import com.pilot.kit.wire.RpcDispatcher;
import com.pilot.server.ext.ExternalPluginService;
import com.pilot.server.store.StorageHealthService;

import tools.jackson.databind.ObjectMapper;

/**
 * 统一 JSON-RPC 2.0 协议入口（P5 + P6）：与既有 REST 端点并行共存。
 * 新客户端（Web / Mobile / TS / Python SDK）可直接调用 {@code POST /api/rpc}、
 * 通过 {@code GET /api/rpc/methods} 自省方法表、或通过 {@code GET /api/rpc/types.d.ts} 获取实时生成的 TypeScript 声明。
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

    public record PluginLoadParams(@Param(required = true, desc = "外部插件 manifest.json 路径") String manifestPath,
        @Param(required = false, desc = "可选：插件进程工作目录，留空默认清单所在目录") String workdir) {
    }

    public record PluginUnloadParams(@Param(required = true, desc = "要卸载的外部插件 ID") String pluginId) {
    }

    public record PluginUnloadResult(String pluginId, boolean unloaded) {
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

    private static final String RPC_TYPE_DECLARATIONS = buildTypeDeclarations();

    private final ObjectMapper mapper;
    private final RpcDispatcher dispatcher;

    public RpcController(ObjectMapper mapper, SessionService sessions, ProjectRepository projects,
        StorageHealthService storageHealth) {
        this(mapper, sessions, projects, storageHealth, (ExternalPluginService)null);
    }

    @Autowired
    public RpcController(ObjectMapper mapper, SessionService sessions, ProjectRepository projects,
        StorageHealthService storageHealth, ObjectProvider<ExternalPluginService> externalPlugins) {
        this(mapper, sessions, projects, storageHealth,
            externalPlugins == null ? null : externalPlugins.getIfAvailable());
    }

    public RpcController(ObjectMapper mapper, SessionService sessions, ProjectRepository projects,
        StorageHealthService storageHealth, ExternalPluginService externalPlugins) {
        this.mapper = mapper;
        RpcDispatcher reg =
            new RpcDispatcher().register("sessions.list", "分页列出会话摘要", SessionListParams.class, params -> {
                List<SessionSummary> filtered = sessions.list().stream()
                    .filter(s -> params.includeArchived() || !s.archived()).map(SessionSummary::from).toList();
                return PageResult.slice(filtered, params.offset() == null ? 0 : params.offset(),
                    params.limit() == null ? 50 : params.limit(), 200);
            }).register("sessions.get", "按会话 ID 读取会话摘要", SessionGetParams.class,
                params -> SessionSummary.from(sessions.find(params.sessionId())
                    .orElseThrow(() -> new NoSuchElementException("会话不存在：" + params.sessionId()))))
                .register("projects.list", "列出全部项目", EmptyParams.class,
                    ignored -> projects.list().stream().map(ProjectSummary::from).toList())
                .register("system.health", "查询服务端存储健康状态", EmptyParams.class, ignored -> storageHealth.snapshot())
                .register("plugins.list", "列出已加载的跨进程外部插件及加载错误", EmptyParams.class,
                    ignored -> externalPlugins == null ? new ExternalPluginService.Snapshot(List.of(), Map.of())
                        : externalPlugins.snapshot())
                .register("plugins.load", "从 manifest.json 动态加载或热重载跨进程插件", PluginLoadParams.class, params -> {
                    if (externalPlugins == null) {
                        throw new IllegalStateException("外部插件宿主未启用");
                    }
                    try {
                        Path manifest = Path.of(params.manifestPath().strip());
                        Path workdir = params.workdir() == null || params.workdir().isBlank() ? null
                            : Path.of(params.workdir().strip());
                        return externalPlugins.load(manifest, workdir);
                    } catch (IOException e) {
                        throw new IllegalArgumentException("加载插件失败：" + e.getMessage(), e);
                    }
                }).register("plugins.unload", "动态卸载跨进程插件并终止其子进程", PluginUnloadParams.class, params -> {
                    if (externalPlugins == null) {
                        throw new IllegalStateException("外部插件宿主未启用");
                    }
                    return new PluginUnloadResult(params.pluginId(), externalPlugins.unload(params.pluginId()));
                });
        this.dispatcher = reg;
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

    /** 由 {@link TsEmitter} 实时生成的 RPC 参数与返回类型 TypeScript 声明，保证外部客户端零手写同步。 */
    @GetMapping(path = "/types.d.ts", produces = "text/plain;charset=UTF-8")
    public String typeDeclarations() {
        return RPC_TYPE_DECLARATIONS;
    }

    private static String buildTypeDeclarations() {
        Map<Class<?>, String> types = new LinkedHashMap<>();
        types.put(SessionListParams.class, "RpcSessionListParams");
        types.put(SessionGetParams.class, "RpcSessionGetParams");
        types.put(SessionSummary.class, "RpcSessionSummary");
        types.put(ProjectSummary.class, "RpcProjectSummary");
        types.put(PluginLoadParams.class, "RpcPluginLoadParams");
        types.put(PluginUnloadParams.class, "RpcPluginUnloadParams");
        types.put(PluginUnloadResult.class, "RpcPluginUnloadResult");
        types.put(ExternalPluginService.ToolSummary.class, "RpcPluginToolSummary");
        types.put(ExternalPluginService.PluginSummary.class, "RpcPluginSummary");
        types.put(ExternalPluginService.Snapshot.class, "RpcPluginSnapshot");
        return "// Auto-generated at runtime by com.pilot.kit.schema.TsEmitter\n\n" + TsEmitter.emit(types);
    }
}
