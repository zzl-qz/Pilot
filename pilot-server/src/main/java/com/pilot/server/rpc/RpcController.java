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
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.kit.schema.Param;
import com.pilot.kit.schema.TsEmitter;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.PageResult;
import com.pilot.kit.wire.RpcDispatcher;
import com.pilot.server.ext.ExternalPluginService;
import com.pilot.server.store.StorageHealthService;

import tools.jackson.databind.ObjectMapper;

/**
 * 统一 JSON-RPC 2.0 协议入口：提供 {@code POST /api/rpc} 请求分发、
 * {@code GET /api/rpc/methods} 方法表自省及 {@code GET /api/rpc/types.d.ts} 实时 TypeScript 声明导出。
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

    private static final int DEFAULT_PAGE_LIMIT = 50; // 会话分页默认条数
    private static final int MAX_PAGE_LIMIT = 200; // 会话分页允许的最大条数
    private static final String RPC_TYPE_DECLARATIONS = buildTypeDeclarations(); // 缓存的实时 TypeScript 声明文本

    private final ObjectMapper mapper; // JSON-RPC 编解码器
    private final RpcDispatcher dispatcher; // 已注册全部业务方法的 JSON-RPC 分发器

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
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        Checks.isNotNull(sessions, "SessionService 不能为空");
        Checks.isNotNull(projects, "ProjectRepository 不能为空");
        Checks.isNotNull(storageHealth, "StorageHealthService 不能为空");
        this.dispatcher = buildDispatcher(sessions, projects, storageHealth, externalPlugins);
    }

    /** 接收单条或批量 JSON-RPC 2.0 请求并分发执行；通知类请求无响应体时返回 204。 */
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Object> handle(@RequestBody(required = false) String rawJson) {
        Object result = dispatcher.dispatchJson(mapper, rawJson);
        if (result == null) {
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.ok(result);
    }

    /** 导出已注册的全部 JSON-RPC 方法及入参 Schema，供客户端动态自省。 */
    @GetMapping(path = "/methods", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> discover() {
        return dispatcher.describeMethods();
    }

    /** 导出由 {@link TsEmitter} 实时生成的 RPC 参数与返回类型 TypeScript 声明。 */
    @GetMapping(path = "/types.d.ts", produces = "text/plain;charset=UTF-8")
    public String typeDeclarations() {
        return RPC_TYPE_DECLARATIONS;
    }

    /** 在这里列出允许远程调用的操作和各自需要的参数。 */
    private static RpcDispatcher buildDispatcher(SessionService sessions, ProjectRepository projects,
        StorageHealthService storageHealth, ExternalPluginService externalPlugins) {
        RpcDispatcher reg = new RpcDispatcher();
        reg.register("sessions.list", "分页列出会话摘要", SessionListParams.class,
            params -> listSessions(sessions, params));
        reg.register("sessions.get", "按会话 ID 读取会话摘要", SessionGetParams.class,
            params -> getSession(sessions, params));
        reg.register("projects.list", "列出全部项目", EmptyParams.class,
            ignored -> projects.list().stream().map(ProjectSummary::from).toList());
        reg.register("system.health", "查询服务端存储健康状态", EmptyParams.class, ignored -> storageHealth.snapshot());
        // 插件功能未启用时仍能查到空列表，实际加载和卸载才要求插件服务可用。
        reg.register("plugins.list", "列出已加载的跨进程外部插件及加载错误", EmptyParams.class,
            ignored -> externalPlugins == null ? new ExternalPluginService.Snapshot(List.of(), Map.of())
                : externalPlugins.snapshot());
        reg.register("plugins.load", "从 manifest.json 动态加载或热重载跨进程插件", PluginLoadParams.class,
            params -> loadPlugin(externalPlugins, params));
        reg.register("plugins.unload", "动态卸载跨进程插件并终止其子进程", PluginUnloadParams.class,
            params -> unloadPlugin(externalPlugins, params));
        return reg;
    }

    /** 先按是否显示归档会话筛选再分页，保证偏移量对应调用方能看到的列表。 */
    private static PageResult<SessionSummary> listSessions(SessionService sessions, SessionListParams params) {
        List<SessionSummary> filtered = sessions.list().stream()
            .filter(session -> params.includeArchived() || !session.archived()).map(SessionSummary::from).toList();
        int offset = params.offset() == null ? 0 : params.offset();
        int limit = params.limit() == null ? DEFAULT_PAGE_LIMIT : params.limit();
        return PageResult.slice(filtered, offset, limit, MAX_PAGE_LIMIT);
    }

    private static SessionSummary getSession(SessionService sessions, SessionGetParams params) {
        Session session = Checks.isNotNull(sessions.find(params.sessionId()).orElse(null),
            () -> new NoSuchElementException("会话不存在：" + params.sessionId()));
        return SessionSummary.from(session);
    }

    /** 清单和启动目录分开指定，用户没填目录时交给插件宿主决定。 */
    private static ExternalPluginService.PluginSummary loadPlugin(ExternalPluginService externalPlugins,
        PluginLoadParams params) {
        ExternalPluginService host =
            Checks.isNotNull(externalPlugins, () -> new IllegalStateException("外部插件宿主未启用"));
        try {
            Path manifest = Path.of(params.manifestPath().strip());
            Path workdir = params.workdir() == null || params.workdir().isBlank() ? null
                : Path.of(params.workdir().strip());
            return host.load(manifest, workdir);
        } catch (IOException e) {
            throw new IllegalArgumentException("加载插件失败：" + e.getMessage(), e);
        }
    }

    private static PluginUnloadResult unloadPlugin(ExternalPluginService externalPlugins, PluginUnloadParams params) {
        ExternalPluginService host =
            Checks.isNotNull(externalPlugins, () -> new IllegalStateException("外部插件宿主未启用"));
        return new PluginUnloadResult(params.pluginId(), host.unload(params.pluginId()));
    }

    /** 给前端用到的请求和响应类型固定名字，按 Java 定义生成对应声明。 */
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
        return "// Auto-generated at runtime by " + TsEmitter.class.getName() + "\n\n" + TsEmitter.emit(types);
    }
}
