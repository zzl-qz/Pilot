package com.pilot.server.observability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunStarted;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.memory.InMemoryRunCheckpointRepository;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.server.run.RecoveryReportService;
import com.pilot.server.run.RunStateTracker;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.StorageHealthService;
import com.pilot.server.validation.ValidationEvidence;
import com.pilot.server.validation.ValidationLedger;
import com.pilot.server.validation.ValidationReason;
import com.pilot.server.validation.WorkspaceFingerprint;

import tools.jackson.databind.json.JsonMapper;

class TaskDiagnosticsServiceTest {
    @TempDir
    Path root;

    private SessionService sessions;
    private Path workspace;
    private String sessionId;
    private ValidationLedger ledger;
    private TaskDiagnosticsService diagnostics;

    @BeforeEach
    void setUp() throws Exception {
        workspace = Files.createDirectories(root.resolve("工作区 with spaces"));
        sessions = new SessionService();
        sessionId = sessions.createSession("校验证据诊断", workspace.toString()).id();
        ledger = new ValidationLedger(new PilotDataDir(root.resolve("data").toString()), JsonMapper.builder().build());
        StorageHealthService storageHealth = new StorageHealthService();
        diagnostics = new TaskDiagnosticsService(sessions,
            new RunStateTracker(new InMemoryRunCheckpointRepository(), "test-instance", storageHealth), ledger,
            new RecoveryReportService(), new DefaultListableBeanFactory().getBeanProvider(CommandTaskManager.class),
            storageHealth);
    }

    @ParameterizedTest
    @CsvSource({"passed, failed, false", "failed, passed, true", "passed, skipped, false"})
    void latestEvidenceControlsStatusAndFingerprintWhenTheFileSetChanges(String oldStatus, String latestStatus,
        boolean covered) throws Exception {
        Files.writeString(workspace.resolve("old.js"), "old content");
        Files.writeString(workspace.resolve("new.js"), "new content");
        record("old", "old.js", oldStatus, Instant.EPOCH);
        ValidationEvidence latest = record("latest", "new.js", latestStatus, Instant.EPOCH.plusSeconds(1));

        TaskDiagnosticsService.ValidationView view = diagnostics.diagnose(sessionId).validation();

        assertEquals(covered, view.covered());
        assertEquals(latestStatus, view.status());
        assertEquals(latest.candidateHash(), view.candidateHash(), "当前指纹必须使用最新证据的文件集合");
        assertEquals(latest.checks(), view.checks());
        assertEquals(latest.recordedAt(), view.recordedAt());
        assertEquals(latest.runId(), view.runId());
        assertEquals(covered ? "" : "skipped".equals(latestStatus) ? "这一轮没有跑完校验" : "最近一次校验没有通过", view.reason());
    }

    @Test
    void changingTheLatestArtifactInvalidatesItsPassingEvidence() throws Exception {
        Files.writeString(workspace.resolve("old.js"), "old content");
        Files.writeString(workspace.resolve("new.js"), "tested content");
        record("old", "old.js", "failed", Instant.EPOCH);
        record("latest", "new.js", "passed", Instant.EPOCH.plusSeconds(1));
        Files.writeString(workspace.resolve("new.js"), "changed after verification");

        TaskDiagnosticsService.ValidationView view = diagnostics.diagnose(sessionId).validation();

        assertFalse(view.covered());
        assertEquals("passed", view.status(), "记录的结果与它是否仍覆盖当前产物分别展示");
        assertEquals("run_latest", view.runId());
        assertEquals(WorkspaceFingerprint.of(workspace, List.of("new.js")), view.candidateHash());
        assertTrue(view.reason().contains("代码已变化"), view.reason());
    }

    @Test
    void emptyLedgerReportsNoEvidenceWithoutInventingAPassingStatus() {
        TaskDiagnosticsService.ValidationView view = diagnostics.diagnose(sessionId).validation();

        assertFalse(view.covered());
        assertEquals("还没有任何校验证据", view.reason());
        assertEquals("", view.status());
        assertEquals("", view.candidateHash());
        assertEquals(List.of(), view.checks());
        assertNull(view.recordedAt());
        assertEquals("", view.runId());
    }

    @Test
    void completedReadOnlyAndDocOnlyRunsReportNoChangesInsteadOfNoEvidence() {
        sessions.publish(sessionId, "run_ro", new RunStarted("分析工作区"));
        sessions.publish(sessionId, "run_ro", new RunCompleted("分析完成", List.of(), List.of()));

        TaskDiagnosticsService.ValidationView readOnlyView = diagnostics.diagnose(sessionId).validation();
        assertFalse(readOnlyView.covered());
        assertEquals(ValidationReason.NO_CHANGES, readOnlyView.code());
        assertEquals("本轮没有需要校验的代码改动", readOnlyView.reason());

        sessions.publish(sessionId, "run_doc", new RunStarted("生成交互文档"));
        sessions.publish(sessionId, "run_doc",
            new RunCompleted("文档已生成", List.of("docs/pilot-overview-interactive.html", "README.md"), List.of()));

        TaskDiagnosticsService.ValidationView docView = diagnostics.diagnose(sessionId).validation();
        assertEquals(ValidationReason.NO_CHANGES, docView.code());
    }

    @Test
    void unverifiedCodeChangeInLatestRunStillReportsNoEvidence() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/Order.java"), "class Order {}\n");
        sessions.publish(sessionId, "run_code", new RunStarted("改代码"));
        sessions.publish(sessionId, "run_code", new RunCompleted("已修改", List.of("src/Order.java"), List.of()));

        TaskDiagnosticsService.ValidationView view = diagnostics.diagnose(sessionId).validation();
        assertFalse(view.covered());
        assertEquals(ValidationReason.NO_EVIDENCE, view.code());
        assertEquals("还没有任何校验证据", view.reason());
        assertEquals(WorkspaceFingerprint.of(workspace, List.of("src/Order.java")), view.candidateHash());
    }

    private ValidationEvidence record(String id, String file, String status, Instant at) {
        ValidationEvidence evidence = new ValidationEvidence("val_" + id, sessionId, "run_" + id,
            WorkspaceFingerprint.of(workspace, List.of(file)), List.of(file),
            "skipped".equals(status) ? List.of()
                : List.of("npm test -- " + file + " → exit " + ("passed".equals(status) ? "0" : "1")),
            status, "test-environment", "run", at);
        ledger.record(evidence);
        return evidence;
    }
}
