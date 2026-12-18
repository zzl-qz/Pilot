package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.model.diagnostics.ModelRequestScope;

/**
 * 压缩前缀复用的闸门。
 *
 * <p>线上实测（2026-12）：deepseek-flash、窗口 128000 且输出预留 16000、安全余量 8000，
 * 因此 {@code admissionLimit} 等于 104000；一次压缩请求实测 78023 token。
 * 这些数字必须能过闸，一旦过不了就会静默退回短摘录，缓存命中只剩 system 那一小段。
 */
class CompactionPrefixGateTest {

    /** {@code ModelCapacity.of(128000, 16000).inputBudget()}，与线上 settings 一致。 */
    private static final int REAL_WIRE_BUDGET = 104_000;
    private static final int REAL_CHAR_BUDGET = 400_000;
    private static final ModelProfile DEEPSEEK = ModelProfile.resolve(URI.create("https://api.deepseek.com"),
        "deepseek-flash", null, null, "", null, null, ModelProfile.COMPACTION_PREFIX, null);

    @Test
    void automaticFlashCompactionKeepsTheSameWorkloadLocal() {
        ModelProfile profile = ModelProfile.resolve(URI.create("https://api.deepseek.com"), "deepseek-flash", null,
            null, "", null, null, null, null);
        assertEquals(ModelProfile.COMPACTION_LOCAL, profile.compactionMode());
        RecordingClient client = new RecordingClient(profile);
        ContextCompactor compactor =
            new ContextCompactor(client, 2).withTools(CompactionPrefixGateTest::toolDefinitions)
                .withTokenLimit(() -> REAL_WIRE_BUDGET).withCharLimit(() -> REAL_CHAR_BUDGET);

        for (int size : List.of(70_000, 110_000)) {
            assertTrue(compactor.compact(history(size), REAL_CHAR_BUDGET, 52_000).compacted());
            assertEquals(0, client.requests.get());
        }
    }

    @Test
    void realDeepSeekBudgetStillAllowsPrefixReuse() {
        List<Message> history = history(70_000);
        RecordingClient client = new RecordingClient(DEEPSEEK);

        ContextCompactor compactor =
            new ContextCompactor(client, 2).withTools(CompactionPrefixGateTest::toolDefinitions)
                .withTokenLimit(() -> REAL_WIRE_BUDGET).withCharLimit(() -> REAL_CHAR_BUDGET);
        ContextCompactor.Outcome outcome = compactor.compact(history, REAL_CHAR_BUDGET, 52_000);

        assertTrue(outcome.compacted());
        assertEquals(1, client.requests.get(), "预算够用时只该发一次前缀复用请求");
        assertTrue(client.seen.get().size() > history.size() - 1, "前缀复用请求必须带上整段历史");
        assertFalse(client.seenTools.get().isEmpty(), "前缀复用请求必须带同一批工具定义，否则缓存前缀立刻断");
        assertEquals(Boolean.TRUE, client.toolsDisabled.get(), "前缀复用摘要也必须禁工具：压缩不允许自己发起工具调用");
        assertEquals("user", client.seen.get().getLast().role(), "历史之后只追加一条整理指令");
    }

    @Test
    void oversizedHistoryFallsBackToShortTranscript() {
        List<Message> history = history(110_000);
        RecordingClient client = new RecordingClient(DEEPSEEK);

        ContextCompactor compactor =
            new ContextCompactor(client, 2).withTools(CompactionPrefixGateTest::toolDefinitions)
                .withTokenLimit(() -> REAL_WIRE_BUDGET).withCharLimit(() -> REAL_CHAR_BUDGET);
        ContextCompactor.Outcome outcome = compactor.compact(history, REAL_CHAR_BUDGET, 52_000);

        assertTrue(outcome.compacted());
        assertEquals(2, client.seen.get().size(), "超预算时退回 system + 短摘录两条消息");
        assertTrue(client.seenTools.get().isEmpty(), "短摘录不重复下发工具定义");
        assertEquals(Boolean.TRUE, client.toolsDisabled.get(), "短摘录没有工具表，仍按原方式显式关掉工具");
    }

