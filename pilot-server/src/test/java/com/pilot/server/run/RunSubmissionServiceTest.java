package com.pilot.server.run;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.event.RunFailed;
import com.pilot.core.session.SessionService;
import com.pilot.server.workspace.ChangeService;
import com.pilot.server.workspace.RunSnapshotService;

class RunSubmissionServiceTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesStartupFailureWhenPublishingFailureAlsoFails(boolean sameFailure) {
        SessionService sessions = mock(SessionService.class);
        RunStarter runs = mock(RunStarter.class);
        RuntimeException startupFailure = new IllegalStateException("cannot start");
        RuntimeException reportingFailure = sameFailure ? startupFailure : new IllegalStateException("cannot report");
        doThrow(startupFailure).when(runs).resume("session", "run");
        doThrow(reportingFailure).when(sessions).publish(eq("session"), eq("run"), any(RunFailed.class));

        RuntimeException actual =
            assertThrows(RuntimeException.class, () -> RunSubmissionService.resume(sessions, runs, "session", "run"));

        assertSame(startupFailure, actual);
        assertArrayEquals(sameFailure ? new Throwable[0] : new Throwable[] {reportingFailure}, actual.getSuppressed());
        verify(runs).abandon("run");
    }

    @Test
    void validatesDependenciesAndHandlesRunControllerEndpoints() {
        SessionService sessions = mock(SessionService.class);
        RunStarter runs = mock(RunStarter.class);
        RunSnapshotService snapshots = mock(RunSnapshotService.class);
        ChangeService changes = mock(ChangeService.class);
        TaskControlService tasks = mock(TaskControlService.class);

        assertThrows(IllegalArgumentException.class, () -> RunSubmissionService.resume(null, runs, "ses", "run"));
        assertThrows(IllegalArgumentException.class, () -> RunSubmissionService.resume(sessions, null, "ses", "run"));
        assertThrows(IllegalArgumentException.class, () -> new RunController(null, snapshots, changes));
        assertThrows(IllegalArgumentException.class, () -> new RunController(runs, null, changes));
        assertThrows(IllegalArgumentException.class, () -> new RunController(runs, snapshots, null));
        assertThrows(IllegalArgumentException.class, () -> new TaskControlController(null, runs, tasks));
        assertThrows(IllegalArgumentException.class, () -> new TaskControlController(sessions, null, tasks));
        assertThrows(IllegalArgumentException.class, () -> new TaskControlController(sessions, runs, null));

        RunController controller = new RunController(runs, snapshots, changes);
        when(runs.cancel("run-1")).thenReturn(true);
        assertTrue(controller.cancel("run-1").accepted());
        ResponseStatusException missingCancel =
            assertThrows(ResponseStatusException.class, () -> controller.cancel("run-missing"));
        assertEquals(HttpStatus.NOT_FOUND, missingCancel.getStatusCode());

        when(runs.pause("run-1")).thenReturn(true);
        assertTrue(controller.pause("run-1").accepted());
        ResponseStatusException busyPause =
            assertThrows(ResponseStatusException.class, () -> controller.pause("run-ended"));
        assertEquals(HttpStatus.CONFLICT, busyPause.getStatusCode());

        ChangeService.RunFileChange fileWithDiff =
            new ChangeService.RunFileChange("a.java", "M", 2, 1, "-old\n+new\n", null, true);
        ChangeService.RunChangeReport fullReport =
            new ChangeService.RunChangeReport("run-1", "/ws", true, List.of(fileWithDiff), 2, 1, false, null, true);
        when(snapshots.changes("run-1")).thenReturn(fullReport);
        ChangeService.RunChangeReport summary = controller.changes("run-1", true);
        assertNull(summary.files().getFirst().diff());

        RunSnapshotService.SnapshotMeta meta =
            new RunSnapshotService.SnapshotMeta("run-1", "/ws", List.of(), false, List.of());
        when(snapshots.meta("run-1")).thenReturn(meta);
        when(runs.lockWorkspace(any(), eq(Path.of("/ws")))).thenReturn(false);
        when(runs.workspaceOccupant(Path.of("/ws"))).thenReturn(Optional.of("会话 A"));
        ResponseStatusException conflictRollback =
            assertThrows(ResponseStatusException.class, () -> controller.rollback("run-1"));
        assertEquals(HttpStatus.CONFLICT, conflictRollback.getStatusCode());
    }
}
