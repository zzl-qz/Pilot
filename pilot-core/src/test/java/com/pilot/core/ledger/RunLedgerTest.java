// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

class RunLedgerTest {
    @Test
    void preservesInsertionOrderOfChangedPathsAndVerificationFreshness() {
        RunLedger ledger = new RunLedger();
        Instant now = Instant.now();
        ledger.appendEntry(new LedgerEntry.UserGoalEntry("Refactor billing", List.of("Keep API"), now));
        ledger.appendEntry(new LedgerEntry.ToolFactEntry("call-1", "edit_file",
            new ToolOutcome.EditOutcome("tx-1", List.of("src/Zeta.java", "src/Alpha.java"), List.of()), now));
        ledger.appendEntry(new LedgerEntry.ToolFactEntry("call-2", "edit_file",
            new ToolOutcome.EditOutcome("tx-2", List.of("src/Mid.java", "src/Zeta.java"), List.of()), now));
        ledger.appendEntry(new LedgerEntry.VerificationEntry(
            new ToolOutcome.VerifyOutcome("maven", true, 12, 0, List.of()), "sha-v1", now));

        assertEquals(List.of("src/Zeta.java", "src/Alpha.java", "src/Mid.java"),
            List.copyOf(ledger.collectChangedPaths()));
        assertTrue(ledger.hasFreshPassingVerification("sha-v1"));
        assertFalse(ledger.hasFreshPassingVerification("sha-v2"));
    }

    @Test
    void rejectsNegativeVerifyCountsAndNullReviewVerdict() {
        assertThrows(IllegalArgumentException.class,
            () -> new ToolOutcome.VerifyOutcome("maven", true, -1, 0, List.of()));
        assertThrows(IllegalArgumentException.class,
            () -> new ToolOutcome.VerifyOutcome("maven", false, 0, -2, List.of()));
        assertThrows(NullPointerException.class,
            () -> new LedgerEntry.ReviewVerdictEntry(null, List.of(), Instant.now()));
    }

    @Test
    void rendersSingleAtomicSummaryWithFailuresWithoutParsingProse() {
        RunLedger ledger = new RunLedger();
        Instant now = Instant.now();
        ledger.appendEntry(new LedgerEntry.ToolFactEntry("call-3", "run_command",
            new ToolOutcome.FailureOutcome("SANDBOX_DENIED", "Command blocked", false), now));
        ledger
            .appendEntry(new LedgerEntry.ReviewVerdictEntry(LedgerEntry.ReviewVerdict.FAILED, List.of("Timeout"), now));

        assertEquals(1, ledger.collectFailures().size());
        assertTrue(LedgerModelProjector.renderCompactSummary(ledger).contains("[SANDBOX_DENIED]"));
    }
}
