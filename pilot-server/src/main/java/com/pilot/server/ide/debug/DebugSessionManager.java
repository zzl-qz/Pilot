package com.pilot.server.ide.debug;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.annotation.PreDestroy;

import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.ide.debug.DebugModels.AiDebugSnapshot;
import com.pilot.server.ide.debug.DebugModels.AttachRequest;
import com.pilot.server.ide.debug.DebugModels.BreakpointResult;
import com.pilot.server.ide.debug.DebugModels.BreakpointsRequest;
import com.pilot.server.ide.debug.DebugModels.DebugSessionDetail;
import com.pilot.server.ide.debug.DebugModels.DebugSessionState;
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

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 调试会话管理器：管理多语言调试会话注册表、执行控制与生命周期回收；
 * 适配器装配下沉至 {@link DebugSessionLauncher}，SSE 订阅广播下沉至 {@link DebugSseHub}。
 */
@Slf4j
@Service
public class DebugSessionManager {

    private static final int MAX_RETAINED_TERMINATED = 24; // 最多保留的已终止历史会话数
    private static final int DETAIL_OUTPUT_LIMIT = 80; // 会话详情返回的近期控制台输出行数
    private static final String DIRECT_SESSION_ID = "direct"; // Direct 调试会话默认所属标识

    private final ConcurrentHashMap<String, ManagedSession> sessions = new ConcurrentHashMap<>(); // 调试会话索引表
    private final DebugSseHub sseHub = new DebugSseHub(); // SSE 订阅与心跳中心

    /** 列出指定会话关联的全部调试会话（按启动时间倒序） */
    public List<DebugSessionSummary> listSessions(String sessionId) {
        return sessions.values().stream().filter(s -> sessionId.equals(s.getSessionId()))
            .sorted(Comparator.comparingLong((ManagedSession s) -> s.getAdapter().startedAt()).reversed())
            .map(ManagedSession::summary).toList();
    }

    /** Launch 模式启动调试会话 */
    public DebugSessionSummary launch(String sessionId, Path workspaceRoot, LaunchRequest request) {
        PathValidator validator = new PathValidator(workspaceRoot);
        DebugAdapter adapter = DebugSessionLauncher.launch(validator, request);
        return registerSession(sessionId, validator.root(), adapter).summary();
    }

    /** 原子化服务端 Launch + Attach（Direct 工作区模式） */
    public DebugSessionSummary launchAndAttach(LaunchDebugRequest request) {
        String workspace = Checks.isNotBlank(request == null ? null : request.workspace(), "缺少启动工作区 workspace");
        Path root = Path.of(workspace).toAbsolutePath().normalize();
        Checks.isTrue(Files.isDirectory(root), "工作区目录不存在: " + request.workspace());
        return launchAndAttach(DIRECT_SESSION_ID, root, request);
    }

    /** 原子化服务端 Launch + Attach（指定会话工作区模式） */
    public DebugSessionSummary launchAndAttach(String sessionId, Path workspaceRoot, LaunchDebugRequest request) {
        PathValidator validator = new PathValidator(workspaceRoot);
        DebugAdapter adapter = DebugSessionLauncher.launchAndAttach(validator, request);
        return registerSession(sessionId, validator.root(), adapter).summary();
    }

    /** Attach 模式附着到运行中的 JVM 或 Node.js 进程 */
    public DebugSessionSummary attach(String sessionId, Path workspaceRoot, AttachRequest request) {
        PathValidator validator = new PathValidator(workspaceRoot);
        DebugAdapter adapter = DebugSessionLauncher.attach(validator, request);
        return registerSession(sessionId, validator.root(), adapter).summary();
    }

    /** 查询单个调试会话的完整状态 */
    public DebugSessionDetail detail(String sessionId, String debugId) {
        return toDetail(requireSession(sessionId, debugId));
    }

    public DebugSessionDetail detailByDebugId(String debugId) {
        return toDetail(requireByDebugId(debugId));
    }

    /** 订阅实时调试事件流（SSE） */
    public SseEmitter subscribeEvents(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        return sseHub.subscribe(managed.getAdapter());
    }

