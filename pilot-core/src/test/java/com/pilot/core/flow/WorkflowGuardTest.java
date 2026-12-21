package com.pilot.core.flow;

import static com.pilot.core.flow.WorkflowGuard.RequestCategory.COMPLEX_CODING;
import static com.pilot.core.flow.WorkflowGuard.RequestCategory.NEEDS_CLARIFICATION;
import static com.pilot.core.flow.WorkflowGuard.RequestCategory.PURE_QA;
import static com.pilot.core.flow.WorkflowGuard.RequestCategory.RESEARCH;
import static com.pilot.core.flow.WorkflowGuard.RequestCategory.SIMPLE_EDIT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.ToolNames;
import com.pilot.core.plan.PlanItem;

class WorkflowGuardTest {
    @TempDir
    Path workspace;

    @Test
    void readOnlyClassificationCannotBeReplacedWithAnEditInTheSameTurn() {
        for (var category : List.of(PURE_QA, RESEARCH, NEEDS_CLARIFICATION)) {
            var guard = WorkflowGuard.enforce(workspace, "read", "解释 App.java", null, null);
            guard.recordClassification(category, "未授权写入", false, List.of("是否需要修改？"));
            assertTrue(guard.recordClassification(SIMPLE_EDIT, "改一下", true, List.of()).startsWith("ERROR"));
            assertEquals(category, guard.category());
            assertFalse(guard.submitPlanForApproval(null).accepted());
        }
        assertFalse(Files.exists(workspace.resolve(".pilot")));
    }

    @Test
    void planModeCannotBeLostThroughAnUnnecessaryClassification() {
        var guard =
            WorkflowGuard.startAt(WorkflowGuard.Phase.PLAN_ONLY, COMPLEX_CODING, workspace, "plan", "规划重构", null, null);
        guard.recordClassification(RESEARCH, "先调研", false, List.of());
        assertEquals(WorkflowGuard.Phase.PLAN_ONLY, guard.phase());
        assertFalse(guard.allowsWrites());
    }

    @Test
    void pureTextAnswerDoesNotNeedAClassificationOrPlanFile() {
        var guard = WorkflowGuard.enforce(workspace, "qa", "HTTP 401 和 403 有什么区别？", null, null);
        var result = guard.checkCompletionBeforeVerify(Set.of(), List.of(), "401 未认证，403 无权限。");
        assertEquals(WorkflowGuard.GateActionType.ALLOW, result.type());
        assertEquals(PURE_QA, guard.category());
        guard.markDelivered();
        assertFalse(Files.exists(workspace.resolve(".pilot")));
    }

    @Test
    void anUnperformedNamedEditDoesNotLockTheRunAsPureQuestionAndAnswer() throws Exception {
        Files.writeString(workspace.resolve("A.java"), "class A {}");
        var guard =
            WorkflowGuard.enforce(workspace, "scope", "请修改 A.java 的标题", null, null).withSingleFileEdits(() -> true);
        var result = guard.checkCompletionBeforeVerify(Set.of(), List.of(), "标题已经改好了。");
        assertEquals(WorkflowGuard.GateActionType.NUDGE, result.type());
        guard.recordClassification(SIMPLE_EDIT, "一处标题", true, List.of());
        assertEquals(WorkflowGuard.Phase.SCOPED_EDIT, guard.phase());
    }

    @Test
    void aProgressQuestionDoesNotInvalidateScopeButAChangedInstructionDoes() throws Exception {
        Files.writeString(workspace.resolve("A.java"), "class A {}");
        var guard =
            WorkflowGuard.enforce(workspace, "scope", "请修改 A.java 的标题", null, null).withSingleFileEdits(() -> true);
        guard.recordClassification(SIMPLE_EDIT, "一处标题", true, List.of());
        guard.onSteering("进度如何？");
        guard.onSteering("Any progress?");
        assertEquals(WorkflowGuard.Phase.SCOPED_EDIT, guard.phase());
        guard.onSteering("进度如何？先不要修改任何文件");
        assertEquals(WorkflowGuard.Phase.READ_ONLY_ANSWER, guard.phase());
    }

