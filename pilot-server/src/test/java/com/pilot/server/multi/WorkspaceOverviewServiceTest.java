package com.pilot.server.multi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.project.InMemoryProjectRepository;
import com.pilot.core.session.InMemorySessionRepository;
import com.pilot.core.session.SessionRepository;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.server.run.RunRegistry;

import tools.jackson.databind.json.JsonMapper;

class WorkspaceOverviewServiceTest {
    @TempDir
    Path workspace;

    @TempDir
    Path otherWorkspace;

    @TempDir
    Path commandStorage;

    @TempDir
    Path attached;

    @TempDir
    Path otherProjectRoot;

    @Test
    void groupsSessionsByWorkspace() {
        SessionRepository sessions = new InMemorySessionRepository();
        sessions.create("ses_a", "会话 A", workspace.toString(), Instant.now());
        sessions.create("ses_b", "会话 B", workspace.toString(), Instant.now());
        sessions.create("ses_c", "另一个工作区", otherWorkspace.toString(), Instant.now());

        WorkspaceOverviewService.Overview overview = service(sessions, "ses_a").overview(workspace.toString());

        assertEquals(List.of("ses_a", "ses_b"),
            overview.sessions().stream().map(WorkspaceOverviewService.SessionView::sessionId).toList());
        assertTrue(overview.sessions().getFirst().running());
        assertFalse(overview.sessions().getLast().running());
    }

    @Test
    void findsSessionsThatOnlyShareAnAttachedFolder() {
        SessionRepository sessions = new InMemorySessionRepository();
        sessions.create("ses_a", "会话 A", workspace.toString(), Instant.now(), "p1");
        sessions.create("ses_b", "会话 B", otherWorkspace.toString(), Instant.now(), "p1");
        sessions.create("ses_c", "会话 C", attached.toString(), Instant.now(), "p1");
        InMemoryProjectRepository projects = projects("p1", workspace, otherWorkspace, attached);

        WorkspaceOverviewService.Overview overview =
            service(sessions, null, projects).overview(workspace.toString());

        assertEquals(List.of("ses_a", "ses_b", "ses_c"),
            overview.sessions().stream().map(WorkspaceOverviewService.SessionView::sessionId).toList());
        assertEquals("p1", overview.projectId());
        assertEquals(3, overview.coordinationDirectories().size(), overview.coordinationDirectories().toString());

        // 从附加目录打开看板，同样能看到同项目里主目录不同的会话
        assertEquals(List.of("ses_a", "ses_b", "ses_c"),
            service(sessions, null, projects).overview(attached.toString()).sessions().stream()
                .map(WorkspaceOverviewService.SessionView::sessionId).toList());
    }

    @Test
    void keepsSessionsOfAnotherProjectOutOfTheOverview() {
        SessionRepository sessions = new InMemorySessionRepository();
        sessions.create("ses_a", "会话 A", workspace.toString(), Instant.now(), "p1");
        sessions.create("ses_b", "会话 B", otherProjectRoot.toString(), Instant.now(), "p2");
        InMemoryProjectRepository projects = projects("p1", workspace);
        projects.create("p2", "另一个项目", List.of(otherProjectRoot.toString()), Instant.now());

        WorkspaceOverviewService.Overview overview =
            service(sessions, null, projects).overview(workspace.toString());

        assertEquals(List.of("ses_a"),
            overview.sessions().stream().map(WorkspaceOverviewService.SessionView::sessionId).toList());
    }

    @Test
    void reportsRealWriteAndPlanLocksInOverview() {
        SessionRepository sessions = new InMemorySessionRepository();
        sessions.create("ses_write", "写会话", workspace.toString(), Instant.now());
        sessions.create("ses_plan", "只读会话", workspace.toString(), Instant.now());
        RunRegistry runs = new RunRegistry();
        assertTrue(runs.claim("run-w", "ses_write", workspace, false));
        assertTrue(runs.claim("run-p", "ses_plan", workspace, true));

        WorkspaceOverviewService overviewService =
            new WorkspaceOverviewService(sessions, runs, commands(), new InMemoryProjectRepository());
        WorkspaceOverviewService.Overview overview = overviewService.overview(workspace.toString());

        assertEquals(2, overview.activeLocks().size());
        assertTrue(overview.activeLocks().stream()
            .anyMatch(lock -> "ses_write".equals(lock.sessionId()) && "write".equals(lock.mode())));
        assertTrue(overview.activeLocks().stream()
            .anyMatch(lock -> "ses_plan".equals(lock.sessionId()) && "plan".equals(lock.mode())));
        var writeSession =
            overview.sessions().stream().filter(s -> "ses_write".equals(s.sessionId())).findFirst().orElseThrow();
        var planSession =
            overview.sessions().stream().filter(s -> "ses_plan".equals(s.sessionId())).findFirst().orElseThrow();
        assertEquals("write", writeSession.runMode());
        assertEquals("plan", planSession.runMode());
    }

    private WorkspaceOverviewService service(SessionRepository sessions, String runningSession) {
        return service(sessions, runningSession, new InMemoryProjectRepository());
    }

    private WorkspaceOverviewService service(SessionRepository sessions, String runningSession,
        InMemoryProjectRepository projects) {
        RunRegistry runs = new RunRegistry();
        if (runningSession != null) {
            runs.register("run-" + runningSession, runningSession);
        }
        return new WorkspaceOverviewService(sessions, runs, commands(), projects);
    }

    private InMemoryProjectRepository projects(String projectId, Path... folders) {
        InMemoryProjectRepository projects = new InMemoryProjectRepository();
        projects.create(projectId, "项目", Arrays.stream(folders).map(Path::toString).toList(), Instant.now());
        return projects;
    }

    private CommandTaskManager commands() {
        return new CommandTaskManager(commandStorage, JsonMapper.builder().build());
    }
}
