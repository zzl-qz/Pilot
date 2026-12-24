package com.pilot.server.ide.debug;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.project.Project;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;
import com.pilot.server.api.ApiErrors;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.ide.debug.DebugModels.AiDebugSnapshot;
import com.pilot.server.ide.debug.DebugModels.AttachRequest;
import com.pilot.server.ide.debug.DebugModels.BreakpointResult;
import com.pilot.server.ide.debug.DebugModels.BreakpointsRequest;
import com.pilot.server.ide.debug.DebugModels.DebugSessionDetail;
import com.pilot.server.ide.debug.DebugModels.DebugSessionSummary;
import com.pilot.server.ide.debug.DebugModels.EvaluateRequest;
import com.pilot.server.ide.debug.DebugModels.EvaluateResult;
import com.pilot.server.ide.debug.DebugModels.ExceptionBreakpointState;
import com.pilot.server.ide.debug.DebugModels.LaunchDebugRequest;
import com.pilot.server.ide.debug.DebugModels.LaunchRequest;
import com.pilot.server.ide.debug.DebugModels.SetVariableRequest;
import com.pilot.server.ide.debug.DebugModels.SetVariableResult;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * IDE 调试控制器：提供 Java JDI、Node Inspector 与 Stdio DAP 调试的 REST 控制接口、SSE 事件流与 AI 断点现场快照。
 */
@RestController
@RequestMapping("/api")
public class DebugController {

    private static final String SESSION_BASE = "/sessions/{id}/ide/debug"; // 会话作用域调试接口前缀
    private static final String DIRECT_BASE = "/ide/debug/sessions"; // Direct 模式调试接口前缀

    private final SessionService sessions; // 聊天会话服务
    private final DebugSessionManager manager; // 调试会话管理器
    private final ProjectRepository projects; // 可选项目仓储（用于校验 Direct 授权目录）
    private final AgentProperties properties; // 可选全局配置（用于校验默认工作区）

