package com.pilot.core.block;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.pilot.core.block.assembly.AssistantBlockAssembler;
import com.pilot.core.block.assembly.AssistantBlockReducer;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.session.EventStreamLimits;
import com.pilot.core.session.LiveOutput;
import com.pilot.core.session.PreviewLimits;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;

/**
 * {@code pilot-core} 助手消息块对抗性测试：
 * 覆盖作废块复活攻击、ordinal 复用碰撞、大块预览分片 revision 冲突、重复预览双倍拼接、
 * 内存 DoS 预算边界、畸形空载荷以及并发预览竞态。
 */
class AssistantBlockAdversarialTest {
    @Test
    void beforeModelCallAbortNeverReusesAbortedBlockIdOrLeaksOrdinalGap() {
        AssistantBlockAssembler assembler = new AssistantBlockAssembler("run_adv_1");
        List<SessionEvent> events = new ArrayList<>();
        assembler.onTextDelta("旧草稿", events::add);
        // 某些 OpenAI 兼容网关可能在正文之后乱序推 reasoning
        assembler.onReasoningDelta("晚到的思考草稿", events::add);
        // 未经过 onRetryOrAbort 直接再次发起模型请求
        assembler.onBeforeModelCall(events::add);
        assembler.onTextDelta("全新答复", events::add);
        assembler.settleFinalText("全新答复", null, events::add);

        AssistantBlockReducer reducer = new AssistantBlockReducer();
        events.forEach(reducer::apply);
        List<AssistantBlock> active = reducer.activeBlocks();
        assertEquals(1, active.size(), "新答复不得因为复用已作废 blockId 而被丢弃");
        assertEquals("全新答复", active.getFirst().text());
        assertEquals(0, active.getFirst().ordinal(), "双草稿回收不得产生 ordinal 空洞");
        assertFalse(events.stream().filter(AssistantBlockEvent.class::isInstance).map(AssistantBlockEvent.class::cast)
            .filter(AssistantBlockEvent::isAborted).map(AssistantBlockEvent::blockId).toList()
            .contains(active.getFirst().blockId()), "新块不得与历史作废块同名");
    }

    @Test
    void abortedBlockCannotBeResurrectedByHigherRevisionBlockEventPreviewOrSnapshot() {
        AssistantBlockReducer reducer = new AssistantBlockReducer();
        reducer.applyPreview(AssistantBlockPreview.textDelta("r:0:0", 0, 1, "草稿", null));
        reducer.applyBlock(AssistantBlockEvent.aborted("r:0:0", 0, AssistantBlockKind.TEXT, 2));

        // 攻击：试图用更高 revision 的定稿事件、预览与重连快照复活已作废块
        reducer.applyBlock(AssistantBlockEvent.settledText("r:0:0", 0, 99, "恶意复活正文", AssistantBlockPhase.FINAL));
        reducer.applyPreview(AssistantBlockPreview.textDelta("r:0:0", 0, 100, "恶意复活预览", AssistantBlockPhase.FINAL));
        reducer.applySnapshot(List.of(new AssistantBlock("r:0:0", 0, AssistantBlockKind.TEXT, 101, true, null,
            AssistantBlockPhase.FINAL, "恶意复活快照", null, AssistantBlock.PROVENANCE_STREAMED)));

        assertTrue(reducer.activeBlocks().isEmpty(), "已作废块必须终态不可复活");
        assertEquals("", reducer.finalText());
    }

    @Test
    void reducerAndRecordConstructorsRejectOrIgnoreMalformedInputs() {
        AssistantBlockReducer reducer = new AssistantBlockReducer();
        reducer.apply(null);
        reducer.applyBlock(null);
        reducer.applyPreview(null);
        reducer.applySnapshot(null);

        assertThrows(IllegalArgumentException.class, () -> new AssistantBlockEvent("", 0, AssistantBlockKind.TEXT, 1,
            null, "bad", null, true, null, AssistantBlockPhase.FINAL));
        assertThrows(NullPointerException.class,
            () -> new AssistantBlockEvent("r:0:0", 0, null, 1, null, "bad", null, true, null, null));
        assertThrows(IllegalArgumentException.class,
            () -> new AssistantBlockPreview("   ", 0, AssistantBlockKind.TEXT, 1, "x", null, null, null));
        assertThrows(NullPointerException.class,
            () -> new AssistantBlockPreview("r:0:1", 0, null, 1, "x", null, null, null));

        assertThrows(IllegalArgumentException.class,
            () -> new AssistantBlockPreview("r:0:neg", -1, AssistantBlockKind.TOOL, 1, null, null, null, null));

        assertThrows(NullPointerException.class,
            () -> new AssistantBlockPreview("r:0:tool-empty", 0, AssistantBlockKind.TOOL, 1, null, null, null, null));

        // 合法但空正文的未定稿事件不得污染活跃块列表
        reducer.applyBlock(
            new AssistantBlockEvent("r:0:empty", 0, AssistantBlockKind.TEXT, 1, null, "", null, false, null, null));
        assertTrue(reducer.activeBlocks().isEmpty());
    }

