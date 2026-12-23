package com.pilot.server.observability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import com.pilot.core.session.SessionService;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.server.maintenance.RetentionService;
import com.pilot.server.run.RecoveryReportService;
import com.pilot.server.run.RunStateTracker;
import com.pilot.server.store.StorageHealthService;
import com.pilot.server.validation.ValidationLedger;

import tools.jackson.databind.json.JsonMapper;

class MetricsAndDiagnosticsGuardTest {

    @Test
    void runMetricsAndMetricsControllerAggregateCountsAndAverageDuration() {
        RunMetrics metrics = new RunMetrics();
        assertEquals(0L, metrics.snapshot().averageRunMs());

        metrics.count("event.tool.started");
        metrics.recordRun("completed", 300L);
        metrics.recordRun("failed", -50L);

        RetentionService retention = mock(RetentionService.class);
        when(retention.retentionDays()).thenReturn(30);
        MetricsController controller = new MetricsController(metrics, retention);
        MetricsController.MetricsResponse response = controller.metrics();

        assertEquals(30, response.retentionDays());
        assertEquals(2L, response.metrics().runs());
        assertEquals(300L, response.metrics().totalRunMs());
        assertEquals(150L, response.metrics().averageRunMs());
        assertEquals(1L, response.metrics().counters().get("event.tool.started"));
        assertEquals(1L, response.metrics().counters().get("run.completed"));
        assertEquals(1L, response.metrics().counters().get("run.failed"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void observabilityConstructorsRejectNullDependencies() {
        RunMetrics metrics = new RunMetrics();
        RetentionService retention = mock(RetentionService.class);
        SessionService sessions = mock(SessionService.class);
        RunStateTracker runStates = mock(RunStateTracker.class);
        ValidationLedger ledger = mock(ValidationLedger.class);
        RecoveryReportService recovery = new RecoveryReportService();
        ObjectProvider<CommandTaskManager> tasks = mock(ObjectProvider.class);
        StorageHealthService health = new StorageHealthService();
        JsonMapper mapper = JsonMapper.builder().build();
        TaskDiagnosticsService diagnostics =
            new TaskDiagnosticsService(sessions, runStates, ledger, recovery, tasks, health);
        DiagnosticsExportService exporter = new DiagnosticsExportService(sessions, recovery, runStates, mapper);

        assertThrows(IllegalArgumentException.class, () -> new MetricsController(null, retention));
        assertThrows(IllegalArgumentException.class, () -> new MetricsController(metrics, null));
        assertThrows(IllegalArgumentException.class, () -> new ModelRequestDumpConfiguration(false, null));
        assertThrows(IllegalArgumentException.class,
            () -> new DiagnosticsExportService(null, recovery, runStates, mapper));
        assertThrows(IllegalArgumentException.class,
            () -> new DiagnosticsController(null, diagnostics, exporter, recovery, runStates));
        assertThrows(IllegalArgumentException.class,
            () -> new TaskDiagnosticsService(null, runStates, ledger, recovery, tasks, health));
        assertThrows(IllegalArgumentException.class, () -> diagnostics.validationView(null));
    }
}
