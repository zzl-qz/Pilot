package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.event.RunFailureCode;
import com.pilot.core.message.Message;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.repository.memory.InMemoryConversationRepository;
import com.pilot.core.session.repository.memory.InMemoryPlanRepository;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.run.ExecutionMode;
import com.pilot.server.run.ExecutionPhase;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.json.JsonMapper;

class AutoContinuePolicyTest {
    @TempDir
    Path tempDir;

    private AutoContinuePolicy policy(InMemoryConversationRepository conversations, int maxReconnect,
        int maxConsecutiveInternal) {
        AgentProperties properties = new AgentProperties(tempDir.toString(), PermissionMode.AUTO, 8, 3, 5, 300, 1,
            60_000, false, false, null, null, null, null, null, null, null, null, null, null);
        TaskControlService taskControls =
            new TaskControlService(JsonMapper.builder().build(), new PilotDataDir(tempDir.toString()));
        AutoContinuePolicy policy =
            new AutoContinuePolicy(new InMemoryPlanRepository(), taskControls, null, conversations, properties);
        policy.maxNetworkAutoReconnect = maxReconnect;
        policy.maxConsecutiveInternalErrors = maxConsecutiveInternal;
        return policy;
    }

    @Test
    void infrastructureFailureRespectsReplayFlagAndBothBounds() {
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        AutoContinuePolicy policy = policy(conversations, 2, 2);

        assertNull(policy.decideAfterInfrastructureFailure("ses_1", "run_1", "COMPLETED", true),
            "非 FAILED 状态不得触发基础设施恢复");
        assertNull(policy.decideAfterInfrastructureFailure("ses_1", "run_1", "FAILED", false), "无落盘对话且不允许重放首轮输入时不得接手");

        var first = assertInstanceOf(AutoContinuePolicy.Reconnect.class,
            policy.decideAfterInfrastructureFailure("ses_1", "run_1", "FAILED", true));
        assertEquals(1, first.attempt());
        var second = assertInstanceOf(AutoContinuePolicy.Reconnect.class,
            policy.decideAfterInfrastructureFailure("ses_1", "run_2", "FAILED", true));
        assertEquals(2, second.attempt());
        assertNull(policy.decideAfterInfrastructureFailure("ses_1", "run_3", "FAILED", true), "连续内部异常达到上限后必须停止并清理计数");

        conversations.save("ses_2", List.of(Message.user("继续任务")));
        policy.maxNetworkAutoReconnect = 2;
        policy.maxConsecutiveInternalErrors = 5;
        assertInstanceOf(AutoContinuePolicy.Reconnect.class,
            policy.decideAfterInfrastructureFailure("ses_2", "r1", "FAILED", false));
        policy.noteRunSettled("ses_2");
        assertInstanceOf(AutoContinuePolicy.Reconnect.class,
            policy.decideAfterInfrastructureFailure("ses_2", "r2", "FAILED", false));
        policy.noteRunSettled("ses_2");
        assertNull(policy.decideAfterInfrastructureFailure("ses_2", "r3", "FAILED", false),
            "即使中间有正常结算清零连续异常计数，总重连次数仍受 maxNetworkAutoReconnect 约束");
    }

    @Test
    void noteRunSettledAndAbandonReconnectAndForgetClearState() {
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        conversations.save("ses_reset", List.of(Message.user("输入")));
        AutoContinuePolicy policy = policy(conversations, 3, 2);

        assertInstanceOf(AutoContinuePolicy.Reconnect.class,
            policy.decideAfterInfrastructureFailure("ses_reset", "r1", "FAILED", false));
        assertInstanceOf(AutoContinuePolicy.Reconnect.class,
            policy.decideAfterInfrastructureFailure("ses_reset", "r2", "FAILED", false));
        policy.noteRunSettled("ses_reset");
        var afterSettle = assertInstanceOf(AutoContinuePolicy.Reconnect.class,
            policy.decideAfterInfrastructureFailure("ses_reset", "r3", "FAILED", false));
        assertEquals(3, afterSettle.attempt(), "正常结算只重置连续内部异常计数，重连累计仍有序推进");

        policy.abandonReconnect("ses_reset");
        var freshCycle = assertInstanceOf(AutoContinuePolicy.Reconnect.class,
            policy.decideAfterInfrastructureFailure("ses_reset", "r4", "FAILED", false));
        assertEquals(1, freshCycle.attempt());

        policy.forget("ses_reset");
        var afterForget = assertInstanceOf(AutoContinuePolicy.Reconnect.class,
            policy.decideAfterInfrastructureFailure("ses_reset", "r5", "FAILED", false));
        assertEquals(1, afterForget.attempt());
    }

