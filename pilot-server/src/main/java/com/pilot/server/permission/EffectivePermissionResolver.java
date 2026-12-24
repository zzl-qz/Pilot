package com.pilot.server.permission;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.exec.SandboxMode;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.project.Project;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 生效权限解析器：按「会话显式覆盖 > 项目安全预设 > 全局 PermissionSettings」计算单次运行的权限档位与 OS 沙箱开关，
 * 供运行准备阶段统一装配会话级 {@link PermissionGate}。
 */
@Component
@Slf4j
public class EffectivePermissionResolver {

    /** 生效值的配置来源，便于日志、诊断或前端展示当前命中层级。 */
    public enum Source {
        SESSION, PROJECT, GLOBAL
    }

    /** 单次解析得到的生效权限配置。 */
    public record EffectivePermission(PermissionMode mode, SandboxMode sandboxMode, Source modeSource,
        Source sandboxSource) {
        public EffectivePermission {
            mode = mode == null ? PermissionMode.AUTO : mode;
            modeSource = modeSource == null ? Source.GLOBAL : modeSource;
            sandboxSource = sandboxSource == null ? Source.GLOBAL : sandboxSource;
        }

        public boolean sandboxEnabled() {
            return sandboxMode != null && sandboxMode.sandboxed();
        }
    }

    /** 会话级显式覆盖（任一字段为 null 表示该项不覆盖，继续向下回落）。 */
    public record SessionOverride(PermissionMode permissionMode, SandboxMode sandboxMode) {
        public static final SessionOverride NONE = new SessionOverride(null, null);

        public boolean isEmpty() {
            return permissionMode == null && sandboxMode == null;
        }
    }

    private static final ObjectMapper JSON = Jsons.mapper(); // 共享线程安全 JSON 编解码器
    private static final String OVERRIDES_FILE_NAME = "session-permissions.json"; // 会话覆盖持久化文件名

    private final PermissionSettings globalSettings; // 全局权限档位与沙箱配置
    private final ObjectProvider<ProjectRepository> projectsProvider; // Spring 容器内的项目仓储延迟提供者
    private final ObjectProvider<SessionService> sessionsProvider; // Spring 容器内的会话服务延迟提供者
    private final ObjectProvider<SessionPermissionMemory> sessionMemoryProvider; // Spring 容器内的会话临时允许记忆提供者
    private final ProjectRepository directProjects; // 非容器/测试直连的项目仓储
    private final SessionService directSessions; // 非容器/测试直连的会话服务
    private final SessionPermissionMemory directSessionMemory; // 非容器/测试直连的会话临时允许记忆
    private final Path storageFile; // 会话覆盖落盘文件（为 null 时仅驻留内存）
    private final Object persistenceLock = new Object(); // 串行化快照生成与原子写盘
    private final ConcurrentMap<String, SessionOverride> sessionOverrides = new ConcurrentHashMap<>(); // 会话级显式覆盖表

    @Autowired
    public EffectivePermissionResolver(PermissionSettings globalSettings,
        ObjectProvider<ProjectRepository> projectsProvider, ObjectProvider<SessionService> sessionsProvider,
        ObjectProvider<SessionPermissionMemory> sessionMemoryProvider, ObjectProvider<PilotDataDir> dataDirProvider) {
        this.globalSettings = Checks.isNotNull(globalSettings, "globalSettings 不能为空");
        this.projectsProvider = projectsProvider;
        this.sessionsProvider = sessionsProvider;
        this.sessionMemoryProvider = sessionMemoryProvider;
        this.directProjects = null;
        this.directSessions = null;
        this.directSessionMemory = null;
        PilotDataDir dataDir = dataDirProvider == null ? null : dataDirProvider.getIfAvailable();
        this.storageFile = dataDir == null ? null : dataDir.file(OVERRIDES_FILE_NAME);
        loadPersistedOverrides();
    }

    /** 供单测与非容器环境直接装配（纯内存，不落盘）。 */
    public EffectivePermissionResolver(PermissionSettings globalSettings, ProjectRepository projects,
        SessionService sessions, SessionPermissionMemory sessionMemory) {
        this(globalSettings, projects, sessions, sessionMemory, null);
    }

    /** 供单测验证跨重启会话权限/沙箱覆盖持久化。 */
    public EffectivePermissionResolver(PermissionSettings globalSettings, ProjectRepository projects,
        SessionService sessions, SessionPermissionMemory sessionMemory, PilotDataDir dataDir) {
        this.globalSettings = Checks.isNotNull(globalSettings, "globalSettings 不能为空");
        this.projectsProvider = null;
        this.sessionsProvider = null;
        this.sessionMemoryProvider = null;
        this.directProjects = projects;
        this.directSessions = sessions;
        this.directSessionMemory = sessionMemory;
        this.storageFile = dataDir == null ? null : dataDir.file(OVERRIDES_FILE_NAME);
        loadPersistedOverrides();
    }

