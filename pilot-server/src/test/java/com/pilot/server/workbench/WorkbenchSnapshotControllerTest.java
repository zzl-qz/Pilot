// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.server.workbench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.Test;

import com.pilot.server.project.ProjectController.ProjectResponse;
import com.pilot.server.session.SessionController.SessionResponse;
import com.pilot.server.settings.HealthController.HealthResponse;
import com.pilot.server.settings.SettingsController.SettingsResponse;

class WorkbenchSnapshotControllerTest {
    @Test
    void preservesWorkspaceForLoopbackAndRedactsForRemoteOrNullRequest() {
        HealthResponse rawHealth =
            new HealthResponse("ok", "gpt-5", List.of("read_symbol"), "AUTO", "/repo", false, null);
        SettingsResponse settings = mock(SettingsResponse.class);
        WorkbenchSnapshotController controller =
            new WorkbenchSnapshotController(new WorkbenchSnapshotService(() -> rawHealth, () -> settings,
                () -> List.of(mock(ProjectResponse.class)), () -> List.of(mock(SessionResponse.class))));

        WorkbenchSnapshotResponse local = controller.getSnapshot(mockRequestWithRemoteAddr("127.0.0.1"));
        assertEquals("/repo", local.health().workspace());
        assertEquals(1, local.projects().size());
        assertEquals(1, local.sessions().size());

        WorkbenchSnapshotResponse remote = controller.getSnapshot(mockRequestWithRemoteAddr("192.168.1.25"));
        assertEquals("", remote.health().workspace());

        // 请求上下文缺失时必须失败关闭，禁止向未知调用方暴露本机工作区路径。
        assertEquals("", controller.getSnapshot(null).health().workspace());
    }

    @Test
    void normalizesNullCollectionsAndRejectsNullDependencies() {
        HealthResponse health = new HealthResponse("ok", "gpt-5", List.of(), "AUTO", "", false, null);
        SettingsResponse settings = mock(SettingsResponse.class);
        WorkbenchSnapshotService service =
            new WorkbenchSnapshotService(() -> health, () -> settings, () -> null, () -> null);

        WorkbenchSnapshotResponse snapshot = service.captureSnapshot(true);
        assertEquals(List.of(), snapshot.projects());
        assertEquals(List.of(), snapshot.sessions());
        assertThrows(NullPointerException.class, () -> new WorkbenchSnapshotController(null));
        assertThrows(NullPointerException.class,
            () -> new WorkbenchSnapshotResponse(null, settings, List.of(), List.of()));
    }

    private static HttpServletRequest mockRequestWithRemoteAddr(String remoteAddr) {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn(remoteAddr);
        return request;
    }
}
