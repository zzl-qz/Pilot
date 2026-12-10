// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.server.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.TaskControlService;

class SessionSnapshotControllerTest {
    @Test
    void aggregatesSessionPlanQueueTaskContextAndActiveRunInSingleCall() {
        SessionService sessions = new SessionService();
        Session created = sessions.createSession("Snapshot Session", "/workspace");
        SessionSnapshotController controller = buildController(sessions, created.id(), Optional.of("run-42"));
        SessionSnapshotController.SessionSnapshotResponse snapshot = controller.fetchSessionSnapshot(created.id());

        assertEquals(created.id(), snapshot.session().id());
        assertEquals(1, snapshot.plan().size());
        assertEquals(1, snapshot.queue().entries().size());
        assertEquals("run-42", snapshot.activeRunId());
    }

    @Test
    void returnsNullActiveRunWhenSessionIsIdleAndNotFoundForMissingId() {
        SessionService sessions = new SessionService();
        Session idleSession = sessions.createSession("Idle", "/workspace");
        SessionSnapshotController controller = buildController(sessions, idleSession.id(), Optional.empty());

        assertNull(controller.fetchSessionSnapshot(idleSession.id()).activeRunId());
        assertThrows(ResponseStatusException.class, () -> controller.fetchSessionSnapshot("missing-id"));
    }

    private static SessionSnapshotController buildController(SessionService sessions, String sessionId,
        Optional<String> activeRun) {
        PlanRepository plans = mock(PlanRepository.class);
        RunStarter runStarter = mock(RunStarter.class);
        TaskControlService taskControls = mock(TaskControlService.class);
        when(plans.load(sessionId)).thenReturn(List.of(new PlanItem("step-1", "completed", null)));
        when(runStarter.queuedMessages(sessionId))
            .thenReturn(List.of(new RunStarter.QueuedMessage("next task", List.of(), List.of())));
        when(runStarter.queueHeld(sessionId)).thenReturn(false);
        when(runStarter.queueWaitingReason(sessionId)).thenReturn("");
        when(runStarter.activeRun(sessionId)).thenReturn(activeRun);
        return new SessionSnapshotController(new SessionSnapshotService(sessions, plans, runStarter, taskControls));
    }
}
