package com.pilot.core.block;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import com.pilot.core.block.assembly.AssistantBlockAssembler;
import com.pilot.core.block.assembly.AssistantBlockReducer;
import com.pilot.core.event.ApprovalDecision;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.AssistantDelta;
import com.pilot.core.event.AssistantReasoning;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;

class AssistantBlockAssemblerPropertyTest {

    private record Simulation(List<SessionEvent> events, List<String> commentaries, List<String> tools,
        String finalText) {
    }

    @Test
    void randomChunkingRetriesDuplicatesAndReconnectsConvergeToIdenticalBlocks() {
        for (long seed = 1; seed <= 40; seed++) {
            Random random = new Random(seed * 9973L);
            Simulation sim = simulateRandomRun(seed, random);
            verifyConvergence(seed, random, sim);
        }
    }

    private Simulation simulateRandomRun(long seed, Random random) {
        AssistantBlockAssembler assembler = new AssistantBlockAssembler("run_prop_" + seed);
        List<SessionEvent> events = new ArrayList<>();
        List<String> commentaries = new ArrayList<>();
        List<String> tools = new ArrayList<>();
        int rounds = 1 + random.nextInt(4);
        String expectedFinal = "最终结论前半段（seed=" + seed + "）。\n最终结论后半段🚀。";

        for (int r = 0; r < rounds; r++) {
            assembler.onBeforeModelCall(events::add);
            if (random.nextBoolean()) {
                streamChunks("思考草稿-" + r, random, chunk -> assembler.onReasoningDelta(chunk, events::add));
                streamChunks("重复作废正文-" + r, random, chunk -> assembler.onTextDelta(chunk, events::add));
                assembler.onRetryOrAbort(events::add);
                assembler.onBeforeModelCall(events::add);
            }
            String reasoning = random.nextBoolean() ? "第" + r + "步思考🤔" : "";
            streamChunks(reasoning, random, chunk -> assembler.onReasoningDelta(chunk, events::add));
            if (r < rounds - 1) {
                simulateIntermediateRound(r, reasoning, random, assembler, events, commentaries, tools);
            } else {
                simulateFinalRound(seed, reasoning, expectedFinal, random, assembler, events);
            }
        }
        return new Simulation(events, commentaries, tools, expectedFinal);
    }

    private void simulateIntermediateRound(int round, String reasoning, Random random,
        AssistantBlockAssembler assembler, List<SessionEvent> events, List<String> commentaries, List<String> tools) {
        String note = random.nextBoolean() ? "准备调用工具 #" + round + "，检查状态。" : "";
        if (!note.isEmpty()) {
            streamChunks(note, random, chunk -> assembler.onTextDelta(chunk, events::add));
            commentaries.add(note);
        }
        assembler.onIntermediateResponse(note, reasoning, events::add);
        int toolCount = 1 + random.nextInt(3);
        for (int t = 0; t < toolCount; t++) {
            String callId = "call_" + round + "_" + t;
            tools.add(callId);
            assembler.onSessionEvent(new ToolStarted(callId, "read_file", "path=a.java"), events::add);
            if (random.nextBoolean()) {
                assembler.onSessionEvent(new ApprovalRequired(callId, "read_file", "path=a.java", null), events::add);
                assembler.onSessionEvent(new ApprovalResolved(callId, ApprovalDecision.APPROVED, "ok"), events::add);
            }
            assembler.onSessionEvent(new ToolCompleted(callId, t % 2 == 0 ? "OK" : "ERROR: fail", 12 + t), events::add);
        }
    }

    private void simulateFinalRound(long seed, String reasoning, String expectedFinal, Random random,
        AssistantBlockAssembler assembler, List<SessionEvent> events) {
        String part1 = "最终结论前半段（seed=" + seed + "）。\n";
        String part2 = "最终结论后半段🚀。";
        if (random.nextBoolean()) {
            streamChunks(part1, random, chunk -> assembler.onTextDelta(chunk, events::add));
            assembler.onOutputLengthContinuation(part1, reasoning, events::add);
            assembler.onBeforeModelCall(events::add);
            if (random.nextBoolean()) {
                streamChunks("半截重试噪声", random, chunk -> assembler.onTextDelta(chunk, events::add));
                assembler.onRetryOrAbort(events::add);
                assembler.onBeforeModelCall(events::add);
            }
            streamChunks(part2, random, chunk -> assembler.onTextDelta(chunk, events::add));
            assertEquals(expectedFinal, assembler.settleFinalText(part2, "", events::add));
        } else {
            streamChunks(expectedFinal, random, chunk -> assembler.onTextDelta(chunk, events::add));
            assertEquals(expectedFinal, assembler.settleFinalText(expectedFinal, reasoning, events::add));
        }
        assembler.onSessionEvent(new RunCompleted("ok", List.of(), List.of()), events::add);
    }

