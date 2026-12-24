package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.MockMakers.SUBCLASS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.RunStarted;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.RunRepository;
import com.pilot.core.session.repository.memory.InMemoryConversationRepository;
import com.pilot.core.session.repository.memory.InMemoryPlanRepository;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.SkillProperties;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.observability.RunMetrics;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.skill.SkillService;
import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.QueuedMessageRepository;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class AgentRunServiceSupportTest {

    @Test
    void budgetProgressTracksStepAdvancementAndHandlesNullPlan() {
        BudgetProgress empty = BudgetProgress.from(null, null);
        BudgetProgress done = BudgetProgress.from(List.of(new PlanItem("补齐单测", "completed", "", "")), null);

        assertFalse(empty.advancedFrom(empty));
        assertTrue(done.advancedFrom(empty));
        assertFalse(empty.advancedFrom(done));
        assertEquals(Set.of("补齐单测"), done.getCompletedSteps());
        assertThrows(IllegalArgumentException.class, () -> done.advancedFrom(null));
    }

    @Test
    void checksGuardNullArgumentsAcrossSupportingClasses() {
        RunUsageAccumulator usage = new RunUsageAccumulator();
        assertThrows(IllegalArgumentException.class, () -> usage.main(null));
        assertThrows(IllegalArgumentException.class, () -> usage.request(null));
        assertThrows(IllegalArgumentException.class, () -> QueuedMessageCodec.encode(null));
        assertThrows(IllegalArgumentException.class, () -> new RunExtensions(null));
        assertThrows(IllegalArgumentException.class, () -> new SessionQueue(null, id -> true));
        assertThrows(IllegalArgumentException.class, () -> new SessionQueue(new QueuedMessageRepository(), null));

        RunStarter.QueuedMessage corrupted = QueuedMessageCodec.decode("{invalid-json");
        assertTrue(corrupted.content().contains("损坏"));
        assertTrue(QueuedMessageCodec.decode("   ").content().isEmpty());
    }

    @Test
    void runHandleNormalizesBlankTuningAndSkillFields() {
        RunHandle handle = new RunHandle("s1", "  ", true, false, "jg", Instant.EPOCH,
            new RunHandle.ExecutionTuning("  high ", "   ", true));

        assertNull(handle.skill);
        assertEquals("high", handle.reasoningEffort);
        assertNull(handle.modelProfileId);
        assertTrue(handle.boostMode);
    }

    @Test
    void forgetClearsRememberedSessionSelection(@TempDir Path tempDir) throws Exception {
        SessionService sessions = new SessionService(Clock.systemUTC(), new InMemorySessionRepository());
        String sessionId = sessions.createSession("cleanup-selection", tempDir.toString()).id();
        AgentProperties properties = new AgentProperties(tempDir.toString(), PermissionMode.AUTO, 4, 3, 5, 300, 1,
            60_000, false, false, null, null, null, null, null, null, null, null, null, "off");
        PilotDataDir dataDir = new PilotDataDir(tempDir.resolve(".pilot").toString());
        ObjectMapper mapper = JsonMapper.builder().build();
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class, withSettings().mockMaker(SUBCLASS));
        when(toolFactory.resolve(anyString())).thenReturn(tempDir);
        when(toolFactory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenReturn(new ToolRegistry());
        when(toolFactory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        ModelClient model = (messages, tools) -> new ModelResponse("完成", List.of());
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        InMemoryPlanRepository plans = new InMemoryPlanRepository();
        RunSnapshotService snapshots = new RunSnapshotService(mapper, dataDir);
        TaskControlService taskControls = new TaskControlService(mapper, dataDir);
        CommandTaskManager commandTasks = new CommandTaskManager(dataDir.file("commands"), mapper);
        SkillService skills = new SkillService(new SkillProperties(true, null, false), properties, dataDir);
        AgentRunPreparation preparation = new AgentRunPreparation(sessions, toolFactory, properties, taskControls,
            commandTasks, snapshots, plans, mapper, skills);
        BlockingQueue<String> doneStatuses = new LinkedBlockingQueue<>();
        RunMetrics metrics = new RunMetrics() {
            @Override
            public void recordRun(String status, long durationMs) {
                super.recordRun(status, durationMs);
                doneStatuses.add(status);
            }
        };
        AgentRunService service = new AgentRunService(sessions, model, toolFactory,
            new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(), properties,
            new ModelSettings(new ModelProperties("", "http://localhost", "test", List.of()),
                new InMemorySettingsStore()),
            snapshots, new RunRegistry(), RunRepository.noop(), conversations, plans, mapper, dataDir,
            new QueuedMessageRepository(), metrics, taskControls, commandTasks, preparation, new DeferredToolRegistry(),
            null, null, null);
        try {
            conversations.save(sessionId, List.of(Message.user("旧消息")));
            String firstRun = service.claimRun(sessionId).orElseThrow();
            sessions.publish(sessionId, firstRun, new RunStarted("测试任务"));
            service.start(sessionId, firstRun, "测试任务", new RunStarter.StartOptions(List.of(), List.of(), null, null,
                "act", false, "max", "custom-profile", true));
            assertEquals("COMPLETED", doneStatuses.poll(5, TimeUnit.SECONDS));

            service.forget(sessionId);

            // 清理会话后，再续跑不应残留旧会话的推理档位、模型预设或 Boost 兜底选择
            String resumedRun = service.claimRun(sessionId).orElseThrow();
            service.resume(sessionId, resumedRun);
            assertEquals("COMPLETED", doneStatuses.poll(5, TimeUnit.SECONDS));

            RunSnapshotService.ConversationCheckpoint checkpoint = snapshots.conversation(resumedRun);
            assertNull(checkpoint.selection().reasoningEffort());
            assertNull(checkpoint.selection().modelProfileId());
            assertFalse(checkpoint.selection().boost());
        } finally {
            service.shutdown();
        }
    }
}
