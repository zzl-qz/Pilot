// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.flow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.pilot.core.ledger.LedgerEntry;
import com.pilot.core.ledger.RunLedger;
import com.pilot.core.ledger.ToolOutcome;

class DevFlowEngineTest {
    @Test
    void selectsFastTrackOrFullSdlcBasedOnRiskAndScope() {
        assertEquals(DevTrack.FAST_TRACK, DevFlowEngine.selectTrack(1, false, false));
        assertEquals(DevTrack.FULL_SDLC, DevFlowEngine.selectTrack(3, false, false));
        assertEquals(DevTrack.FULL_SDLC, DevFlowEngine.selectTrack(1, true, false));
        assertEquals(DevTrack.FULL_SDLC, DevFlowEngine.selectTrack(1, false, true));
    }

    @Test
    void rejectsDeliveryWhenLaterVerificationOrReviewFails() {
        RunLedger ledger = new RunLedger();
        DevFlowEngine engine = DevFlowEngine.start("flow-full", DevTrack.FULL_SDLC, ledger);
        advanceToReview(engine, ledger);
        recordVerify(ledger, true);
        recordReview(ledger, LedgerEntry.ReviewVerdict.PASSED);
        recordVerify(ledger, false);
        assertFalse(ledger.hasPassingVerificationAfterLastEdit());
        assertThrows(IllegalStateException.class, () -> engine.advanceTo(DevStage.DELIVER));

        recordVerify(ledger, true);
        recordReview(ledger, LedgerEntry.ReviewVerdict.REFACTOR_REQUIRED);
        assertFalse(ledger.hasPassingReviewAfterLastEdit());
        assertThrows(IllegalStateException.class, () -> engine.advanceTo(DevStage.DELIVER));

        recordReview(ledger, LedgerEntry.ReviewVerdict.PASSED);
        assertEquals(DevStage.DELIVER, engine.advanceTo(DevStage.DELIVER).currentStage());
        assertThrows(IllegalStateException.class, () -> engine.pauseForUser("too late"));
    }

    @Test
    void blocksCrossTrackResumeStageSkippingAndClearsRollbackStages() {
        RunLedger ledger = new RunLedger();
        DevFlowEngine fastEngine = DevFlowEngine.start("flow-fast", DevTrack.FAST_TRACK, ledger);
        fastEngine.pauseForUser("check");
        assertThrows(IllegalArgumentException.class, () -> fastEngine.resumeFromUser(DevStage.EXPLORE));
        assertThrows(IllegalStateException.class, () -> fastEngine.resumeFromUser(DevStage.DELIVER));

        fastEngine.resumeFromUser(DevStage.IMPLEMENT);
        fastEngine.advanceTo(DevStage.VERIFY);
        DevFlowState rolledBack = fastEngine.advanceTo(DevStage.IMPLEMENT);
        assertFalse(rolledBack.completedStages().contains(DevStage.VERIFY));
        assertFalse(rolledBack.completedStages().contains(DevStage.IMPLEMENT));
    }

    @Test
    void invalidatesPreviousVerificationWhenAnotherEditOccurs() {
        RunLedger ledger = new RunLedger();
        DevFlowEngine engine = DevFlowEngine.start("flow-reedit", DevTrack.FAST_TRACK, ledger);
        recordEdit(ledger, "src/App.java");
        recordVerify(ledger, true);
        recordEdit(ledger, "src/App.java");

        engine.advanceTo(DevStage.VERIFY);
        assertFalse(ledger.hasPassingVerificationAfterLastEdit());
        assertThrows(IllegalStateException.class, () -> engine.advanceTo(DevStage.DELIVER));

        recordVerify(ledger, true);
        assertEquals(DevStage.DELIVER, engine.advanceTo(DevStage.DELIVER).currentStage());
        assertTrue(engine.captureState().changedFiles().contains("src/App.java"));
    }

    private static void advanceToReview(DevFlowEngine engine, RunLedger ledger) {
        engine.advanceTo(DevStage.DESIGN);
        engine.advanceTo(DevStage.PLAN);
        engine.advanceTo(DevStage.IMPLEMENT);
        recordEdit(ledger, "src/Service.java");
        engine.advanceTo(DevStage.VERIFY);
        engine.advanceTo(DevStage.REVIEW);
    }

    private static void recordEdit(RunLedger ledger, String filePath) {
        ToolOutcome.EditOutcome edit = new ToolOutcome.EditOutcome("tx-1", List.of(filePath), List.of());
        ledger.appendEntry(new LedgerEntry.ToolFactEntry("call-1", "anchored_edit", edit, Instant.now()));
    }

    private static void recordVerify(RunLedger ledger, boolean isPassed) {
        ToolOutcome.VerifyOutcome outcome =
            new ToolOutcome.VerifyOutcome("maven-surefire", isPassed, isPassed ? 5 : 4, isPassed ? 0 : 1, List.of());
        ledger.appendEntry(new LedgerEntry.VerificationEntry(outcome, "v1", Instant.now()));
    }

    private static void recordReview(RunLedger ledger, LedgerEntry.ReviewVerdict verdict) {
        ledger.appendEntry(new LedgerEntry.ReviewVerdictEntry(verdict, List.of(), Instant.now()));
    }
}
