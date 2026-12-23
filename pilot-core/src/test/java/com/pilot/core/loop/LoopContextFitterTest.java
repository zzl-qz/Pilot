package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.ContextCompacted;
import com.pilot.core.event.RunContinued;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelCapacity;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.ToolRegistry;

class LoopContextFitterTest {

    private static LoopContextFitter newFitter(ModelClient client, int contextLimit, AtomicBoolean observedCacheHit) {
        ToolRegistry tools = new ToolRegistry();
        ToolExecutor executor =
            new ToolExecutor(tools, new PolicyPermissionGate(PermissionMode.READ_ONLY), ApprovalBroker.denyAll());
        AgentLoop.Config config = new AgentLoop.Config(4, 3, "sys", List::of, contextLimit, false);
        LoopContextFitter.Callbacks callbacks = new LoopContextFitter.Callbacks(() -> null, () -> null,
            (messages, guidance) -> guidance == null || guidance.isBlank() ? List.copyOf(messages)
                : appendGuidance(messages, guidance));
        return new LoopContextFitter(client, tools, config, executor, observedCacheHit, callbacks);
    }

    private static List<Message> appendGuidance(List<Message> messages, String guidance) {
        List<Message> combined = new ArrayList<>(messages);
        combined.add(Message.ephemeralRuntime(guidance));
        return combined;
    }

