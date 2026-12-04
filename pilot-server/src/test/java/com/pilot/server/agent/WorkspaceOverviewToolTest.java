package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.project.InMemoryProjectRepository;
import com.pilot.core.session.InMemorySessionRepository;
import com.pilot.core.session.SessionRepository;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.server.multi.WorkspaceOverviewService;
import com.pilot.server.run.RunRegistry;

import tools.jackson.databind.json.JsonMapper;

class WorkspaceOverviewToolTest {
    @TempDir
    Path workspace;

    @TempDir
    Path commandStorage;

    @Test
    void summarizesOtherSessionsWithoutTouchingFiles() throws IOException {
        SessionRepository sessions = new InMemorySessionRepository();
        sessions.create("ses_a", "会话 A", workspace.toString(), Instant.now());
        sessions.create("ses_b", "会话 B", workspace.toString(), Instant.now());
        WorkspaceOverviewTool tool = new WorkspaceOverviewTool(overviewService(sessions), workspace);

        String text = tool.execute(Map.of());

        assertTrue(text.contains("ses_a"));
        assertTrue(text.contains("ses_b"));
        assertEquals("workspace_overview", tool.name());
        assertTrue(tool.readOnly());
    }

    @Test
    void missingWorkspaceReturnsAnErrorInsteadOfThrowing() throws IOException {
        WorkspaceOverviewTool tool = new WorkspaceOverviewTool(
            overviewService(new InMemorySessionRepository()), workspace.resolve("missing"));

        assertTrue(tool.execute(Map.of()).startsWith("ERROR: "));
    }

    private WorkspaceOverviewService overviewService(SessionRepository sessions) {
        return new WorkspaceOverviewService(sessions, new RunRegistry(),
            new CommandTaskManager(commandStorage, JsonMapper.builder().build()), new InMemoryProjectRepository());
    }
}