    /** 按工作区文件批量同步断点 */
    public List<BreakpointResult> setBreakpoints(String sessionId, String debugId, BreakpointsRequest request) {
        String rawPath = Checks.isNotBlank(request == null ? null : request.path(), "缺少断点文件路径 path");
        ManagedSession managed = requireSession(sessionId, debugId);
        PathValidator validator = new PathValidator(managed.getWorkspaceRoot());
        Path resolved = validator.resolve(rawPath);
        String relative = validator.display(resolved);
        return managed.getAdapter().setBreakpoints(resolved, relative, request.breakpoints());
    }

    /** 配置当前调试会话的异常断点开关 */
    public ExceptionBreakpointState setExceptionBreakpoints(String sessionId, String debugId,
        ExceptionBreakpointState state) {
        ExceptionBreakpointState req = state == null ? ExceptionBreakpointState.NONE : state;
        return requireSession(sessionId, debugId).getAdapter().setExceptionBreakpoints(req.caught(), req.uncaught());
    }

    public ExceptionBreakpointState setExceptionBreakpointsByDebugId(String debugId, ExceptionBreakpointState state) {
        ExceptionBreakpointState req = state == null ? ExceptionBreakpointState.NONE : state;
        return requireByDebugId(debugId).getAdapter().setExceptionBreakpoints(req.caught(), req.uncaught());
    }

    public DebugSessionSummary resume(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        managed.getAdapter().resume();
        return managed.summary();
    }

    public DebugSessionSummary stepOver(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        managed.getAdapter().stepOver();
        return managed.summary();
    }

    public DebugSessionSummary stepInto(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        managed.getAdapter().stepInto();
        return managed.summary();
    }

    public DebugSessionSummary stepOut(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        managed.getAdapter().stepOut();
        return managed.summary();
    }

    public DebugSessionSummary pause(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        managed.getAdapter().pause();
        return managed.summary();
    }

    public DebugSessionSummary terminate(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        managed.getAdapter().terminate();
        return managed.summary();
    }

    public DebugSessionSummary terminateByDebugId(String debugId) {
        ManagedSession managed = requireByDebugId(debugId);
        managed.getAdapter().terminate();
        return managed.summary();
    }

    public DebugSessionSummary disconnect(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        managed.getAdapter().disconnect();
        return managed.summary();
    }

    public DebugSessionSummary disconnectByDebugId(String debugId) {
        ManagedSession managed = requireByDebugId(debugId);
        managed.getAdapter().disconnect();
        return managed.summary();
    }

    public List<StackFrameInfo> frames(String sessionId, String debugId, String threadId) {
        return requireSession(sessionId, debugId).getAdapter().frames(threadId);
    }

    public List<VariableInfo> variables(String sessionId, String debugId, String frameId, String variablesReference) {
        return requireSession(sessionId, debugId).getAdapter().variables(frameId, variablesReference);
    }

    /** 运行暂停态修改指定栈帧或作用域内的变量值 */
    public SetVariableResult setVariable(String sessionId, String debugId, SetVariableRequest request) {
        return applySetVariable(requireSession(sessionId, debugId), request);
    }

    public SetVariableResult setVariableByDebugId(String debugId, SetVariableRequest request) {
        return applySetVariable(requireByDebugId(debugId), request);
    }

    public EvaluateResult evaluate(String sessionId, String debugId, EvaluateRequest request) {
        Checks.isNotBlank(request == null ? null : request.expression(), "缺少待求值表达式 expression");
        return requireSession(sessionId, debugId).getAdapter().evaluate(request.frameId(), request.expression());
    }

    /** 一键采集当前暂停现场快照（源码上下文 + 调用栈 + 局部变量 + 近期输出 + Agent 提示词） */
    public AiDebugSnapshot aiSnapshot(String sessionId, String debugId, String frameId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        return buildAiSnapshot(managed.getWorkspaceRoot(), managed.getAdapter(), frameId);
    }

    /** 构造可直接发给 Pilot Agent 的断点现场快照 */
    static AiDebugSnapshot buildAiSnapshot(Path workspaceRoot, DebugAdapter adapter, String frameId) {
        return DebugSnapshotBuilder.build(workspaceRoot, adapter, frameId);
    }

    /** 应用退出时逐个断开调试器，一个会话关闭失败也要继续收回其余连接。 */
    @EventListener(ContextClosedEvent.class)
    @PreDestroy
    public void shutdownAll() {
        for (ManagedSession managed : sessions.values()) {
            try {
                managed.getAdapter().close();
            } catch (RuntimeException e) {
                log.debug("关闭调试会话异常 debugId={}: {}", managed.getDebugId(), e.getMessage());
            }
            sseHub.completeAll(managed.getDebugId());
        }
        sessions.clear();
        sseHub.shutdown();
    }

