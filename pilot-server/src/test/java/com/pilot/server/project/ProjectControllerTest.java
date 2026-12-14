package com.pilot.server.project;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.permission.PermissionMode;
import com.pilot.core.project.InMemoryProjectRepository;
import com.pilot.core.session.SessionService;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.session.SessionCleanupService;
import com.pilot.server.workspace.WorkspaceService;

class ProjectControllerTest {
    @TempDir
    Path projectDir;

    private ProjectController controller() {
        InMemoryProjectRepository projects = new InMemoryProjectRepository();
        SessionService sessions = new SessionService();
        SessionCleanupService cleanup = mock(SessionCleanupService.class);
        AgentProperties properties =
            new AgentProperties(projectDir.toString(), PermissionMode.AUTO, 120, 3, 5, 300, 4, 120_000, true);
        Clock clock = Clock.fixed(Instant.parse("2026-12-11T00:00:00Z"), ZoneOffset.UTC);
        return new ProjectController(projects, sessions, cleanup, new WorkspaceService(), properties, clock);
    }

    @Test
    void createAndQueryExposeProjectSecurityPreset() {
        ProjectController controller = controller();

        ProjectController.ProjectResponse created = controller.create(new ProjectController.CreateProjectRequest("安全仓库",
            List.of(projectDir.toString()), null, "ask", true, null));

        assertEquals("ASK", created.permissionMode());
        assertEquals(Boolean.TRUE, created.sandboxEnabled());

        ProjectController.ProjectResponse fetched = controller.get(created.id());
        assertEquals("ASK", fetched.permissionMode());
        assertEquals(Boolean.TRUE, fetched.sandboxEnabled());

        List<ProjectController.ProjectResponse> listed = controller.list();
        assertEquals(1, listed.size());
        assertEquals("ASK", listed.getFirst().permissionMode());
        assertEquals(Boolean.TRUE, listed.getFirst().sandboxEnabled());
    }

    @Test
    void patchRenamesWithoutClobberingPresetAndSupportsUpdatingOrResettingPreset() {
        ProjectController controller = controller();
        ProjectController.ProjectResponse created = controller.create(new ProjectController.CreateProjectRequest("仓库 A",
            List.of(projectDir.toString()), null, "AUTO_EDIT", true, null));

        // 1. 仅重命名：不得覆盖既有安全预设
        ProjectController.ProjectResponse renamed =
            controller.rename(created.id(), new ProjectController.RenameProjectRequest("仓库 A-重命名"));
        assertEquals("仓库 A-重命名", renamed.name());
        assertEquals("AUTO_EDIT", renamed.permissionMode());
        assertEquals(Boolean.TRUE, renamed.sandboxEnabled());

        // 2. 仅更新权限档位（未传 name 与 sandboxEnabled）：保留原名和原沙箱开关
        ProjectController.ProjectResponse modeOnly =
            controller.rename(created.id(), new ProjectController.RenameProjectRequest(null, "READ_ONLY", null));
        assertEquals("仓库 A-重命名", modeOnly.name());
        assertEquals("READ_ONLY", modeOnly.permissionMode());
        assertEquals(Boolean.TRUE, modeOnly.sandboxEnabled());

        // 3. 完整保存并复位为继承全局（null / 空字符串）
        ProjectController.ProjectResponse inherited = controller.rename(created.id(),
            new ProjectController.RenameProjectRequest("仓库 A-继承", "", null, null, true));
        assertEquals("仓库 A-继承", inherited.name());
        assertNull(inherited.permissionMode());
        assertNull(inherited.sandboxEnabled());

        // 4. 独立安全预设端点支持切换和清空
        ProjectController.ProjectResponse updated = controller.updateSecurityPreset(created.id(),
            new ProjectController.SecurityPresetRequest("AUTO", false, null));
        assertEquals("AUTO", updated.permissionMode());
        assertEquals(Boolean.FALSE, updated.sandboxEnabled());

        ProjectController.ProjectResponse cleared = controller.updateSecurityPreset(created.id(),
            new ProjectController.SecurityPresetRequest(null, null, null));
        assertNull(cleared.permissionMode());
        assertNull(cleared.sandboxEnabled());
    }

    @Test
    void projectSandboxModeRoundTripsAndDerivesLegacyBoolean() {
        ProjectController controller = controller();
        ProjectController.ProjectResponse created = controller.create(new ProjectController.CreateProjectRequest("只读项目",
            List.of(projectDir.toString()), null, null, null, "READ_ONLY"));
        assertEquals("READ_ONLY", created.sandboxMode());
        assertEquals(Boolean.TRUE, created.sandboxEnabled());

        ProjectController.ProjectResponse updated = controller.updateSecurityPreset(created.id(),
            new ProjectController.SecurityPresetRequest(null, false, null));
        assertEquals("DANGER_FULL_ACCESS", updated.sandboxMode());
        assertEquals(Boolean.FALSE, updated.sandboxEnabled());
    }

    @Test
    void invalidPermissionModeReturnsBadRequest() {
        ProjectController controller = controller();
        ResponseStatusException createErr = assertThrows(ResponseStatusException.class,
            () -> controller.create(new ProjectController.CreateProjectRequest("坏配置", List.of(projectDir.toString()),
                null, "ROOT_ADMIN", true, null)));
        assertEquals(400, createErr.getStatusCode().value());

        ProjectController.ProjectResponse created =
            controller.create(new ProjectController.CreateProjectRequest("正常项目", List.of(projectDir.toString()), null));
        ResponseStatusException patchErr = assertThrows(ResponseStatusException.class, () -> controller
            .rename(created.id(), new ProjectController.RenameProjectRequest("正常项目", "INVALID", null, null, true)));
        assertEquals(400, patchErr.getStatusCode().value());

        ResponseStatusException putErr = assertThrows(ResponseStatusException.class, () -> controller
            .updateSecurityPreset(created.id(), new ProjectController.SecurityPresetRequest("INVALID", false, null)));
        assertEquals(400, putErr.getStatusCode().value());
    }
}