    @Test
    void oversizedPreviewChunkIsNotSplitIntoSameRevisionDuplicatesThatDropTailText() throws Exception {
        PreviewLimits tiny = new PreviewLimits(10, 64, 1024 * 1024, 2 * 1024 * 1024, 16);
        try (SessionService service = new SessionService(Clock.systemUTC(), new InMemorySessionRepository(),
            EventStreamLimits.defaults(), tiny)) {
            var session = service.createSession("oversize-preview");
            String runId = service.sendMessage(session.id(), "大块预览测试").runId();
            List<EventEnvelope> delivered = new CopyOnWriteArrayList<>();
            CountDownLatch toolArrived = new CountDownLatch(1);
            try (var ignored = service.subscribe(session.id(), 0, event -> {
                delivered.add(event);
                if (event.payload() instanceof ToolStarted) {
                    toolArrived.countDown();
                }
            })) {
                String largeChunk = "A".repeat(300) + "TAIL_MARKER_END";
                service.preview(session.id(), runId,
                    AssistantBlockPreview.textDelta(runId + ":0:0", 0, 1, largeChunk, null));
                // 触发聚合器刷新
                service.publish(session.id(), runId, new ToolStarted("c1", "read_file", "x"));
                assertTrue(toolArrived.await(3, TimeUnit.SECONDS));

                AssistantBlockReducer reducer = new AssistantBlockReducer();
                delivered.stream().map(EventEnvelope::payload).forEach(reducer::apply);
                String reduced = reducer.activeBlocks().stream().filter(b -> (runId + ":0:0").equals(b.blockId()))
                    .map(AssistantBlock::text).findFirst().orElse("");
                assertEquals(largeChunk, reduced, "超长单帧预览经过聚合器后不得因同 revision 切分而丢尾");
            }
        }
    }

    @Test
    void duplicatePreviewFrameDoesNotDoubleAppendAndSettledBlockCannotResurrectInLiveSnapshot() throws Exception {
        PreviewLimits limits = new PreviewLimits(5, 4096, 65536, 131072, 16);
        try (SessionService service = new SessionService(Clock.systemUTC(), new InMemorySessionRepository(),
            EventStreamLimits.defaults(), limits)) {
            var session = service.createSession("dup-preview");
            String runId = service.sendMessage(session.id(), "重复预览测试").runId();

            // 发送两次完全相同的 (blockId, revision=1) 预览
            AssistantBlockPreview dup = AssistantBlockPreview.textDelta(runId + ":0:0", 0, 1, "只应出现一次", null);
            service.preview(session.id(), runId, dup);
            service.preview(session.id(), runId, dup);
            // 强制刷新聚合器进入 LiveOutputCache
            service.preview(session.id(), runId, AssistantBlockPreview.toolUpdate(runId + ":0:1", 1, 1,
                new AssistantBlockToolCall("c1", "read_file", "a", "run", null, null, null)));

            LiveOutput snap = snapshot(service, session.id());
            String text = snap.blocks().stream().filter(b -> (runId + ":0:0").equals(b.blockId()))
                .map(AssistantBlock::text).findFirst().orElse("");
            assertEquals("只应出现一次", text, "重复 revision 的预览帧不得在快照中双倍拼接");

            // 定稿后，延迟到达的旧块预览不得让其复活进 LiveOutputCache
            service.publish(session.id(), runId,
                AssistantBlockEvent.settledText(runId + ":0:0", 0, 2, "最终定稿", AssistantBlockPhase.FINAL));
            service.preview(session.id(), runId,
                AssistantBlockPreview.textDelta(runId + ":0:0", 0, 99, "延迟幽灵预览", null));
            service.preview(session.id(), runId, AssistantBlockPreview.toolUpdate(runId + ":0:1", 1, 2,
                new AssistantBlockToolCall("c1", "read_file", "a", "run", null, null, null)));

            LiveOutput afterSettle = snapshot(service, session.id());
            boolean resurrected = afterSettle.blocks().stream().anyMatch(b -> (runId + ":0:0").equals(b.blockId()));
            assertFalse(resurrected, "已定稿块不得因迟到预览复活进未定稿快照");
        }
    }

