package com.pilot.server.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.run.RunStarter;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.workspace.WorkspaceService;

/**
 * WorktreeController 与 BranchController 构造守卫、参数校验与端到端行为测试。
 */
class WorktreeAndBranchControllerTest {

    @TempDir
    Path root;

    @Test
    void constructorsRejectNullDependencies() {
        GitWorktrees worktrees = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()));
        SessionService sessions = mock(SessionService.class);
        WorkspaceService workspaces = mock(WorkspaceService.class);
        AgentProperties properties = mock(AgentProperties.class);
        RunStarter runs = mock(RunStarter.class);

        assertThrows(IllegalArgumentException.class, () -> new WorktreeController(null, sessions, workspaces));
        assertThrows(IllegalArgumentException.class, () -> new WorktreeController(worktrees, null, workspaces));
        assertThrows(IllegalArgumentException.class, () -> new WorktreeController(worktrees, sessions, null));
        assertThrows(IllegalArgumentException.class, () -> new BranchController(null, properties, runs));
        assertThrows(IllegalArgumentException.class, () -> new BranchController(sessions, null, runs));
        assertThrows(IllegalArgumentException.class, () -> new BranchController(sessions, properties, null));
        assertThrows(IllegalArgumentException.class, () -> new GitWorktrees(null));
    }

    @Test
    void worktreeControllerLifecycleCreateInfoListHandoffAndPrune() throws Exception {
        Path repo = initRepo("wt-ctrl-repo");
        GitWorktrees worktrees = new GitWorktrees(new PilotDataDir(root.resolve("wt-ctrl-data").toString()));
        SessionService sessions = mock(SessionService.class);
        WorkspaceService workspaces = mock(WorkspaceService.class);
        when(workspaces.requireDirectory(repo.toString())).thenReturn(repo);

        WorktreeController controller = new WorktreeController(worktrees, sessions, workspaces);

        ResponseStatusException badReq = assertThrows(ResponseStatusException.class,
            () -> controller.create(new WorktreeController.CreateRequest("   ", "", "", "")));
        assertEquals(HttpStatus.BAD_REQUEST, badReq.getStatusCode());

        List<Session> createdSessions = new ArrayList<>();
        when(sessions.createSession(any(), any(), any(), eq(false))).thenAnswer(inv -> {
            Session s = new Session("ses_wt1", inv.getArgument(0), Instant.now(), SessionStatus.CREATED,
                inv.getArgument(1));
            createdSessions.add(s);
            return s;
        });

        WorktreeController.Opened opened =
            controller.create(new WorktreeController.CreateRequest(repo.toString(), "", "并行开发", null, false));
        assertEquals("ses_wt1", opened.sessionId());
        assertEquals("并行开发", opened.title());
        assertTrue(opened.worktreeBranch().startsWith("pilot/wt_"));

        WorktreeController.Info wtInfo = controller.info(opened.path());
        assertTrue(wtInfo.worktree());
        assertEquals(opened.worktreeBranch(), wtInfo.worktreeBranch());

        WorktreeController.Info mainInfo = controller.info(repo.toString());
        assertFalse(mainInfo.worktree());
        assertFalse(mainInfo.branch().isBlank());

        when(sessions.list()).thenReturn(createdSessions);
        List<WorktreeController.Listed> listed = controller.list(repo.toString());
        assertEquals(1, listed.size());
        assertEquals("ses_wt1", listed.getFirst().sessionId());
        assertFalse(listed.getFirst().orphan());

        Files.writeString(Path.of(opened.path(), "note.txt"), "from-wt\n");
        when(sessions.find("ses_wt1")).thenReturn(Optional.of(createdSessions.getFirst()));
        WorktreeController.Handed handed = controller.handoff("ses_wt1", true, false, false, false);
        assertEquals(1, handed.files());
        assertEquals("from-wt\n", Files.readString(repo.resolve("note.txt")));
        verify(sessions).moveToWorkspace("ses_wt1", handed.workspace());

        // 模拟会话已迁回原目录，原 worktree 成为孤儿并被 prune 清理
        when(sessions.list()).thenReturn(List.of());
        GitWorktrees.PruneResult pruned = controller.prune(true);
        assertEquals(1, pruned.removed().size());
        assertTrue(pruned.skipped().isEmpty());
        assertFalse(Files.exists(Path.of(opened.path())));
    }

    @Test
    void branchControllerValidatesRejectsConflictsAndSwitchesBranch() throws Exception {
        Path repo = initRepo("branch-ctrl-repo");
        SessionService sessions = mock(SessionService.class);
        AgentProperties properties = mock(AgentProperties.class);
        RunStarter runs = mock(RunStarter.class);
        Session session = new Session("ses_1", "主会话", Instant.now(), SessionStatus.CREATED, repo.toString());
        when(sessions.find("ses_1")).thenReturn(Optional.of(session));
        when(sessions.list()).thenReturn(List.of(session));

        BranchController controller = new BranchController(sessions, properties, runs);

        ResponseStatusException badName = assertThrows(ResponseStatusException.class,
            () -> controller.create("ses_1", new BranchController.BranchRequest("-bad")));
        assertEquals(HttpStatus.BAD_REQUEST, badName.getStatusCode());

        when(runs.claimRun("ses_1")).thenReturn(Optional.empty());
        ResponseStatusException busy = assertThrows(ResponseStatusException.class,
            () -> controller.create("ses_1", new BranchController.BranchRequest("feat/test")));
        assertEquals(HttpStatus.CONFLICT, busy.getStatusCode());

        when(runs.claimRun("ses_1")).thenReturn(Optional.of("slot_1"));
        when(runs.lockWorkspace("slot_1", repo.toAbsolutePath().normalize())).thenReturn(true);
        BranchController.BranchResponse resp =
            controller.create("ses_1", new BranchController.BranchRequest("feat/switch-ok"));
        assertEquals("feat/switch-ok", resp.name());
        assertEquals(repo.toAbsolutePath().normalize().toString(), resp.workspace());
        verify(runs).abandon("slot_1");

        GitWorktrees probe = new GitWorktrees(new PilotDataDir(root.resolve("probe").toString()));
        assertEquals("feat/switch-ok", probe.currentBranch(repo));
    }

    private Path initRepo(String name) throws Exception {
        Path repo = Files.createDirectories(root.resolve(name));
        git(repo, "init");
        git(repo, "config", "user.email", "t@example.com");
        git(repo, "config", "user.name", "test");
        git(repo, "config", "core.autocrlf", "false");
        Files.writeString(repo.resolve("README.md"), "init\n");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "init");
        return repo;
    }

    private static void git(Path directory, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));
    }
}