    /** 包内注册测试或外部创建的适配器实例 */
    DebugSessionSummary registerAdapter(String sessionId, Path workspaceRoot, DebugAdapter adapter) {
        return registerSession(sessionId, workspaceRoot, adapter).summary();
    }

    /** 先接上事件转发再公开会话，收到结束事件后通知并关闭所有订阅者。 */
    private ManagedSession registerSession(String sessionId, Path workspaceRoot, DebugAdapter adapter) {
        ManagedSession managed = new ManagedSession(adapter.debugId(), sessionId, workspaceRoot, adapter);
        adapter.addEventListener(event -> {
            sseHub.broadcast(managed.getDebugId(), event);
            if ("terminated".equals(event.type())) {
                sseHub.completeAll(managed.getDebugId());
                pruneTerminatedSessions();
            }
        });
        sessions.put(managed.getDebugId(), managed);
        pruneTerminatedSessions();
        return managed;
    }

    /** 从会话里操作调试器时必须同时核对两个 ID，不能串到别的会话。 */
    private ManagedSession requireSession(String sessionId, String debugId) {
        ManagedSession managed = sessions.get(debugId);
        if (managed == null || !managed.getSessionId().equals(sessionId)) {
            throw new NoSuchElementException("调试会话不存在: " + debugId);
        }
        return managed;
    }

    /** 直接调试接口没有外层会话 ID，只按调试 ID 查找。 */
    private ManagedSession requireByDebugId(String debugId) {
        ManagedSession managed = sessions.get(debugId);
        if (managed == null) {
            throw new NoSuchElementException("调试会话不存在: " + debugId);
        }
        return managed;
    }

    /** 运行中的程序随时会换位置，只有暂停时才取当前线程的调用栈。 */
    private static DebugSessionDetail toDetail(ManagedSession managed) {
        DebugAdapter adapter = managed.getAdapter();
        List<StackFrameInfo> frames =
            adapter.state() == DebugSessionState.PAUSED ? adapter.frames(adapter.currentThreadId()) : List.of();
        return new DebugSessionDetail(managed.summary(), adapter.threads(), frames, adapter.allBreakpoints(),
            adapter.recentOutput(DETAIL_OUTPUT_LIMIT), adapter.exceptionBreakpoints());
    }

    private static SetVariableResult applySetVariable(ManagedSession managed, SetVariableRequest request) {
        Checks.isNotBlank(request == null ? null : request.name(), "缺少变量名 name");
        return managed.getAdapter().setVariable(request.frameId(), request.scope(), request.name(), request.value());
    }

    /** 只淘汰已经结束或失败的旧记录，不限制列表里正在调试的会话。 */
    private void pruneTerminatedSessions() {
        List<ManagedSession> ended = sessions.values().stream()
            .filter(s -> s.getAdapter().state() == DebugSessionState.TERMINATED
                || s.getAdapter().state() == DebugSessionState.FAILED)
            .sorted(Comparator.comparingLong((ManagedSession s) -> s.getAdapter().startedAt()).reversed()).toList();
        for (int i = MAX_RETAINED_TERMINATED; i < ended.size(); i++) {
            sessions.remove(ended.get(i).getDebugId());
        }
    }

    @Getter
    private static class ManagedSession {

        private final String debugId; // 调试会话 ID
        private final String sessionId; // 关联聊天会话 ID
        private final Path workspaceRoot; // 校验后的工作区根目录
        private final DebugAdapter adapter; // 底层调试适配器

        ManagedSession(String debugId, String sessionId, Path workspaceRoot, DebugAdapter adapter) {
            this.debugId = debugId;
            this.sessionId = sessionId;
            this.workspaceRoot = workspaceRoot;
            this.adapter = adapter;
        }

        DebugSessionSummary summary() {
            return new DebugSessionSummary(debugId, sessionId, adapter.runtime().wire(), adapter.mode().wire(),
                adapter.state().wire(), adapter.label(), adapter.target(), adapter.currentThreadId(),
                adapter.currentLocation(), adapter.startedAt(), adapter.endedAt(), adapter.errorMessage(),
                adapter.exceptionBreakpoints());
        }
    }
}
