package com.pilot.server.workbench;

import java.util.List;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.kit.util.Checks;
import com.pilot.server.project.ProjectController;
import com.pilot.server.project.ProjectController.ProjectResponse;
import com.pilot.server.session.SessionController;
import com.pilot.server.session.SessionController.SessionResponse;
import com.pilot.server.settings.HealthController;
import com.pilot.server.settings.HealthController.HealthResponse;
import com.pilot.server.settings.SettingsController;
import com.pilot.server.settings.SettingsController.SettingsResponse;

/**
 * 工作台首屏聚合服务：通过查询端口汇总健康状态、配置设置、项目与会话列表，并对非回环访问强制剥离本机工作区路径。
 */
@Service
public class WorkbenchSnapshotService {

    private final Supplier<HealthResponse> healthQuery; // 健康状态查询端口
    private final Supplier<SettingsResponse> settingsQuery; // 全局设置查询端口
    private final Supplier<List<ProjectResponse>> projectsQuery; // 项目列表查询端口
    private final Supplier<List<SessionResponse>> sessionsQuery; // 会话列表查询端口

    @Autowired
    public WorkbenchSnapshotService(HealthController healthController, SettingsController settingsController,
        ProjectController projectController, SessionController sessionController) {
        this(Checks.isNotNull(healthController, "healthController 不能为空")::health,
            Checks.isNotNull(settingsController, "settingsController 不能为空")::get,
            Checks.isNotNull(projectController, "projectController 不能为空")::list,
            sessionListQuery(sessionController));
    }

    public WorkbenchSnapshotService(Supplier<HealthResponse> healthQuery, Supplier<SettingsResponse> settingsQuery,
        Supplier<List<ProjectResponse>> projectsQuery, Supplier<List<SessionResponse>> sessionsQuery) {
        this.healthQuery = Checks.isNotNull(healthQuery, "healthQuery 不能为空");
        this.settingsQuery = Checks.isNotNull(settingsQuery, "settingsQuery 不能为空");
        this.projectsQuery = Checks.isNotNull(projectsQuery, "projectsQuery 不能为空");
        this.sessionsQuery = Checks.isNotNull(sessionsQuery, "sessionsQuery 不能为空");
    }

    /** 采集工作台完整首屏快照；非回环调用强制剥离本机工作区绝对路径。 */
    public WorkbenchSnapshotResponse captureSnapshot(boolean isLoopbackClient) {
        HealthResponse safeHealth = redactWorkspaceIfRemote(healthQuery.get(), isLoopbackClient);
        return new WorkbenchSnapshotResponse(safeHealth, settingsQuery.get(), projectsQuery.get(), sessionsQuery.get());
    }

    private static Supplier<List<SessionResponse>> sessionListQuery(SessionController sessionController) {
        SessionController controller = Checks.isNotNull(sessionController, "sessionController 不能为空");
        return () -> controller.list(null);
    }

    /** 远程请求只隐藏健康信息里的本机工作目录，模型和工具状态仍可展示。 */
    private static HealthResponse redactWorkspaceIfRemote(HealthResponse health, boolean isLoopbackClient) {
        if (health == null || isLoopbackClient) {
            return health;
        }
        return new HealthResponse(health.status(), health.model(), health.tools(), health.permissionMode(), "",
            health.frontendStale(), health.sandbox());
    }
}
