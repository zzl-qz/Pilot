package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.Message;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.session.repository.memory.InMemoryConversationRepository;
import com.pilot.core.session.repository.memory.InMemoryPlanRepository;
import com.pilot.server.config.AgentProperties;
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
        AutoContinuePolicy policy = new AutoContinuePolicy(new InMemoryPlanRepository(), taskControls, null,
            conversations, properties);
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
        assertNull(policy.decideAfterInfrastructureFailure("ses_1", "run_1", "FAILED", false),
            "无落盘对话且不允许重放首轮输入时不得接手");

        var first = assertInstanceOf(AutoContinuePolicy.Reconnect.class,
            policy.decideAfterInfrastructureFailure("ses_1", "run_1", "FAILED", true));
        assertEquals(1, first.attempt());
        var second = assertInstanceOf(AutoContinuePolicy.Reconnect.class,
            policy.decideAfterInfrastructureFailure("ses_1", "run_2", "FAILED", true));
        assertEquals(2, second.attempt());
        assertNull(policy.decideAfterInfrastructureFailure("ses_1", "run_3", "FAILED", true),
            "连续内部异常达到上限后必须停止并清理计数");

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
}
