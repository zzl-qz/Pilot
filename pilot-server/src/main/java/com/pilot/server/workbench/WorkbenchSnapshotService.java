// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.server.workbench;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.server.project.ProjectController;
import com.pilot.server.project.ProjectController.ProjectResponse;
import com.pilot.server.session.SessionController;
import com.pilot.server.session.SessionController.SessionResponse;
import com.pilot.server.settings.HealthController;
import com.pilot.server.settings.HealthController.HealthResponse;
import com.pilot.server.settings.SettingsController;
import com.pilot.server.settings.SettingsController.SettingsResponse;

/**
 * 工作台首屏聚合服务：通过纯查询端口聚合健康状态、配置设置、项目与会话列表，
 * 不耦合 Servlet 传输层，并对非回环调用强制执行失败关闭的工作区脱敏策略。
 */
@Service
public class WorkbenchSnapshotService {
    private final Supplier<HealthResponse> healthQuery;
    private final Supplier<SettingsResponse> settingsQuery;
    private final Supplier<List<ProjectResponse>> projectsQuery;
    private final Supplier<List<SessionResponse>> sessionsQuery;

    /**
     * Spring 装配构造器：桥接现有领域装配端口，保持 DTO 结构单一真相。
     *
     * <p>示例：{@code new WorkbenchSnapshotService(health, settings, projects, sessions);}
     */
    @Autowired
    public WorkbenchSnapshotService(HealthController healthController, SettingsController settingsController,
        ProjectController projectController, SessionController sessionController) {
        this(
            Objects.requireNonNull(healthController,
                "healthController null is invalid: expected HealthController")::health,
            Objects.requireNonNull(settingsController,
                "settingsController null is invalid: expected SettingsController")::get,
            Objects.requireNonNull(projectController,
                "projectController null is invalid: expected ProjectController")::list,
            () -> Objects
                .requireNonNull(sessionController, "sessionController null is invalid: expected SessionController")
                .list(null));
    }

    /**
     * 面向测试与解耦调用的纯查询端口构造器（零 Spring / Servlet / Mock 依赖）。
     *
     * <p>示例：{@code new WorkbenchSnapshotService(() -> health, () -> settings, List::of, List::of);}
     */
    public WorkbenchSnapshotService(Supplier<HealthResponse> healthQuery, Supplier<SettingsResponse> settingsQuery,
        Supplier<List<ProjectResponse>> projectsQuery, Supplier<List<SessionResponse>> sessionsQuery) {
        this.healthQuery = Objects.requireNonNull(healthQuery, "healthQuery null is invalid: expected Supplier");
        this.settingsQuery = Objects.requireNonNull(settingsQuery, "settingsQuery null is invalid: expected Supplier");
        this.projectsQuery = Objects.requireNonNull(projectsQuery, "projectsQuery null is invalid: expected Supplier");
        this.sessionsQuery = Objects.requireNonNull(sessionsQuery, "sessionsQuery null is invalid: expected Supplier");
    }

    /**
     * 采集当前工作台完整首屏快照；非回环访问强制剥离本机工作区绝对路径。
     *
     * <p>示例：{@code WorkbenchSnapshotResponse snapshot = service.captureSnapshot(true);}
     */
    public WorkbenchSnapshotResponse captureSnapshot(boolean isLoopbackClient) {
        HealthResponse rawHealth = healthQuery.get();
        HealthResponse safeHealth = redactWorkspaceIfRemote(rawHealth, isLoopbackClient);
        return new WorkbenchSnapshotResponse(safeHealth, settingsQuery.get(), projectsQuery.get(), sessionsQuery.get());
    }

    private static HealthResponse redactWorkspaceIfRemote(HealthResponse health, boolean isLoopbackClient) {
        if (health == null || isLoopbackClient) {
            return health;
        }
        return new HealthResponse(health.status(), health.model(), health.tools(), health.permissionMode(), "",
            health.frontendStale(), health.sandbox());
    }
}