    private void verifyConvergence(long seed, Random random, Simulation sim) {
        List<SessionEvent> allEvents = sim.events();
        AssistantBlockReducer full = new AssistantBlockReducer();
        allEvents.forEach(full::apply);

        AssistantBlockReducer persisted = new AssistantBlockReducer();
        allEvents.stream().filter(AssistantBlockEvent.class::isInstance).forEach(persisted::apply);

        AssistantBlockReducer noisy = reduceWithDuplicates(allEvents, random);
        AssistantBlockReducer reconnected = reduceWithReconnect(allEvents, random.nextInt(allEvents.size()));

        List<AssistantBlock> expected = persisted.activeBlocks();
        assertEquals(expected, full.activeBlocks(), "seed=" + seed + " 实时流必须等于持久回放");
        assertEquals(expected, noisy.activeBlocks(), "seed=" + seed + " 重复/过期乱序事件必须幂等收敛");
        assertEquals(expected, reconnected.activeBlocks(), "seed=" + seed + " 断线快照重连必须一致");
        assertContiguousSettledInvariants(seed, expected);
        assertEquals(sim.commentaries(),
            expected.stream().filter(AssistantBlock::isCommentary).map(AssistantBlock::text).toList());
        assertEquals(sim.tools(), expected.stream().filter(b -> b.kind() == AssistantBlockKind.TOOL)
            .map(b -> b.toolCall().callId()).toList());
        assertEquals(sim.finalText(), full.finalText());
    }

    private static AssistantBlockReducer reduceWithDuplicates(List<SessionEvent> allEvents, Random random) {
        AssistantBlockReducer noisy = new AssistantBlockReducer();
        for (int i = 0; i < allEvents.size(); i++) {
            SessionEvent event = allEvents.get(i);
            noisy.apply(event);
            if (random.nextBoolean()) {
                noisy.apply(event);
            }
            if (i > 0 && random.nextInt(3) == 0) {
                noisy.apply(allEvents.get(random.nextInt(i)));
            }
        }
        return noisy;
    }

    private static AssistantBlockReducer reduceWithReconnect(List<SessionEvent> allEvents, int splitAt) {
        AssistantBlockReducer beforeDisconnect = new AssistantBlockReducer();
        AssistantBlockReducer reconnected = new AssistantBlockReducer();
        for (int i = 0; i < splitAt; i++) {
            SessionEvent event = allEvents.get(i);
            beforeDisconnect.apply(event);
            if (event instanceof AssistantBlockEvent durable) {
                reconnected.applyBlock(durable);
            }
        }
        reconnected.applySnapshot(beforeDisconnect.activeBlocks());
        for (int i = splitAt; i < allEvents.size(); i++) {
            reconnected.apply(allEvents.get(i));
        }
        return reconnected;
    }

    private static void assertContiguousSettledInvariants(long seed, List<AssistantBlock> blocks) {
        Set<String> ids = new HashSet<>();
        for (int idx = 0; idx < blocks.size(); idx++) {
            AssistantBlock block = blocks.get(idx);
            assertEquals(idx, block.ordinal(), "seed=" + seed + " 活跃块不得跳号或重叠");
            assertTrue(ids.add(block.blockId()), "blockId 必须唯一");
            assertTrue(block.settled(), "运行结束后所有活跃块必须已定稿");
            assertFalse(block.isAborted());
        }
    }

    @Test
    void legacyReconstructorPreservesReasoningCommentaryToolsAndFinalAnswer() {
        Instant now = Instant.parse("2026-12-04T01:00:00Z");
        List<EventEnvelope> events = List.of(EventEnvelope.of(1, now, "s1", "r1", new AssistantReasoning("分析需求")),
            EventEnvelope.of(2, now, "s1", "r1", new AssistantDelta("先查代码")),
            EventEnvelope.of(3, now, "s1", "r1", new ToolStarted("c1", "read_file", "path=App.java")),
            EventEnvelope.of(4, now, "s1", "r1", new ToolCompleted("c1", "OK", 18)),
            EventEnvelope.of(5, now, "s1", "r1", new AssistantDelta("已完成修改。")));
        List<AssistantBlock> blocks = AssistantBlockReducer.reconstructFromEvents("r1", events);
        assertEquals(4, blocks.size());
        assertEquals(AssistantBlockKind.REASONING, blocks.get(0).kind());
        assertEquals(AssistantBlockPhase.COMMENTARY, blocks.get(1).phase());
        assertEquals("先查代码", blocks.get(1).text());
        assertEquals(AssistantBlockKind.TOOL, blocks.get(2).kind());
        assertEquals("ok", blocks.get(2).toolCall().status());
        assertEquals("18 ms", blocks.get(2).toolCall().meta());
        assertEquals(AssistantBlockPhase.FINAL, blocks.get(3).phase());
        assertEquals("已完成修改。", blocks.get(3).text());
        assertTrue(blocks.stream().allMatch(b -> AssistantBlock.PROVENANCE_RECONSTRUCTED.equals(b.provenance())));
    }