    @Test
    void stopsOnAdjacentZeroProgressAndCrossRoundOscillationCycles() {
        InMemoryPlanRepository plans = new InMemoryPlanRepository();
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        TaskControlService taskControls =
            new TaskControlService(JsonMapper.builder().build(), new PilotDataDir(tempDir.toString()));
        AgentProperties properties =
            new AgentProperties(tempDir.toString(), PermissionMode.AUTO, 8, 3, 5, 300, 1, 60_000, false, true);
        AutoContinuePolicy policy = new AutoContinuePolicy(plans, taskControls, null, conversations, properties);
        AutoContinuePolicy.RunSignals signals = new AutoContinuePolicy.RunSignals(false, false);

        // 1. 相邻两轮零进展（S_n == S_{n-1}）立即停止
        plans.save("ses_adj", List.of(new PlanItem("步骤A", "in_progress")));
        assertInstanceOf(AutoContinuePolicy.Continue.class,
            policy.decide("ses_adj", "r1", RunFailureCode.MAX_STEPS.name(), signals, null));
        assertInstanceOf(AutoContinuePolicy.None.class,
            policy.decide("ses_adj", "r2", RunFailureCode.MAX_STEPS.name(), signals, null), "相邻两轮完全无变化必须立即停止");

        // 2. 跨轮乒乓震荡（A -> B -> A -> B）立即停止
        plans.save("ses_osc", List.of(new PlanItem("步骤A", "in_progress"), new PlanItem("步骤B", "pending")));
        assertInstanceOf(AutoContinuePolicy.Continue.class,
            policy.decide("ses_osc", "r1", RunFailureCode.MAX_STEPS.name(), signals, null));
        plans.save("ses_osc", List.of(new PlanItem("步骤A", "pending"), new PlanItem("步骤B", "in_progress")));
        assertInstanceOf(AutoContinuePolicy.Continue.class,
            policy.decide("ses_osc", "r2", RunFailureCode.MAX_STEPS.name(), signals, null));
        plans.save("ses_osc", List.of(new PlanItem("步骤A", "in_progress"), new PlanItem("步骤B", "pending")));
        assertInstanceOf(AutoContinuePolicy.Continue.class,
            policy.decide("ses_osc", "r3", RunFailureCode.MAX_STEPS.name(), signals, null));
        plans.save("ses_osc", List.of(new PlanItem("步骤A", "pending"), new PlanItem("步骤B", "in_progress")));
        assertInstanceOf(AutoContinuePolicy.None.class,
            policy.decide("ses_osc", "r4", RunFailureCode.MAX_STEPS.name(), signals, null),
            "A -> B -> A -> B 跨轮震荡环必须立即终止自动续跑");
    }

    @Test
    void detectsGoalModeGapOscillationAndConsecutiveSameGapWithoutProgress() {
        InMemoryPlanRepository plans = new InMemoryPlanRepository();
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        TaskControlService taskControls =
            new TaskControlService(JsonMapper.builder().build(), new PilotDataDir(tempDir.toString()));
        AgentProperties properties =
            new AgentProperties(tempDir.toString(), PermissionMode.AUTO, 8, 3, 5, 300, 1, 60_000, false, true);
        AutoContinuePolicy policy = new AutoContinuePolicy(plans, taskControls, null, conversations, properties);
        AutoContinuePolicy.RunSignals signals = new AutoContinuePolicy.RunSignals(false, false);

        // Goal 模式 A -> B -> A -> B 缺口震荡
        taskControls.start("ses_goal", "修复登录并过单测", List.of(), List.of());
        setGoalExecution(taskControls, "ses_goal", ExecutionPhase.EXECUTING.name(), "错误 A", List.of("A.java"));
        assertInstanceOf(AutoContinuePolicy.Continue.class,
            policy.decide("ses_goal", "g1", RunFailureCode.MAX_STEPS.name(), signals, null));
        setGoalExecution(taskControls, "ses_goal", ExecutionPhase.EXECUTING.name(), "错误 B", List.of("A.java"));
        assertInstanceOf(AutoContinuePolicy.Continue.class,
            policy.decide("ses_goal", "g2", RunFailureCode.MAX_STEPS.name(), signals, null));
        setGoalExecution(taskControls, "ses_goal", ExecutionPhase.EXECUTING.name(), "错误 A", List.of("A.java"));
        assertInstanceOf(AutoContinuePolicy.Continue.class,
            policy.decide("ses_goal", "g3", RunFailureCode.MAX_STEPS.name(), signals, null));
        setGoalExecution(taskControls, "ses_goal", ExecutionPhase.EXECUTING.name(), "错误 B", List.of("A.java"));
        assertInstanceOf(AutoContinuePolicy.None.class,
            policy.decide("ses_goal", "g4", RunFailureCode.MAX_STEPS.name(), signals, null),
            "Goal 模式下 (plan, phase, gap) 出现 A->B->A->B 震荡必须熔断");

        // Goal 模式连续同错（即使计划文本抖动）且无进展 -> 立即熔断
        taskControls.start("ses_same_gap", "修编译错误", List.of(), List.of());
        plans.save("ses_same_gap", List.of(new PlanItem("尝试1", "in_progress")));
        setGoalExecution(taskControls, "ses_same_gap", ExecutionPhase.EXECUTING.name(),
            "Compilation failed at Foo.java", List.of("Foo.java"));
        assertInstanceOf(AutoContinuePolicy.Continue.class,
            policy.decide("ses_same_gap", "s1", RunFailureCode.MAX_STEPS.name(), signals, null));
        plans.save("ses_same_gap", List.of(new PlanItem("尝试2", "in_progress")));
        assertInstanceOf(AutoContinuePolicy.Continue.class,
            policy.decide("ses_same_gap", "s2", RunFailureCode.MAX_STEPS.name(), signals, null));
        plans.save("ses_same_gap", List.of(new PlanItem("尝试3", "in_progress")));
        assertInstanceOf(AutoContinuePolicy.None.class,
            policy.decide("ses_same_gap", "s3", RunFailureCode.MAX_STEPS.name(), signals, null),
            "连续三轮相同错误缺口且无进展必须终止续跑");
    }

