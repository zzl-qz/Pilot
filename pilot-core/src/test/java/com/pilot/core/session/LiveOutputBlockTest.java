package com.pilot.core.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.pilot.core.block.AssistantBlock;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.block.AssistantBlockToolCall;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;

class LiveOutputBlockTest {

    @Test
    void blockPreviewCoalescesAndSnapshotsAndClearsOnSettle() throws Exception {
        SessionService service = new SessionService(Clock.systemUTC(), new InMemorySessionRepository(),
            EventStreamLimits.defaults(), new PreviewLimits(10000, 4096, 131072, 16777216, 8));
        String sessionId = service.createSession("块快照").id();
        try {
            String runId = service.sendMessage(sessionId, "开始").runId();
            String blockId = runId + ":0:0";
            service.preview(sessionId, runId, AssistantBlockPreview.textDelta(blockId, 0, 1, "你好", null));
            service.preview(sessionId, runId, AssistantBlockPreview.textDelta(blockId, 0, 2, "，世界", null));

            LiveOutput mid = snapshot(service, sessionId);
            assertEquals(1, mid.blocks().size());
            AssistantBlock live = mid.blocks().getFirst();
            assertEquals(blockId, live.blockId());
            assertEquals(2, live.revision());
            assertEquals("你好，世界", live.text());
            assertEquals(AssistantBlockKind.TEXT, live.kind());

            // 工具块预览立即可见
            String toolBlockId = runId + ":0:1";
            service.preview(sessionId, runId, AssistantBlockPreview.toolUpdate(toolBlockId, 1, 1,
                new AssistantBlockToolCall("c1", "read_file", "path=a.java", "run", null, null, null)));
            LiveOutput withTool = snapshot(service, sessionId);
            assertEquals(2, withTool.blocks().size());
            assertEquals("c1", withTool.blocks().get(1).toolCall().callId());

            // 持久化定稿后移出未定稿快照，避免重连重复
            EventEnvelope settled = service.publish(sessionId, runId,
                AssistantBlockEvent.settledText(blockId, 0, 3, "你好，世界", AssistantBlockPhase.FINAL));
            assertEquals(1, settled.version());
            LiveOutput afterSettle = snapshot(service, sessionId);
            assertEquals(1, afterSettle.blocks().size());
            assertEquals(toolBlockId, afterSettle.blocks().getFirst().blockId());

            // 验证订阅重放能拿到持久化块 + 剩余实时块快照
            List<EventEnvelope> replayed = new CopyOnWriteArrayList<>();
            CompletableFuture<LiveOutput> snapFuture = new CompletableFuture<>();
            try (var sub = service.subscribe(sessionId, 0, 0L, replayed::add, null, snapFuture::complete, () -> {
            })) {
                LiveOutput reconnectSnap = snapFuture.get(3, TimeUnit.SECONDS);
                assertEquals(1, reconnectSnap.blocks().size());
                assertEquals(toolBlockId, reconnectSnap.blocks().getFirst().blockId());
                assertTrue(replayed.stream().anyMatch(e -> e.payload() instanceof AssistantBlockEvent));
            }
        } finally {
            service.delete(sessionId);
        }
    }

    private static LiveOutput snapshot(SessionService service, String sessionId) throws Exception {
        CompletableFuture<LiveOutput> future = new CompletableFuture<>();
        try (var sub = service.subscribe(sessionId, service.latestSequence(sessionId), 0L, e -> {
        }, null, future::complete, () -> {
        })) {
            return future.get(3, TimeUnit.SECONDS);
        }
    }
}