    @Test
    void eachRejectionReasonIsDistinguishable() {
        ContextCompactor compactor = new ContextCompactor(new RecordingClient(DEEPSEEK));
        List<Message> history = history(1_000);
        String instruction = "摘要指令";

        assertEquals(ContextCompactor.PrefixDecision.ELIGIBLE,
            compactor.prefixDecision(DEEPSEEK, history, instruction, 1_000, REAL_WIRE_BUDGET, REAL_CHAR_BUDGET));
        assertEquals(ContextCompactor.PrefixDecision.MODE_SHORT, compactor.prefixDecision(ModelProfile.generic(),
            history, instruction, 1_000, REAL_WIRE_BUDGET, REAL_CHAR_BUDGET));
        assertEquals(ContextCompactor.PrefixDecision.EMPTY_HISTORY,
            compactor.prefixDecision(DEEPSEEK, List.of(), instruction, 1_000, REAL_WIRE_BUDGET, REAL_CHAR_BUDGET));
        assertEquals(ContextCompactor.PrefixDecision.NO_BUDGET,
            compactor.prefixDecision(DEEPSEEK, history, instruction, 1_000, 0, REAL_CHAR_BUDGET));
        assertEquals(ContextCompactor.PrefixDecision.OVER_TOKEN_BUDGET, compactor.prefixDecision(DEEPSEEK, history,
            instruction, REAL_WIRE_BUDGET - 1_000, REAL_WIRE_BUDGET, REAL_CHAR_BUDGET));
        assertEquals(ContextCompactor.PrefixDecision.OVER_CHAR_BUDGET,
            compactor.prefixDecision(DEEPSEEK, history, instruction, 1_000, REAL_WIRE_BUDGET, 1_000));
    }

    @Test
    void explicitShortCompactionOnDeepSeekIsHonoredUnlessCacheHitObserved() {
        ModelProfile deepSeekShort = ModelProfile.resolve(URI.create("https://api.deepseek.com"), "deepseek-chat", null,
            null, "", null, null, ModelProfile.COMPACTION_SHORT, null);
        ModelProfile deepSeekNoCache = ModelProfile.resolve(URI.create("https://api.deepseek.com"), "deepseek-chat",
            null, ModelProfile.CACHE_NONE, "", null, null, ModelProfile.COMPACTION_SHORT, null);
        List<Message> history = history(1_000);
        ContextCompactor cold = new ContextCompactor(new RecordingClient(deepSeekShort));
        assertEquals(ContextCompactor.PrefixDecision.MODE_SHORT,
            cold.prefixDecision(deepSeekShort, history, "摘要指令", 1_000, REAL_WIRE_BUDGET, REAL_CHAR_BUDGET));

        ContextCompactor warm =
            new ContextCompactor(new RecordingClient(deepSeekShort)).withObservedCacheHit(() -> true);
        assertEquals(ContextCompactor.PrefixDecision.ELIGIBLE,
            warm.prefixDecision(deepSeekShort, history, "摘要指令", 1_000, REAL_WIRE_BUDGET, REAL_CHAR_BUDGET));
        assertEquals(ContextCompactor.PrefixDecision.MODE_SHORT,
            warm.prefixDecision(deepSeekNoCache, history, "摘要指令", 1_000, REAL_WIRE_BUDGET, REAL_CHAR_BUDGET));
    }

    /** 线上压缩请求的实际构成：system + tools + 一大段工具结果，中文一字约一 token。 */
    private static List<Message> history(int characters) {
        ArrayList<Message> messages = new ArrayList<>();
        messages.add(Message.system("系统提示"));
        int groups = 10;
        int perTool = Math.max(400, characters / groups);
        for (int i = 0; i < groups; i++) {
            messages.add(
                Message.assistant("step " + i, List.of(new ToolCall("c" + i, "read_file", Map.of("path", "f" + i)))));
            messages.add(Message.tool("c" + i, "中".repeat(perTool)));
        }
        return messages;
    }

    private static List<ToolDefinition> toolDefinitions() {
        ArrayList<ToolDefinition> definitions = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            definitions.add(new ToolDefinition("tool_" + i, "工具说明".repeat(700), Map.of()));
        }
        return definitions;
    }

    /** 记录压缩请求的样子：消息、工具表，以及这一路是否被关掉了工具。 */
    private static final class RecordingClient implements ModelClient {
        private final ModelProfile profile;
        private final AtomicInteger requests = new AtomicInteger();
        private final AtomicReference<List<Message>> seen = new AtomicReference<>();
        private final AtomicReference<List<ToolDefinition>> seenTools = new AtomicReference<>();
        private final AtomicReference<Boolean> toolsDisabled = new AtomicReference<>();

        RecordingClient(ModelProfile profile) {
            this.profile = profile;
        }

        @Override
        public ModelProfile profile() {
            return profile;
        }

        @Override
        public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
            requests.incrementAndGet();
            seen.set(List.copyOf(messages));
            seenTools.set(List.copyOf(tools));
            toolsDisabled.set(ModelRequestScope.current().toolsDisabled());
            return new ModelResponse("<summary>已完成先前工作</summary>", List.of());
        }
    }
}