    @Test
    void networkReconnectDefaultsToFiveIsHardCappedAndComputesExponentialBackoff() {
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        conversations.save("ses_net", List.of(Message.user("继续")));
        AgentProperties properties =
            new AgentProperties(tempDir.toString(), PermissionMode.AUTO, 8, 3, 5, 300, 1, 60_000, false, true);
        TaskControlService taskControls =
            new TaskControlService(JsonMapper.builder().build(), new PilotDataDir(tempDir.toString()));
        AutoContinuePolicy policy =
            new AutoContinuePolicy(new InMemoryPlanRepository(), taskControls, null, conversations, properties);
        AutoContinuePolicy.RunSignals transientNet = new AutoContinuePolicy.RunSignals(false, true);

        // 默认网络重连上限提升为 5 次，第 6 次必须停止
        for (int attempt = 1; attempt <= 5; attempt++) {
            var reconnect = assertInstanceOf(AutoContinuePolicy.Reconnect.class,
                policy.decide("ses_net", "r" + attempt, "FAILED", transientNet, null));
            assertEquals(attempt, reconnect.attempt());
            assertEquals(5, reconnect.cap());
        }
        assertInstanceOf(AutoContinuePolicy.None.class, policy.decide("ses_net", "r6", "FAILED", transientNet, null),
            "超过默认 5 次上限必须终止重连");

        // 即使被手动改大也受硬上限保护，绝不允许无限重连
        policy.maxNetworkAutoReconnect = 999;
        for (int attempt = 1; attempt <= AutoContinuePolicy.HARD_MAX_NETWORK_AUTO_RECONNECT; attempt++) {
            var reconnect = assertInstanceOf(AutoContinuePolicy.Reconnect.class,
                policy.decide("ses_net", "cap_" + attempt, "FAILED", transientNet, null));
            assertEquals(AutoContinuePolicy.HARD_MAX_NETWORK_AUTO_RECONNECT, reconnect.cap());
        }
        assertInstanceOf(AutoContinuePolicy.None.class,
            policy.decide("ses_net", "cap_over", "FAILED", transientNet, null), "超硬上限后必须熔断");

        // 指数退避建议值：1s -> 2s -> 4s -> 8s -> 16s -> 封顶 30s（防溢出）
        assertEquals(1_000L, AutoContinuePolicy.recommendedReconnectDelayMs(1));
        assertEquals(2_000L, AutoContinuePolicy.recommendedReconnectDelayMs(2));
        assertEquals(4_000L, AutoContinuePolicy.recommendedReconnectDelayMs(3));
        assertEquals(8_000L, AutoContinuePolicy.recommendedReconnectDelayMs(4));
        assertEquals(16_000L, AutoContinuePolicy.recommendedReconnectDelayMs(5));
        assertEquals(30_000L, AutoContinuePolicy.recommendedReconnectDelayMs(6));
        assertEquals(30_000L, AutoContinuePolicy.recommendedReconnectDelayMs(100));
    }

    private static void setGoalExecution(TaskControlService tasks, String sessionId, String phase, String gap,
        List<String> changedPaths) {
        var contract = tasks.load(sessionId);
        var exec = new TaskControlService.Execution(ExecutionMode.GOAL.name(), "test",
            List.of(new TaskControlService.Criterion("完成目标", "证据", true)), List.of(), 1, 100L, List.of(), phase, gap, 0,
            "", 0, 0L, 7, TaskControlService.Usage.empty(), changedPaths, "修补并重测", "测试通过", 0);
        tasks.execution(sessionId, contract, exec);
    }
}
