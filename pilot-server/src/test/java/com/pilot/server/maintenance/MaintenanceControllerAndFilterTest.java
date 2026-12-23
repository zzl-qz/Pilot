package com.pilot.server.maintenance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import jakarta.servlet.FilterChain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.exec.ExecutionIsolation;
import com.pilot.core.exec.ExecutionSettings;
import com.pilot.core.exec.LocalExecutionBackend;
import com.pilot.server.compat.PluginCompatService;
import com.pilot.server.maintenance.backup.BackupService;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.StorageHealthService;
import com.pilot.server.workspace.RunSnapshotService;

class MaintenanceControllerAndFilterTest {

    @TempDir
    Path temp;

    @Test
    void controllerAggregatesStatusContractsAndMapsBusyPurgeToConflict() {
        BackupService backups = mock(BackupService.class);
        RetentionService retention = mock(RetentionService.class);
        PluginCompatService plugins = mock(PluginCompatService.class);
        StorageHealthService health = new StorageHealthService();
        ExecutionBackends.Selection execution = new ExecutionBackends.Selection(
            new LocalExecutionBackend(EnvironmentSanitizer.defaults()), ExecutionIsolation.CONTAINER, true, "未启用沙箱",
            ExecutionSettings.local());

        BackupService.Status backupStatus =
            new BackupService.Status("/data", 128L, 2, "20260101", health.snapshot(), List.of("tasks"), List.of());
        when(backups.status()).thenReturn(backupStatus);
        when(retention.snapshotUsage()).thenReturn(new RunSnapshotService.SnapshotUsage(4096L, 3));
        when(retention.retentionDays()).thenReturn(7);
        when(retention.attachmentsDays()).thenReturn(14);
        when(retention.snapshotsMaxMb()).thenReturn(512L);
        when(retention.purgeNow()).thenThrow(new DataMaintenance.Busy("维护锁正被占用"));

        MaintenanceController controller = new MaintenanceController(backups, retention, execution, plugins, health);

        MaintenanceController.Status status = controller.status();
        assertEquals(backupStatus, status.backup());
        assertEquals(7, status.retentionDays());
        assertEquals(14, status.attachmentsDays());
        assertEquals(512L, status.snapshotsMaxMb());
        assertEquals(4096L, status.snapshotBytes());
        assertEquals(3, status.snapshotRuns());
        assertTrue(status.executionIsolation().contains("未启用沙箱"));
        assertFalse(status.isolated());
        assertTrue(status.degraded());
        assertFalse(controller.contracts().contracts().isEmpty());

        ResponseStatusException conflict = assertThrows(ResponseStatusException.class, controller::purge);
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());

        assertThrows(IllegalArgumentException.class,
            () -> new MaintenanceController(backups, retention, execution, null, health));
        assertThrows(IllegalArgumentException.class,
            () -> new MaintenanceController(backups, retention, execution, plugins, null));
    }

    @Test
    void filterSkipsMaintenanceEndpointsAndRejectsRequestsDuringExclusiveWindow() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new MaintenanceFilter(null));

        PilotDataDir dataDir = new PilotDataDir(temp.resolve("filter-data").toString());
        MaintenanceFilter filter = new MaintenanceFilter(dataDir);

        assertTrue(filter.shouldNotFilter(new MockHttpServletRequest("GET", "/api/maintenance/status")));
        assertTrue(filter.shouldNotFilter(new MockHttpServletRequest("POST", "/api/maintenance/backup")));
        assertTrue(filter.shouldNotFilter(new MockHttpServletRequest("POST", "/api/maintenance/purge")));
        assertFalse(filter.shouldNotFilter(new MockHttpServletRequest("GET", "/api/sessions")));

        MockHttpServletResponse allowed = new MockHttpServletResponse();
        boolean[] invoked = {false};
        FilterChain chain = (req, res) -> invoked[0] = true;
        filter.doFilter(new MockHttpServletRequest("GET", "/api/sessions"), allowed, chain);
        assertTrue(invoked[0]);

        try (var exclusive = dataDir.maintenance().exclusive(Duration.ofSeconds(2))) {
            MockHttpServletResponse busy = CompletableFuture.supplyAsync(() -> {
                MockHttpServletResponse response = new MockHttpServletResponse();
                try {
                    filter.doFilter(new MockHttpServletRequest("GET", "/api/sessions"), response, chain);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                return response;
            }).join();
            assertEquals(503, busy.getStatus());
            assertEquals("2", busy.getHeader("Retry-After"));
        }
    }
}