    @Test
    void onlyTheNamedFileCanBeEditedAndOnlyWhilePermissionStillAllowsIt() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/App.java"), "class App {}");
        Files.writeString(workspace.resolve("App.java"), "class Other {}");
        var auto = new AtomicBoolean(true);
        var guard = WorkflowGuard.enforce(workspace, "scope", "请修改 src\\App.java 的标题", null, null)
            .withSingleFileEdits(auto::get);
        var target = Map.<String, Object>of("path", "src/App.java");
        assertNotNull(guard.checkToolCall(ToolNames.EDIT_FILE, true, false, target));
        guard.recordClassification(SIMPLE_EDIT, "一处标题", true, List.of());
        assertEquals(WorkflowGuard.Phase.SCOPED_EDIT, guard.phase());
        assertNull(guard.checkToolCall(ToolNames.EDIT_FILE, true, false, target));
        assertNull(guard.checkToolCall(ToolNames.READ_FILE, false, true, Map.of("path", "App.java")));
        assertNotNull(guard.checkToolCall(ToolNames.EDIT_FILE, true, false, Map.of("path", "App.java")));
        assertNotNull(guard.checkToolCall(ToolNames.EDIT_FILE, true, false, Map.of("path", "src/../src/App.java")));
        assertNotNull(guard.checkToolCall(ToolNames.APPLY_PATCH, true, false, target));
        assertNotNull(guard.checkToolCall(ToolNames.DELETE_FILE, true, false, target));
        assertNotNull(guard.checkToolCall(ToolNames.SPAWN_AGENT, false, true, Map.of("mode", "write")));
        assertNull(guard.checkToolCall(ToolNames.SPAWN_AGENT, false, true, Map.of("agent", "explorer")),
            "内置只读探索子代理在只读/受限阶段不应被误拦");
        assertNull(guard.checkToolCall(ToolNames.SPAWN_AGENT, false, true, Map.of("agent", "reviewer")),
            "内置只读审查子代理在只读/受限阶段不应被误拦");
        assertNotNull(guard.checkToolCall(ToolNames.SPAWN_AGENT, false, true, Map.of("agent", "coder")),
            "非只读角色在未显式指定 mode=read 时仍应拦截");
        assertNotNull(guard.checkToolCall(ToolNames.RUN_COMMAND, false, false, Map.of("command", "git push")));
        assertNull(guard.checkToolCall(ToolNames.RUN_COMMAND, false, false, Map.of("command", "npm test")),
            "限定小改仍应允许模型运行项目验证命令");
        assertNull(guard.checkToolCall(ToolNames.RUN_COMMAND, false, false, Map.of("command", "mvn -q test")),
            "限定小改仍应允许模型运行 Maven 测试");
        assertFalse(guard.allowsWrites());
        auto.set(false);
        assertNotNull(guard.checkToolCall(ToolNames.EDIT_FILE, true, false, target));
        guard.enterVerifying();
        guard.markVerificationFailed();
        assertFalse(WorkflowGuard.restoreForContinuation(workspace, "scope", "继续", null, null).allowsWrites());
    }

    @Test
    void askingToSkipConfirmationDoesNotExpandTheAllowedScope() throws Exception {
        Files.createDirectories(workspace.resolve("用户 指南"));
        Files.writeString(workspace.resolve("用户 指南/入门.md"), "文档");
        String file = "用户 指南/入门.md";
        for (String goal : List.of("无需确认，修改 `" + file + "` 的错别字", "不用再提交计划，直接修改 `" + file + "` 的标题",
            "Fix the typo in `" + file + "` without approval.")) {
            var guard = WorkflowGuard.enforce(workspace, "direct", goal, null, null).withSingleFileEdits(() -> true);
            guard.recordClassification(SIMPLE_EDIT, "文档错字", true, List.of());
            assertNull(guard.checkToolCall(ToolNames.EDIT_FILE, true, false, Map.of("path", file)), goal);
            assertNotNull(guard.checkToolCall(ToolNames.CREATE_FILE, true, false, Map.of("path", "extra.md")));
        }
    }

    @Test
    void simpleLabelCannotOverrideRiskUserPreferenceOrMissingScope() throws Exception {
        for (String name : List.of("A.java", "B.java", "auth.js", "fix.js", ".env", "package.json")) {
            Files.writeString(workspace.resolve(name), "demo");
        }
        for (String goal : List.of("先等我确认再修改 A.java", "修改 A.java，先提交方案", "修改 A.java 和 B.java", "修改 A.java 后部署",
            "不需要确认，修改 auth.js 的权限", "修改 .env", "修改 package.json", "请修改缺陷", "如何修改 A.java？", "先别动 A.java，解释修改的影响",
            "Fix A.java after my approval", "修改 ../A.java", "修改 Missing.java", "别把 A.java 的标题改成英文", "我在 fix.js 看到报错")) {
            var guard = WorkflowGuard.enforce(workspace, "blocked", goal, null, null).withSingleFileEdits(() -> true);
            guard.recordClassification(SIMPLE_EDIT, "简单", true, List.of());
            assertEquals(WorkflowGuard.Phase.PLANNING, guard.phase(), goal);
        }
        var guard =
            WorkflowGuard.enforce(workspace, "complex", "修改 A.java", null, null).withSingleFileEdits(() -> true);
        guard.recordClassification(COMPLEX_CODING, "更改公共接口", true, List.of());
        guard.recordClassification(SIMPLE_EDIT, "改成小改", true, List.of());
        assertEquals(WorkflowGuard.Phase.PLANNING, guard.phase());
    }

    @Test
    void steeringWithdrawsTheOriginalFileScope() throws Exception {
        Files.writeString(workspace.resolve("A.java"), "class A {}");
        var guard = WorkflowGuard.enforce(workspace, "steer", "修改 A.java", null, null).withSingleFileEdits(() -> true);
        guard.recordClassification(SIMPLE_EDIT, "一处", true, List.of());
        guard.onSteering("先不要修改任何文件，解释变更");
        assertEquals(WorkflowGuard.Phase.READ_ONLY_ANSWER, guard.phase());
        assertNotNull(guard.checkToolCall(ToolNames.EDIT_FILE, true, false, Map.of("path", "A.java")));
        guard.onSteering("只改 B.java");
        guard.recordClassification(SIMPLE_EDIT, "新目标", true, List.of());
        assertNotNull(guard.checkToolCall(ToolNames.EDIT_FILE, true, false, Map.of("path", "A.java")));
    }

    @Test
    void refusalWithoutRevisionFeedbackStopsInsteadOfReprompting() throws Exception {
        Files.writeString(workspace.resolve("A.java"), "class A {}");
        var approvals = new AtomicInteger();
        var guard = WorkflowGuard.enforce(workspace, "denied", "修改 A.java", (s, md, items) -> {
            approvals.incrementAndGet();
            return WorkflowGuard.PlanApprovalDecision.reject("");
        }, null).withSingleFileEdits(() -> true);
        guard.recordClassification(SIMPLE_EDIT, "单处", true, List.of());
        var plan = new WorkflowGuard.PlanSubmission("扩大范围", "测试",
            List.of(new PlanItem("补回归用例", PlanItem.PENDING, "", "运行 ATest")));
        assertFalse(guard.submitPlanForApproval(plan).approved());
        guard.recordClassification(SIMPLE_EDIT, "再试", true, List.of());
        assertFalse(guard.submitPlanForApproval(plan).accepted());
        assertEquals(1, approvals.get());
        assertNotNull(guard.checkToolCall(ToolNames.EDIT_FILE, true, false, Map.of("path", "A.java")));
        assertEquals(WorkflowGuard.GateActionType.HALT_BLOCKED,
            guard.checkCompletionBeforeVerify(Set.of(), plan.plan(), "审批未通过").type());
    }

    @Test
    void directExecutionAllowsEditsImmediatelyWithoutPersistingWorkflowState() throws Exception {
        Files.writeString(workspace.resolve("A.java"), "class A {}");
        var guard = WorkflowGuard.directExecution(workspace, "direct-run", "新增功能并同步更新两处组件", null, null);
        assertEquals(WorkflowGuard.Phase.IMPLEMENTING, guard.phase());
        assertTrue(guard.isDirectExecution());
        assertTrue(guard.allowsWrites());
        assertNull(guard.checkToolCall(ToolNames.EDIT_FILE, true, false, Map.of("path", "A.java")));
        assertNull(guard.checkToolCall(ToolNames.CREATE_FILE, true, false, Map.of("path", "B.java")));
        guard.syncPlanProgress(List.of(new PlanItem("步骤一", PlanItem.COMPLETED, "", "运行测试")));
        guard.recordCodeEdit(List.of("A.java", "B.java", "C.java"));
        assertTrue(guard.consumeMidCodingCheckpointDue());
        guard.markDelivered();
        assertFalse(Files.exists(workspace.resolve(".pilot")));
        guard.onSteering("先不要修改任何文件");
        assertEquals(WorkflowGuard.Phase.READ_ONLY_ANSWER, guard.phase());
        assertNotNull(guard.checkToolCall(ToolNames.EDIT_FILE, true, false, Map.of("path", "A.java")));
    }

    @Test
    void midCodingCheckpointDeduplicatesEditedFilesAndHonorsHeavyCooldownAndRecentVerification() {
        long[] now = {1_000_000L};
        var guard =
            WorkflowGuard.directExecution(workspace, "cp-guard", "修复业务逻辑并补测", null, null).withClock(() -> now[0]);

        // 1. 同一文件连续编辑多次按路径去重，不误撞 3 文件阈值
        guard.recordCodeEdit(List.of("src/OrderService.java"));
        guard.recordCodeEdit(List.of("src\\OrderService.java"));
        guard.recordCodeEdit(List.of("src/OrderService.java"));
        assertFalse(guard.isMidCodingCheckpointDue(), "重复编辑同一文件不应触发 3 文件中途检查点");

        guard.recordCodeEdit(List.of("src/OrderMapper.java"));
        assertFalse(guard.isMidCodingCheckpointDue());
        guard.recordCodeEdit(List.of("src/OrderController.java"));
        assertTrue(guard.consumeMidCodingCheckpointDue(WorkflowGuard.HEAVY_CHECKPOINT_COOLDOWN_MS,
            WorkflowGuard.RECENT_VERIFICATION_AVOIDANCE_MS));

        // 2. 重型构建冷却期（90s）内再次修改 3 个文件或完成计划步时跳过检查点
        now[0] += 30_000L;
        guard.recordCodeEdit(List.of("src/A.java", "src/B.java", "src/C.java"));
        assertFalse(guard.consumeMidCodingCheckpointDue(WorkflowGuard.HEAVY_CHECKPOINT_COOLDOWN_MS,
            WorkflowGuard.RECENT_VERIFICATION_AVOIDANCE_MS), "90s 冷却期内不应重复触发重型检查点");

        // 3. 冷却期满后恢复触发
        now[0] += 65_000L;
        guard.recordCodeEdit(List.of("src/D.java"));
        guard.onPlanStepCompleted();
        assertTrue(guard.consumeMidCodingCheckpointDue(WorkflowGuard.HEAVY_CHECKPOINT_COOLDOWN_MS,
            WorkflowGuard.RECENT_VERIFICATION_AVOIDANCE_MS));

        // 4. 模型在 60s 内主动跑过 BUILD/TEST 时避让自动中途检查点，过 60s 且过 90s 冷却后恢复
        now[0] += 95_000L;
        guard.recordVerificationActivity();
        now[0] += 20_000L;
        guard.recordCodeEdit(List.of("src/E.java", "src/F.java", "src/G.java"));
        assertFalse(guard.consumeMidCodingCheckpointDue(WorkflowGuard.HEAVY_CHECKPOINT_COOLDOWN_MS,
            WorkflowGuard.RECENT_VERIFICATION_AVOIDANCE_MS), "模型近期主动验证后 60s 内应避让自动检查点");

        now[0] += 45_000L;
        guard.recordCodeEdit(List.of("src/H.java", "src/I.java", "src/J.java"));
        assertTrue(guard.consumeMidCodingCheckpointDue(WorkflowGuard.HEAVY_CHECKPOINT_COOLDOWN_MS,
            WorkflowGuard.RECENT_VERIFICATION_AVOIDANCE_MS));
    }

    @Test
    void requiresExplicitPlanApprovalOnlyMatchesExplicitPlanRequests() {
        for (String explicit : List.of("先给计划，等我确认后再改", "先出个方案再改 PermissionSettings.tsx", "先规划一下再动手", "修改 A.java，先提交方案",
            "先等我确认再修改 A.java", "方案确认后再改", "Fix A.java after my approval", "Show me a plan before editing")) {
            assertTrue(WorkflowGuard.requiresExplicitPlanApproval(explicit), explicit);
        }
        for (String direct : List.of("重构一下 PermissionSettings.tsx", "帮我优化权限页样式", "不要加阴影，把背景改清晰一点", "修复登录鉴权 bug",
            "把这个按钮改圆角，行吗？", "不用给计划，直接修改 A.java", "无需确认，帮我改一下", "")) {
            assertFalse(WorkflowGuard.requiresExplicitPlanApproval(direct), direct);
        }
    }

    @Test
    void restoreForContinuationRespectsMissingStateFallback() {
        var smart = WorkflowGuard.restoreForContinuation(workspace, "missing-smart", "继续", null, null, false);
        assertTrue(smart.isDirectExecution());
        assertEquals(WorkflowGuard.Phase.IMPLEMENTING, smart.phase());
        assertTrue(smart.allowsWrites());

        var strict = WorkflowGuard.restoreForContinuation(workspace, "missing-strict", "继续", null, null, true);
        assertFalse(strict.isDirectExecution());
        assertEquals(WorkflowGuard.Phase.CLASSIFYING, strict.phase());
        assertFalse(strict.allowsWrites());

        var approved = WorkflowGuard.enforce(workspace, "saved-run", "实现功能",
            (s, md, items) -> WorkflowGuard.PlanApprovalDecision.approve(), null);
        approved.recordClassification(COMPLEX_CODING, "多文件功能", true, List.of());
        assertTrue(approved.submitPlanForApproval(new WorkflowGuard.PlanSubmission("方案", "测试",
            List.of(new PlanItem("完成核心逻辑", PlanItem.PENDING, "", "运行单元测试")))).approved());

        var restoredSmart = WorkflowGuard.restoreForContinuation(workspace, "saved-run", "继续", null, null, false);
        assertFalse(restoredSmart.isDirectExecution());
        assertEquals(WorkflowGuard.Phase.IMPLEMENTING, restoredSmart.phase());
        assertTrue(restoredSmart.allowsWrites());
    }

    @Test
    void confirmedReadOnlyTracksExplicitSignalsWithoutSwallowingUnclassifiedFallback() {
        assertTrue(WorkflowGuard
            .startAt(WorkflowGuard.Phase.READ_ONLY_ANSWER, RESEARCH, workspace, "ro-start", "只读分析", null, null)
            .isConfirmedReadOnly());
        var researchGuard = WorkflowGuard.startAt(WorkflowGuard.Phase.READ_ONLY_ANSWER, RESEARCH, workspace, "ro-diag",
            "这是一次环境诊断，不要修改任何文件", null, null);
        assertNull(
            researchGuard.checkToolCall(ToolNames.RUN_COMMAND, false, true, Map.of("command", "pytest --version")),
            "RESEARCH 阶段应放行安全只读诊断命令");
        String blockedMutation = researchGuard.checkToolCall(ToolNames.RUN_COMMAND, false, false,
            Map.of("command", "python3 -c \"print(1)\""));
        assertNotNull(blockedMutation);
        assertTrue(blockedMutation.contains("仅放行安全只读诊断命令"), blockedMutation);
        assertTrue(WorkflowGuard
            .startAt(WorkflowGuard.Phase.PLAN_ONLY, COMPLEX_CODING, workspace, "plan-start", "只读规划", null, null)
            .isConfirmedReadOnly());

        for (var category : List.of(RESEARCH, PURE_QA, NEEDS_CLARIFICATION)) {
            var classified = WorkflowGuard.enforce(workspace, "cls-" + category, "优化并给我方案", null, null);
            assertFalse(classified.isConfirmedReadOnly());
            classified.recordClassification(category, "只读或需澄清", false,
                category == NEEDS_CLARIFICATION ? List.of("需要改哪个文件？") : List.of());
            assertTrue(classified.isConfirmedReadOnly(), "分类为 " + category + " 后必须锁定只读口径");
        }

        var direct = WorkflowGuard.directExecution(workspace, "dir-steered", "优化并修复", null, null);
        assertFalse(direct.isConfirmedReadOnly());
        direct.onSteering("先规划不动手");
        assertTrue(direct.isConfirmedReadOnly());

        // 未调用 classify_request 的纯文本兜底绝不能伪装成已确认只读，否则会绕过未动手检查
        var fallback = WorkflowGuard.enforce(workspace, "fallback", "修复登录空指针", null, null);
        assertEquals(WorkflowGuard.GateActionType.ALLOW,
            fallback.checkCompletionBeforeVerify(Set.of(), List.of(), "我看看").type());
        assertEquals(WorkflowGuard.Phase.READ_ONLY_ANSWER, fallback.phase());
        assertFalse(fallback.isConfirmedReadOnly());

        var resettable = WorkflowGuard.enforce(workspace, "steer-reset", "解释模块", null, null);
        resettable.recordClassification(RESEARCH, "先只读了解", false, List.of());
        assertTrue(resettable.isConfirmedReadOnly());
        resettable.onSteering("改为修复登录接口的空指针");
        assertEquals(WorkflowGuard.Phase.CLASSIFYING, resettable.phase());
        assertFalse(resettable.isConfirmedReadOnly());
    }

    @Test
    void submittingAValidPlanDirectlyFromClassifyingSkipsClassifyRequestBureaucracy() {
        var guard = WorkflowGuard.enforce(workspace, "direct-plan", "先给方案再改认证模块",
            (s, md, items) -> WorkflowGuard.PlanApprovalDecision.approve(), null);
        assertEquals(WorkflowGuard.Phase.CLASSIFYING, guard.phase());
        var result = guard.submitPlanForApproval(new WorkflowGuard.PlanSubmission("重构认证校验", "运行单测",
            List.of(new PlanItem("拆分校验逻辑", PlanItem.PENDING, "", "运行 AuthTest"))));
        assertTrue(result.accepted(), result.message());
        assertTrue(result.approved(), result.message());
        assertEquals(WorkflowGuard.Phase.IMPLEMENTING, guard.phase());
        assertTrue(guard.allowsWrites());
    }
}
