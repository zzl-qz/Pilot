package com.pilot.server.validation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.json.JsonMapper;

class ValidationStatusServiceTest {
    @TempDir
    Path root;

    private Path workspace;
    private ValidationLedger ledger;
    private ValidationStatusService statusService;

    @BeforeEach
    void setUp() throws Exception {
        workspace = Files.createDirectories(root.resolve("workspace"));
        ledger = new ValidationLedger(new PilotDataDir(root.resolve("data").toString()), JsonMapper.builder().build());
        statusService = new ValidationStatusService(ledger);
    }

    @Test
    void readOnlyAndDocOnlyRunsReportNoChangesWhenLedgerIsEmpty() {
        ValidationSnapshot readOnly = statusService.snapshot("ses_ro", workspace, null, List.of(), true);
        assertEquals(ValidationReason.NO_CHANGES, readOnly.code());
        assertFalse(readOnly.verified());

        ValidationSnapshot docOnly = statusService.snapshot("ses_doc", workspace, null,
            List.of("docs/pilot-overview-interactive.html", "README.md"), true);
        assertEquals(ValidationReason.NO_CHANGES, docOnly.code());

        ValidationSnapshot codeUnverified =
            statusService.snapshot("ses_code", workspace, null, List.of("src/App.java"), true);
        assertEquals(ValidationReason.NO_EVIDENCE, codeUnverified.code());
    }

    @Test
    void artifactScopedSnapshotStillReportsNoEvidenceWithoutEvidence() {
        ValidationSnapshot productSnapshot =
            statusService.snapshot("ses_doc", workspace, "docs/guide.md", List.of("docs/guide.md"), true);
        assertEquals(ValidationReason.NO_EVIDENCE, productSnapshot.code());
    }

    @Test
    void delegatesVerifiedAndStaleStatesConsistently() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/App.java"), "class App {}\n");
        String hash = WorkspaceFingerprint.of(workspace, List.of("src/App.java"));
        ledger.record(new ValidationEvidence("val_1", "ses_1", "run_1", hash, List.of("src/App.java"),
            List.of("mvn -q test → exit 0"), ValidationEvidence.PASSED, "env", "run", Instant.now()));

        assertTrue(statusService.snapshot("ses_1", workspace, "src/App.java").verified());

        Files.writeString(workspace.resolve("src/App.java"), "class App { int x; }\n");
        ValidationSnapshot stale = statusService.snapshot("ses_1", workspace, "src/App.java");
        assertTrue(stale.stale());
        assertEquals(ValidationReason.STALE_CANDIDATE, stale.code());
    }
}
