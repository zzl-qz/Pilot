package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;

import tools.jackson.databind.json.JsonMapper;

class PhaseRoutingModelClientTest {

    @Test
    void routesPlanningToExecutionAndEscalatesBackToPlannerWhenStuckOrFailing() {
        List<String> calls = new ArrayList<>();
        ModelClient planner = (messages, tools) -> {
            calls.add("planner");
            return new ModelResponse("plan", List.of(), null, null, null);
        };
        ModelClient executor = (messages, tools) -> {
            calls.add("executor");
            return new ModelResponse("exec", List.of(), null, null, null);
        };

        PhaseRoutingModelClient router = new PhaseRoutingModelClient(planner, executor);
        assertEquals(PhaseRoutingModelClient.Phase.PLANNING, router.currentPhase());

        // 1. 初始规划回合走强推理规划模型
        router.chat(List.of(Message.user("实现新模块")), List.of());
        assertEquals(List.of("planner"), calls);

        // 2. 仅调用 update_plan 仍处于规划审批期，不提前切走；确认后开始改代码（hasCodeChange=true）才切换到轻快执行模型
        router.onToolOutcome(ToolNames.UPDATE_PLAN, false, false, false);
        assertEquals(PhaseRoutingModelClient.Phase.PLANNING, router.currentPhase());
        router.onToolOutcome(ToolNames.EDIT_FILE, false, true, false);
        assertEquals(PhaseRoutingModelClient.Phase.EXECUTION, router.currentPhase());
        router.chat(List.of(Message.user("继续")), List.of());
        assertEquals(List.of("planner", "executor"), calls);

        // 3. 执行阶段连续两次工具失败 -> 自动把控制权交回规划模型
        router.onToolOutcome(ToolNames.EDIT_FILE, true, false, false);
        assertEquals(PhaseRoutingModelClient.Phase.EXECUTION, router.currentPhase());
        router.onToolOutcome(ToolNames.EDIT_FILE, true, false, false);
        assertEquals(PhaseRoutingModelClient.Phase.REPLAN, router.currentPhase());
        assertEquals(1, router.escalationCount());

        // 4. 规划模型执行一轮重规划后自动交还执行模型
        router.chat(List.of(Message.user("重规划")), List.of());
        assertEquals(List.of("planner", "executor", "planner"), calls);
        assertEquals(PhaseRoutingModelClient.Phase.EXECUTION, router.currentPhase());

        // 5. 构建/测试验证失败 -> 立即交回规划模型诊断
        router.onToolOutcome(ToolNames.RUN_COMMAND, true, false, true);
        assertEquals(PhaseRoutingModelClient.Phase.REPLAN, router.currentPhase());
        assertEquals(2, router.escalationCount());
        router.chat(List.of(Message.user("分析测试失败")), List.of());
        assertEquals(List.of("planner", "executor", "planner", "planner"), calls);
        assertTrue(router.transitions().size() >= 4);
    }

    @Test
    void outerMeteredWrapperPreservesReplanVerifyPhasesInjectsSingleSwitchMarkerAndStripsOpaqueReasoning() {
        var mapper = JsonMapper.builder().build();
        List<List<Message>> executorReceived = new ArrayList<>();
        List<RequestReport> reports = new ArrayList<>();
        ModelProfile plannerProfile = new ModelProfile(ModelProfile.PROVIDER_GEMINI, "gemini-3-pro",
            ModelProfile.CACHE_IMPLICIT, "", false, false, false, ModelProfile.COMPACTION_SHORT, null);
        ModelProfile executorProfile = new ModelProfile(ModelProfile.PROVIDER_OPENAI, "gpt-5.4",
            ModelProfile.CACHE_IMPLICIT, "", true, true, true, ModelProfile.COMPACTION_SHORT, null);

        ModelClient planner = new ModelClient() {
            @Override
            public ModelProfile profile() {
                return plannerProfile;
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                return new ModelResponse("plan-ok", List.of(), ModelUsage.unknown(), ModelResponse.FinishReason.STOP);
            }
        };
        ModelClient executor = new ModelClient() {
            @Override
            public ModelProfile profile() {
                return executorProfile;
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                executorReceived.add(List.copyOf(messages));
                return new ModelResponse("exec-ok", List.of(), ModelUsage.unknown(), ModelResponse.FinishReason.STOP);
            }
        };

        PhaseRoutingModelClient router = new PhaseRoutingModelClient(planner, executor);
        MeteredModelClient metered = new MeteredModelClient(router, "s1", "main", List.of(), reports::add);
        assertSame(router, PhaseRoutingModelClient.unwrap(metered));

        // 1. PLANNING
        metered.chat(List.of(Message.user("start")), List.of());

        // 2. EXECUTION with foreign Gemini thoughtSignature & OpenAI encrypted_content in history
        router.switchToExecution("start exec");
        String geminiEnvelope = ReasoningEnvelope.encodeGeminiThought(mapper, "gem-think", Map.of("c1", "sig-xyz"));
        String openAiEnvelope = ReasoningEnvelope.encodeOpenAiReasoningItems(mapper,
            List.of(Map.of("type", "reasoning", "encrypted_content", "enc-secret")));
        List<Message> history = List.of(Message.user("start"),
            Message.assistant("step1", List.of(new ToolCall("c1", "read_file", Map.of())), geminiEnvelope),
            Message.tool("c1", "ok"), Message.assistant("step2", List.of(), openAiEnvelope), Message.user("next"));
        metered.chat(history, List.of());

        // 3. REPLAN -> must record REPLAN even though afterModelTurn transitions back to EXECUTION
        router.escalateToPlanner("test failed");
        metered.chat(List.of(Message.user("diagnose")), List.of());
        assertEquals(PhaseRoutingModelClient.Phase.EXECUTION, router.currentPhase());

        // 4. VERIFY -> must record VERIFY
        router.enterVerify("final check");
        metered.chat(List.of(Message.user("verify")), List.of());

        assertEquals(List.of("PLANNING", "EXECUTION", "REPLAN", "VERIFY"),
            reports.stream().map(RequestReport::modelPhase).toList());
        assertEquals(1, executorReceived.size());
        List<Message> sentToExec = executorReceived.getFirst();
        long switchMarkers = sentToExec.stream()
            .filter(m -> "user".equals(m.role()) && m.content().startsWith(Message.MODEL_SWITCH_MARKER)).count();
        assertEquals(1, switchMarkers, "内外双层不得重复注入 MODEL_SWITCH_MARKER");
        assertTrue(
            sentToExec.stream().filter(m -> "assistant".equals(m.role())).allMatch(m -> m.reasoningContent().isEmpty()),
            "跨模型切换必须过滤 thoughtSignature 与 encrypted_content");
    }