    @Test
    void manyDistinctPreviewBlocksRespectSnapshotByteBudgetUnderDoSFlood() throws Exception {
        // 严格限制单会话快照字节预算为 2048 字节
        PreviewLimits strict = new PreviewLimits(1, 1024, 2048, 4096, 8);
        try (SessionService service = new SessionService(Clock.systemUTC(), new InMemorySessionRepository(),
            EventStreamLimits.defaults(), strict)) {
            var session = service.createSession("dos-blocks");
            String runId = service.sendMessage(session.id(), "洪水测试").runId();
            for (int i = 0; i < 500; i++) {
                service.preview(session.id(), runId,
                    AssistantBlockPreview.textDelta(runId + ":0:" + i, i, 1, "x", null));
            }
            // 用工具预览强制刷新最后一帧
            service.preview(session.id(), runId, AssistantBlockPreview.toolUpdate(runId + ":0:999", 999, 1,
                new AssistantBlockToolCall("c", "t", "", "run", null, null, null)));

            LiveOutput snap = snapshot(service, session.id());
            assertFalse(snap.complete(), "超过快照预算时必须标记 complete=false");
            assertTrue(snap.blocks().size() <= 32, "快照块数必须受字节预算约束，防止空/微块 map DoS，实际: " + snap.blocks().size());
        }
    }

    @Test
    void parallelOutOfOrderToolsAndCancelMidFlightProduceValidSettledBlocks() {
        AssistantBlockAssembler assembler = new AssistantBlockAssembler("run_par");
        List<SessionEvent> events = new ArrayList<>();
        assembler.onSessionEvent(new ToolStarted("c1", "read_file", "a.java"), events::add);
        assembler.onSessionEvent(new ToolStarted("c2", "read_file", "b.java"), events::add);
        assembler.onSessionEvent(new ToolStarted("c3", "read_file", "c.java"), events::add);
        // 乱序完成：c3 成功，c2 报错，c1 未完成即取消
        assembler.onSessionEvent(new ToolCompleted("c3", "ok-c", 5), events::add);
        assembler.onSessionEvent(new ToolCompleted("c2", "ERROR: permission denied", 12), events::add);
        assembler.onTextDelta("半截草稿", events::add);
        assembler.onSessionEvent(new RunCancelled("user_stop"), events::add);

        AssistantBlockReducer reducer = new AssistantBlockReducer();
        events.forEach(reducer::apply);
        List<AssistantBlock> active = reducer.activeBlocks();
        assertEquals(3, active.size(), "取消时草稿正文作废，三个工具块保留终态");
        assertEquals("interrupted", active.get(0).toolCall().status());
        assertEquals("error", active.get(1).toolCall().status());
        assertEquals("ok", active.get(2).toolCall().status());
        assertTrue(active.stream().allMatch(AssistantBlock::settled));
    }

    @Test
    void concurrentPreviewAndAppendStressMaintainsConsistentState() throws Exception {
        try (SessionService service = new SessionService(Clock.systemUTC(), new InMemorySessionRepository(),
            EventStreamLimits.defaults(), PreviewLimits.defaults())) {
            var session = service.createSession("concurrent");
            String runId = service.sendMessage(session.id(), "并发压测").runId();
            ExecutorService pool = Executors.newFixedThreadPool(4);
            CountDownLatch done = new CountDownLatch(4);
            List<Throwable> errors = new CopyOnWriteArrayList<>();
            for (int t = 0; t < 4; t++) {
                int worker = t;
                pool.submit(() -> {
                    try {
                        for (int i = 1; i <= 40; i++) {
                            String blockId = runId + ":0:" + worker;
                            service.preview(session.id(), runId,
                                AssistantBlockPreview.textDelta(blockId, worker, i, "p" + i, null));
                        }
                        service.publish(session.id(), runId, AssistantBlockEvent.settledText(runId + ":0:" + worker,
                            worker, 100, "done-" + worker, AssistantBlockPhase.COMMENTARY));
                    } catch (Throwable failure) {
                        errors.add(failure);
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(done.await(15, TimeUnit.SECONDS));
            pool.shutdownNow();
            assertTrue(errors.isEmpty(), "并发预览与定稿不得抛异常: " + errors);
            service.publish(session.id(), runId, new RunCompleted("ok", List.of(), List.of()));
            List<AssistantBlock> rebuilt =
                AssistantBlockReducer.reconstructFromEvents(runId, service.events(session.id()));
            assertEquals(4, rebuilt.size());
        }
    }

    private static LiveOutput snapshot(SessionService service, String sessionId) throws Exception {
        CompletableFuture<LiveOutput> future = new CompletableFuture<>();
        try (var ignored =
            service.subscribe(sessionId, service.latestSequence(sessionId), service.historyRevision(sessionId), e -> {
            }, null, future::complete, () -> {
            })) {
            return future.get(3, TimeUnit.SECONDS);
        }
    }
}
