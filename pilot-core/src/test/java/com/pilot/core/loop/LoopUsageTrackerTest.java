package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.pilot.core.event.RunUsageUpdated;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelCapacity;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;

class LoopUsageTrackerTest {
    private final List<SessionEvent> events = new ArrayList<>();
    private final List<ModelUsage> observed = new ArrayList<>();
    private final ModelCapacity capacity = new ModelCapacity(200_000, 180_000, 8_000, 1_000, 1_000);

    private LoopUsageTracker tracker() {
        return new LoopUsageTracker(events::add, observed::add, () -> capacity);
    }

    private RunUsageUpdated lastEvent() {
        return (RunUsageUpdated)events.getLast();
    }

    @Test
    void startPublishesAnInexactEstimate() {
        tracker().start(List.of(Message.user("hello")), 100_000);

        RunUsageUpdated event = lastEvent();
        assertEquals(1, event.modelRequests());
        assertTrue(event.inputTokens() > 0);
        assertFalse(event.exact());
    }

    @Test
    void finishUsesReportedUsageAndCountsCachedInput() {
        LoopUsageTracker tracker = tracker();
        tracker.start(List.of(Message.user("hi")), 100_000);

        ModelUsage usage = new ModelUsage(100, 20, 0, 40, 0, true);
        tracker.finish(new ModelResponse("ok", List.of(), usage, ModelResponse.FinishReason.STOP, ""));

        RunUsageUpdated event = lastEvent();
        assertEquals(100, event.inputTokens());
        assertEquals(20, event.outputTokens());
        assertEquals(40, event.cachedInputTokens());
        assertTrue(event.exact());
        assertEquals(List.of(usage), observed);
    }

    @Test
    void abortKeepsTheEstimateAndMarksTheRunInexact() {
        LoopUsageTracker tracker = tracker();
        tracker.start(List.of(Message.user("hi")), 100_000);
        long estimated = lastEvent().inputTokens();

        tracker.abort();

        assertEquals(estimated, lastEvent().inputTokens());
        assertFalse(lastEvent().exact());
    }
}