    @Test
    void agentLoopWithBlockAssemblerEmitsOrderedBlocksAcrossToolsAndLengthContinuation() {
        AssistantBlockAssembler assembler = new AssistantBlockAssembler("run_loop_1");
        List<SessionEvent> emitted = new ArrayList<>();
        ToolRegistry registry = new ToolRegistry();
        registry.register(echoTool());
        AgentLoop loop = new AgentLoop(scriptedLengthClient(), registry, new PolicyPermissionGate(PermissionMode.AUTO),
            new AgentLoop.Config(10, 128000, "sys")).withLiveReasoning(delta -> {
            }).withBlockAssembler(assembler);

        loop.run("测试块装配", List.of(), List.of(), List.of(), emitted::add, history -> {
        });

        AssistantBlockReducer reducer = new AssistantBlockReducer();
        emitted.forEach(reducer::apply);
        List<AssistantBlock> blocks = reducer.activeBlocks();
        assertEquals(4, blocks.size());
        assertEquals(AssistantBlockKind.REASONING, blocks.get(0).kind());
        assertEquals("需要调用 echo_tool", blocks.get(0).text());
        assertEquals(AssistantBlockPhase.COMMENTARY, blocks.get(1).phase());
        assertEquals("我先运行 echo_tool。", blocks.get(1).text());
        assertEquals(AssistantBlockKind.TOOL, blocks.get(2).kind());
        assertEquals("ok", blocks.get(2).toolCall().status());
        assertEquals(AssistantBlockPhase.FINAL, blocks.get(3).phase());
        assertEquals("前半部分答案，后半部分答案。", blocks.get(3).text());
        assertTrue(emitted.stream().anyMatch(AssistantBlockPreview.class::isInstance));
        assertTrue(emitted.stream().anyMatch(AssistantDelta.class::isInstance));
    }

    private static Tool echoTool() {
        return new Tool() {
            @Override
            public String name() {
                return "echo_tool";
            }

            @Override
            public String description() {
                return "echo";
            }

            @Override
            public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public String execute(Map<String, Object> args) {
                return "echo-ok";
            }
        };
    }

    private static ModelClient scriptedLengthClient() {
        AtomicInteger callCount = new AtomicInteger();
        return new ModelClient() {
            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> onDelta,
                Consumer<String> onReasoning) {
                int step = callCount.incrementAndGet();
                if (step == 1) {
                    onReasoning.accept("需要调用 echo_tool");
                    onDelta.accept("我先运行 echo_tool。");
                    return new ModelResponse("我先运行 echo_tool。", List.of(new ToolCall("call_1", "echo_tool", Map.of())),
                        ModelUsage.unknown(), ModelResponse.FinishReason.TOOL_CALLS, "需要调用 echo_tool");
                }
                if (step == 2) {
                    onDelta.accept("前半部分答案");
                    return new ModelResponse("前半部分答案", List.of(), ModelUsage.unknown(),
                        ModelResponse.FinishReason.LENGTH, "");
                }
                onDelta.accept("，后半部分答案。");
                return new ModelResponse("，后半部分答案。", List.of(), ModelUsage.unknown(), ModelResponse.FinishReason.STOP,
                    "");
            }
        };
    }

    private static void streamChunks(String text, Random random, Consumer<String> sink) {
        if (text.isEmpty() || random.nextInt(5) == 0) {
            return;
        }
        int index = 0;
        while (index < text.length()) {
            int step = 1 + random.nextInt(4);
            int next = Math.min(text.length(), index + step);
            if (next < text.length() && Character.isHighSurrogate(text.charAt(next - 1))) {
                next++;
            }
            sink.accept(text.substring(index, next));
            index = next;
        }
    }
}
