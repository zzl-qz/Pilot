package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelPricing;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.PhaseRoutingModelClient;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.tool.ToolCallScope;
import com.pilot.core.tool.agent.AskUserTool;
import com.pilot.core.tool.agent.RecordHypothesisTool;
import com.pilot.core.tool.runtime.QuestionBroker;
import com.pilot.server.model.ModelClientProvider;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.run.BoostMode;
import com.pilot.server.run.GrillMode;
import com.pilot.server.store.InMemorySettingsStore;

class Wave1AgentLoopUpgradeTest {

    @Test
    void boostAndGrillModesParseCommandsAndSkillsCleanly() {
        assertTrue(BoostMode.parse("/boost 分析这个死锁根因").active());
        assertEquals("分析这个死锁根因", BoostMode.parse("/boost 分析这个死锁根因").goal());
        assertFalse(BoostMode.parse("boost without slash").active());

        assertTrue(GrillMode.parse("/grill-me 设计订单状态机", null).active());
        assertTrue(GrillMode.parse("任意需求", "plan-interview").active());
        assertFalse(GrillMode.parse("普通任务", null).active());
    }

    @Test
    void recordHypothesisToolRequiresEvidenceOnVerdictAndEmitsEntries() {
        List<RecordHypothesisTool.Entry> emitted = new ArrayList<>();
        RecordHypothesisTool tool = new RecordHypothesisTool(emitted::add);

        String opened =
            tool.execute(new RecordHypothesisTool.Args("H1", "线程池饥饿导致超时", "OPEN", "压测 100 并发无排队则证伪", "", 1));
        assertTrue(opened.contains("H1"));
        assertEquals(1, emitted.size());
        assertEquals("OPEN", emitted.getFirst().status());

        String rejected = tool.execute(new RecordHypothesisTool.Args("H1", "线程池饥饿导致超时", "CONFIRMED", "", "", 1));
        assertTrue(rejected.startsWith("ERROR:"));

        tool.observe(new ToolCall("read-log", ToolNames.READ_FILE, Map.of("path", "pool.log")),
            "255 | active=100 queued=25 timeouts=5", false);
        String confirmed =
            tool.execute(new RecordHypothesisTool.Args("H1", null, "CONFIRMED", null, "pool.log:255", 2));
        assertTrue(confirmed.contains("CONFIRMED"));
        assertEquals(2, emitted.size());
        assertEquals("CONFIRMED", emitted.get(1).status());
        assertEquals("read-log", emitted.get(1).evidenceCallId());
        assertEquals(1, emitted.get(1).evidenceVersion());
        assertTrue(emitted.get(1).evidence().contains("active=100 queued=25 timeouts=5"));
        assertEquals(2, emitted.get(1).round());
    }

    @Test
    void phaseRoutingEmitsTransitionsToListener() {
        ModelClient planner = stubClient("claude-opus-4-6");
        ModelClient executor = stubClient("deepseek-chat");
        List<PhaseRoutingModelClient.Transition> events = new ArrayList<>();
        PhaseRoutingModelClient router =
            new PhaseRoutingModelClient(planner, executor).withTransitionListener(events::add);

        router.switchToExecution("计划已批准");
        router.escalateToPlanner("测试失败");

        assertEquals(2, events.size());
        assertEquals(PhaseRoutingModelClient.Phase.PLANNING, events.get(0).from());
        assertEquals(PhaseRoutingModelClient.Phase.EXECUTION, events.get(0).to());
        assertEquals(PhaseRoutingModelClient.Phase.REPLAN, events.get(1).to());
    }

    @Test
    void modelClientProviderResolvesCrossProviderProfileSnapshot() {
        ModelSettings settings =
            new ModelSettings(new ModelProperties("k1", "https://api.main.example/v1", "main-model", List.of()),
                new InMemorySettingsStore());
        AtomicReference<ModelSettings.Snapshot> built = new AtomicReference<>();
        ModelClientProvider provider = new ModelClientProvider(settings, snap -> {
            built.set(snap);
            return stubClient(snap.model());
        }).withProfileResolver(id -> "prof_anthropic".equals(id)
            ? Optional.of(new ModelSettings.Snapshot("https://api.anthropic.com/v1", "claude-opus-4-6", "k2"))
            : Optional.empty());

        ModelClient resolved = provider.clientFor("prof_anthropic");
        assertEquals("claude-opus-4-6", resolved.profile().model());
        assertNotNull(built.get());
        assertEquals("https://api.anthropic.com/v1", built.get().endpoint());
    }

    @Test
    void askUserToolPropagatesStructuredRecommendationAndRationalesToBroker() throws Exception {
        QuestionBroker broker = new QuestionBroker();
        AskUserTool tool = new AskUserTool(broker, "ses-1");

        CompletableFuture<String> callFuture = CompletableFuture.supplyAsync(() -> {
            ToolCallScope.bind("call-q1");
            try {
                return tool.execute(new AskUserTool.Args("选择存储方案", List.of("SQLite", "PostgreSQL"), 0,
                    List.of("零依赖单机即开即用", "适合集群多写"), false, "1/3"));
            } finally {
                ToolCallScope.clear();
            }
        });

        long deadline = System.currentTimeMillis() + 2000;
        while (broker.pending().isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, broker.pending().size());
        QuestionBroker.PendingQuestion pending = broker.pending().getFirst();
        assertEquals(0, pending.recommendedIndex());
        assertEquals(List.of("零依赖单机即开即用", "适合集群多写"), pending.rationales());
        assertFalse(pending.multiSelect());
        assertEquals("1/3", pending.stepHint());

        assertTrue(broker.answer("ses-1", "call-q1", "SQLite"));
        assertEquals("用户选择：SQLite", callFuture.get());
    }

    @Test
    void modelRequestScopePropagatesAndRestoresPerTurnReasoningEffort() {
        assertEquals("", ModelRequestScope.current().reasoningEffort());
        String inside =
            ModelRequestScope.withReasoningEffort("high", () -> ModelRequestScope.current().reasoningEffort());
        assertEquals("high", inside);
        assertEquals("", ModelRequestScope.current().reasoningEffort());
    }

    private static ModelClient stubClient(String modelName) {
        return new ModelClient() {
            @Override
            public ModelProfile profile() {
                return new ModelProfile("test", modelName, ModelProfile.CACHE_NONE, "", false, false, false,
                    ModelProfile.COMPACTION_SHORT, ModelPricing.unknown());
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                return new ModelResponse("ok", List.of(), ModelUsage.unknown(), ModelResponse.FinishReason.STOP);
            }
        };
    }
}
