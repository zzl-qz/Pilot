package com.pilot.server.workbench;

import java.util.List;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.project.ProjectController.ProjectResponse;
import com.pilot.server.session.SessionController.SessionResponse;
import com.pilot.server.settings.HealthController.HealthResponse;
import com.pilot.server.settings.SettingsController.SettingsResponse;

/**
 * 工作台首屏聚合快照 DTO（对应 GET /api/workbench/snapshot）。
 */
public record WorkbenchSnapshotResponse(HealthResponse health, SettingsResponse settings,
    List<ProjectResponse> projects, List<SessionResponse> sessions) {
    public WorkbenchSnapshotResponse {
        health = Checks.isNotNull(health, () -> new NullPointerException("health 不能为空"));
        settings = Checks.isNotNull(settings, () -> new NullPointerException("settings 不能为空"));
        projects = Copies.list(projects);
        sessions = Copies.list(sessions);
    }
}
