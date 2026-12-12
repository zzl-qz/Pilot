package com.pilot.server.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.permission.PermissionMode;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.server.config.AgentProperties;

class ProjectInstructionsControllerTest {
    @TempDir
    Path tempDir;

    private ProjectInstructionsController controller(Path workspace) {
        SessionService sessions = new SessionService();
        AgentProperties properties =
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 120, 3, 5, 300, 4, 120_000, true);
        return new ProjectInstructionsController(sessions, new WorkspaceService(), properties);
    }

    @Test
    void readsWritesClearsAndListsRulesSafely() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("repo"));
        SessionService sessions = new SessionService();
        Session created = sessions.createSession("测试项目说明", workspace.toString());
        AgentProperties properties =
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 120, 3, 5, 300, 4, 120_000, true);
        ProjectInstructionsController ctrl =
            new ProjectInstructionsController(sessions, new WorkspaceService(), properties);

        Path rulesDir = Files.createDirectories(workspace.resolve(".pilot/rules/backend"));
        Files.writeString(rulesDir.resolve("java-style.md"), "# 规范\n优先使用 Checks 断言。\n");
        Files.writeString(rulesDir.resolve("ignore.txt"), "not markdown");

        var initial = ctrl.sessionInstructions(created.id());
        assertFalse(initial.exists());
        assertEquals("", initial.content());
        assertEquals(ProjectRulesFile.MAX_CHARS, initial.maxChars());
        assertEquals(1, initial.rules().size());
        assertEquals("backend/java-style.md", initial.rules().get(0).name());
        assertEquals(".pilot/rules/backend/java-style.md", initial.rules().get(0).path());
        assertTrue(initial.rules().get(0).preview().contains("优先使用 Checks"));

        var saved = ctrl.saveSessionInstructions(created.id(),
            new ProjectInstructionsController.SaveInstructionsRequest("# AGENTS\r\n- 执行 ./mvnw test\r\n"));
        assertTrue(saved.exists());
        assertEquals("# AGENTS\n- 执行 ./mvnw test\n", saved.content());
        assertEquals("# AGENTS\n- 执行 ./mvnw test\n", Files.readString(workspace.resolve("AGENTS.md")));

        var viaWorkspace = ctrl.workspaceInstructions(workspace.toString());
        assertTrue(viaWorkspace.exists());
        assertEquals("# AGENTS\n- 执行 ./mvnw test\n", viaWorkspace.content());

        var cleared = ctrl.saveWorkspaceInstructions(workspace.toString(),
            new ProjectInstructionsController.SaveInstructionsRequest("   \n  "));
        assertFalse(cleared.exists());
        assertFalse(Files.exists(workspace.resolve("AGENTS.md")));
    }

    @Test
    void rejectsOversizedAgentsAndSymlinkTargets() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("repo2"));
        ProjectInstructionsController ctrl = controller(workspace);

        String tooLong = "A".repeat(ProjectRulesFile.MAX_CHARS + 1);
        ResponseStatusException sizeError =
            assertThrows(ResponseStatusException.class, () -> ctrl.saveWorkspaceInstructions(workspace.toString(),
                new ProjectInstructionsController.SaveInstructionsRequest(tooLong)));
        assertEquals(400, sizeError.getStatusCode().value());

        Path outside = tempDir.resolve("outside.md");
        Files.writeString(outside, "external");
        try {
            Files.createSymbolicLink(workspace.resolve("AGENTS.md"), outside);
        } catch (UnsupportedOperationException | SecurityException | IOException e) {
            Assumptions.assumeTrue(false, "当前文件系统不支持创建符号链接：" + e.getMessage());
        }
        ResponseStatusException symlinkError =
            assertThrows(ResponseStatusException.class, () -> ctrl.saveWorkspaceInstructions(workspace.toString(),
                new ProjectInstructionsController.SaveInstructionsRequest("overwrite")));
        assertEquals(400, symlinkError.getStatusCode().value());
    }
}
