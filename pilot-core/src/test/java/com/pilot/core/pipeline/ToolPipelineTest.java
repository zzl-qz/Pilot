// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.core.ledger.RunLedger;
import com.pilot.core.ledger.ToolOutcome;

class ToolPipelineTest {
    @Test
    void executesMiddlewaresInOrderAndRecordsLedgerEntry() {
        RunLedger ledger = new RunLedger();
        List<String> trace = new ArrayList<>();
        ToolMiddleware tracingMiddleware = (invocation, nextStep) -> {
            trace.add("before:" + invocation.toolName());
            ToolOutcome result = nextStep.proceed(invocation);
            trace.add("after:" + result.isSucceeded());
            return result;
        };
        ToolPipeline pipeline = new ToolPipeline(List.of(tracingMiddleware, ToolPipeline.recordToLedger(ledger)),
            invocation -> new ToolOutcome.SearchOutcome("query", 3, List.of("App.java")));

        ToolOutcome outcome = pipeline.execute(new ToolInvocation("c1", "search_code", Map.of(), true));
        assertTrue(outcome.isSucceeded());
        assertEquals(List.of("before:search_code", "after:true"), trace);
        assertEquals(1, ledger.snapshotEntries().size());
    }

    @Test
    void allowsMiddlewareToShortCircuitWithoutCallingTerminalHandler() {
        ToolMiddleware denyMiddleware =
            (invocation, nextStep) -> new ToolOutcome.FailureOutcome("DENIED", "Blocked by policy", false);
        ToolPipeline pipeline = new ToolPipeline(List.of(denyMiddleware), invocation -> {
            throw new AssertionError("Terminal handler should not run when middleware denies");
        });

        ToolOutcome outcome = pipeline.execute(new ToolInvocation("c2", "write_file", Map.of(), false));
        assertFalse(outcome.isSucceeded());
    }
}
