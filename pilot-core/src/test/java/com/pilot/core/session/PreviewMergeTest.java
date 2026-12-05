package com.pilot.core.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;

import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;

class PreviewMergeTest {
    private SessionService service(long millis, int bytes, int sessions) {
        return new SessionService(Clock.systemUTC(), new InMemorySessionRepository(), EventStreamLimits.defaults(),
            new PreviewLimits(millis, bytes, 131072, 16777216, sessions));
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long end = System.nanoTime() + 3_000_000_000L;
        while (!condition.getAsBoolean() && System.nanoTime() < end) {
            Thread.sleep(5);
        }
        assertTrue(condition.getAsBoolean());
    }

    @Test
    void burstRetainsTextAndFlushesBeforeDurableEvent() throws Exception {
        var service = service(10000, 8192, 256);
        var id = service.createSession("合并").id();
        var run = service.sendMessage(id, "开始").runId();
        var events = new CopyOnWriteArrayList<EventEnvelope>();
        String blockId = run + ":0:0";
        try (var subscription = service.subscribe(id, 1, events::add)) {
            for (int i = 0; i < 1000; i++) {
                service.preview(id, run, AssistantBlockPreview.textDelta(blockId, 0, i + 1, "中🙂", null));
            }
            service.publish(id, run,
                AssistantBlockEvent.settledText(blockId, 0, 1001, "完整", AssistantBlockPhase.FINAL));
            await(() -> events.size() == 2);
            assertEquals("中🙂".repeat(1000), ((AssistantBlockPreview)events.getFirst().payload()).delta());
            assertEquals("assistant.block", events.getLast().type());
            assertEquals(1000, service.streamMetrics().previewInputs());
            assertEquals(1, service.streamMetrics().previewOutputs());
            assertEquals(2, service.eventCount(id));
            assertEquals(0, service.streamMetrics().pendingPreviews());
        }
    }

    @Test
    void switchingKindsResetAndTerminalKeepOrder() throws Exception {
        var service = service(10000, 8192, 256);
        var id = service.createSession("顺序").id();
        var run = service.sendMessage(id, "开始").runId();
        var events = new CopyOnWriteArrayList<EventEnvelope>();
        try (var subscription = service.subscribe(id, 1, events::add)) {
            service.preview(id, run, AssistantBlockPreview.reasoningDelta(run + ":0:0", 0, 1, "推理"));
            service.preview(id, run, AssistantBlockPreview.textDelta(run + ":0:1", 1, 1, "旧", null));
            service.preview(id, run, AssistantBlockPreview.resetBlock(run + ":0:1", 1, AssistantBlockKind.TEXT, 2));
            service.preview(id, run, AssistantBlockPreview.textDelta(run + ":0:1", 1, 3, "新", null));
            service.publish(id, run, new RunCancelled("停止"));
            await(() -> events.size() == 5);
            assertEquals(List.of("assistant.block.preview", "assistant.block.preview", "assistant.block.preview",
                "assistant.block.preview", "run.cancelled"), events.stream().map(EventEnvelope::type).toList());
            assertTrue(((AssistantBlockPreview)events.get(2).payload()).isReset());
            assertEquals("新", ((AssistantBlockPreview)events.get(3).payload()).delta());
        }
    }

    @Test
    void timerFlushesAndUtf8ChunksDoNotSplitEmoji() throws Exception {
        var service = service(20, 8, 256);
        var id = service.createSession("字节").id();
        var run = service.sendMessage(id, "开始").runId();
        var events = new CopyOnWriteArrayList<EventEnvelope>();
        String input = "🙂中🙂文🙂结尾";
        try (var subscription = service.subscribe(id, 1, events::add)) {
            service.preview(id, run, AssistantBlockPreview.textDelta(run + ":0:0", 0, 1, input, null));
            await(() -> events.stream().map(e -> ((AssistantBlockPreview)e.payload()).delta())
                .reduce("", String::concat).equals(input));
            for (var event : events) {
                String text = ((AssistantBlockPreview)event.payload()).delta();
                assertEquals(text, new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8));
            }
        }
    }

    @Test
    void pendingCapacityAndDeletionReleaseBuffers() throws Exception {
        var service = service(10000, 8192, 1);
        var a = service.createSession("A").id();
        var b = service.createSession("B").id();
        var ra = service.sendMessage(a, "开始").runId();
        var rb = service.sendMessage(b, "开始").runId();
        var events = new CopyOnWriteArrayList<EventEnvelope>();
        try (var sub = service.subscribe(b, 1, events::add)) {
            service.preview(a, ra, AssistantBlockPreview.textDelta(ra + ":0:0", 0, 1, "缓冲", null));
            service.preview(b, rb, AssistantBlockPreview.textDelta(rb + ":0:0", 0, 1, "直接投递", null));
            await(() -> events.size() == 1);
            assertEquals(1, service.streamMetrics().pendingPreviews());
            service.delete(a);
            assertEquals(0, service.streamMetrics().pendingPreviews());
            service.preview(a, ra, AssistantBlockPreview.textDelta(ra + ":0:0", 0, 2, "迟到", null));
            assertEquals(0, service.streamMetrics().pendingPreviews());
        }
    }
}
