package com.pilot.server.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Set;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;

import com.pilot.core.permission.PermissionMode;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.permission.PermissionSettings;
import com.pilot.server.store.SqliteStore;

class HealthControllerTest {
    @Test
    void hidesWorkspaceFromNonLoopbackRequestsAndKeepsLoopbackBehavior() {
        AgentProperties agent = mock(AgentProperties.class);
        ModelSettings model = mock(ModelSettings.class);
        PermissionSettings permission = mock(PermissionSettings.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<ToolRegistry> registry = mock(ObjectProvider.class);
        when(agent.workspace()).thenReturn("/private/workspace");
        when(model.snapshot()).thenReturn(new ModelSettings.Snapshot("", "model", ""));
        when(permission.mode()).thenReturn(PermissionMode.AUTO);
        HealthController controller = new HealthController(agent, model, permission, registry);

        MockHttpServletRequest remote = new MockHttpServletRequest();
        remote.setRemoteAddr("192.0.2.10");
        assertEquals("", controller.health(remote).workspace());
        assertEquals("/private/workspace", controller.health(null).workspace());
        remote.setRemoteAddr("127.0.0.2");
        assertEquals("/private/workspace", controller.health(remote).workspace());
        remote.setRemoteAddr("::1");
        assertEquals("/private/workspace", controller.health(remote).workspace());
    }

    @Test
    void exposesNativeEngineStorageHealthAndActiveRunCount() {
        AgentProperties agent = mock(AgentProperties.class);
        ModelSettings model = mock(ModelSettings.class);
        PermissionSettings permission = mock(PermissionSettings.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<ToolRegistry> registry = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<SqliteStore> storeProvider = mock(ObjectProvider.class);
        SqliteStore store = mock(SqliteStore.class);
        when(agent.workspace()).thenReturn("/ws");
        when(model.snapshot()).thenReturn(new ModelSettings.Snapshot("", "model", ""));
        when(permission.mode()).thenReturn(PermissionMode.AUTO);
        when(storeProvider.getIfAvailable()).thenReturn(store);
        when(store.activeRunIds()).thenReturn(Set.of("run-1", "run-2"));

        HealthController controller = new HealthController(agent, model, permission, registry);
        controller.setSqliteStore(storeProvider);

        var ok = controller.health();
        Assertions.assertNotNull(ok.nativeEngine());
        Assertions.assertTrue("native".equals(ok.nativeEngine().mode()) || "fallback".equals(ok.nativeEngine().mode()));
        Assertions.assertTrue(ok.storageHealthy());
        assertEquals(2, ok.activeRuns());

        when(store.activeRunIds()).thenThrow(new IllegalStateException("sqlite locked"));
        var degraded = controller.health();
        Assertions.assertFalse(degraded.storageHealthy());
        assertEquals(0, degraded.activeRuns());
    }

    @Test
    void rejectsNullDependenciesOnConstruction() {
        AgentProperties agent = mock(AgentProperties.class);
        ModelSettings model = mock(ModelSettings.class);
        PermissionSettings permission = mock(PermissionSettings.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<ToolRegistry> registry = mock(ObjectProvider.class);

        assertThrows(IllegalArgumentException.class, () -> new HealthController(null, model, permission, registry));
        assertThrows(IllegalArgumentException.class, () -> new HealthController(agent, null, permission, registry));
        assertThrows(IllegalArgumentException.class, () -> new HealthController(agent, model, null, registry));
        assertThrows(IllegalArgumentException.class, () -> new HealthController(agent, model, permission, null));
    }
}
