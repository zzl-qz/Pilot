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

    @Test
    void stripsVolatileTimingLinesSoStalledCommandStillTripsRemindAndAbort() {
        DynamicPollTracker tracker = new DynamicPollTracker(2, 4);
        DynamicPollTracker.Decision last = DynamicPollTracker.Decision.NONE;
        for (int poll = 1; poll <= 8; poll++) {
            int quietSec = 10 + poll * 15;
            String body = "任务ID: cmd_1\n状态: RUNNING\n已运行: " + quietSec + "s\n耗时: " + quietSec + "s\n静默无输出: " + quietSec
                + "s\n提示：进程已连续静默 " + quietSec + "s 无新输出\n输出尾部:\nwaiting...";
            List<ToolExecutor.Outcome> outcomes = List.of(new ToolExecutor.Outcome("command_status", body, List.of(),
                List.of(), ToolExecutor.OutcomeStatus.RUNNING));
            last = tracker.observe("sig-stalled", POLL, outcomes);
            assertEquals(poll, last.unchangedCount());
            assertEquals(poll == 2, last.remind());
            assertEquals(poll >= 8, last.abort());
        }
        assertTrue(last.abort());
    }

    @Test
    void tracksWaitAgentsAsDynamicPoll() {
        DynamicPollTracker tracker = new DynamicPollTracker(2, 4);
        List<ToolCall> waitCalls = List.of(new ToolCall("w1", "wait_agents", Map.of("agent_ids", List.of("a1"))));
        List<ToolExecutor.Outcome> running1 = List.of(new ToolExecutor.Outcome("wait_agents",
            "子代理 a1（仍在运行）\n- 状态：running\n已运行: 12s", List.of(), List.of(), ToolExecutor.OutcomeStatus.SUCCESS));
        List<ToolExecutor.Outcome> running2 = List.of(new ToolExecutor.Outcome("wait_agents",
            "子代理 a1（仍在运行）\n- 状态：running\n已运行: 25s", List.of(), List.of(), ToolExecutor.OutcomeStatus.SUCCESS));

        DynamicPollTracker.Decision first = tracker.observe("wait-sig", waitCalls, running1);
        assertEquals(1, first.unchangedCount());
        assertTrue(tracker.canObserveAgain("wait-sig", waitCalls));

        DynamicPollTracker.Decision second = tracker.observe("wait-sig", waitCalls, running2);
        assertEquals(2, second.unchangedCount());
        assertTrue(second.remind());

        List<ToolExecutor.Outcome> done = List.of(new ToolExecutor.Outcome("wait_agents", "子代理 a1（已完成）\n- 状态：completed",
            List.of(), List.of(), ToolExecutor.OutcomeStatus.SUCCESS));
        assertEquals(0, tracker.observe("wait-sig", waitCalls, done).unchangedCount());
        assertFalse(tracker.canObserveAgain("wait-sig", waitCalls));
    }
}