    private static ModelClient fixedCapacityClient(long inputTokens, ModelResponse reply) {
        ModelCapacity capacity = new ModelCapacity(inputTokens + 200, inputTokens, 100, 50, 200);
        return new ModelClient() {
            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                return reply;
            }

            @Override
            public ModelCapacity capacity() {
                return capacity;
            }

            @Override
            public ModelProfile profile() {
                return ModelProfile.generic();
            }
        };
    }

    @Test
    void constructorAllowsNullObservedCacheHitWithoutNpe() {
        ModelClient client = fixedCapacityClient(4_000, new ModelResponse("summary", List.of()));
        LoopContextFitter fitter = assertDoesNotThrow(() -> newFitter(client, 4_000, null));

        List<Message> messages = new ArrayList<>(List.of(Message.system("sys"), Message.user("hi")));
        fitter.seedObserved(messages, false);
        assertDoesNotThrow(() -> fitter.applyStepBudget(messages, null));
    }

    @Test
    void fitHistoryToInputBudgetHandlesNullEventsWhenCompactingAndShrinking() {
        ModelClient client = fixedCapacityClient(1_200, new ModelResponse("精简摘要", List.of()));
        LoopContextFitter fitter = newFitter(client, 1_200, new AtomicBoolean(false));
        List<Message> messages = new ArrayList<>();
        messages.add(Message.system("sys"));
        messages.add(Message.user("初始任务"));
        for (int i = 0; i < 6; i++) {
            messages.add(Message.assistant("步骤 " + i, List.of(new ToolCall("c" + i, "read_file", Map.of()))));
            messages.add(Message.tool("c" + i, "大段输出".repeat(300)));
        }
        messages.add(Message.user("继续"));
        fitter.markObserved(messages.size() - 1);

        int before = ContextCompactor.totalChars(messages);
        assertDoesNotThrow(() -> fitter.fitHistoryToInputBudget(messages, null, null));
        assertTrue(ContextCompactor.totalChars(messages) < before, "events 为 null 时仍应正常完成压缩且不抛 NPE");
    }

    @Test
    void fitHistoryToInputBudgetDisablesWarmPrefixCacheWhenAlreadyOverWireBudget() {
        AtomicInteger compactionCalls = new AtomicInteger();
        ModelCapacity capacity = new ModelCapacity(42_000, 40_000, 100, 50, 200);
        ModelClient client = new ModelClient() {
            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                compactionCalls.incrementAndGet();
                return new ModelResponse("摘要结果", List.of());
            }

            @Override
            public ModelCapacity capacity() {
                return capacity;
            }

            @Override
            public ModelProfile profile() {
                return ModelProfile.generic();
            }
        };
        AtomicBoolean cacheHit = new AtomicBoolean(true);
        LoopContextFitter fitter = newFitter(client, 100_000, cacheHit);
        // 压低 tokenScale 到 0.72，使超窗后 scaledUsage 仍可能受 warmPrefixCache 拦截。
        fitter.recordObservedUsage(10_000, new ModelUsage(7_200, 100, 0, true));

        // 先通过 applyStepBudget 把 warmPrefixCache 置为 true
        fitter.applyStepBudget(new ArrayList<>(List.of(Message.system("sys"), Message.user("短消息"))), ignored -> {
        });

        // 构造已超 wireLimit (39850) 且按 0.72 校准后仍达压缩水位的英文对话历史，验证超窗后关闭热缓存拦截并压缩至安全预算内
        List<Message> overWindow = new ArrayList<>();
        overWindow.add(Message.system("sys"));
        overWindow.add(Message.user("goal: " + "alpha ".repeat(1_200)));
        for (int i = 0; i < 22; i++) {
            overWindow.add(Message.assistant("analysis-" + i + ": " + "beta ".repeat(1_200), List.of()));
            overWindow.add(Message.user("confirm-" + i + ": " + "gamma ".repeat(1_200)));
        }
        overWindow.add(Message.user("final step"));
        fitter.markObserved(overWindow.size() - 1);
        assertFalse(fitter.assessBudget(overWindow).fits(), "测试前置条件：请求必须超出 wire inputLimit");

        List<SessionEvent> events = new ArrayList<>();
        fitter.fitHistoryToInputBudget(overWindow, events::add, null);

        assertTrue(fitter.assessBudget(overWindow).fits(), "超窗后必须关闭热缓存拦截并将历史压缩至安全预算内");
        assertTrue(compactionCalls.get() > 0, "超窗后应触发摘要压缩而非被热缓存状态挡住");
        assertTrue(events.stream().anyMatch(ContextCompacted.class::isInstance), "应发出 ContextCompacted 事件");
        assertTrue(events.stream().anyMatch(RunContinued.class::isInstance), "应发出 RunContinued 事件");
    }

    @Test
    void shaveLongestMessageSkipsUnshrinkableHandoffAndShavesNextLongestRegularMessage() {
        ModelClient client = fixedCapacityClient(4_000, new ModelResponse("ok", List.of()));
        LoopContextFitter fitter = newFitter(client, 4_000, new AtomicBoolean(false));

        String protectedHandoff = "[上下文交接摘要]\n" + "受保护摘要".repeat(200);
        Attachment image = new Attachment("shot.png", "image/png", "/tmp/shot.png");
        String regularAssistant = "次长普通分析详情：".repeat(90);
        assertTrue(protectedHandoff.length() > regularAssistant.length(), "前置条件：受保护 handoff 是最长消息");

        List<Message> messages = new ArrayList<>();
        messages.add(Message.system("sys"));
        messages.add(Message.user(protectedHandoff, List.of(image)));
        messages.add(Message.assistant(regularAssistant, List.of()));
        fitter.markObserved(messages.size());

        // 模拟受保护的 handoff 无法再缩短（返回原串），确认跳过它继续裁剪次长普通消息而不返回 false
        boolean shaved =
            fitter.shaveLongestMessage(messages, (content, keep) -> content.startsWith("[上下文交接摘要]") ? content : null);

        assertTrue(shaved, "最长消息不可缩时必须跳过并裁剪次长普通消息");
        assertEquals(protectedHandoff, messages.get(1).content(), "不可缩的 handoff 内容应保持完好");
        assertTrue(messages.get(1).attachments().contains(image), "存在可裁次长消息时不应抢先删掉旧图片");
        assertTrue(messages.get(2).content().length() < regularAssistant.length(), "次长普通消息必须被真实截短");
        assertTrue(messages.get(2).content().contains("[中间已截断以留出上下文]"), messages.get(2).content());
    }
}