    /** 为指定会话设置显式覆盖（两项均为 null 时等效于清除覆盖），并同步落盘以防服务重启后漂移。 */
    public void setSessionOverride(String sessionId, PermissionMode permissionMode, SandboxMode sandboxMode) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        String key = sessionId.strip();
        SessionOverride override = new SessionOverride(permissionMode, sandboxMode);
        if (override.isEmpty()) {
            sessionOverrides.remove(key);
        } else {
            sessionOverrides.put(key, override);
        }
        persistOverrides();
    }

    public void setSessionOverride(String sessionId, PermissionMode permissionMode, Boolean sandboxEnabled) {
        setSessionOverride(sessionId, permissionMode, toSandboxMode(sandboxEnabled));
    }

    /** 清除指定会话的显式覆盖（会话结束或用户切回继承时调用）。 */
    public void clearSessionOverride(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        if (sessionOverrides.remove(sessionId.strip()) != null) {
            persistOverrides();
        }
    }

    /** 没有单独设置的会话继续继承项目或全局配置。 */
    public SessionOverride sessionOverride(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return SessionOverride.NONE;
        }
        return sessionOverrides.getOrDefault(sessionId.strip(), SessionOverride.NONE);
    }

    /** 按会话 ID 计算当前生效的权限档位与沙箱开关。 */
    public EffectivePermission resolve(String sessionId) {
        return resolve(sessionId, null, (SandboxMode)null);
    }

    /** 按会话 ID 与当次运行显式覆盖（如 plan 只读或无人值守完全放行）计算生效配置。 */
    public EffectivePermission resolve(String sessionId, PermissionMode explicitModeOverride,
        SandboxMode explicitSandboxOverride) {
        SessionOverride stored = sessionOverride(sessionId);
        PermissionMode sessionMode = explicitModeOverride != null ? explicitModeOverride : stored.permissionMode();
        SandboxMode sessionSandbox = explicitSandboxOverride != null ? explicitSandboxOverride : stored.sandboxMode();
        Project project = projectOfSession(sessionId).orElse(null);
        return resolve(new SessionOverride(sessionMode, sessionSandbox), project);
    }

    /** 兼容旧调用方：布尔覆盖映射成工作区可写 / 完全访问。 */
    public EffectivePermission resolve(String sessionId, PermissionMode explicitModeOverride,
        Boolean explicitSandboxOverride) {
        return resolve(sessionId, explicitModeOverride, toSandboxMode(explicitSandboxOverride));
    }

    /** 纯函数合并：会话显式覆盖 > 项目安全预设 > 全局 {@link PermissionSettings}。 */
    public EffectivePermission resolve(SessionOverride sessionOverride, Project project) {
        // 1. 解析生效权限档位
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

        // 2. 解析生效命令沙箱模式
        SandboxMode sandboxMode;
        Source sandboxSource;
        if (sessionOverride != null && sessionOverride.sandboxMode() != null) {
            sandboxMode = sessionOverride.sandboxMode();
            sandboxSource = Source.SESSION;
        } else if (project != null && project.sandboxMode() != null) {
            sandboxMode = project.sandboxMode();
            sandboxSource = Source.PROJECT;
        } else {
            sandboxMode = globalSettings.sandboxMode();
            sandboxSource = Source.GLOBAL;
        }

        return new EffectivePermission(mode, sandboxMode, modeSource, sandboxSource);
    }

    public PermissionMode resolveMode(String sessionId) {
        return resolve(sessionId).mode();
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

    /** 解析权限档位字符串；空或非法值返回 null（调用方视为未配置，继续向下回落）。 */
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

    /** 顺着会话上保存的项目编号找权限设置，未关联项目时跳过这一层。 */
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

    /** 启动时读回用户给各个会话单独指定的权限。 */
    private void loadPersistedOverrides() {
        if (storageFile == null || !Files.isRegularFile(storageFile)) {
            return;
        }
        try {
            JsonNode root = JSON.readTree(Files.readString(storageFile, StandardCharsets.UTF_8));
            if (root == null || !root.isObject()) {
                return;
            }
            // 每个会话单独检查，缺少编号或结构不对的记录直接忽略。
            root.properties().forEach(entry -> {
                String sessionId = entry.getKey() == null ? "" : entry.getKey().strip();
                JsonNode node = entry.getValue();
                if (sessionId.isEmpty() || node == null || !node.isObject()) {
                    return;
                }
                // 权限和沙箱可以只指定其中一项，另一项继续继承上层配置。
                PermissionMode mode = parsePermissionMode(node.path("permissionMode").asString(null));
                SandboxMode sandbox = SandboxMode.parse(node.path("sandboxMode").asString(null), null);
                SessionOverride override = new SessionOverride(mode, sandbox);
                if (!override.isEmpty()) {
                    sessionOverrides.put(sessionId, override);
                }
            });
        } catch (IOException | RuntimeException e) {
            log.warn("读取持久化会话权限覆盖失败（忽略并继续启动） {}: {}", storageFile, e.getMessage());
        }
    }

    /** 只保存用户明确改过的项，不能把继承来的值也固定下来。 */
    private void persistOverrides() {
        if (storageFile == null) {
            return;
        }
        // 在写入锁内重新取值，避免较早生成的那份内容最后才落盘。
        synchronized (persistenceLock) {
            Map<String, Map<String, String>> snapshot = new LinkedHashMap<>();
            sessionOverrides.forEach((sessionId, override) -> {
                if (override == null || override.isEmpty()) {
                    return;
                }
                // 没单独设置的字段不写入文件，方便下次加载时继续继承。
                Map<String, String> entry = new LinkedHashMap<>();
                if (override.permissionMode() != null) {
                    entry.put("permissionMode", override.permissionMode().name());
                }
                if (override.sandboxMode() != null) {
                    entry.put("sandboxMode", override.sandboxMode().name());
                }
                snapshot.put(sessionId, entry);
            });
            try {
                FileTrees.writeAtomic(storageFile, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(snapshot));
            } catch (IOException | RuntimeException e) {
                log.warn("写入会话权限覆盖失败 {}: {}", storageFile, e.getMessage());
            }
        }
    }

    /** 兼容以前的沙箱开关，没传开关仍表示沿用上层选择。 */
    private static SandboxMode toSandboxMode(Boolean enabled) {
        if (enabled == null) {
            return null;
        }
        return enabled ? SandboxMode.WORKSPACE_WRITE : SandboxMode.DANGER_FULL_ACCESS;
    }
}
