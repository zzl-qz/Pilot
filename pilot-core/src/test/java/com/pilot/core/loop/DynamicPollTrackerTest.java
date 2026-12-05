package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.ToolCall;

class DynamicPollTrackerTest {
    private static final List<ToolCall> POLL = List.of(new ToolCall("call-1", "command_status", Map.of()));
    private static final List<ToolExecutor.Outcome> RUNNING = List.of(new ToolExecutor.Outcome("command_status",
        "running", List.of(), List.of(), ToolExecutor.OutcomeStatus.RUNNING));

    @Test
    void remindsThenAbortsAfterARepeatedUnchangedObservation() {
        DynamicPollTracker tracker = new DynamicPollTracker(2, 4);
        assertFalse(tracker.canObserveAgain("sig", POLL));

        DynamicPollTracker.Decision first = tracker.observe("sig", POLL, RUNNING);
        assertEquals(1, first.unchangedCount());
        assertFalse(first.remind());
        assertTrue(tracker.canObserveAgain("sig", POLL));

        DynamicPollTracker.Decision second = tracker.observe("sig", POLL, RUNNING);
        assertEquals(2, second.unchangedCount());
        assertTrue(second.remind());
        assertFalse(second.abort());

        DynamicPollTracker.Decision last = second;
        for (int i = 3; i <= 8; i++) {
            last = tracker.observe("sig", POLL, RUNNING);
        }
        assertEquals(8, last.unchangedCount());
        assertTrue(last.abort());
    }

    @Test
    void resetsOnNonPollCallsOrChangedObservation() {
        DynamicPollTracker tracker = new DynamicPollTracker(2, 4);
        tracker.observe("sig", POLL, RUNNING);

        List<ToolCall> fileCall = List.of(new ToolCall("call-2", "read_file", Map.of()));
        DynamicPollTracker.Decision reset = tracker.observe("sig", fileCall, List.of(
            new ToolExecutor.Outcome("read_file", "text", List.of(), List.of(), ToolExecutor.OutcomeStatus.SUCCESS)));
        assertEquals(0, reset.unchangedCount());
        assertFalse(tracker.canObserveAgain("sig", POLL));

        tracker.observe("sig", POLL, RUNNING);
        List<ToolExecutor.Outcome> finished = List.of(new ToolExecutor.Outcome("command_status", "done", List.of(),
            List.of(), ToolExecutor.OutcomeStatus.SUCCESS));
        assertEquals(0, tracker.observe("sig", POLL, finished).unchangedCount());
    }
}
