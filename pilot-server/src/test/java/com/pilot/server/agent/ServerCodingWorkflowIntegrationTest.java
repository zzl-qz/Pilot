package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.MockMakers.SUBCLASS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.RunStarted;
import com.pilot.core.flow.WorkflowRecordStore;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.RunRepository;
import com.pilot.core.session.repository.memory.InMemoryConversationRepository;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.agent.UpdatePlanTool;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.file.CreateFileTool;
import com.pilot.core.tool.file.EditFileTool;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.SkillProperties;
import com.pilot.server.config.WorkflowSettings;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.observability.RunMetrics;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.TaskControlStatus;
import com.pilot.server.skill.SkillService;
import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.store.JdbcPlanRepository;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.QueuedMessageRepository;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.validation.VerificationPolicyService;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.json.JsonMapper;

/**
 * 服务端全链路验收测试：覆盖三类验收场景（纯问答零改动、编码全流程含审批与真实命令自动测试修复、
 * 边界模糊待澄清）以及「批准计划执行不清空原计划/原目标」缺陷回归。
 */
class ServerCodingWorkflowIntegrationTest {
    @TempDir
    Path tempDir;

    private Path nodeWorkspace() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("real-node"));
        Files.writeString(workspace.resolve("package.json"), """
            {"name":"pilot-verify-demo","scripts":{"test":"node calc.test.js"}}
            """, StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("calc.js"), "exports.sum = (a, b) => a - b;\n", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("calc.test.js"), """
            const assert = require('node:assert');
            const { sum } = require('./calc');
            assert.strictEqual(sum(2, 3), 5);
            console.log('REAL_NODE_TEST_PASSED_OK');
            """, StandardCharsets.UTF_8);
        return workspace;
    }

    @Test
    void simpleNamedEditNeedsNoPlanAndStillRunsProjectTests() throws Exception {
        Path workspace = nodeWorkspace();
        AtomicInteger turns = new AtomicInteger();
        ModelClient model = (List<Message> msgs, List<ToolDefinition> defs) -> switch (turns.incrementAndGet()) {
            case 1 -> new ModelResponse("定位加法错误",
                List.of(
                    new ToolCall("c1", ToolNames.CLASSIFY_REQUEST,
                        Map.of("category", "SIMPLE_EDIT", "reason", "修复单处运算符", "needsCodeChanges", true)),
                    new ToolCall("r1", ToolNames.READ_FILE, Map.of("path", "calc.js"))));
            case 2 -> new ModelResponse("修正一处运算符", List.of(new ToolCall("e1", ToolNames.EDIT_FILE,
                Map.of("path", "calc.js", "old_string", "a - b", "new_string", "a + b"))));
            default -> new ModelResponse("已将减号改为加号。", List.of());
        };

        try (Harness h = new Harness(workspace, model)) {
            AtomicInteger approvals = new AtomicInteger();
            h.sessions.subscribe(h.sessionId, 0L, env -> {
                if (env.payload() instanceof ApprovalRequired req) {
                    approvals.incrementAndGet();
                    h.approvals.resolve(req.callId(), false);
                }
            });
            String status = h.runAndWait("只把 calc.js 的 a - b 改成 a + b", false);
            assertTrue(Files.readString(workspace.resolve("calc.js")).contains("a + b"));
            assertEquals(TaskControlStatus.COMPLETED.name(), status);
            assertEquals(3, turns.get());
            assertEquals(0, approvals.get());
            assertTrue(h.plans.load(h.sessionId).isEmpty());
            assertFalse(Files.exists(WorkflowRecordStore.planPath(workspace, h.sessionId)));
            String verified = Files.readString(WorkflowRecordStore.verificationPath(workspace, h.sessionId));
            assertTrue(verified.contains("REAL_NODE_TEST_PASSED_OK"), verified);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"calc.js", "docs/example.md"})
    void missingRequiredCheckIsVisibleBeforeDeliveryAndPolicyCannotExecuteShellText(String path) throws Exception {
        Path workspace = nodeWorkspace();
        if (path.startsWith("docs/")) {
            Files.writeString(Files.createDirectory(workspace.resolve("docs")).resolve("example.md"), "a - b");
        }
        Files.writeString(workspace.resolve("pilot.policy.yaml"), """
            checks:
              "**/*.js": ["npm test", "node unexpected.js"]
              "docs/**": ["node unexpected.js"]
            """);
        Files.writeString(workspace.resolve("unexpected.js"), "require('fs').writeFileSync('unexpected.txt', 'ran')");
        AtomicInteger turns = new AtomicInteger();
        ModelClient model = (List<Message> msgs, List<ToolDefinition> defs) -> switch (turns.incrementAndGet()) {
            case 1 -> new ModelResponse("定位加法错误",
                List.of(
                    new ToolCall("c1", ToolNames.CLASSIFY_REQUEST,
                        Map.of("category", "SIMPLE_EDIT", "reason", "修复一处运算符", "needsCodeChanges", true)),
                    new ToolCall("r1", ToolNames.READ_FILE, Map.of("path", path))));
            case 2 -> new ModelResponse("修正运算符", List.of(new ToolCall("e1", ToolNames.EDIT_FILE,
                Map.of("path", path, "old_string", "a - b", "new_string", "a + b"))));
            default -> new ModelResponse("已经全部通过。", List.of());
        };
        try (Harness harness = new Harness(workspace, model)) {
            var beans = new DefaultListableBeanFactory();
            beans.registerSingleton("policies", new VerificationPolicyService());
            harness.service.setExtensions(new RunExtensions(beans));
            String status = harness.runAndWait("只把 " + path + " 的 a - b 改成 a + b", false);
            assertEquals(TaskControlStatus.VERIFICATION_FAILED.name(), status);
            String report = Files.readString(WorkflowRecordStore.verificationPath(workspace, harness.sessionId));
            assertTrue(report.contains("pilot.policy.yaml") && report.contains("node unexpected.js"), report);
            assertFalse(report.contains("**PASSED**"), report);
            assertFalse(Files.exists(workspace.resolve("unexpected.txt")));
            assertTrue(turns.get() <= 4);
        }
    }

    @Test
    void scopedScriptEditWithoutTestsChecksSyntaxAndDoesNotCreateAProject() throws Exception {
        Path workspace = Files.createDirectory(tempDir.resolve("single-file"));
        Files.writeString(workspace.resolve("calc.js"), "exports.sum = (a, b) => a - b;\n");
        AtomicInteger turns = new AtomicInteger();
        ModelClient model = (List<Message> msgs, List<ToolDefinition> defs) -> switch (turns.incrementAndGet()) {
            case 1 -> new ModelResponse("定位运算符",
                List.of(
                    new ToolCall("c1", ToolNames.CLASSIFY_REQUEST,
                        Map.of("category", "SIMPLE_EDIT", "reason", "修复一处运算符", "needsCodeChanges", true)),
                    new ToolCall("r1", ToolNames.READ_FILE, Map.of("path", "calc.js"))));
            case 2 -> new ModelResponse("修正运算符", List.of(new ToolCall("e1", ToolNames.EDIT_FILE,
                Map.of("path", "calc.js", "old_string", "a - b", "new_string", "a + b"))));
            default -> new ModelResponse("已修正运算符。", List.of());
        };
        try (Harness harness = new Harness(workspace, model)) {
            String status = harness.runAndWait("只把 calc.js 的 a - b 改成 a + b", false);
            assertEquals(TaskControlStatus.COMPLETED.name(), status);
            assertEquals(3, turns.get());
            assertFalse(Files.exists(workspace.resolve("package.json")));
            assertTrue(Files.readString(workspace.resolve("calc.js")).contains("a + b"));
            String verified = Files.readString(WorkflowRecordStore.verificationPath(workspace, harness.sessionId));
            assertTrue(verified.contains("node --check") && verified.contains("语法"), verified);
            assertFalse(verified.contains("**PASSED**"), "语法检查不等于单元测试");
        }
    }

    @Test
    void realServerEnforcesCodingWorkflowWithBrokerApprovalSqlitePlanAndRealNodeTestExecution() throws Exception {
        Path workspace = nodeWorkspace();

        AtomicInteger turns = new AtomicInteger();
        ModelClient model =
            (List<Message> msgs, List<ToolDefinition> defs) -> codingModelTurn(turns.incrementAndGet(), msgs);

        try (Harness h = new Harness(workspace, model)) {
            // 监听 ApprovalRequired，收到 request_plan_approval 时自动批准
            h.sessions.subscribe(h.sessionId, 0L, env -> {
                if (env.payload() instanceof ApprovalRequired req
                    && ToolNames.REQUEST_PLAN_APPROVAL.equals(req.name())) {
                    assertTrue(String.valueOf(req.args().get("planMarkdown")).contains("修正 sum 函数"));
                    h.approvals.resolve(req.callId(), true);
                }
            });

            String status = h.runAndWait("修复 calc.js 的 sum 函数，先给计划，等我确认后再改", false);
            assertEquals(TaskControlStatus.COMPLETED.name(), status);

            // 验证 SQLite v3 持久化了 plan_items.verification 列
            List<PlanItem> savedPlan = h.plans.load(h.sessionId);
            assertEquals(1, savedPlan.size());
            assertTrue(savedPlan.getFirst().verification().contains("npm test"));

            // 验证工作区 plan.md 与 verification.md 真实落盘且含真实 node 进程输出
            Path planFile = WorkflowRecordStore.planPath(workspace, h.sessionId);
            Path verifyFile = WorkflowRecordStore.verificationPath(workspace, h.sessionId);
            assertTrue(Files.isRegularFile(planFile));
            assertTrue(Files.isRegularFile(verifyFile));
            assertTrue(Files.readString(planFile, StandardCharsets.UTF_8).contains("**APPROVED**"));
            String verifyText = Files.readString(verifyFile, StandardCharsets.UTF_8);
            assertTrue(verifyText.contains("**PASSED**"), verifyText);
            assertTrue(verifyText.contains("REAL_NODE_TEST_PASSED_OK"), verifyText);
            assertTrue(verifyText.contains("exit 1"), "必须记录首次真实失败再自动修复通过的完整轨迹");
        }
    }

    @Test
    void approvingPlanFromPriorPlanModePreservesOriginalGoalAndPersistedPlan() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("plan-keep"));
        AtomicInteger callIndex = new AtomicInteger();
        var planTools = new AtomicReference<List<String>>();
        var executionTools = new AtomicReference<List<String>>();
        ModelClient model = (List<Message> msgs, List<ToolDefinition> defs) -> {
            int idx = callIndex.incrementAndGet();
            if (idx == 1) {
                planTools.set(defs.stream().map(ToolDefinition::name).toList());
                return new ModelResponse("先制定两步计划",
                    List.of(new ToolCall("u1", ToolNames.UPDATE_PLAN,
                        Map.of("explanation", "制定计划", "plan",
                            List.of(Map.of("step", "抽离折扣规则", "status", "pending", "verification", "运行 DiscountTest"),
                                Map.of("step", "补充边界单测", "status", "pending", "verification", "运行 mvn test"))))));
            }
            if (idx == 2) {
                return new ModelResponse("计划已整理完毕，请确认后执行。", List.of());
            }
            if (idx == 3) {
                executionTools.set(defs.stream().map(ToolDefinition::name).toList());
                return new ModelResponse("按已保留计划逐项收口",
                    List.of(new ToolCall("u2", ToolNames.UPDATE_PLAN,
                        Map.of("explanation", "完成计划步骤", "plan",
                            List.of(Map.of("step", "抽离折扣规则", "status", "completed", "verification", "运行 DiscountTest"),
                                Map.of("step", "补充边界单测", "status", "completed", "verification", "运行 mvn test"))))));
            }
            return new ModelResponse("已按原计划执行完成。", List.of());
        };

        try (Harness h = new Harness(workspace, model)) {
            String planStatus = h.runAndWait("重构支付折扣计算模块", true);
            assertEquals(TaskControlStatus.COMPLETED.name(), planStatus);
            assertEquals(2, h.plans.load(h.sessionId).size());

            // 模拟前端 PlanReview 点击「批准并按此执行」切换到 act 模式
            String actStatus = h.runAndWait("方案已确认，请切换到执行模式并按上述方案逐步实施与验证。", false);
            assertEquals(TaskControlStatus.COMPLETED.name(), actStatus);

            List<PlanItem> afterApproval = h.plans.load(h.sessionId);
            assertEquals(2, afterApproval.size(), "批准计划执行时绝不能删除已保存的 plan_items");
            assertEquals("运行 DiscountTest", afterApproval.getFirst().verification());
            assertEquals("重构支付折扣计算模块", h.taskControls.load(h.sessionId).originalGoal(), "批准计划执行时绝不能覆盖原始目标");
            assertFalse(planTools.get().contains(ToolNames.CLASSIFY_REQUEST));
            assertFalse(executionTools.get().contains(ToolNames.CLASSIFY_REQUEST));
            assertFalse(executionTools.get().contains(ToolNames.REQUEST_PLAN_APPROVAL));
        }
    }

    @Test
    void readOnlyPermissionNeverRequestsACodingPlan() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("readonly"));
        var available = new AtomicReference<List<String>>();
        ModelClient model = (List<Message> msgs, List<ToolDefinition> defs) -> {
            available.set(defs.stream().map(ToolDefinition::name).toList());
            return new ModelResponse("当前会话为只读，未修改文件。", List.of());
        };
        try (Harness h = new Harness(workspace, model, PermissionMode.READ_ONLY)) {
            assertEquals(TaskControlStatus.COMPLETED.name(), h.runAndWait("修改 calc.js", false));
            assertFalse(available.get().contains(ToolNames.CLASSIFY_REQUEST));
            assertFalse(available.get().contains(ToolNames.REQUEST_PLAN_APPROVAL));
            assertFalse(Files.exists(workspace.resolve(".pilot")));
        }
    }

    @Test
    void serverRoutesPureQaAndAmbiguousRequestsWithoutAnyFileModification() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("qa-clarify"));
        AtomicInteger qaTurn = new AtomicInteger();
        ModelClient qaModel = (List<Message> msgs, List<ToolDefinition> defs) -> {
            if (qaTurn.incrementAndGet() == 1) {
                return new ModelResponse("分类为纯问答", List.of(new ToolCall("q1", ToolNames.CLASSIFY_REQUEST,
                    Map.of("category", "PURE_QA", "reason", "纯知识概念问答", "needsCodeChanges", false))));
            }
            return new ModelResponse("HTTP 401 表示未认证，HTTP 403 表示已认证但无权限。", List.of());
        };
        try (Harness h = new Harness(workspace, qaModel)) {
            assertEquals(TaskControlStatus.COMPLETED.name(), h.runAndWait("HTTP 401 和 403 有什么区别？", false));
            assertEquals(0L, Files.list(workspace).count(), "纯问答不应在工作区创建任何文件");
        }

        AtomicInteger clarifyTurn = new AtomicInteger();
        ModelClient clarifyModel = (List<Message> msgs, List<ToolDefinition> defs) -> {
            if (clarifyTurn.incrementAndGet() == 1) {
                return new ModelResponse("边界模糊需澄清",
                    List.of(new ToolCall("cl1", ToolNames.CLASSIFY_REQUEST,
                        Map.of("category", "NEEDS_CLARIFICATION", "reason", "未说明目标模块和衡量标准", "needsCodeChanges", false,
                            "clarificationQuestions", List.of("需要排查哪个接口的耗时？", "目标延迟阈值是多少？")))));
            }
            return new ModelResponse("请先确认：1) 需要排查哪个接口？2) 期望延迟阈值是多少？", List.of());
        };
        try (Harness h = new Harness(workspace, clarifyModel)) {
            assertEquals(TaskControlStatus.NEED_INPUT.name(), h.runAndWait("看看系统是不是有点慢", false));
            assertEquals(0L, Files.list(workspace).count(), "模糊澄清请求不应修改工作区");
        }
    }

    @Test
    void smartDirectModeEditsMultipleFilesDirectlyWithoutApprovalAndRunsRealTests() throws Exception {
        Path workspace = nodeWorkspace();
        var available = new AtomicReference<List<String>>();
        AtomicInteger turns = new AtomicInteger();
        ModelClient model = (List<Message> msgs, List<ToolDefinition> defs) -> switch (turns.incrementAndGet()) {
            case 1 -> {
                available.set(defs.stream().map(ToolDefinition::name).toList());
                yield new ModelResponse("先只读定位 calc.js",
                    List.of(new ToolCall("r1", ToolNames.READ_FILE, Map.of("path", "calc.js"))));
            }
            case 2 -> new ModelResponse("直接实施跨文件修改",
                List.of(
                    new ToolCall("e1", ToolNames.EDIT_FILE,
                        Map.of("path", "calc.js", "old_string", "a - b", "new_string", "a + b")),
                    new ToolCall("c1", ToolNames.CREATE_FILE,
                        Map.of("path", "helper.js", "content", "exports.doubleSum = (a, b) => (a + b) * 2;\n"))));
            default -> new ModelResponse("已修复 calc.js 并补充 helper.js。", List.of());
        };

        try (Harness h = new Harness(workspace, model, PermissionMode.AUTO_EDIT, WorkflowSettings.smartDefaults())) {
            AtomicInteger planApprovals = new AtomicInteger();
            AtomicInteger commandApprovals = new AtomicInteger();
            h.sessions.subscribe(h.sessionId, 0L, env -> {
                if (env.payload() instanceof ApprovalRequired req) {
                    if (ToolNames.RUN_COMMAND.equals(req.name())) {
                        commandApprovals.incrementAndGet();
                        h.approvals.resolve(req.callId(), true);
                    } else {
                        planApprovals.incrementAndGet();
                        h.approvals.resolve(req.callId(), false);
                    }
                }
            });
            String status = h.runAndWait("修复 calc.js 的 sum 并在 helper.js 新增 doubleSum", false);
            assertEquals(TaskControlStatus.COMPLETED.name(), status);
            assertTrue(Files.readString(workspace.resolve("calc.js")).contains("a + b"));
            assertTrue(Files.readString(workspace.resolve("helper.js")).contains("doubleSum"));
            assertEquals(0, planApprovals.get(), "默认智能直行模式不应弹窗请求计划审批");
            assertTrue(commandApprovals.get() >= 1, "AUTO_EDIT 下仍应对独立验证命令做命令级确认");
            assertFalse(available.get().contains(ToolNames.CLASSIFY_REQUEST));
            assertFalse(available.get().contains(ToolNames.REQUEST_PLAN_APPROVAL));
            assertFalse(Files.exists(WorkflowRecordStore.planPath(workspace, h.sessionId)));
            assertFalse(Files.exists(WorkflowRecordStore.statePath(workspace, h.sessionId)));
            String verified = Files.readString(WorkflowRecordStore.verificationPath(workspace, h.sessionId));
            assertTrue(verified.contains("REAL_NODE_TEST_PASSED_OK"), verified);
        }
    }

    @Test
    void smartDirectModeStillEnforcesPlanApprovalWhenUserExplicitlyRequestsPlan() throws Exception {
        Path workspace = nodeWorkspace();
        var available = new AtomicReference<List<String>>();
        AtomicInteger turns = new AtomicInteger();
        ModelClient model = (List<Message> msgs, List<ToolDefinition> defs) -> {
            int idx = turns.incrementAndGet();
            if (idx == 1) {
                available.set(defs.stream().map(ToolDefinition::name).toList());
            }
            return codingModelTurn(idx, msgs);
        };

        try (Harness h = new Harness(workspace, model, PermissionMode.AUTO_EDIT, WorkflowSettings.smartDefaults())) {
            AtomicInteger planApprovals = new AtomicInteger();
            h.sessions.subscribe(h.sessionId, 0L, env -> {
                if (env.payload() instanceof ApprovalRequired req) {
                    if (ToolNames.REQUEST_PLAN_APPROVAL.equals(req.name())) {
                        planApprovals.incrementAndGet();
                        h.approvals.resolve(req.callId(), true);
                    } else if (ToolNames.RUN_COMMAND.equals(req.name())) {
                        h.approvals.resolve(req.callId(), true);
                    }
                }
            });
            String status = h.runAndWait("修改 calc.js，先给计划，等我确认后再改", false);
            assertEquals(TaskControlStatus.COMPLETED.name(), status);
            assertTrue(available.get().contains(ToolNames.CLASSIFY_REQUEST));
            assertTrue(available.get().contains(ToolNames.REQUEST_PLAN_APPROVAL));
            assertEquals(1, planApprovals.get());
            assertTrue(Files.readString(workspace.resolve("calc.js")).contains("a + b"));
        }
    }

    @Test
    void smartDirectModeLocksWritesOnExplicitReadOnlyGoal() throws Exception {
        Path workspace = nodeWorkspace();
        var available = new AtomicReference<List<String>>();
        AtomicInteger turns = new AtomicInteger();
        ModelClient model = (List<Message> msgs, List<ToolDefinition> defs) -> {
            if (turns.incrementAndGet() == 1) {
                available.set(defs.stream().map(ToolDefinition::name).toList());
                return new ModelResponse("尝试写入会被只读锁拦截",
                    List.of(new ToolCall("r1", ToolNames.READ_FILE, Map.of("path", "calc.js")), new ToolCall("e1",
                        ToolNames.EDIT_FILE, Map.of("path", "calc.js", "old_string", "a - b", "new_string", "a + b"))));
            }
            return new ModelResponse("已只读分析，calc.js 未被修改。", List.of());
        };

        try (Harness h = new Harness(workspace, model, PermissionMode.AUTO_EDIT, WorkflowSettings.smartDefaults())) {
            String status = h.runAndWait("不要改代码，分析一下 calc.js", false);
            assertEquals(TaskControlStatus.COMPLETED.name(), status);
            assertTrue(Files.readString(workspace.resolve("calc.js")).contains("a - b"));
            assertFalse(available.get().contains(ToolNames.CLASSIFY_REQUEST));
            assertFalse(Files.exists(workspace.resolve(".pilot")));
        }
    }

    private static ModelResponse codingModelTurn(int turn, List<Message> msgs) {
        return switch (turn) {
            case 1 -> new ModelResponse("入口分类", List.of(new ToolCall("c1", ToolNames.CLASSIFY_REQUEST,
                Map.of("category", "SIMPLE_EDIT", "reason", "修复 calc.js 运算符", "needsCodeChanges", true))));
            case 2 ->
                new ModelResponse("读取源码并提交计划审批",
                    List.of(new ToolCall("r1", ToolNames.READ_FILE, Map.of("path", "calc.js")),
                        new ToolCall("p1", ToolNames.REQUEST_PLAN_APPROVAL, Map.of("summary", "修复 calc.js 的 sum 函数",
                            "testStrategy", "运行 npm test", "plan",
                            List.of(Map.of("step", "修正 sum 函数运算符", "verification", "运行 npm test 验证 sum(2,3)===5"))))));
            case 3 -> new ModelResponse("先改一版错误实现以验证真实测试失败与自修闭环", List.of(new ToolCall("e1", ToolNames.EDIT_FILE,
                Map.of("path", "calc.js", "old_string", "a - b", "new_string", "a * b"))));
            case 4 -> new ModelResponse("修完了", List.of());
            case 5 -> new ModelResponse("读取真实 AssertionError 后修正为加法", List.of(new ToolCall("e2", ToolNames.EDIT_FILE,
                Map.of("path", "calc.js", "old_string", "a * b", "new_string", "a + b"))));
            default -> new ModelResponse("已修复 sum 函数并通过真实测试。", List.of());
        };
    }

    private final class Harness implements AutoCloseable {
        final SqliteStore sqlite;
        final SessionService sessions = new SessionService();
        final InMemoryApprovalBroker approvals = new InMemoryApprovalBroker(Duration.ofSeconds(30));
        final JdbcPlanRepository plans;
        final TaskControlService taskControls;
        final AgentRunService service;
        final String sessionId;
        final BlockingQueue<String> finished = new LinkedBlockingQueue<>();

        Harness(Path workspace, ModelClient model) throws Exception {
            this(workspace, model, PermissionMode.AUTO);
        }

        Harness(Path workspace, ModelClient model, PermissionMode permission) throws Exception {
            this(workspace, model, permission, WorkflowSettings.defaults());
        }

        Harness(Path workspace, ModelClient model, PermissionMode permission, WorkflowSettings workflowSettings)
            throws Exception {
            Path dataPath = Files.createTempDirectory(tempDir, "pilot-data-");
            this.sqlite = new SqliteStore(dataPath.resolve("pilot.db"));
            this.plans = new JdbcPlanRepository(sqlite);
            this.sessionId = sessions.createSession("工作流验收", workspace.toString()).id();
            JsonMapper mapper = JsonMapper.builder().build();
            PilotDataDir dataDir = new PilotDataDir(dataPath.toString());
            AgentProperties props =
                new AgentProperties(workspace.toString(), permission, 30, 3, 5, 30, 2, 120_000, true, false);
            CommandTaskManager commandTasks = new CommandTaskManager(dataDir.file("commands"), mapper);
            WorkspaceToolFactory factory = mock(WorkspaceToolFactory.class, withSettings().mockMaker(SUBCLASS));
            when(factory.resolve(any())).thenReturn(workspace);
            when(factory.registryFor(anyString(), anyList(), any(PlanSink.class))).thenAnswer(inv -> {
                PlanSink sink = inv.getArgument(2);
                ToolRegistry reg = new ToolRegistry();
                PathValidator paths = new PathValidator(workspace);
                ReadTracker tracker = new ReadTracker();
                reg.register(new ReadFileTool(paths, tracker));
                reg.register(new CreateFileTool(paths, SnapshotSink.none(), tracker));
                reg.register(new EditFileTool(paths, SnapshotSink.none(), tracker));
                reg.register(new UpdatePlanTool(sink, () -> plans.load(sessionId)));
                return reg;
            });
            when(factory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
            RunMetrics metrics = new RunMetrics() {
                @Override
                public void recordRun(String status, long durationMs) {
                    super.recordRun(status, durationMs);
                    finished.add(status);
                }
            };
            RunSnapshotService snapshots = new RunSnapshotService(mapper, dataDir);
            this.taskControls = new TaskControlService(mapper, dataDir);
            SkillService skills = new SkillService(new SkillProperties(true, null, false), props, dataDir);
            AgentRunPreparation prep = new AgentRunPreparation(sessions, factory, props, taskControls, commandTasks,
                snapshots, plans, mapper, skills);
            this.service =
                new AgentRunService(sessions, model, factory, new PolicyPermissionGate(permission), approvals, props,
                    new ModelSettings(new ModelProperties("", "http://localhost", "test", List.of()),
                        new InMemorySettingsStore()),
                    snapshots, new RunRegistry(), RunRepository.noop(), new InMemoryConversationRepository(), plans,
                    mapper, dataDir, new QueuedMessageRepository(), metrics, taskControls, commandTasks, prep,
                    new DeferredToolRegistry(), null, null, null);
            this.service.setWorkflowSettings(workflowSettings);
        }

        String runAndWait(String input, boolean planMode) throws InterruptedException {
            String runId = service.claimRun(sessionId, planMode ? "plan" : "act").orElseThrow();
            sessions.publish(sessionId, runId, new RunStarted(input));
            service.start(sessionId, runId, input,
                new RunStarter.StartOptions(List.of(), List.of(), null, null, planMode ? "plan" : "act"));
            return finished.poll(30, TimeUnit.SECONDS);
        }

        @Override
        public void close() {
            service.shutdown();
            sqlite.close();
        }
    }
}
