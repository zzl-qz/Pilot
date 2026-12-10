package com.pilot.server.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.util.HostOs;

import tools.jackson.databind.ObjectMapper;

class CommandTaskControllerTest {
    @TempDir
    Path temp;

    @Test
    void runsUserCommandInWorkspaceAndStreamsOutput() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("repo"));
        SessionService sessions = new SessionService(Clock.systemUTC(), new InMemorySessionRepository());
        String sessionId = sessions.createSession("终端测试", workspace.toString()).id();
        CommandTaskManager manager = new CommandTaskManager(temp.resolve("commands"), new ObjectMapper());
        CommandTaskController controller = new CommandTaskController(sessions, manager);
        try {
            var started = controller.run(sessionId, new CommandTaskController.RunRequest("echo pilot-ok", null, 30));
            assertEquals("echo pilot-ok", started.command());
            assertTrue(started.taskId() != null && !started.taskId().isBlank());

            long deadline = System.currentTimeMillis() + 5_000;
            CommandTaskManager.Task current = started;
            while ("RUNNING".equals(current.status()) && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
                current = controller.status(sessionId, started.taskId());
            }
            assertEquals("COMPLETED", current.status());
            assertEquals(0, current.exitCode());
            var logs = controller.logs(sessionId, started.taskId(), 0, 16000);
            assertTrue(logs.text().contains("pilot-ok"), logs.text());
        } finally {
            manager.close();
        }
    }

    @Test
    void rejectsBlankCommandAndWorkspaceTraversalAndBuildsCrossPlatformShell() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("repo"));
        SessionService sessions = new SessionService(Clock.systemUTC(), new InMemorySessionRepository());
        String sessionId = sessions.createSession("边界测试", workspace.toString()).id();
        CommandTaskManager manager = new CommandTaskManager(temp.resolve("commands"), new ObjectMapper());
        CommandTaskController controller = new CommandTaskController(sessions, manager);
        try {
            ResponseStatusException empty = assertThrows(ResponseStatusException.class,
                () -> controller.run(sessionId, new CommandTaskController.RunRequest("   ", null, null)));
            assertEquals(HttpStatus.BAD_REQUEST, empty.getStatusCode());

            ResponseStatusException escape = assertThrows(ResponseStatusException.class,
                () -> controller.run(sessionId, new CommandTaskController.RunRequest("echo hi", "../outside", null)));
            assertEquals(HttpStatus.BAD_REQUEST, escape.getStatusCode());

            assertEquals(List.of("cmd.exe", "/d", "/s", "/c", "echo hi"),
                CommandTaskController.shellCommand("echo hi", true));
            assertEquals(List.of("/bin/sh", "-c", "echo hi"), CommandTaskController.shellCommand("echo hi", false));
            assertEquals(HostOs.isWindows() ? "cmd.exe" : "/bin/sh",
                CommandTaskController.shellCommand("echo hi", HostOs.isWindows()).get(0));
        } finally {
            manager.close();
        }
    }
}