    @Test
    void legacyInnerMeteredWrapperStillReceivesPhaseViaModelRequestScope() {
        List<RequestReport> reports = new ArrayList<>();
        ModelProfile plannerProfile = new ModelProfile(ModelProfile.PROVIDER_OPENAI, "gpt-6-sol",
            ModelProfile.CACHE_IMPLICIT, "", true, true, true, ModelProfile.COMPACTION_SHORT, null);
        ModelProfile executorProfile = new ModelProfile(ModelProfile.PROVIDER_ANTHROPIC, "claude-sonnet-4-6",
            ModelProfile.CACHE_EXPLICIT, "", false, false, false, ModelProfile.COMPACTION_SHORT, null);
        ModelClient rawPlanner = new ModelClient() {
            @Override
            public ModelProfile profile() {
                return plannerProfile;
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                return new ModelResponse("p", List.of(), ModelUsage.unknown(), ModelResponse.FinishReason.STOP);
            }
        };
        ModelClient rawExecutor = new ModelClient() {
            @Override
            public ModelProfile profile() {
                return executorProfile;
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                return new ModelResponse("e", List.of(), ModelUsage.unknown(), ModelResponse.FinishReason.STOP);
            }
        };

        ModelClient meteredPlanner = new MeteredModelClient(rawPlanner, "s:p", "planning", List.of(), reports::add);
        ModelClient meteredExecutor = new MeteredModelClient(rawExecutor, "s:e", "execution", List.of(), reports::add);
        PhaseRoutingModelClient router = new PhaseRoutingModelClient(meteredPlanner, meteredExecutor);

        router.chat(List.of(Message.user("1")), List.of());
        router.switchToExecution("go");
        router.chat(List.of(Message.user("2")), List.of());
        router.escalateToPlanner("fail");
        router.chat(List.of(Message.user("3")), List.of());
        assertEquals(List.of("PLANNING", "EXECUTION", "REPLAN"),
            reports.stream().map(RequestReport::modelPhase).toList());
    }

    @Test
    void selectsHeterogeneousReviewClientAndDetectsCrossFamilyPairs() {
        ModelProfile gpt5 =
            ModelProfile.resolve(null, "gpt-5.4", ModelProfile.PROVIDER_OPENAI, null, null, null, null, null, null);
        ModelProfile gpt6 =
            ModelProfile.resolve(null, "gpt-6-sol", ModelProfile.PROVIDER_OPENAI, null, null, null, null, null, null);
        ModelProfile claude = ModelProfile.resolve(null, "claude-sonnet-4-6", ModelProfile.PROVIDER_ANTHROPIC, null,
            null, null, null, null, null);
        ModelProfile gemini = ModelProfile.resolve(null, "google/gemini-3-pro", ModelProfile.PROVIDER_GENERIC, null,
            null, null, null, null, null);

        assertTrue(PhaseRoutingModelClient.isHeterogeneous(gpt5, claude));
        assertTrue(PhaseRoutingModelClient.isHeterogeneous(gpt5, gemini));
        assertTrue(PhaseRoutingModelClient.isHeterogeneous(claude, gemini));
        assertEquals(false, PhaseRoutingModelClient.isHeterogeneous(gpt5, gpt6), "同属 OpenAI 家族不视为异构");

        ModelClient planner = stubClient(claude);
        ModelClient executor = stubClient(gpt5);
        ModelClient dedicatedReviewer = stubClient(gemini);

        PhaseRoutingModelClient withoutDedicated = new PhaseRoutingModelClient(planner, executor);
        assertSame(planner, withoutDedicated.selectReviewClient(executor));

        PhaseRoutingModelClient withDedicated = new PhaseRoutingModelClient(planner, executor, dedicatedReviewer);
        assertSame(dedicatedReviewer, withDedicated.selectReviewClient(executor));
    }

    private static ModelClient stubClient(ModelProfile profile) {
        return new ModelClient() {
            @Override
            public ModelProfile profile() {
                return profile;
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                return new ModelResponse("ok", List.of(), ModelUsage.unknown(), ModelResponse.FinishReason.STOP);
            }
        };
    }
}
