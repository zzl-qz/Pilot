package com.pilot.server.permission;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.project.Project;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;

/**
 * 生效权限解析器：按 {@code 会话显式覆盖 > 项目安全预设(Project.permissionMode / sandboxEnabled) > 全局 PermissionSettings}
 * 计算单次运行的权限档位与 OS 沙箱开关，供 {@code AgentRunPreparation} 统一装配会话级 {@link PermissionGate}。
 */
@Component
public final class EffectivePermissionResolver {
    /** 生效值的配置来源，便于日志、诊断或前端展示当前命中哪一层级。 */
    public enum Source {
        SESSION, PROJECT, GLOBAL
    }

    /** 单次解析得到的生效权限配置。 */
    public record EffectivePermission(PermissionMode mode, boolean sandboxEnabled, Source modeSource,
        Source sandboxSource) {
        public EffectivePermission {
            mode = mode == null ? PermissionMode.AUTO : mode;
            modeSource = modeSource == null ? Source.GLOBAL : modeSource;
            sandboxSource = sandboxSource == null ? Source.GLOBAL : sandboxSource;
        }
    }

    /** 会话级显式覆盖（任一字段为 {@code null} 表示该项不覆盖，继续向下回落）。 */
    public record SessionOverride(PermissionMode permissionMode, Boolean sandboxEnabled) {
        public static final SessionOverride NONE = new SessionOverride(null, null);

        public boolean isEmpty() {
            return permissionMode == null && sandboxEnabled == null;
        }
    }

    private final PermissionSettings globalSettings;
    private final ObjectProvider<ProjectRepository> projectsProvider;
    private final ObjectProvider<SessionService> sessionsProvider;
    private final ObjectProvider<SessionPermissionMemory> sessionMemoryProvider;
    private final ProjectRepository directProjects;
    private final SessionService directSessions;
    private final SessionPermissionMemory directSessionMemory;
    private final ConcurrentMap<String, SessionOverride> sessionOverrides = new ConcurrentHashMap<>();

    @Autowired
    public EffectivePermissionResolver(PermissionSettings globalSettings,
        ObjectProvider<ProjectRepository> projectsProvider, ObjectProvider<SessionService> sessionsProvider,
        ObjectProvider<SessionPermissionMemory> sessionMemoryProvider) {
        this.globalSettings = Objects.requireNonNull(globalSettings, "globalSettings must not be null");
        this.projectsProvider = projectsProvider;
        this.sessionsProvider = sessionsProvider;
        this.sessionMemoryProvider = sessionMemoryProvider;
        this.directProjects = null;
        this.directSessions = null;
        this.directSessionMemory = null;
    }

    /** 供单测与非容器环境直接装配。 */
    public EffectivePermissionResolver(PermissionSettings globalSettings, ProjectRepository projects,
        SessionService sessions, SessionPermissionMemory sessionMemory) {
        this.globalSettings = Objects.requireNonNull(globalSettings, "globalSettings must not be null");
        this.projectsProvider = null;
        this.sessionsProvider = null;
        this.sessionMemoryProvider = null;
        this.directProjects = projects;
        this.directSessions = sessions;
        this.directSessionMemory = sessionMemory;
    }

