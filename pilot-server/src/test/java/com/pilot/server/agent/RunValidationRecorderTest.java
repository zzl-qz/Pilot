package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.MockMakers.SUBCLASS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.TaskControlStatus;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.validation.ValidationEvidence;
import com.pilot.server.validation.ValidationLedger;
import com.pilot.server.validation.ValidationStatusService;
import com.pilot.server.validation.VerificationPolicyService;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.ObjectMapper;

class RunValidationRecorderTest {
    @TempDir
    Path workspace;

    @Test
    void goalKeepsThePassingCheckButDoesNotVerifyAMissingPolicyRequirement() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        PilotDataDir data = new PilotDataDir(workspace.resolve(".pilot").toString());
        TaskControlService tasks = new TaskControlService(mapper, data);
        ValidationLedger ledger = new ValidationLedger(data, mapper);
        WorkspaceToolFactory factory = mock(WorkspaceToolFactory.class, withSettings().mockMaker(SUBCLASS));
        when(factory.resolve(workspace.toString())).thenReturn(workspace);
        RunSnapshotService snapshots = mock(RunSnapshotService.class, withSettings().mockMaker(SUBCLASS));
        var files = List.of(new RunSnapshotService.SnapshotEntry("app.js", true));
        when(snapshots.meta("run_1"))
            .thenReturn(new RunSnapshotService.SnapshotMeta("run_1", workspace.toString(), files, true, List.of()));
        Files.writeString(workspace.resolve("app.js"), "const value = 1;");
        List<String> checks = List.of("npm test → exit 0");
        for (String mode : List.of("all", "any", "override", "none", "absent", "goalFailed")) {
            Path policy = workspace.resolve("pilot.policy.yaml");
            Files.deleteIfExists(policy);
            if (!mode.equals("none")) {
                String rule = mode.equals("override") ? "allowOverride: true"
                    : "require: " + (mode.equals("any") ? "any" : "all");
                Files.writeString(policy,
                    "checks:\n  \"app.js\": [\"npm test\", \"npm run lint\"]\ncompletion:\n  " + rule + "\n");
            }
            var task = tasks.start(mode, "验证修改", List.of(), List.of());
            tasks.execution(mode, task, new TaskControlService.Execution("GOAL", "", List.of(), List.of(), 0, 0,
                List.of(), "EXECUTING", "", 0, ""));
            if (mode.equals("goalFailed")) {
                tasks.status(mode, TaskControlStatus.VERIFICATION_FAILED);
            }
            var recorder = new RunValidationRecorder(ledger, snapshots, factory, tasks,
                mode.equals("absent") ? () -> null : VerificationPolicyService::new);
            recorder.record(mode, "run_1", workspace.toString(), checks, !mode.equals("goalFailed"), null);
            var evidence = ledger.recent(mode).getLast();
            assertEquals(checks, evidence.checks());
            if (mode.equals("all") || mode.equals("goalFailed")) {
                assertEquals(TaskControlStatus.VERIFICATION_FAILED.name(), tasks.load(mode).status());
                assertEquals(ValidationEvidence.FAILED, evidence.status(), mode);
                assertFalse(new ValidationStatusService(ledger).snapshot(mode, workspace, null).verified());
            } else {
                assertEquals(ValidationEvidence.PASSED, evidence.status(), mode);
            }
        }
        // 任务契约尚未创建时，项目策略依旧独立约束产物证据。
        new RunValidationRecorder(ledger, snapshots, factory, tasks, VerificationPolicyService::new)
            .record("withoutTask", "run_1", workspace.toString(), checks, true, null);
        assertEquals(ValidationEvidence.FAILED, ledger.recent("withoutTask").getLast().status());
    }
}
