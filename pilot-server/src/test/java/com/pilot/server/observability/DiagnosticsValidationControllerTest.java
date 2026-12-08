package com.pilot.server.observability;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunOutcome;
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
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.json.JsonMapper;

class DiagnosticsValidationControllerTest {
    @TempDir
    Path root;

    private Path workspace;
    private SessionService sessions;
    private ValidationLedger ledger;
    private RunSnapshotService snapshots;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() throws Exception {
        workspace = Files.createDirectories(root.resolve("workspace"));
        sessions = new SessionService();
        JsonMapper mapper = JsonMapper.builder().build();
        PilotDataDir dataDir = new PilotDataDir(root.resolve("data").toString());
        StorageHealthService storageHealth = new StorageHealthService();
        RunStateTracker runStates =
            new RunStateTracker(new InMemoryRunCheckpointRepository(), "inst-val", storageHealth);
        ledger = new ValidationLedger(dataDir, mapper);
        snapshots = new RunSnapshotService(mapper, dataDir);
        RecoveryReportService recovery = new RecoveryReportService();
        TaskDiagnosticsService diagnostics = new TaskDiagnosticsService(sessions, runStates, ledger, recovery,
            new DefaultListableBeanFactory().getBeanProvider(CommandTaskManager.class), storageHealth);
        diagnostics.setSnapshots(snapshots);
        DiagnosticsExportService exporter = new DiagnosticsExportService(sessions, recovery, runStates, mapper);
        DiagnosticsController controller =
            new DiagnosticsController(sessions, diagnostics, exporter, ledger, recovery, runStates);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void readOnlySessionValidationEndpointReturnsNoChanges() throws Exception {
        String sessionId = sessions.createSession("只读分析", workspace.toString()).id();
        sessions.publish(sessionId, "run_ro", new RunStarted("分析架构"));
        sessions.publish(sessionId, "run_ro", new RunCompleted("分析完成", List.of(), List.of()));

        mockMvc.perform(get("/api/sessions/{id}/validation", sessionId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.report.current").value(false))
            .andExpect(jsonPath("$.report.code").value(ValidationReason.NO_CHANGES))
            .andExpect(jsonPath("$.report.reason").value("本轮没有需要校验的代码改动"));
    }

    @Test
    void standaloneHtmlAndDocsSessionReturnsNoChanges() throws Exception {
        String sessionId = sessions.createSession("交互文档", workspace.toString()).id();
        sessions.publish(sessionId, "run_html", new RunStarted("生成说明页"));
        sessions.publish(sessionId, "run_html",
            new RunEnded(RunOutcome.COMPLETED, "", "已生成", List.of("docs/pilot-overview-interactive.html", "README.md"),
                List.of(), 0, 0, List.of(), List.of(), List.of(), false));

        mockMvc.perform(get("/api/sessions/{id}/validation", sessionId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.report.current").value(false))
            .andExpect(jsonPath("$.report.code").value(ValidationReason.NO_CHANGES));
    }

    @Test
    void cancelledCodeEditWithoutLedgerStillReportsNoEvidenceViaSnapshot() throws Exception {
        String sessionId = sessions.createSession("中途取消", workspace.toString()).id();
        Files.createDirectories(workspace.resolve("src"));
        Path target = workspace.resolve("src/Service.java");
        Files.writeString(target, "class Service {}\n");

        snapshots.bind("run_cancel", workspace, List.of());
        try {
            snapshots.beforeWrite(target);
            Files.writeString(target, "class Service { int v = 1; }\n");
        } finally {
            snapshots.finish();
            snapshots.clear();
        }
        sessions.publish(sessionId, "run_cancel", new RunStarted("修改服务"));
        sessions.publish(sessionId, "run_cancel", new RunCancelled("用户取消"));

        mockMvc.perform(get("/api/sessions/{id}/validation", sessionId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.report.current").value(false))
            .andExpect(jsonPath("$.report.code").value(ValidationReason.NO_EVIDENCE));
    }

    @Test
    void verifiedFailedAndStaleStatesStayAccurateAcrossFollowUpReadOnlyRun() throws Exception {
        String sessionId = sessions.createSession("代码修改", workspace.toString()).id();
        Files.createDirectories(workspace.resolve("src"));
        Path target = workspace.resolve("src/App.java");
        Files.writeString(target, "class App {}\n");
        String hash = WorkspaceFingerprint.of(workspace, List.of("src/App.java"));

        ledger.record(new ValidationEvidence("val_fail", sessionId, "run_1", hash, List.of("src/App.java"),
            List.of("mvn test → exit 1"), ValidationEvidence.FAILED, "env", "run", Instant.now()));
        mockMvc.perform(get("/api/sessions/{id}/validation", sessionId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.report.current").value(false))
            .andExpect(jsonPath("$.report.code").value(ValidationReason.FAILED));

        ledger.record(new ValidationEvidence("val_ok", sessionId, "run_2", hash, List.of("src/App.java"),
            List.of("mvn test → exit 0"), ValidationEvidence.PASSED, "env", "run", Instant.now()));
        sessions.publish(sessionId, "run_followup", new RunStarted("解释改动"));
        sessions.publish(sessionId, "run_followup", new RunCompleted("解释完毕", List.of(), List.of()));
        mockMvc.perform(get("/api/sessions/{id}/validation", sessionId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.report.current").value(true))
            .andExpect(jsonPath("$.report.code").value(ValidationReason.OK));

        Files.writeString(target, "class App { int changed; }\n");
        mockMvc.perform(get("/api/sessions/{id}/validation", sessionId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.report.current").value(false))
            .andExpect(jsonPath("$.report.code").value(ValidationReason.STALE_CANDIDATE));
    }
}