    /** 为指定会话设置显式覆盖（两项均为 null 时等效于清除覆盖）。 */
    public void setSessionOverride(String sessionId, PermissionMode permissionMode, Boolean sandboxEnabled) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        String key = sessionId.strip();
        SessionOverride override = new SessionOverride(permissionMode, sandboxEnabled);
        if (override.isEmpty()) {
            sessionOverrides.remove(key);
        } else {
            sessionOverrides.put(key, override);
        }
    }

    /** 清除指定会话的显式覆盖（会话结束或用户切回继承时调用）。 */
    public void clearSessionOverride(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        sessionOverrides.remove(sessionId.strip());
    }

    public SessionOverride sessionOverride(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return SessionOverride.NONE;
        }
        return sessionOverrides.getOrDefault(sessionId.strip(), SessionOverride.NONE);
    }

    /** 按会话 ID 计算当前生效的权限档位与沙箱开关。 */
    public EffectivePermission resolve(String sessionId) {
        return resolve(sessionId, null, null);
    }

    /**
     * 按会话 ID 计算当前生效配置；若调用方提供了当次运行的显式覆盖（如 plan 模式强制 {@code READ_ONLY} 或
     * unattended fullAccess 强制 {@code AUTO}），优先于会话存储覆盖、项目预设与全局设置。
     */
    public EffectivePermission resolve(String sessionId, PermissionMode explicitModeOverride,
        Boolean explicitSandboxOverride) {
        SessionOverride stored = sessionOverride(sessionId);
        PermissionMode sessionMode = explicitModeOverride != null ? explicitModeOverride : stored.permissionMode();
        Boolean sessionSandbox = explicitSandboxOverride != null ? explicitSandboxOverride : stored.sandboxEnabled();
        Project project = projectOfSession(sessionId).orElse(null);
        return resolve(new SessionOverride(sessionMode, sessionSandbox), project);
    }

    /** 纯函数合并：会话显式覆盖 > 项目安全预设 > 全局 {@link PermissionSettings}。 */
    public EffectivePermission resolve(SessionOverride sessionOverride, Project project) {
        PermissionMode mode;
        Source modeSource;
        PermissionMode projectMode = project == null ? null : parsePermissionMode(project.permissionMode());
        if (sessionOverride != null && sessionOverride.permissionMode() != null) {
            mode = sessionOverride.permissionMode();
            modeSource = Source.SESSION;
        } else if (projectMode != null) {
            mode = projectMode;
            modeSource = Source.PROJECT;
        } else {
            mode = globalSettings.mode();
            modeSource = Source.GLOBAL;
        }

        boolean sandboxEnabled;
        Source sandboxSource;
        if (sessionOverride != null && sessionOverride.sandboxEnabled() != null) {
            sandboxEnabled = sessionOverride.sandboxEnabled();
            sandboxSource = Source.SESSION;
        } else if (project != null && project.sandboxEnabled() != null) {
            sandboxEnabled = project.sandboxEnabled();
            sandboxSource = Source.PROJECT;
        } else {
            sandboxEnabled = globalSettings.sandboxEnabled();
            sandboxSource = Source.GLOBAL;
        }
        return new EffectivePermission(mode, sandboxEnabled, modeSource, sandboxSource);
    }

    public PermissionMode resolveMode(String sessionId) {
        return resolve(sessionId).mode();
    }

    public boolean resolveSandboxEnabled(String sessionId) {
        return resolve(sessionId).sandboxEnabled();
    }

    /** 为会话构造动态感知项目预设与会话覆盖的 {@link PermissionGate}，并自动叠加 {@link SessionPermissionMemory}。 */
    public PermissionGate gateForSession(String sessionId) {
        return gateForSession(sessionId, null, null);
    }

    /** 为单次运行构造动态 {@link PermissionGate}（支持 planMode / fullAccess 等显式覆盖）。 */
    public PermissionGate gateForSession(String sessionId, PermissionMode explicitModeOverride,
        Boolean explicitSandboxOverride) {
        PolicyPermissionGate policyGate =
            new PolicyPermissionGate(() -> resolve(sessionId, explicitModeOverride, explicitSandboxOverride).mode(),
                () -> resolve(sessionId, explicitModeOverride, explicitSandboxOverride).sandboxEnabled());
        SessionPermissionMemory memory = sessionMemory();
        return memory == null ? policyGate : memory.wrap(policyGate, sessionId);
    }

    /** 解析权限档位字符串；空或非法值返回 {@code null}（调用方视为未配置，继续向下回落）。 */
    public static PermissionMode parsePermissionMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return PermissionMode.valueOf(raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private Optional<Project> projectOfSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        SessionService sessionService = sessions();
        ProjectRepository projectRepository = projects();
        if (sessionService == null || projectRepository == null) {
            return Optional.empty();
        }
        return sessionService.find(sessionId.strip()).map(Session::projectId).filter(id -> !id.isBlank())
            .flatMap(projectRepository::find);
    }

    private ProjectRepository projects() {
        if (directProjects != null) {
            return directProjects;
        }
        return projectsProvider == null ? null : projectsProvider.getIfAvailable();
    }

    private SessionService sessions() {
        if (directSessions != null) {
            return directSessions;
        }
        return sessionsProvider == null ? null : sessionsProvider.getIfAvailable();
    }

    private SessionPermissionMemory sessionMemory() {
        if (directSessionMemory != null) {
            return directSessionMemory;
        }
        return sessionMemoryProvider == null ? null : sessionMemoryProvider.getIfAvailable();
    }
}