    @Autowired
    public DebugController(SessionService sessions, DebugSessionManager manager,
        ObjectProvider<ProjectRepository> projects, ObjectProvider<AgentProperties> properties) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.manager = Checks.isNotNull(manager, "manager 不能为空");
        this.projects = projects == null ? null : projects.getIfAvailable();
        this.properties = properties == null ? null : properties.getIfAvailable();
    }

    public DebugController(SessionService sessions, DebugSessionManager manager) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.manager = Checks.isNotNull(manager, "manager 不能为空");
        this.projects = null;
        this.properties = null;
    }

    @GetMapping(SESSION_BASE + "/sessions")
    public List<DebugSessionSummary> listSessions(@PathVariable String id) {
        requireWorkspace(id);
        return manager.listSessions(id);
    }

    @PostMapping(SESSION_BASE + "/launch")
    public DebugSessionSummary launch(@PathVariable String id, @RequestBody LaunchRequest request) {
        return manager.launch(id, requireWorkspace(id), request);
    }

    /** 由服务端负责启动程序并连上调试端口，前端不用自己轮询端口是否就绪。 */
    @PostMapping(SESSION_BASE + "/sessions/launch")
    public DebugSessionSummary launchSessionAtomic(@PathVariable String id, @RequestBody LaunchDebugRequest request) {
        return manager.launchAndAttach(id, requireWorkspace(id), request);
    }

    /** 直接调试没有会话提供工作区，启动前要另查请求里的目录是否已获准。 */
    @PostMapping(DIRECT_BASE + "/launch")
    public DebugSessionSummary launchDirectAtomic(@RequestBody LaunchDebugRequest request) {
        requireRegisteredDirectWorkspace(request);
        return manager.launchAndAttach(request);
    }

    /** 目标进程已经在运行，这里只建立调试连接。 */
    @PostMapping(SESSION_BASE + "/attach")
    public DebugSessionSummary attach(@PathVariable String id, @RequestBody AttachRequest request) {
        return manager.attach(id, requireWorkspace(id), request);
    }

    @GetMapping(SESSION_BASE + "/{debugId}")
    public DebugSessionDetail detail(@PathVariable String id, @PathVariable String debugId) {
        requireWorkspace(id);
        return manager.detail(id, debugId);
    }

    @GetMapping(DIRECT_BASE + "/{debugId}")
    public DebugSessionDetail detailDirect(@PathVariable String debugId) {
        return manager.detailByDebugId(debugId);
    }

    /** 暂停和继续事件要立即到达编辑器，避免代理把一批消息攒起来再发。 */
    @GetMapping(value = SESSION_BASE + "/{debugId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> events(@PathVariable String id, @PathVariable String debugId) {
        requireWorkspace(id);
        SseEmitter emitter = manager.subscribeEvents(id, debugId);
        return ResponseEntity.ok().header("Cache-Control", "no-cache").header("X-Accel-Buffering", "no").body(emitter);
    }

    @PostMapping(SESSION_BASE + "/{debugId}/breakpoints")
    public List<BreakpointResult> breakpoints(@PathVariable String id, @PathVariable String debugId,
        @RequestBody BreakpointsRequest request) {
        requireWorkspace(id);
        return manager.setBreakpoints(id, debugId, request);
    }

    @PutMapping(SESSION_BASE + "/{debugId}/exception-breakpoints")
    public ExceptionBreakpointState exceptionBreakpoints(@PathVariable String id, @PathVariable String debugId,
        @RequestBody ExceptionBreakpointState request) {
        requireWorkspace(id);
        return manager.setExceptionBreakpoints(id, debugId, request);
    }

    @PutMapping(DIRECT_BASE + "/{debugId}/exception-breakpoints")
    public ExceptionBreakpointState exceptionBreakpointsDirect(@PathVariable String debugId,
        @RequestBody ExceptionBreakpointState request) {
        return manager.setExceptionBreakpointsByDebugId(debugId, request);
    }

    @PostMapping(SESSION_BASE + "/{debugId}/resume")
    public DebugSessionSummary resume(@PathVariable String id, @PathVariable String debugId) {
        requireWorkspace(id);
        return manager.resume(id, debugId);
    }

    @PostMapping(SESSION_BASE + "/{debugId}/step-over")
    public DebugSessionSummary stepOver(@PathVariable String id, @PathVariable String debugId) {
        requireWorkspace(id);
        return manager.stepOver(id, debugId);
    }

    @PostMapping(SESSION_BASE + "/{debugId}/step-into")
    public DebugSessionSummary stepInto(@PathVariable String id, @PathVariable String debugId) {
        requireWorkspace(id);
        return manager.stepInto(id, debugId);
    }

    @PostMapping(SESSION_BASE + "/{debugId}/step-out")
    public DebugSessionSummary stepOut(@PathVariable String id, @PathVariable String debugId) {
        requireWorkspace(id);
        return manager.stepOut(id, debugId);
    }

    @PostMapping(SESSION_BASE + "/{debugId}/pause")
    public DebugSessionSummary pause(@PathVariable String id, @PathVariable String debugId) {
        requireWorkspace(id);
        return manager.pause(id, debugId);
    }

    @PostMapping(SESSION_BASE + "/{debugId}/terminate")
    public DebugSessionSummary terminate(@PathVariable String id, @PathVariable String debugId) {
        requireWorkspace(id);
        return manager.terminate(id, debugId);
    }

    @PostMapping(DIRECT_BASE + "/{debugId}/terminate")
    public DebugSessionSummary terminateDirect(@PathVariable String debugId) {
        return manager.terminateByDebugId(debugId);
    }

    /** 断开和停止是两个操作，连到已有进程时用户可能希望程序继续跑。 */
    @PostMapping(SESSION_BASE + "/{debugId}/disconnect")
    public DebugSessionSummary disconnect(@PathVariable String id, @PathVariable String debugId) {
        requireWorkspace(id);
        return manager.disconnect(id, debugId);
    }

    @PostMapping(DIRECT_BASE + "/{debugId}/disconnect")
    public DebugSessionSummary disconnectDirect(@PathVariable String debugId) {
        return manager.disconnectByDebugId(debugId);
    }

    @GetMapping(SESSION_BASE + "/{debugId}/frames")
    public List<StackFrameInfo> frames(@PathVariable String id, @PathVariable String debugId,
        @RequestParam(required = false) String threadId) {
        requireWorkspace(id);
        return manager.frames(id, debugId, threadId);
    }

    /** 首次按栈帧取变量，展开对象时再传上一层给出的引用。 */
    @GetMapping(SESSION_BASE + "/{debugId}/variables")
    public List<VariableInfo> variables(@PathVariable String id, @PathVariable String debugId,
        @RequestParam(required = false) String frameId, @RequestParam(required = false) String variablesReference) {
        requireWorkspace(id);
        return manager.variables(id, debugId, frameId, variablesReference);
    }

    @PostMapping(SESSION_BASE + "/{debugId}/variables/set")
    public SetVariableResult setVariable(@PathVariable String id, @PathVariable String debugId,
        @RequestBody SetVariableRequest request) {
        requireWorkspace(id);
        return manager.setVariable(id, debugId, request);
    }

    @PostMapping(DIRECT_BASE + "/{debugId}/variables/set")
    public SetVariableResult setVariableDirect(@PathVariable String debugId, @RequestBody SetVariableRequest request) {
        return manager.setVariableByDebugId(debugId, request);
    }

    @PostMapping(SESSION_BASE + "/{debugId}/evaluate")
    public EvaluateResult evaluate(@PathVariable String id, @PathVariable String debugId,
        @RequestBody EvaluateRequest request) {
        requireWorkspace(id);
        return manager.evaluate(id, debugId, request);
    }

    /** 用户可以切到调用栈中的其他位置，再让模型分析那一帧的现场。 */
    @GetMapping(SESSION_BASE + "/{debugId}/ai-snapshot")
    public AiDebugSnapshot aiSnapshot(@PathVariable String id, @PathVariable String debugId,
        @RequestParam(required = false) String frameId) {
        requireWorkspace(id);
        return manager.aiSnapshot(id, debugId, frameId);
    }

    @ExceptionHandler({WorkspaceViolationException.class, IllegalArgumentException.class})
    public ResponseEntity<Map<String, String>> onBadRequest(RuntimeException error) {
        return ApiErrors.message(HttpStatus.BAD_REQUEST, error.getMessage());
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, String>> onNotFound(NoSuchElementException error) {
        return ApiErrors.message(HttpStatus.NOT_FOUND, error.getMessage());
    }

    /** 例如程序已经继续运行，无法再改暂停时的变量，客户端应先刷新状态。 */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> onConflict(IllegalStateException error) {
        return ApiErrors.message(HttpStatus.CONFLICT, error.getMessage());
    }

    private Path requireWorkspace(String sessionId) {
        Session session = SessionLookup.require(sessions, sessionId);
        String workspace = Checks.isNotBlank(session.workspace(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "该会话没有绑定工作区"));
        return Path.of(workspace);
    }

    /** Direct 调试接口仅允许在已注册会话工作区、项目绑定目录或默认配置工作区内启动目标进程，防止任意目录执行 */
    private void requireRegisteredDirectWorkspace(LaunchDebugRequest request) {
        String rawWorkspace = Checks.isNotBlank(request == null ? null : request.workspace(), "缺少启动工作区 workspace");
        Path target = canonicalOrNull(rawWorkspace);
        Checks.isTrue(target != null && Files.isDirectory(target), "工作区目录不存在: " + request.workspace());
        if (isAllowedDirectRoot(target)) {
            return;
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN,
            "Direct 调试工作区未在已注册会话或项目中授权: " + request.workspace());
    }

    /** 默认工作区、已有会话和项目绑定目录都可以作为直接调试的起点。 */
    private boolean isAllowedDirectRoot(Path target) {
        if (properties != null && isInsideRoot(target, properties.workspace())) return true;
        for (Session session : sessions.list()) {
            if (isInsideRoot(target, session.workspace())) return true;
        }
        if (projects == null) return false;
        for (Project project : projects.list()) {
            if (isInsideProjectFolders(target, project)) return true;
        }
        return false;
    }

    private static boolean isInsideProjectFolders(Path target, Project project) {
        for (String folder : project.folders()) {
            if (isInsideRoot(target, folder)) return true;
        }
        return false;
    }

    private static boolean isInsideRoot(Path target, String rawRoot) {
        Path root = canonicalOrNull(rawRoot);
        return root != null && Files.isDirectory(root) && target.startsWith(root);
    }

    /** 比较前先找到链接实际指向的目录，路径无效则不能据此授权。 */
    private static Path canonicalOrNull(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        try {
            Path normalized = Path.of(rawPath.strip()).toAbsolutePath().normalize();
            return Files.exists(normalized) ? normalized.toRealPath() : normalized;
        } catch (RuntimeException | IOException ignored) {
            return null;
        }
    }
}
