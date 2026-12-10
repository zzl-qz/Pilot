// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.server.workbench;

import java.util.List;
import java.util.Objects;

import com.pilot.kit.util.Copies;
import com.pilot.server.project.ProjectController.ProjectResponse;
import com.pilot.server.session.SessionController.SessionResponse;
import com.pilot.server.settings.HealthController.HealthResponse;
import com.pilot.server.settings.SettingsController.SettingsResponse;

/**
 * 工作台首屏聚合快照 DTO（对应 {@code GET /api/workbench/snapshot}）。
 */
public record WorkbenchSnapshotResponse(HealthResponse health, SettingsResponse settings,
    List<ProjectResponse> projects, List<SessionResponse> sessions) {
    public WorkbenchSnapshotResponse {
        health = Objects.requireNonNull(health, "Health snapshot null is invalid: expected HealthResponse");
        settings = Objects.requireNonNull(settings, "Settings snapshot null is invalid: expected SettingsResponse");
        projects = Copies.list(projects);
        sessions = Copies.list(sessions);
    }
}
