package com.pilot.server.session.lookup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.permission.PermissionMode;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.server.config.AgentProperties;

class SessionLookupTest {

    @Test
    void requireReturnsExistingSessionAndThrowsNotFoundWhenMissing(@TempDir Path tempDir) {
        try (SessionService sessions = new SessionService()) {
            Session created = sessions.createSession("lookup-test", tempDir.toString());
            assertEquals(created.id(), SessionLookup.require(sessions, created.id()).id());

            ResponseStatusException missing =
                assertThrows(ResponseStatusException.class, () -> SessionLookup.require(sessions, "missing-id"));
            assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());
            assertTrue(missing.getReason().contains("session not found: missing-id"));
            assertEquals("会话不存在", SessionLookup.MISSING);
        }
    }

    @Test
    void resolvesWorkspaceWithFallbacksAndOptionalSessionHandling(@TempDir Path tempDir) {
        Path defaultDir = tempDir.resolve("default-ws");
        Path customDir = tempDir.resolve("custom-ws");
        AgentProperties properties =
            new AgentProperties(defaultDir.toString(), PermissionMode.AUTO, 10, 3, 5, 60, 2, 40_000, false);

        try (SessionService sessions = new SessionService()) {
            Session withWorkspace = sessions.createSession("with-ws", customDir.toString());
            Session withoutWorkspace = sessions.createSession("without-ws", null);

            assertEquals(customDir.toAbsolutePath().normalize(), SessionLookup.workspaceOf(withWorkspace));
            assertEquals(Path.of(System.getProperty("user.dir", ".")), SessionLookup.workspaceOf(withoutWorkspace));
            assertEquals(Path.of(System.getProperty("user.dir", ".")), SessionLookup.workspaceOf(null));

            assertEquals(customDir, SessionLookup.workspace(sessions, properties, withWorkspace.id()));
            assertEquals(defaultDir.toAbsolutePath().normalize(),
                SessionLookup.workspace(sessions, properties, withoutWorkspace.id()));

            assertNull(SessionLookup.workspaceOrNull(sessions, null));
            assertNull(SessionLookup.workspaceOrNull(sessions, "   "));
            assertEquals(customDir.toString(), SessionLookup.workspaceOrNull(sessions, withWorkspace.id()));
            assertThrows(ResponseStatusException.class, () -> SessionLookup.workspaceOrNull(sessions, "absent"));
        }
    }

    @Test
    void rejectsNullCollaboratorsWithIllegalArgument() {
        assertThrows(IllegalArgumentException.class, () -> SessionLookup.require(null, "id"));
        try (SessionService sessions = new SessionService()) {
            assertThrows(IllegalArgumentException.class, () -> SessionLookup.workspace(sessions, null, "id"));
        }
    }
}
