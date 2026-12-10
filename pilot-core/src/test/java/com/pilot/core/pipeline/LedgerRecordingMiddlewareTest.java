// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.core.ledger.LedgerEntry;
import com.pilot.core.ledger.RunLedger;
import com.pilot.core.ledger.ToolOutcome;

class LedgerRecordingMiddlewareTest {
    @Test
    void appendsTypedToolAndVerifyOutcomesIntoRunLedger() {
        Instant fixedTime = Instant.parse("2026-12-10T10:00:00Z");
        RunLedger ledger = new RunLedger();
        ToolPipeline pipeline =
            new ToolPipeline(List.of(new LedgerRecordingMiddleware(ledger, Clock.fixed(fixedTime, ZoneOffset.UTC))),
                invocation -> new ToolOutcome.VerifyOutcome("maven-surefire", true, 3, 0, List.of()));

        ToolOutcome outcome = pipeline.execute(new ToolInvocation("call-42", "verify", Map.of(), true));

        assertTrue(outcome.isSucceeded());
        assertTrue(ledger.hasPassingVerificationAfterLastEdit());
        LedgerEntry.ToolFactEntry recorded = (LedgerEntry.ToolFactEntry)ledger.snapshotEntries().getFirst();
        assertEquals(fixedTime, recorded.recordedAt());
    }

    @Test
    void recordsFailureOutcomeBeforeRethrowingUnexpectedRuntimeException() {
        RunLedger ledger = new RunLedger();
        ToolPipeline pipeline = new ToolPipeline(List.of(new LedgerRecordingMiddleware(ledger)), invocation -> {
            throw new IllegalStateException("disk full");
        });

        assertThrows(IllegalStateException.class,
            () -> pipeline.execute(new ToolInvocation("call-99", "anchored_edit", Map.of(), false)));
        assertEquals(1, ledger.collectFailures().size());
        assertEquals("disk full", ledger.collectFailures().getFirst().message());
    }
}
