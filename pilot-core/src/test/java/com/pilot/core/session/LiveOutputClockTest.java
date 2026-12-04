package com.pilot.core.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.SessionEvent;

class LiveOutputClockTest {
    private final LiveOutputCache cache = new LiveOutputCache(PreviewLimits.defaults());
    private final Instant start = Instant.parse("2026-11-12T00:00:00Z");

    private void emit(long seconds, SessionEvent event) {
        cache.update(EventEnvelope.of(1, start.plusSeconds(seconds), "session", "run", event));
    }

    private LiveOutput snapshot() {
        return cache.snapshot("session", "run", 1, 0, true);
    }

    @Test
    void reconnectRetryAndSettlePreserveClockAndNewReasoningResumesIt() {
        cache.begin("session", "run");
        emit(0, AssistantBlockPreview.reasoningDelta("run:0:0", 0, 1, "开始"));
        emit(30, AssistantBlockPreview.reasoningDelta("run:0:0", 0, 2, "继续"));
        assertEquals(start, snapshot().reasoningStartedAt());
        assertNull(snapshot().reasoningFinishedAt());
        emit(40, AssistantBlockPreview.resetBlock("run:0:0", 0, AssistantBlockKind.REASONING, 3));
        emit(50, AssistantBlockPreview.reasoningDelta("run:1:0", 0, 1, "重试"));
        assertEquals(start, snapshot().reasoningStartedAt());
        emit(60, AssistantBlockPreview.textDelta("run:1:1", 1, 1, "正文", AssistantBlockPhase.FINAL));
        emit(70, AssistantBlockPreview.textDelta("run:1:1", 1, 2, "继续正文", AssistantBlockPhase.FINAL));
        assertEquals(start.plusSeconds(60), snapshot().reasoningFinishedAt());
        cache.settleBlock("session", "run", "run:1:1", AssistantBlockKind.TEXT, start.plusSeconds(80));
        assertEquals(start, snapshot().reasoningStartedAt());
        assertEquals(start.plusSeconds(60), snapshot().reasoningFinishedAt());
        emit(90, AssistantBlockPreview.reasoningDelta("run:1:2", 2, 1, "下一步"));
        assertEquals(start, snapshot().reasoningStartedAt());
        assertNull(snapshot().reasoningFinishedAt());
        cache.settleBlock("session", "run", "run:1:3", AssistantBlockKind.TEXT, start.plusSeconds(100));
        assertEquals(start.plusSeconds(100), snapshot().reasoningFinishedAt());
    }

    @Test
    void emptyChunksDoNotStartClockAndRunsSessionsAndDeletionAreIsolated() {
        cache.begin("session", "run");
        emit(0, AssistantBlockPreview.reasoningDelta("run:0:0", 0, 1, ""));
        assertNull(snapshot().reasoningStartedAt());
        emit(1, AssistantBlockPreview.reasoningDelta("run:0:0", 0, 2, "思考"));
        emit(2, AssistantBlockPreview.textDelta("run:0:1", 1, 1, "", AssistantBlockPhase.FINAL));
        assertNull(snapshot().reasoningFinishedAt());
        cache.begin("other", "run");
        assertNull(cache.snapshot("other", "run", 1, 0, true).reasoningStartedAt());
        cache.begin("session", "new-run");
        emit(10, AssistantBlockPreview.reasoningDelta("run:0:0", 0, 3, "旧回调"));
        assertNull(snapshot().reasoningStartedAt());
        cache.clear("session");
        assertNull(snapshot().reasoningStartedAt());
        assertEquals(0, cache.blockBytes());
    }
}
