package com.pilot.server.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.permission.PermissionMode;
import com.pilot.core.project.InMemoryProjectRepository;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.store.PilotDataDir;

class WorkspaceServiceTest {
    @Test
    void rootShortcutsRespectServerPlatformCaseRules(@TempDir Path temp) {
        var entries = WorkspaceService.roots(temp.resolve("Project"), temp.resolve("project"), List.of());
        assertEquals(File.separatorChar == '\\' ? 1 : 2, entries.size());
        assertEquals("主目录", entries.getFirst().label());
    }

    @Test
    void equivalentRootsAreDeduplicatedWithoutLosingTheHomeLabel(@TempDir Path temp) {
        var entries = WorkspaceService.roots(temp, temp.resolve("."), List.of(temp, temp.getRoot()));
        assertEquals(2, entries.size());
        assertEquals("主目录", entries.getFirst().label());
        assertEquals(temp.getRoot().toString(), entries.getLast().path());
    }

    @Test
    void restrictsFileAccessToRegisteredWorkspacesAndBlocksDotPilot(@TempDir Path temp) throws Exception {
        Path allowed = Files.createDirectories(temp.resolve("allowed-project"));
        Path unregistered = Files.createDirectories(temp.resolve("unregistered-dir"));
        Path normalFile = Files.writeString(allowed.resolve("README.md"), "ok");
        Path dotPilot = Files.createDirectories(allowed.resolve(".pilot"));
        Files.writeString(dotPilot.resolve("pilot.db"), "secret");

        AgentProperties props = new AgentProperties(allowed.toString(), null, 0, null, null, 0, 0, null, null);
        WorkspaceService service = new WorkspaceService(props, new InMemoryProjectRepository(),
            new InMemorySessionRepository(), new PilotDataDir(dotPilot.toString()));

        assertEquals(allowed.toRealPath(), service.requireRegisteredWorkspace(allowed.toString()));
        assertThrows(IllegalArgumentException.class, () -> service.requireRegisteredWorkspace(unregistered.toString()));
        assertEquals(normalFile.toRealPath(), service.requireSafeWorkspaceFile(allowed, "README.md"));
        IllegalArgumentException blocked = assertThrows(IllegalArgumentException.class,
            () -> service.requireSafeWorkspaceFile(allowed, ".pilot/pilot.db"));
        assertTrue(blocked.getMessage().contains(".pilot"));
    }

    @Test
    void exercisesWorkspaceControllerSessionFilesSupportAndSymbolControllerWithoutLoopback(@TempDir Path temp)
        throws Exception {
        Path ws = Files.createDirectories(temp.resolve("demo-ws"));
        Files.createDirectories(ws.resolve("src"));
        Files.createDirectories(ws.resolve("node_modules"));
        Files.createDirectories(ws.resolve(".pilot/rules"));
        Files.writeString(ws.resolve("AGENTS.md"), "# 约定\n## 测试规范\n使用单测。\n");
        Files.writeString(ws.resolve(".pilot/rules/style.md"), "globs: *.java\n保持代码简洁。\n");
        Files.writeString(ws.resolve("src/OrderService.java"), "public class OrderService {}\n");
        Files.writeString(ws.resolve("node_modules/Ignored.js"), "export function Ignored() {}\n");

        AgentProperties props = new AgentProperties(ws.toString(), PermissionMode.AUTO, 120, 3, 5, 300, 4, 120_000, true);
        WorkspaceService service = new WorkspaceService(props, new InMemoryProjectRepository(),
            new InMemorySessionRepository(), new PilotDataDir(ws.resolve(".pilot").toString()));
        WorkspaceController wsCtrl = new WorkspaceController(service);

        var tree = wsCtrl.tree(ws.toString(), "");
        assertTrue(tree.entries().stream().anyMatch(e -> e.directory() && "src".equals(e.name())));
        assertFalse(tree.entries().stream().anyMatch(e -> "node_modules".equals(e.name())));

        var flat = wsCtrl.files(ws.toString(), 50);
        assertTrue(flat.files().contains("AGENTS.md"));
        assertTrue(flat.files().contains("src/OrderService.java"));
        assertFalse(flat.files().contains("node_modules/Ignored.js"));

        var loaded = wsCtrl.file(ws.toString(), "src/OrderService.java");
        var saved = wsCtrl.save(new WorkspaceController.WorkspaceSaveRequest(ws.toString(), "src/OrderService.java",
            "public class OrderService { int v = 1; }\n", loaded.sha256()));
        assertEquals("src/OrderService.java", saved.path());
        assertEquals(409, assertThrows(ResponseStatusException.class,
            () -> wsCtrl.save(new WorkspaceController.WorkspaceSaveRequest(ws.toString(), "src/OrderService.java",
                "stale", loaded.sha256()))).getStatusCode().value());

        SessionService sessions = new SessionService();
        Session session = sessions.createSession("符号单测", ws.toString());
        WorkspaceSymbolController symbolCtrl = new WorkspaceSymbolController(sessions, props);
        assertTrue(symbolCtrl.symbols(session.id(), "order", 10).stream()
            .anyMatch(s -> "OrderService".equals(s.name())));
        assertTrue(symbolCtrl.rules(session.id(), "测试").stream().anyMatch(r -> "测试规范".equals(r.label())));

        assertThrows(IllegalArgumentException.class, () -> new WorkspaceController(null));
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceSymbolController(null, props));
    }
}
