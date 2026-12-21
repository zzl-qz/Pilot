package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.MockMakers.SUBCLASS;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunOutcome;
import com.pilot.core.event.RunStarted;
import com.pilot.core.event.RunSteered;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.RunRepository;
import com.pilot.core.session.repository.memory.InMemoryConversationRepository;
import com.pilot.core.session.repository.memory.InMemoryPlanRepository;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.config.AgentProperties;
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

import tools.jackson.databind.json.JsonMapper;

/** 跨 HTTP 之外的真实运行服务测试，验证输入路由、持久目标和循环边界一起工作。 */
class AgentRunTaskControlTest {
    @TempDir
    Path workspace;
    @TempDir
    Path dataRoot;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"按这张图调整", ""})
    void queuedGuidanceMovesAttachmentsAtomicallyAndRejectsStaleOrDuplicateClicks(String input) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CopyOnWriteArrayList<List<Message>> requests = new CopyOnWriteArrayList<>();
        ModelClient model = (messages, tools) -> {
            requests.add(List.copyOf(messages));
            if (requests.size() == 1) {
                entered.countDown();
                await(release);
            }
            return done();
        };
        try (Fixture f = new Fixture(model, null)) {
            f.start(new TaskControlService.Requirements(List.of(), List.of()));
            await(entered);
            var image = new Attachment("参考.png", "image/png", workspace.resolve("参考.png").toString());
            assertTrue(f.service.followup(f.id, input, List.of(image), List.of(0)));
            String revision = RunStarter.queueRevision(f.service.queuedMessages(f.id));
            assertFalse(f.service.steerQueued(f.id, "old-run", 0, revision));
            assertTrue(f.service.followup(f.id, "然后运行测试"));
            assertFalse(f.service.steerQueued(f.id, f.firstRun, 0, revision), "队列变化时不得按旧下标引导");
            assertFalse(f.service.editQueued(f.id, 0, "不应修改", revision));
            assertFalse(f.service.moveQueued(f.id, 0, 1, revision));
            assertFalse(f.service.removeQueued(f.id, 0, revision));
            revision = RunStarter.queueRevision(f.service.queuedMessages(f.id));
            assertFalse(f.service.steerQueued(f.id, f.firstRun, -1, revision));
            String taskId = f.tasks.load(f.id).taskId();
            assertTrue(f.service.steerQueued(f.id, f.firstRun, 0, revision));
            assertFalse(f.service.steerQueued(f.id, f.firstRun, 0, revision), "重复点击不能取走下一条");
            assertEquals(List.of("然后运行测试"), f.service.queued(f.id));
            assertEquals(taskId, f.tasks.load(f.id).taskId(), "引导不创建新任务");
            release.countDown();
            f.finished("COMPLETED", "COMPLETED");
            Message guide = requests.get(1).stream().filter(m -> m.content().equals(input)).findFirst().orElseThrow();
            assertEquals(List.of(image), guide.attachments());
            assertEquals(List.of(0), guide.imagePositions());
            List<EventEnvelope> events = f.sessions.events(f.id);
            var steered = events.stream().filter(e -> e.payload() instanceof RunSteered).toList();
            assertEquals(1, steered.size());
            assertEquals(f.firstRun, steered.getFirst().runId());
            assertEquals(List.of(image), ((RunSteered)steered.getFirst().payload()).attachments());
            assertFalse(f.service.steerQueued(f.id, f.firstRun, 0, revision), "已结束运行不能引导");
        } finally {
            release.countDown();
        }
    }

    @Test
    void followupCreatesIndependentTaskWhileSteerChangesTheCurrentRun() throws Exception {
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch firstRelease = new CountDownLatch(1);
        CountDownLatch correctedEntered = new CountDownLatch(1);
        CountDownLatch correctedRelease = new CountDownLatch(1);
        CopyOnWriteArrayList<List<Message>> requests = new CopyOnWriteArrayList<List<Message>>();
        AtomicInteger calls = new AtomicInteger();
        ModelClient model = (messages, tools) -> {
            requests.add(List.copyOf(messages));
            return switch (calls.getAndIncrement()) {
                case 0 -> {
                    firstEntered.countDown();
                    await(firstRelease);
                    yield new ModelResponse("旧方向",
                        List.of(new ToolCall("old", "read_file", Map.of("path", "obsolete.txt"))));
                }
                case 1 -> {
                    correctedEntered.countDown();
                    await(correctedRelease);
                    yield done();
                }
                default -> done();
            };
        };
        try (Fixture f = new Fixture(model, null)) {
            f.start(new TaskControlService.Requirements(List.of("只改重连逻辑"), List.of()));
            await(firstEntered);
            String taskId = f.tasks.load(f.id).taskId();
            assertTrue(f.service.followup(f.id, "下一件事：整理文档"));
            assertFalse(f.service.steer(f.id, "run_previous", "过期纠正"), "旧运行的纠正不得进入新任务");
            assertTrue(f.service.steer(f.id, "立即改查服务端重启后的重连"));
            assertEquals(List.of("下一件事：整理文档"), f.service.queued(f.id));
            assertEquals("修复断线重连", f.tasks.load(f.id).originalGoal());
            assertEquals(taskId, f.tasks.load(f.id).taskId());
            firstRelease.countDown();
            await(correctedEntered);
            List<String> currentInput = userInputs(requests.get(1));
            assertTrue(currentInput.contains("立即改查服务端重启后的重连"));
            assertFalse(currentInput.contains("下一件事：整理文档"));
            // 目标/约束/纠正在独立的持久任务上下文消息里，不一定叠在第一条 system 提示上。
            assertTrue(messagesContain(requests.get(1), "只改重连逻辑"));
            assertTrue(messagesContain(requests.get(1), "立即改查服务端重启后的重连"));
            correctedRelease.countDown();
            f.finished("COMPLETED", "COMPLETED");
            List<EventEnvelope> events = f.sessions.events(f.id);
            assertEquals(2, events.stream().filter(e -> e.payload() instanceof RunStarted).count());
            EventEnvelope steer =
                events.stream().filter(e -> e.payload() instanceof RunSteered).findFirst().orElseThrow();
            assertEquals(f.firstRun, steer.runId(), "立即纠正必须留在当前运行内");
            assertFalse(events.stream().anyMatch(e -> "tool.started".equals(e.type())), "返回的旧方案工具不能继续执行");
            TaskControlService.TaskContract next = f.tasks.load(f.id);
            assertNotEquals(taskId, next.taskId());
            assertEquals(taskId, f.tasks.result(f.firstRun).taskId());
            assertEquals("修复断线重连", f.tasks.result(f.firstRun).originalGoal());
            assertEquals("下一件事：整理文档", next.originalGoal());
            assertTrue(next.constraints().isEmpty(), "下一件独立任务不能继承上一件的范围约束");
            assertTrue(next.corrections().isEmpty());
            assertTrue(f.service.queued(f.id).isEmpty());
        } finally {
            firstRelease.countDown();
            correctedRelease.countDown();
        }
    }

    @Test
    void pauseWaitsForCurrentToolAndResumeReinjectsOriginalRequirements() throws Exception {
        CountDownLatch toolEntered = new CountDownLatch(1);
        CountDownLatch toolRelease = new CountDownLatch(1);
        AtomicInteger executions = new AtomicInteger();
        CopyOnWriteArrayList<List<Message>> requests = new CopyOnWriteArrayList<List<Message>>();
        AtomicInteger calls = new AtomicInteger();
        Tool blocking = new Tool() {
            public String name() {
                return "inspect_connection";
            }

            public String description() {
                return "读取连接状态";
            }

            public Map<String, Object> parameters() {
                return Map.of("type", "object");
            }

            public boolean readOnly() {
                return true;
            }

            public String execute(Map<String, Object> args) {
                executions.incrementAndGet();
                toolEntered.countDown();
                await(toolRelease);
                return "连接状态已记录";
            }
        };
        ModelClient model = (messages, tools) -> {
            requests.add(List.copyOf(messages));
            return calls.getAndIncrement() == 0
                ? new ModelResponse("检查连接", List.of(new ToolCall("inspect", "inspect_connection", Map.of()))) : done();
        };
        try (Fixture f = new Fixture(model, blocking)) {
            TaskControlService.Requirements requirements = new TaskControlService.Requirements(List.of("不得修改数据库"),
                List.of(new TaskControlService.Acceptance("断线后重连测试通过", false, "")));
            f.start(requirements);
            await(toolEntered);
            TaskControlService.TaskContract original = f.tasks.load(f.id);
            assertTrue(f.service.followup(f.id, "下一件事"));
            assertTrue(f.service.pause(f.firstRun));
            assertFalse(f.service.steer(f.id, "暂停后不能再插入"));
            assertTrue(f.service.activeRun(f.id).isPresent(), "正在执行的工具应在安全边界结束，不能提前释放工作区");
            assertFalse(f.sessions.events(f.id).stream().anyMatch(e -> e.payload() instanceof RunCompleted));
            toolRelease.countDown();
            f.finished("PAUSED");
            TaskControlService.TaskContract paused = f.tasks.load(f.id);
            assertEquals("PAUSED", paused.status());
            assertEquals(original.taskId(), paused.taskId());
            assertEquals(original.constraints(), paused.constraints());
            assertEquals(original.acceptance(), paused.acceptance());
            assertEquals(List.of("下一件事"), f.service.queued(f.id));
            assertEquals(1, executions.get());
            assertTrue(f.sessions.events(f.id).stream().anyMatch(e -> e.payload() instanceof RunFailed failure
                && "PAUSED".equals(failure.code()) && failure.retryable()));
            assertTrue(f.conversations.load(f.id).stream().anyMatch(
                m -> "tool".equals(m.role()) && m.content().startsWith("连接状态已记录") && m.content().contains("[工具输出未归档")),
                "续跑必须能看到已经完成的工具结果");

            String resumed = f.service.claimRun(f.id).orElseThrow();
            f.sessions.publish(f.id, resumed, new RunStarted("（继续上一次未完成的任务）"));
            f.service.resume(f.id, resumed);
            f.finished("AWAITING_REVIEW");
            assertEquals(original.taskId(), f.tasks.load(f.id).taskId());
            assertEquals("修复断线重连", f.tasks.load(f.id).originalGoal());
            assertTrue(messagesContain(requests.getLast(), "修复断线重连"));
            assertTrue(messagesContain(requests.getLast(), "不得修改数据库"));
            assertTrue(messagesContain(requests.getLast(), "断线后重连测试通过"));
            assertEquals(List.of("下一件事"), f.service.queued(f.id));
            assertEquals(2, calls.get(), "未验收时不能自动开始下一件事");
            assertTrue(f.service.activeRun(f.id).isEmpty());
        } finally {
            toolRelease.countDown();
        }
    }

    @Test
    void completedModelOutputDoesNotDrainQueueUntilExplicitAcceptanceIsReviewed() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        ModelClient model = (messages, tools) -> {
            calls.incrementAndGet();
            entered.countDown();
            await(release);
            return done();
        };
        try (Fixture f = new Fixture(model, null)) {
            f.start(new TaskControlService.Requirements(List.of(),
                List.of(new TaskControlService.Acceptance("通过重连测试", false, ""))));
            await(entered);
            assertTrue(f.service.followup(f.id, "另一个独立任务"));
            release.countDown();
            f.finished("AWAITING_REVIEW");
            assertEquals("AWAITING_REVIEW", f.tasks.load(f.id).status());
            assertEquals(List.of("另一个独立任务"), f.service.queued(f.id));
            assertEquals(1, calls.get());
            RunCompleted result = f.sessions.events(f.id).stream().map(e -> e.payload())
                .filter(RunCompleted.class::isInstance).map(RunCompleted.class::cast).findFirst().orElseThrow();
            assertTrue(result.openSteps().contains("待验收：通过重连测试"));
            assertTrue(result.planOpen());
            f.tasks.update(f.id, List.of(), List.of(new TaskControlService.Acceptance("通过重连测试", true, "重连测试通过日志")));
            f.service.requirementsUpdated(f.id);
            f.finished("COMPLETED");
            assertTrue(f.service.queued(f.id).isEmpty());
            assertEquals("另一个独立任务", f.tasks.load(f.id).originalGoal());
            assertEquals(2, calls.get());
        } finally {
            release.countDown();
        }
    }

    @Test
    void regenerateAfterResumePreservesOriginalGoalAndCorrections() throws Exception {
        CopyOnWriteArrayList<List<Message>> requests = new CopyOnWriteArrayList<List<Message>>();
        ModelClient model = (messages, tools) -> {
            requests.add(List.copyOf(messages));
            return done();
        };
        try (Fixture f = new Fixture(model, null)) {
            f.start(new TaskControlService.Requirements(List.of("不得修改数据库"), List.of()));
            f.finished("COMPLETED");
            TaskControlService.TaskContract original = f.tasks.correct(f.id, "优先检查服务端重启后的重连");
            String resumed = f.service.claimRun(f.id).orElseThrow();
            f.sessions.publish(f.id, resumed, new RunStarted("（继续上一次未完成的任务）"));
            f.service.resume(f.id, resumed);
            f.finished("COMPLETED");
            String regenerated = f.service.claimRun(f.id).orElseThrow();
            f.service.regenerate(f.id, regenerated, "（继续上一次未完成的任务）");
            f.finished("COMPLETED");
            TaskControlService.TaskContract task = f.tasks.load(f.id);
            assertEquals(original.taskId(), task.taskId());
            assertEquals("修复断线重连", task.originalGoal());
            assertEquals(original.corrections(), task.corrections());
            assertEquals(List.of("修复断线重连"), userInputs(requests.getLast()));
            assertTrue(messagesContain(requests.getLast(), "优先检查服务端重启后的重连"));
        }
    }

    @Test
    void confirmedAcceptanceWakesQueuedTaskWithNewGoal() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        ModelClient model = (messages, tools) -> {
            if (calls.getAndIncrement() == 0) {
                entered.countDown();
                await(release);
            }
            return done();
        };
        try (Fixture f = new Fixture(model, null)) {
            f.start(new TaskControlService.Requirements(List.of(),
                List.of(new TaskControlService.Acceptance("重连测试通过", false, ""))));
            await(entered);
            assertTrue(f.service.followup(f.id, "验收后继续整理文档"));
            release.countDown();
            f.finished("AWAITING_REVIEW");
            assertEquals(1, calls.get());
            f.tasks.update(f.id, List.of(),
                List.of(new TaskControlService.Acceptance("重连测试通过", true, "ReconnectTest 全部通过")));
            f.service.requirementsUpdated(f.id);
            f.finished("COMPLETED");
            assertEquals(2, calls.get());
            assertEquals("验收后继续整理文档", f.tasks.load(f.id).originalGoal());
            assertTrue(f.service.queued(f.id).isEmpty());
        } finally {
            release.countDown();
        }
    }

    @Test
    void goalReviewKeepsQueueUntilVerifiedAndManuallyAccepted() throws Exception {
        Files.writeString(workspace.resolve("a.txt"), "真实复现证据");
        CountDownLatch secondExecution = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<TaskControlService> tasksRef = new AtomicReference<TaskControlService>();
        AtomicReference<String> idRef = new AtomicReference<String>();
        AtomicInteger executions = new AtomicInteger();
        AtomicInteger reviews = new AtomicInteger();
        ModelClient model = (messages, tools) -> {
            if (tools.size() == 1 && tools.getFirst().name().equals("submit_decision")) {
                if (reviews.getAndIncrement() == 0) {
                    return GoalExecutionPolicyTest.decision(Map.of("decision", "CONTINUE", "gap", "还缺集成核对",
                        "next_action", "完成集成核对", "expected_observation", "得到集成证据", "coverage",
                        List.of(Map.of("criterion", 0, "satisfied", false, "evidence", List.of()))));
                }
                List<TaskControlService.Evidence> evidence = tasksRef.get().load(idRef.get()).execution().evidence();
                String readEvidence =
                    evidence.stream().filter(e -> e.tool().equals("read_file")).findFirst().orElseThrow().id();
                return GoalExecutionPolicyTest.decision(
                    Map.of("decision", "COMPLETE", "gap", "", "next_action", "", "expected_observation", "", "coverage",
                        List.of(Map.of("criterion", 0, "satisfied", true, "evidence", List.of(readEvidence)))));
            }
            int index = executions.getAndIncrement();
            if (index == 0) {
                return new ModelResponse("", List.of(new ToolCall("goal", "promote_goal",
                    Map.of("reason", "需要跨轮核验", "completion_conditions", List.of("集成行为已核对")))));
            }
            if (index == 1) {
                return new ModelResponse("", List.of(new ToolCall("read", "read_file", Map.of("path", "a.txt"))));
            }
            if (index == 3) {
                secondExecution.countDown();
                await(release);
            }
            return done();
        };
        try (Fixture f = new Fixture(model, null, true)) {
            tasksRef.set(f.tasks);
            idRef.set(f.id);
            f.start(new TaskControlService.Requirements(List.of(),
                List.of(new TaskControlService.Acceptance("人工核对", false, ""))));
            await(secondExecution);
            assertTrue(f.service.followup(f.id, "下一件事"));
            assertFalse(f.sessions.events(f.id).stream().anyMatch(e -> e.payload() instanceof RunCompleted));
            assertFalse(f.sessions.events(f.id).stream().anyMatch(e -> e.payload() instanceof AssistantBlockEvent b
                && b.kind() == AssistantBlockKind.TEXT && b.phase() == AssistantBlockPhase.FINAL));
            release.countDown();
            f.finished("AWAITING_REVIEW");
            assertEquals(1, f.sessions.events(f.id).stream().filter(e -> e.payload() instanceof RunCompleted).count());
            assertEquals(List.of("下一件事"), f.service.queued(f.id));
            assertFalse(f.tasks.load(f.id).acceptance().getFirst().checked());
        } finally {
            release.countDown();
        }
    }

    @Test
    void pauseDuringFirstExecutionRequestNeverCompletesTask() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        ModelClient model = (messages, tools) -> {
            calls.incrementAndGet();
            entered.countDown();
            await(release);
            return done();
        };
        try (Fixture f = new Fixture(model, null, true)) {
            f.start(null);
            await(entered);
            assertTrue(f.service.pause(f.firstRun));
            release.countDown();
            f.finished("PAUSED");
            assertEquals(1, calls.get());
            assertEquals("PAUSED", f.tasks.load(f.id).status());
            assertFalse(f.sessions.events(f.id).stream().anyMatch(e -> e.payload() instanceof RunCompleted));
        } finally {
            release.countDown();
        }
    }

    @Test
    void ordinaryExecutionKeepsOpenPlanAndDoesNotClaimVerification() throws Exception {
        ModelClient model = (messages, tools) -> done();
        try (Fixture f = new Fixture(model, null, true)) {
            f.plans.save(f.id, List.of(new PlanItem("已经被目标核验覆盖的旧计划", PlanItem.PENDING)));

            f.start(null);
            f.finished("AWAITING_REVIEW");

            assertEquals("AWAITING_REVIEW", f.tasks.load(f.id).status());
            assertFalse(f.plans.load(f.id).isEmpty(), "普通收尾不能假装核验已覆盖未完成计划");
            assertEquals("UNVERIFIED", f.tasks.load(f.id).execution().phase());
            RunCompleted completed = f.sessions.events(f.id).stream().map(EventEnvelope::payload)
                .filter(RunCompleted.class::isInstance).map(RunCompleted.class::cast).findFirst().orElseThrow();
            assertFalse(completed.openSteps().isEmpty(), "未完成步骤仍应如实显示");
        }
    }

    @Test
    void onlyIndependentlyVerifiedGoalClearsStaleInternalPlan() throws Exception {
        Files.writeString(workspace.resolve("known.txt"), "实际资料");
        AtomicInteger mainCalls = new AtomicInteger();
        AtomicReference<TaskControlService> tasks = new AtomicReference<>();
        AtomicReference<String> session = new AtomicReference<>();
        ModelClient model = (messages, tools) -> {
            if (tools.size() == 1 && "submit_decision".equals(tools.getFirst().name())) {
                String evidence = tasks.get().load(session.get()).execution().evidence().stream()
                    .filter(e -> "read_file".equals(e.tool()) && "SUCCESS".equals(e.status())).findFirst().orElseThrow()
                    .id();
                return new ModelResponse("",
                    List.of(new ToolCall("review", "submit_decision",
                        Map.of("decision", "COMPLETE", "gap", "", "next_action", "", "expected_observation", "",
                            "coverage",
                            List.of(Map.of("criterion", 0, "satisfied", true, "evidence", List.of(evidence)))))));
            }
            return switch (mainCalls.getAndIncrement()) {
                case 0 -> new ModelResponse("", List.of(new ToolCall("goal", "promote_goal",
                    Map.of("reason", "核对真实资料", "completion_conditions", List.of("读取实际资料")))));
                case 1 ->
                    new ModelResponse("", List.of(new ToolCall("read", "read_file", Map.of("path", "known.txt"))));
                default -> done();
            };
        };
        try (Fixture f = new Fixture(model, null, true)) {
            tasks.set(f.tasks);
            session.set(f.id);
            f.plans.save(f.id, List.of(new PlanItem("读取资料", PlanItem.PENDING)));
            f.start(null);
            f.finished("COMPLETED");
            assertEquals("VERIFIED", f.tasks.load(f.id).execution().phase());
            assertTrue(f.plans.load(f.id).isEmpty());
            assertTrue(
                f.sessions.events(f.id).stream().map(EventEnvelope::payload).filter(RunCompleted.class::isInstance)
                    .map(RunCompleted.class::cast).allMatch(e -> e.openSteps().isEmpty()));
            assertEquals("VERIFIED", f.tasks.result(f.firstRun).execution().phase());
        }
    }

    @Test
    void directReadOnlyRunCompletesWithEmptyGapOnTaskExecution() throws Exception {
        Files.writeString(workspace.resolve("known.txt"), "项目概况");
        AtomicInteger calls = new AtomicInteger();
        ModelClient model = (messages, tools) -> switch (calls.getAndIncrement()) {
            case 0 -> new ModelResponse("", List.of(new ToolCall("r1", "read_file", Map.of("path", "known.txt"))));
            default -> done();
        };
        try (Fixture f = new Fixture(model, null, true)) {
            f.start(null);
            f.finished("COMPLETED");
            TaskControlService.TaskContract task = f.tasks.load(f.id);
            assertNotNull(task);
            assertEquals("COMPLETED", task.status());
            assertNotNull(task.execution());
            assertEquals("DIRECT", task.execution().mode());
            assertEquals("UNVERIFIED", task.execution().phase());
            assertTrue(task.execution().changedPaths().isEmpty());
            assertEquals("", task.execution().gap(), "纯只读 DIRECT 完成后不得残留缺验证 gap");
        }
    }

    @Test
    void autoModeGoalClearsStalePlanOnVerificationAndBlocksUnverifiedCodeEvenWhenDefaultGateOff() throws Exception {
        // 场景 1：PermissionMode.AUTO + completionChecks=false 下，Goal 经独立核验 VERIFIED 后应清理陈旧未勾计划并 COMPLETED（不得被 RunFinisher 反杀）
        Files.writeString(workspace.resolve("known.txt"), "实际资料");
        AtomicInteger mainCalls = new AtomicInteger();
        AtomicReference<TaskControlService> tasks = new AtomicReference<>();
        AtomicReference<String> session = new AtomicReference<>();
        ModelClient verifiedGoalModel = (messages, tools) -> {
            if (tools.size() == 1 && "submit_decision".equals(tools.getFirst().name())) {
                String evidence = tasks.get().load(session.get()).execution().evidence().stream()
                    .filter(e -> "read_file".equals(e.tool()) && "SUCCESS".equals(e.status())).findFirst().orElseThrow()
                    .id();
                return new ModelResponse("",
                    List.of(new ToolCall("review", "submit_decision",
                        Map.of("decision", "COMPLETE", "gap", "", "next_action", "", "expected_observation", "",
                            "coverage",
                            List.of(Map.of("criterion", 0, "satisfied", true, "evidence", List.of(evidence)))))));
            }
            return switch (mainCalls.getAndIncrement()) {
                case 0 -> new ModelResponse("", List.of(new ToolCall("goal", "promote_goal",
                    Map.of("reason", "AUTO 模式核验目标", "completion_conditions", List.of("核对资料")))));
                case 1 ->
                    new ModelResponse("", List.of(new ToolCall("read", "read_file", Map.of("path", "known.txt"))));
                default -> done();
            };
        };
        try (Fixture f = new Fixture(verifiedGoalModel, null, true, PermissionMode.AUTO)) {
            tasks.set(f.tasks);
            session.set(f.id);
            f.plans.save(f.id, List.of(new PlanItem("陈旧未勾步骤", PlanItem.PENDING)));
            f.start(null);
            f.finished("COMPLETED");
            assertEquals("VERIFIED", f.tasks.load(f.id).execution().phase());
            assertTrue(f.plans.load(f.id).isEmpty(), "AUTO 模式下 VERIFIED Goal 同样应清空陈旧计划");
        }

        // 场景 2：PermissionMode.AUTO + completionChecks=false 下，Goal 改了代码却不跑测试仍须被严格门禁拦截
        Tool editTool = new Tool() {
            @Override
            public String name() {
                return "edit_file";
            }

            @Override
            public String description() {
                return "edit";
            }

            @Override
            public Map<String, Object> parameters() {
                return Map.of("type", "object");
            }

            @Override
            public boolean readOnly() {
                return false;
            }

            @Override
            public String execute(Map<String, Object> args) {
                return "ok";
            }

            @Override
            public ToolResult executeResult(Map<String, Object> args) {
                return new ToolResult("ok", List.of("src/Goal.java"), List.of());
            }
        };
        AtomicInteger codeGoalCalls = new AtomicInteger();
        ModelClient unverifiedCodeGoalModel = (messages, tools) -> switch (codeGoalCalls.getAndIncrement()) {
            case 0 -> new ModelResponse("", List.of(new ToolCall("goal", "promote_goal",
                Map.of("reason", "长任务重构", "completion_conditions", List.of("重构并通过测试")))));
            case 1 ->
                new ModelResponse("", List.of(new ToolCall("edit", "edit_file", Map.of("path", "src/Goal.java"))));
            default -> done();
        };
        try (Fixture f = new Fixture(unverifiedCodeGoalModel, editTool, true, PermissionMode.AUTO)) {
            f.start(null);
            f.finished("TASK_INCOMPLETE");
            assertEquals("AWAITING_REVIEW", f.tasks.load(f.id).status());
        }
    }

    @Test
    void verifierProtocolFailureKeepsDedicatedTaskStatus() throws Exception {
        AtomicInteger mainCalls = new AtomicInteger();
        ModelClient model = (messages, tools) -> {
            if (tools.size() == 1 && "submit_decision".equals(tools.getFirst().name())) {
                return new ModelResponse("无效核验结果", List.of());
            }
            if (mainCalls.getAndIncrement() == 0) {
                return new ModelResponse("", List.of(new ToolCall("goal", "promote_goal",
                    Map.of("reason", "需要跨轮独立核验", "completion_conditions", List.of("结果经过独立核验")))));
            }
            return done();
        };
        try (Fixture f = new Fixture(model, null, true)) {
            f.start(null);
            f.finished("VERIFICATION_FAILED");

            assertEquals("VERIFICATION_FAILED", f.tasks.load(f.id).status());
            assertTrue(f.sessions.events(f.id).stream().map(EventEnvelope::payload).anyMatch(
                event -> event instanceof RunEnded ended && ended.outcome() == RunOutcome.VERIFICATION_FAILED));
        }
    }

    @Test
    void unattendedUsesTaskPermissionAndAutomaticallyAcceptsOnlyVerifiedEvidence() throws Exception {
        unattendedAction(false);
    }

    @Test
    void unattendedCannotBypassExplicitActionConfirmation() throws Exception {
        unattendedAction(true);
    }

    @Test
    void unattendedFullAccessStillEnforcesWorkspaceDenyRules() throws Exception {
        AtomicInteger effects = new AtomicInteger();
        Tool action = new Tool() {
            public String name() {
                return "local_action";
            }

            public String description() {
                return "测试无人值守 deny 规则";
            }

            public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }

            public boolean readOnly() {
                return false;
            }

            public String execute(Map<String, Object> args) {
                effects.incrementAndGet();
                return "不应该被执行";
            }
        };
        AtomicInteger requests = new AtomicInteger();
        ModelClient model = (messages, tools) -> {
            if (requests.incrementAndGet() == 1) {
                return new ModelResponse("", List.of(new ToolCall("denied_call", "local_action", Map.of())));
            }
            return done();
        };
        try (Fixture f = new Fixture(model, action)) {
            Path settingsFile = workspace.resolve(".pilot/settings.json");
            Files.createDirectories(settingsFile.getParent());
            Files.writeString(settingsFile, "{\"permissions\":{\"deny\":[\"local_action\"]}}");
            f.start(new TaskControlService.Requirements(List.of(),
                List.of(new TaskControlService.Acceptance("操作成功", false, "")),
                new TaskControlService.Automation("scheduled_deny", true, false)));
            String status = f.finished.poll(8, TimeUnit.SECONDS);
            assertNotNull(status);
            assertNotEquals("COMPLETED", status);
            assertEquals(0, effects.get(), "无人值守 fullAccess 绝不能绕过工作区显式 deny 规则");
            assertFalse(f.tasks.load(f.id).acceptance().getFirst().checked());
            assertTrue(
                f.conversations.load(f.id).stream()
                    .anyMatch(msg -> "tool".equals(msg.role()) && msg.content().contains("命中 deny 规则")),
                "被 workspace deny 拦截的工具结果应明确记录拒绝原因");
        }
    }

    private void unattendedAction(boolean requiresConfirmation) throws Exception {
        AtomicReference<TaskControlService> taskRef = new AtomicReference<>();
        AtomicReference<String> sessionRef = new AtomicReference<>();
        AtomicInteger effects = new AtomicInteger();
        Tool action = new Tool() {
            public String name() {
                return "local_action";
            }

            public String description() {
                return "测试无人值守权限";
            }

            public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }

            public boolean readOnly() {
                return false;
            }

            public boolean confirm(Map<String, Object> args) {
                return requiresConfirmation;
            }

            // 外部系统副作用：按当前政策，即使无人值守完全权限也必须保留审批
            public boolean approvalRequiredEvenInAuto(Map<String, Object> args) {
                return requiresConfirmation;
            }

            public String execute(Map<String, Object> args) {
                effects.incrementAndGet();
                return "操作成功，结果已验证";
            }
        };
        AtomicInteger requests = new AtomicInteger();
        ModelClient model = (messages, tools) -> {
            if (tools.stream().anyMatch(t -> "submit_decision".equals(t.name()))) {
                var state = taskRef.get().load(sessionRef.get()).execution();
                String evidence = state.evidence().stream().filter(e -> "local_action".equals(e.tool())).findFirst()
                    .orElseThrow().id();
                var coverage = IntStream.range(0, state.criteria().size())
                    .mapToObj(i -> Map.of("criterion", i, "satisfied", true, "evidence", List.of(evidence))).toList();
                return new ModelResponse("", List.of(new ToolCall("review", "submit_decision", Map.of("decision",
                    "COMPLETE", "gap", "", "next_action", "", "expected_observation", "", "coverage", coverage))));
            }
            if (requests.incrementAndGet() == 1) {
                return new ModelResponse("", List.of(new ToolCall("action", "local_action", Map.of())));
            }
            return done();
        };
        try (Fixture f = new Fixture(model, action)) {
            taskRef.set(f.tasks);
            sessionRef.set(f.id);
            f.start(new TaskControlService.Requirements(List.of(),
                List.of(new TaskControlService.Acceptance("操作成功", false, "")),
                new TaskControlService.Automation("scheduled", true, false)));
            if (requiresConfirmation) {
                f.finished("NO_PROGRESS");
                assertEquals(0, effects.get());
                assertFalse(f.tasks.load(f.id).acceptance().getFirst().checked());
                return;
            }
            f.finished("COMPLETED");
            assertEquals(1, effects.get());
            assertEquals("COMPLETED", f.tasks.load(f.id).status());
            assertTrue(f.tasks.load(f.id).acceptance().getFirst().checked());
            assertTrue(f.tasks.load(f.id).acceptance().getFirst().evidence().contains("证据"));
        }
    }

    @Test
    void unattendedReviewCannotSkipTheResearchPolicy() throws Exception {
        CountDownLatch inspected = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean hasPolicy = new AtomicBoolean();
        ModelClient model = (messages, tools) -> {
            hasPolicy.set(tools.stream().anyMatch(t -> "record_research".equals(t.name())));
            inspected.countDown();
            await(release);
            return done();
        };
        try (Fixture f = new Fixture(model, null)) {
            String run = f.service.claimRun(f.id).orElseThrow();
            f.sessions.publish(f.id, run, new RunStarted("/review 检查调度"));
            f.service.start(f.id, run, "/review 检查调度", List.of(), new TaskControlService.Requirements(List.of(),
                List.of(), new TaskControlService.Automation("scheduled", true, true)));
            await(inspected);
            assertTrue(hasPolicy.get());
            assertEquals("GOAL", f.tasks.load(f.id).execution().mode());
            f.service.cancel(run);
            release.countDown();
            f.finished("CANCELLED");
            assertEquals("PAUSED", f.tasks.load(f.id).status());
        } finally {
            release.countDown();
        }
    }

    @Test
    void shutdownLeavesUnattendedTaskInterruptedForRecovery() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ModelClient model = (messages, tools) -> {
            entered.countDown();
            await(release);
            return done();
        };
        try (Fixture f = new Fixture(model, null)) {
            f.start(new TaskControlService.Requirements(List.of(), List.of(),
                new TaskControlService.Automation("scheduled", true, true)));
            await(entered);
            f.service.shutdown();
            release.countDown();
            assertNotNull(f.finished.poll(8, TimeUnit.SECONDS));
            assertEquals("INTERRUPTED", f.tasks.load(f.id).status());
        } finally {
            release.countDown();
        }
    }

    @Test
    void cancellingQueuedWorkerStillReleasesItsSessionSlot() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        ModelClient model = (messages, tools) -> {
            calls.incrementAndGet();
            entered.countDown();
            await(release);
            return done();
        };
        try (Fixture f = new Fixture(model, null)) {
            f.start(null);
            await(entered);
            // 用只读 plan 模式排队等待唯一工作线程，避免受同一目录写互斥拦截
            String second = f.sessions.createSession("等待线程", workspace.toString()).id();
            String queuedRun = f.service.claimRun(second, "plan").orElseThrow();
            f.sessions.publish(second, queuedRun, new RunStarted("等待执行"));
            f.service.start(second, queuedRun, "等待执行",
                new RunStarter.StartOptions(List.of(), List.of(), null, null, "plan"));
            assertTrue(f.service.cancel(queuedRun));
            release.countDown();
            f.finished("COMPLETED", "CANCELLED");
            assertTrue(f.service.activeRun(second).isEmpty());
            assertEquals(1, calls.get());
        } finally {
            release.countDown();
        }
    }

    @Test
    void goalRunWiresCachedInputTokensAndVerifierObservationEndToEnd() throws Exception {
        Files.writeString(workspace.resolve("README.md"), "# Goal Wiring Test\n");
        AtomicInteger mainStep = new AtomicInteger();
        AtomicReference<String> reviewPrompt = new AtomicReference<>();
        AtomicReference<TaskControlService> tasksRef = new AtomicReference<>();
        AtomicReference<String> sessionRef = new AtomicReference<>();
        ModelClient model = (messages, tools) -> {
            if (tools.stream().anyMatch(def -> "submit_decision".equals(def.name()))) {
                reviewPrompt.set(messages.getLast().content());
                TaskControlService.Execution exec = tasksRef.get().load(sessionRef.get()).execution();
                String verifierId = exec.evidence().stream()
                    .filter(e -> ToolNames.SPAWN_AGENT.equals(e.tool()) && "verifier:fresh".equals(e.target()))
                    .map(TaskControlService.Evidence::id).findFirst().orElseThrow();
                return new ModelResponse("", List.of(new ToolCall("rev-1", "submit_decision",
                    Map.of("decision", "COMPLETE", "gap", "", "next_action", "", "expected_observation", "", "coverage",
                        List.of(Map.of("criterion", 0, "satisfied", true, "evidence", List.of(verifierId)))))),
                    new ModelUsage(1_000, 100, 0, 800, 0, true, true, false));
            }
            if (!messages.isEmpty() && messages.getFirst().content().contains("只读验证子代理")) {
                return new ModelResponse("VERIFIER_E2E_OK: 已复核 README.md 与当前版本状态。", List.of(),
                    new ModelUsage(4_000, 200, 0, 3_000, 0, true, true, false));
            }
            if (mainStep.getAndIncrement() == 0) {
                assertTrue(tools.stream().anyMatch(def -> ToolNames.SPAWN_AGENT.equals(def.name())),
                    "/goal 首轮工具列表必须直出 spawn_agent");
                return new ModelResponse("",
                    List.of(new ToolCall("call-verifier", ToolNames.SPAWN_AGENT,
                        Map.of("agent", "verifier", "mode", "read", "fork_turns", "none", "task", "核验 README.md 状态"))),
                    new ModelUsage(10_000, 300, 0, 9_000, 0, true, true, false));
            }
            return new ModelResponse("已完成 /goal 核验交付。", List.of(),
                new ModelUsage(12_000, 400, 0, 10_000, 0, true, true, false));
        };
        try (Fixture f = new Fixture(model, null, true, PermissionMode.AUTO, 0)) {
            tasksRef.set(f.tasks);
            sessionRef.set(f.id);
            String runId = f.service.claimRun(f.id).orElseThrow();
            String goalInput = "/goal 核验 README.md 状态并交付结论";
            f.sessions.publish(f.id, runId, new RunStarted(goalInput));
            f.service.start(f.id, runId, goalInput);
            f.finished("COMPLETED");

            TaskControlService.Execution exec = f.tasks.load(f.id).execution();
            assertNotNull(exec);
            assertEquals("GOAL", exec.mode());
            assertEquals("VERIFIED", exec.phase());
            assertEquals(27_000L, exec.usage().inputTokens(), "主循环 + 子代理 + 核验器输入 token 均应记账");
            assertEquals(22_800L, exec.usage().cache().cachedInputTokens(), "cachedInputTokens 必须透传落账以驱动有效输入预算");
            assertTrue(
                exec.evidence().stream()
                    .anyMatch(e -> ToolNames.SPAWN_AGENT.equals(e.tool()) && "verifier:fresh".equals(e.target())),
                "spawn_agent(agent=verifier) 必须经 AgentLoop -> GoalExecutionPolicy 记为 verifier:fresh 证据");
            assertNotNull(reviewPrompt.get());
            assertTrue(reviewPrompt.get().contains("VERIFIER_E2E_OK"), reviewPrompt.get());
            assertTrue(reviewPrompt.get().contains("当前版本独立只读 verifier 审计证据 id"), reviewPrompt.get());
        }
    }

    private class Fixture implements AutoCloseable {
        final SessionService sessions = new SessionService();
        final InMemoryPlanRepository plans = new InMemoryPlanRepository();
        final InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        final BlockingQueue<String> finished = new LinkedBlockingQueue<>();
        final String id = sessions.createSession("任务控制测试", workspace.toString()).id();
        final TaskControlService tasks;
        final AgentRunService service;
        final com.pilot.core.tool.command.CommandTaskManager commandTasks;
        String firstRun;

        Fixture(ModelClient model, Tool additional) {
            this(model, additional, false);
        }

        Fixture(ModelClient model, Tool additional, boolean goals) {
            this(model, additional, goals, PermissionMode.READ_ONLY);
        }

        Fixture(ModelClient model, Tool additional, boolean goals, PermissionMode mode) {
            this(model, additional, goals, mode, 40);
        }

        Fixture(ModelClient model, Tool additional, boolean goals, PermissionMode mode, int maxSteps) {
            AgentProperties properties =
                new AgentProperties(workspace.toString(), mode, maxSteps, 3, 5, 300, 1, 60_000, false, goals);
            JsonMapper mapper = JsonMapper.builder().build();
            PilotDataDir data = new PilotDataDir(dataRoot.toString());
            commandTasks = new com.pilot.core.tool.command.CommandTaskManager(data.file("commands"), mapper);
            tasks = new TaskControlService(mapper, data);
            WorkspaceToolFactory factory = mock(WorkspaceToolFactory.class, withSettings().mockMaker(SUBCLASS));
            when(factory.resolve(anyString())).thenReturn(workspace);
            when(factory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenAnswer(invocation -> {
                ToolRegistry tools = new ToolRegistry();
                tools.register(new ReadFileTool(new PathValidator(workspace)));
                if (additional != null) {
                    tools.register(additional);
                }
                return tools;
            });
            when(factory.scopedLocalRegistryFor(anyString(), any(), anyList(),
                org.mockito.ArgumentMatchers.anyBoolean())).thenAnswer(invocation -> {
                    ToolRegistry tools = new ToolRegistry();
                    tools.register(new ReadFileTool(new PathValidator(workspace)));
                    return tools;
                });
            RunMetrics metrics = new RunMetrics() {
                public void recordRun(String status, long durationMs) {
                    super.recordRun(status, durationMs);
                    finished.add(status);
                }
            };
            RunSnapshotService snapshots = new RunSnapshotService(mapper, data);
            AgentRunPreparation preparation =
                new AgentRunPreparation(sessions, factory, properties, tasks, commandTasks, snapshots, plans, mapper,
                    new SkillService(new com.pilot.server.config.SkillProperties(true, null), properties, data));
            preparation.setAgentProfiles(new AgentProfileService(properties, data));
            service = new AgentRunService(sessions, model, factory, new PolicyPermissionGate(mode),
                ApprovalBroker.denyAll(), properties,
                new ModelSettings(new ModelProperties("", "http://localhost", "test", List.of()),
                    new InMemorySettingsStore()),
                snapshots, new RunRegistry(), RunRepository.noop(), conversations, plans, mapper, data,
                new QueuedMessageRepository(), metrics, tasks, commandTasks, preparation, new DeferredToolRegistry(),
                null, null, null);
        }

        void start(TaskControlService.Requirements requirements) {
            firstRun = service.claimRun(id).orElseThrow();
            sessions.publish(id, firstRun, new RunStarted("修复断线重连"));
            service.start(id, firstRun, "修复断线重连", List.of(), requirements);
        }

        void finished(String... statuses) throws InterruptedException {
            for (String status : statuses) {
                assertEquals(status, finished.poll(8, TimeUnit.SECONDS));
            }
        }

        public void close() {
            service.shutdown();
            commandTasks.close();
        }
    }

    private static List<String> userInputs(List<Message> messages) {
        return messages.stream().filter(message -> "user".equals(message.role())).map(Message::content)
            .filter(content -> !content.startsWith("## 仓库现状"))
            .filter(content -> !content.contains("[Runtime task context]")).toList();
    }

    /** 持久任务上下文可能在任意一条消息里，不依赖「第一条就是全部约束」。 */
    private static boolean messagesContain(List<Message> messages, String needle) {
        return messages.stream().map(Message::content).anyMatch(content -> content.contains(needle));
    }

    private static ModelResponse done() {
        return new ModelResponse("检查完成", List.of());
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(8, TimeUnit.SECONDS), "expected run boundary was not reached");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
