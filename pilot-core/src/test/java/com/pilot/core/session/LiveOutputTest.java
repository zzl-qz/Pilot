package com.pilot.core.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;
import com.pilot.kit.test.FixedClock;

class LiveOutputTest {
    @Test
    void mergedPreviewUsesArrivalTimeRatherThanReconnectFlushTime() throws Exception {
        var start = Instant.parse("2026-11-12T00:00:00Z");
        var clock = FixedClock.utc(start);
        var service = new SessionService(clock, new InMemorySessionRepository(), EventStreamLimits.defaults(),
            new PreviewLimits(10000, 8192, 131072, 16777216, 8));
        var id = service.createSession("计时").id();
        try {
            var run = service.sendMessage(id, "开始").runId();
            service.preview(id, run, AssistantBlockPreview.reasoningDelta(run + ":0:0", 0, 1, "起点"));
            clock.set(start.plusSeconds(60));
            assertEquals(start, snapshot(service, id).reasoningStartedAt());
            service.preview(id, run,
                AssistantBlockPreview.textDelta(run + ":0:1", 1, 1, "正文", AssistantBlockPhase.FINAL));
            clock.set(start.plusSeconds(120));
            assertEquals(start.plusSeconds(60), snapshot(service, id).reasoningFinishedAt());
            service.publish(id, run,
                AssistantBlockEvent.settledText(run + ":0:1", 1, 2, "正文", AssistantBlockPhase.FINAL));
            assertEquals(start, snapshot(service, id).reasoningStartedAt());
            assertEquals(start.plusSeconds(60), snapshot(service, id).reasoningFinishedAt());
        } finally {
            service.delete(id);
        }
    }

    private SessionService service(int bytes, int sessions) {
        return new SessionService(Clock.systemUTC(), new InMemorySessionRepository(), EventStreamLimits.defaults(),
            new PreviewLimits(10000, 8, bytes, bytes * 2L, sessions));
    }

    private LiveOutput snapshot(SessionService service, String id) throws Exception {
        var future = new CompletableFuture<LiveOutput>();
        try (var sub = service.subscribe(id, service.latestSequence(id), 0L, e -> {
        }, null, future::complete, () -> {
        })) {
            return future.get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void reconnectCapturesPendingBlocksAndContinuesAfterSnapshotBoundary() throws Exception {
        var service = service(4096, 8);
        var id = service.createSession("恢复").id();
        var run = service.sendMessage(id, "开始").runId();
        String reasoningId = run + ":0:0";
        String textId = run + ":0:1";
        service.preview(id, run, AssistantBlockPreview.reasoningDelta(reasoningId, 0, 1, "思考"));
        service.preview(id, run, AssistantBlockPreview.textDelta(textId, 1, 1, "头", AssistantBlockPhase.FINAL));
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var received = new CopyOnWriteArrayList<Object>();
        try (var sub = service.subscribe(id, 0, 0L, e -> {
            if (e.sequence() == 1 && e.type().equals("run.started")) {
                reached.countDown();
                try {
                    release.await();
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                }
            }
            received.add(e);
        }, null, received::add, () -> {
        })) {
            assertTrue(reached.await(2, TimeUnit.SECONDS));
            service.preview(id, run, AssistantBlockPreview.textDelta(textId, 1, 2, "尾", AssistantBlockPhase.FINAL));
            service.publish(id, run, AssistantBlockEvent.settledText(textId, 1, 3, "头尾", AssistantBlockPhase.FINAL));
            release.countDown();
            long end = System.nanoTime() + 3_000_000_000L;
            while (received.size() < 4 && System.nanoTime() < end) {
                Thread.sleep(5);
            }
            assertEquals(4, received.size());
            var state = (LiveOutput)received.get(1);
            var live = (EventEnvelope)received.get(2);
            assertEquals(2, state.blocks().size());
            assertEquals("思考", state.blocks().get(0).text());
            assertEquals("头", state.blocks().get(1).text());
            assertTrue(state.complete());
            assertEquals(state.previewId(), live.previewId());
            assertTrue(live.previewOffset() > state.previewOffset());
            assertEquals("尾", ((AssistantBlockPreview)live.payload()).delta());
            assertEquals("assistant.block", ((EventEnvelope)received.get(3)).type());
            assertEquals(1, snapshot(service, id).blocks().size());
            assertEquals(reasoningId, snapshot(service, id).blocks().getFirst().blockId());
        } finally {
            release.countDown();
            service.delete(id);
        }
    }

    @Test
    void retryLimitsTerminalAndStaleRunCallbacksDoNotMix() throws Exception {
        var service = service(400, 2);
        var id = service.createSession("边界").id();
        var run = service.sendMessage(id, "开始").runId();
        String b0 = run + ":0:0";
        service.preview(id, run, AssistantBlockPreview.textDelta(b0, 0, 1, "abcdefghijklmnopqrstuvwxyz", null));
        var bounded = snapshot(service, id);
        assertFalse(bounded.complete());
        assertTrue(service.streamMetrics().livePreviewBytes() <= 400);
        service.preview(id, run, AssistantBlockPreview.resetBlock(b0, 0, AssistantBlockKind.TEXT, 2));
        service.preview(id, run, AssistantBlockPreview.textDelta(b0, 0, 3, "新", null));
        assertEquals("新", snapshot(service, id).blocks().getFirst().text());
        assertTrue(snapshot(service, id).complete());
        service.publish(id, run, new RunCancelled("结束"));
        service.preview(id, run, AssistantBlockPreview.textDelta(b0, 0, 4, "迟到", null));
        assertTrue(snapshot(service, id).blocks().isEmpty());
        assertEquals(0, service.streamMetrics().livePreviewBytes());
        var next = service.sendMessage(id, "继续").runId();
        service.preview(id, run, AssistantBlockPreview.textDelta(b0, 0, 5, "旧回调", null));
        service.preview(id, next, AssistantBlockPreview.textDelta(next + ":0:0", 0, 1, "新", null));
        assertEquals("新", snapshot(service, id).blocks().getFirst().text());
        service.dropEventsFrom(id, 1);
        assertEquals(0, service.streamMetrics().livePreviewSessions());
        service.delete(id);
    }

    @Test
    void staleCallbacksCannotReplaceCurrentPendingOutput() throws Exception {
        var service = service(4096, 8);
        var id = service.createSession("迟到回调").id();
        var old = service.sendMessage(id, "旧任务").runId();
        var current = service.sendMessage(id, "新任务").runId();
        var events = new CopyOnWriteArrayList<EventEnvelope>();
        String bCur = current + ":0:0";
        try (var sub = service.subscribe(id, service.latestSequence(id), events::add)) {
            service.preview(id, current, AssistantBlockPreview.textDelta(bCur, 0, 1, "新", null));
            service.preview(id, old, AssistantBlockPreview.textDelta(old + ":0:0", 0, 1, "旧", null));
            service.preview(id, old, AssistantBlockPreview.resetBlock(old + ":0:0", 0, AssistantBlockKind.TEXT, 2));
            service.preview(id, old, AssistantBlockPreview.reasoningDelta(old + ":0:1", 1, 1, "旧推理"));
            service.preview(id, current, AssistantBlockPreview.textDelta(bCur, 0, 2, "文", null));
            service.publish(id, current, AssistantBlockEvent.settledText(bCur, 0, 3, "新文", AssistantBlockPhase.FINAL));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (events.stream().noneMatch(e -> e.type().equals("assistant.block")) && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(2, events.size());
            assertTrue(events.stream().allMatch(e -> e.runId().equals(current)));
            assertEquals("新文", ((AssistantBlockPreview)events.getFirst().payload()).delta());
        } finally {
            service.delete(id);
        }
    }

    @Test
    void truncatedHistorySnapshotUsesRemainingCursorAndNeverReusesSequence() throws Exception {
        var service = service(4096, 8);
        var id = service.createSession("截断恢复").id();
        var run = service.sendMessage(id, "开始").runId();
        service.publish(id, run,
            AssistantBlockEvent.settledText(run + ":0:0", 0, 1, "删除的尾部", AssistantBlockPhase.FINAL));
        service.editHistory(id, 2, 0L, () -> {
        });
        var first = new CompletableFuture<LiveOutput>();
        try (var sub = service.subscribe(id, 0, 1L, event -> {
        }, null, first::complete, () -> {
        })) {
            assertEquals(1, first.get(3, TimeUnit.SECONDS).baseSequence());
        }
        service.editHistory(id, 1, 1L, () -> {
        });
        var empty = new CompletableFuture<LiveOutput>();
        try (var sub = service.subscribe(id, 0, 2L, event -> {
        }, null, empty::complete, () -> {
        })) {
            var state = empty.get(3, TimeUnit.SECONDS);
            assertEquals(0, state.baseSequence());
            assertTrue(state.complete());
        }
        service.sendMessage(id, "重新开始");
        assertEquals(3, service.events(id).getLast().sequence());
        service.delete(id);
    }

    @Test
    void globalCacheExhaustionIsExplicitAndDeletionReleasesIt() throws Exception {
        var service = service(160, 1);
        var a = service.createSession("A").id();
        var b = service.createSession("B").id();
        var ra = service.sendMessage(a, "开始").runId();
        var rb = service.sendMessage(b, "开始").runId();
        service.preview(a, ra, AssistantBlockPreview.textDelta(ra + ":0:0", 0, 1, "abcd", null));
        service.preview(b, rb, AssistantBlockPreview.textDelta(rb + ":0:0", 0, 1, "efgh", null));
        assertFalse(snapshot(service, b).complete());
        assertEquals(1, service.streamMetrics().livePreviewSessions());
        service.delete(a);
        assertEquals(0, service.streamMetrics().livePreviewSessions());
        assertEquals(0, service.streamMetrics().livePreviewBytes());
        service.delete(b);
    }
}
