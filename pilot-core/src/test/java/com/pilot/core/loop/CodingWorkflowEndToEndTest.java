package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.event.RunFailureCode;
import com.pilot.core.flow.ClassifyRequestTool;
import com.pilot.core.flow.RequestPlanApprovalTool;
import com.pilot.core.flow.WorkflowGuard;
import com.pilot.core.flow.WorkflowRecordStore;
import com.pilot.core.lint.LintGate;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.agent.UpdatePlanTool;
import com.pilot.core.tool.file.CreateFileTool;
import com.pilot.core.tool.file.EditFileTool;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.verify.ProjectTestDetector;
import com.pilot.core.workspace.PathValidator;

class CodingWorkflowEndToEndTest {
    @TempDir
    Path tempDir;

    @Test
    void scenario1PureQaBlocksAllWritesEvenInAutoModeAndAnswersDirectly() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("qa-repo"));
        WorkflowGuard guard = WorkflowGuard.enforce(workspace, "ses-qa", "解释 Java 虚拟线程和传统线程池的区别",
            (s, md, p) -> WorkflowGuard.PlanApprovalDecision.approve(), null);
        ToolRegistry tools = baseTools(workspace, guard, new AtomicReference<>(List.of()));

        AtomicInteger turns = new AtomicInteger();
        ModelClient model = (List<Message> msgs, List<ToolDefinition> defs) -> {
            int turn = turns.incrementAndGet();
            if (turn == 1) {
                // 试图绕过分流直接写文件，应被硬门禁拦截
                return new ModelResponse("直接创建笔记",
                    List.of(new ToolCall("w1", ToolNames.CREATE_FILE, Map.of("path", "note.txt", "content", "hack"))));
            }
            if (turn == 2) {
                assertTrue(lastToolOutput(msgs).contains("入口分流"), lastToolOutput(msgs));
                return new ModelResponse("先分类", List.of(new ToolCall("c1", ToolNames.CLASSIFY_REQUEST,
                    Map.of("category", "PURE_QA", "reason", "纯概念解释无需改动代码", "needsCodeChanges", false))));
            }
            if (turn == 3) {
                // 分类为 PURE_QA 后仍试图偷改文件，必须再次被只读硬门禁拦截
                return new ModelResponse("尝试写文件",
                    List.of(new ToolCall("w2", ToolNames.CREATE_FILE, Map.of("path", "hack.txt", "content", "nope"))));
            }
            assertTrue(lastToolOutput(msgs).contains("只读模式"), lastToolOutput(msgs));
            return new ModelResponse("Java 虚拟线程由 JVM 轻量调度，适合高并发 IO 阻塞任务，传统线程池直接映射 OS 线程。", List.of());
        };

        AgentLoop loop = newLoop(model, tools, workspace, guard, IndependentVerificationGate.disabled(), List::of);
        AgentLoop.Result result = loop.run("解释 Java 虚拟线程和传统线程池的区别", List.of(), e -> {
        });

        assertNull(result.failureCode());
        assertTrue(result.changedFiles().isEmpty(), "纯问答绝不能修改任何文件");
        assertFalse(Files.exists(workspace.resolve("note.txt")));
        assertFalse(Files.exists(workspace.resolve("hack.txt")));
        assertEquals(WorkflowGuard.Phase.DELIVERED, guard.phase());
    }

    @Test
    void scenario2CodingEnforcesClassifyPlanApprovalPersistAutoTestAndAutoFixLoop() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("node-repo"));
        Files.writeString(workspace.resolve("package.json"), """
            {"name":"demo","scripts":{"test":"node test.js"}}
            """, StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("math.js"), "exports.add = (a, b) => a - b;\n", StandardCharsets.UTF_8);

        AtomicInteger approvalCalls = new AtomicInteger();
        WorkflowGuard guard = WorkflowGuard.enforce(workspace, "ses-code", "修复 math.js 的 add 函数", (s, md, p) -> {
            if (approvalCalls.incrementAndGet() == 1) {
                return WorkflowGuard.PlanApprovalDecision.reject("请补充边界用例验证");
            }
            return WorkflowGuard.PlanApprovalDecision.approve();
        }, null);
        AtomicReference<List<PlanItem>> planRef = new AtomicReference<>(List.of());
        ToolRegistry tools = baseTools(workspace, guard, planRef);

        AtomicInteger verifyRuns = new AtomicInteger();
        IndependentVerificationGate verifyGate =
            IndependentVerificationGate.create(workspace, "ses-code", "修复 math.js 的 add 函数", 3, 2, (dir, cmd) -> {
                assertTrue(cmd.contains("test"), "必须自动识别并运行 package.json 测试命令: " + cmd);
                String code = readUtf8(dir.resolve("math.js"));
                verifyRuns.incrementAndGet();
                if (code.contains("a + b")) {
                    return new IndependentVerificationGate.CommandExecution(0, "PASS: add(2, 3) === 5 (2/2 tests)");
                }
                return new IndependentVerificationGate.CommandExecution(1,
                    "AssertionError: expected add(2, 3) to equal 5, got -1 at math.js:1");
            });

        AtomicInteger turns = new AtomicInteger();
        ModelClient model =
            (List<Message> msgs, List<ToolDefinition> defs) -> codingScenarioTurn(turns.incrementAndGet(), msgs);

        AgentLoop loop = newLoop(model, tools, workspace, guard, verifyGate, planRef::get);
        AgentLoop.Result result = loop.run("修复 math.js 的 add 函数", List.of(), e -> {
        });

        assertNull(result.failureCode(), "自动修复后验证通过应正常完成");
        assertEquals(2, approvalCalls.get(), "第一次被拒后应保持锁写，修订后二次审批通过");
        assertEquals(2, verifyRuns.get(), "应经历 1 次失败 + 自动修复 + 1 次通过");
        assertTrue(result.finalText().contains("PASS: add(2, 3) === 5"), "最终输出必须带真实命令输出摘要");
        Path planFile = WorkflowRecordStore.planPath(workspace, "ses-code");
        Path verifyFile = WorkflowRecordStore.verificationPath(workspace, "ses-code");
        assertTrue(Files.isRegularFile(planFile), "计划必须落盘工作区可追溯");
        assertTrue(Files.isRegularFile(verifyFile), "验证记录必须落盘工作区可追溯");
        assertTrue(readUtf8(planFile).contains("**APPROVED**"));
        assertTrue(readUtf8(verifyFile).contains("**PASSED**"));
        assertTrue(readUtf8(verifyFile).contains("AssertionError"));
    }

    @Test
    void scenario3AmbiguousRequestClassifiesAsClarificationBlocksWritesAndEndsNeedInput() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("clarify-repo"));
        WorkflowGuard guard = WorkflowGuard.enforce(workspace, "ses-clarify", "帮我优化一下这个项目",
            (s, md, p) -> WorkflowGuard.PlanApprovalDecision.approve(), null);
        ToolRegistry tools = baseTools(workspace, guard, new AtomicReference<>(List.of()));

        AtomicInteger turns = new AtomicInteger();
        ModelClient model = (List<Message> msgs, List<ToolDefinition> defs) -> {
            int turn = turns.incrementAndGet();
            if (turn == 1) {
                return new ModelResponse("边界模糊，分类为待澄清",
                    List.of(new ToolCall("c1", ToolNames.CLASSIFY_REQUEST,
                        Map.of("category", "NEEDS_CLARIFICATION", "reason", "未指明优化目标（性能/可读性/构建速度）与范围",
                            "needsCodeChanges", false, "clarificationQuestions",
                            List.of("希望优化哪一方面（启动耗时、接口延迟还是代码结构）？", "是否允许改动公共接口？")))));
            }
            if (turn == 2) {
                return new ModelResponse("试图偷改",
                    List.of(new ToolCall("w1", ToolNames.CREATE_FILE, Map.of("path", "x.js", "content", "bad"))));
            }
            assertTrue(lastToolOutput(msgs).contains("待澄清"), lastToolOutput(msgs));
            return new ModelResponse("动手前请先确认两点：1) 优化目标侧重性能还是代码结构？2) 是否允许改动对外接口？", List.of());
        };

        AgentLoop loop = newLoop(model, tools, workspace, guard, IndependentVerificationGate.disabled(), List::of);
        AgentLoop.Result result = loop.run("帮我优化一下这个项目", List.of(), e -> {
        });

        assertEquals(RunFailureCode.NEED_INPUT.name(), result.failureCode());
        assertTrue(result.changedFiles().isEmpty());
        assertFalse(Files.exists(workspace.resolve("x.js")));
    }

    @Test
    void noTestsProjectRequiresWritingTestsFirstAndSameFailureTripsBreaker() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("notest-repo"));
        Files.writeString(workspace.resolve("package.json"), """
            {"name":"notest","scripts":{"test":"echo \\"Error: no test specified\\" && exit 1"}}
            """, StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("app.js"), "exports.ok = () => false;\n", StandardCharsets.UTF_8);

        ProjectTestDetector.DetectedTestSuite initial = ProjectTestDetector.detect(workspace, true);
        assertFalse(initial.hasExistingTests(), "npm 默认占位 scripts.test 不应被当成已有测试");

        IndependentVerificationGate gate = IndependentVerificationGate.create(workspace, "ses-notest", "补测试并修复", 3, 2,
            (dir, cmd) -> new IndependentVerificationGate.CommandExecution(1, "FAIL: expected true got false"));
        gate.onCodeChanged();

        var first = gate.evaluate(Set.of("app.js"), List.of());
        assertEquals(IndependentVerificationGate.Status.RETRY_FIX, first.status());
        assertTrue(first.guidance().contains("项目尚无有效测试"), first.guidance());

        // 模拟 Agent 补齐真实测试后，门禁实际运行测试并触发同指纹 2 次熔断
        Files.writeString(workspace.resolve("package.json"), """
            {"name":"notest","scripts":{"test":"node app.test.js"}}
            """, StandardCharsets.UTF_8);
        var second = gate.evaluate(Set.of("app.js", "app.test.js"), List.of());
        assertEquals(IndependentVerificationGate.Status.RETRY_FIX, second.status());
        var third = gate.evaluate(Set.of("app.js", "app.test.js"), List.of());
        assertEquals(IndependentVerificationGate.Status.HALT_FAILED, third.status(), "同错误指纹连续 2 次必须提前熔断");
        assertTrue(third.reason().contains("熔断"), third.reason());
    }

    @Test
    void completionGateDoesNotMaskFailureWithUnrelatedPassingCommandAndDetectsCrossPlatformSuites() throws Exception {
        CompletionGate gate = new CompletionGate(true, "修复单测");
        gate.recordOutcome(List.of("src/App.java"), List.of());
        gate.recordOutcome(List.of(), List.of("mvn test -Dtest=AppTest → exit 1"));
        // 运行不相关命令通过不能清零 AppTest 失败标记
        gate.recordOutcome(List.of(), List.of("mvn compile → exit 0"));
        assertFalse(gate.isVerifiedDelivery(Set.of("src/App.java"),
            List.of("mvn test -Dtest=AppTest → exit 1", "mvn compile → exit 0")));

        // 跨平台测试探测器校验：Maven wrapper / Gradle wrapper / Go / Python / Rust / pnpm
        Path mvnDir = Files.createDirectories(tempDir.resolve("p-mvn"));
        Files.writeString(mvnDir.resolve("pom.xml"), "<project/>");
        Files.writeString(mvnDir.resolve("mvnw.cmd"), "@echo off");
        Files.writeString(mvnDir.resolve("mvnw"), "#!/bin/sh");
        Files.createDirectories(mvnDir.resolve("src/test/java"));
        Files.writeString(mvnDir.resolve("src/test/java/FooTest.java"), "class FooTest {}");
        assertEquals("mvnw.cmd test", ProjectTestDetector.detect(mvnDir, true).command());
        assertEquals("./mvnw test", ProjectTestDetector.detect(mvnDir, false).command());
        assertTrue(ProjectTestDetector.detect(mvnDir, true).hasExistingTests());

        Path goDir = Files.createDirectories(tempDir.resolve("p-go"));
        Files.writeString(goDir.resolve("go.mod"), "module demo");
        Files.writeString(goDir.resolve("calc_test.go"), "package demo");
        assertEquals("go test ./...", ProjectTestDetector.detect(goDir, false).command());
        assertTrue(ProjectTestDetector.detect(goDir, false).hasExistingTests());

        Path pyDir = Files.createDirectories(tempDir.resolve("p-py"));
        Files.writeString(pyDir.resolve("pyproject.toml"), "[tool.pytest.ini_options]");
        Files.writeString(pyDir.resolve("test_calc.py"), "def test_ok(): assert True");
        assertEquals("pytest -q", ProjectTestDetector.detect(pyDir, false).command());
        assertTrue(ProjectTestDetector.detect(pyDir, false).hasExistingTests());
    }

    @Test
    void detectsDeepNestedMavenTestsAndScopedMixedMonorepo() throws Exception {
        Path repo = Files.createDirectories(tempDir.resolve("mixed-monorepo"));
        Files.writeString(repo.resolve("pom.xml"),
            "<project><properties><skipFrontend>false</skipFrontend></properties></project>", StandardCharsets.UTF_8);
        Files.writeString(repo.resolve("mvnw.cmd"), "@echo off\n", StandardCharsets.UTF_8);
        Files.writeString(repo.resolve("mvnw"), "#!/bin/sh\n", StandardCharsets.UTF_8);
        Files.writeString(Files.createDirectories(repo.resolve("pilot-core")).resolve("pom.xml"), "<project/>",
            StandardCharsets.UTF_8);
        Path deepTestDir = Files.createDirectories(repo.resolve("pilot-core/src/test/java/com/pilot/core/util/nested"));
        Files.writeString(deepTestDir.resolve("DeepUnitTest.java"), "class DeepUnitTest {}", StandardCharsets.UTF_8);
        Path pilotWeb = Files.createDirectories(repo.resolve("pilot-web"));
        Files.writeString(pilotWeb.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);
        Path frontend = Files.createDirectories(pilotWeb.resolve("frontend"));
        Files.writeString(frontend.resolve("package.json"), "{\"name\":\"fe\",\"scripts\":{\"test\":\"vitest run\"}}",
            StandardCharsets.UTF_8);

        ProjectTestDetector.DetectedTestSuite rootWin = ProjectTestDetector.detect(repo, true);
        assertTrue(rootWin.hasExistingTests(), "深层嵌套 Java 测试路径（深度 >= 8）必须被正常扫描到");
        ProjectTestDetector.DetectedTestSuite rootUnix = ProjectTestDetector.detect(repo, false);
        assertEquals("./mvnw test", rootUnix.command());

        List<String> mixedChanged = List.of("pilot-core/src/main/java/A.java", "pilot-web/frontend/src/App.tsx");
        ProjectTestDetector.DetectedTestSuite scopedWin = ProjectTestDetector.detect(repo, mixedChanged, true);
        assertTrue(scopedWin.hasExistingTests());
        assertTrue(scopedWin.command().contains("-pl pilot-core -am"), scopedWin.command());
        assertTrue(scopedWin.command().contains("-DskipFrontend=true"), scopedWin.command());

        ProjectTestDetector.DetectedTestSuite scopedUnix = ProjectTestDetector.detect(repo, mixedChanged, false);
        assertEquals("./mvnw test -pl pilot-core -am -DskipFrontend=true", scopedUnix.command());
    }

    @Test
    void independentVerificationGateAcceptsAgentVerifiedTestsAndSkipsPureVcsRuns() throws Exception {
        // Sub-case A: CompletionGate.hasPassingTestForCurrentVersion
        CompletionGate completionGate = new CompletionGate(true, "修复单测并验证");
        completionGate.recordOutcome(List.of("src/App.java"), List.of());
        assertFalse(completionGate.hasPassingTestForCurrentVersion(List.of()));
        completionGate.recordOutcome(List.of(), List.of("mvn compile → exit 0"));
        assertFalse(completionGate.hasPassingTestForCurrentVersion(List.of("mvn compile → exit 0")),
            "仅 compile 属于 BUILD，不构成测试通过证据");
        completionGate.recordOutcome(List.of(), List.of("mvn test -Dtest=AppTest → exit 0"));
        assertTrue(completionGate
            .hasPassingTestForCurrentVersion(List.of("mvn compile → exit 0", "mvn test -Dtest=AppTest → exit 0")));
        completionGate.recordOutcome(List.of("src/App.java"), List.of());
        assertFalse(completionGate.hasPassingTestForCurrentVersion(List.of("mvn test -Dtest=AppTest → exit 0")),
            "再次改码后旧版测试通过记录必须失效");
        completionGate.recordOutcome(List.of(), List.of("mvn test -Dtest=AppTest → exit 0"));
        completionGate.recordOutcome(List.of(), List.of("mvn test -Dtest=OtherTest → exit 1"));
        assertFalse(completionGate.hasPassingTestForCurrentVersion(
            List.of("mvn test -Dtest=AppTest → exit 0", "mvn test -Dtest=OtherTest → exit 1")), "存在失败测试时不能掩盖并放行");

        // Sub-case B: IndependentVerificationGate 采信当前版本已通过的定向测试
        Path verifyWorkspace = Files.createDirectories(tempDir.resolve("verified-ws"));
        AtomicInteger runnerCalls = new AtomicInteger();
        IndependentVerificationGate trustedGate = IndependentVerificationGate.create(verifyWorkspace,
            "ses-agent-verified", "修复 AppTest 并验证", 3, 2, (dir, cmd) -> {
                runnerCalls.incrementAndGet();
                throw new AssertionError("Should not invoke CommandRunner when agent already verified current code");
            });
        trustedGate.onCodeChanged();
        IndependentVerificationGate.Outcome trustedOutcome =
            trustedGate.evaluate(Set.of("src/App.java"), List.of("mvn test -Dtest=AppTest → exit 0"), true);
        assertEquals(IndependentVerificationGate.Status.PASS, trustedOutcome.status());
        assertEquals(0, runnerCalls.get(), "当前版本已有通过定向测试时不应对外重跑全量测试");
        Path verifyRecord = WorkflowRecordStore.verificationPath(verifyWorkspace, "ses-agent-verified");
        assertTrue(Files.isRegularFile(verifyRecord));
        assertTrue(readUtf8(verifyRecord).contains("**PASSED**"));

        // Sub-case C: AgentLoop 执行纯 Git 提交推送任务（仅 run_command，无直接编辑文件）时跳过验证与自审门禁
        Path vcsWorkspace = Files.createDirectories(tempDir.resolve("vcs-ws"));
        ToolRegistry vcsTools = new ToolRegistry();
        vcsTools.register(new Tool() {
            @Override
            public String name() {
                return ToolNames.RUN_COMMAND;
            }

            @Override
            public String description() {
                return "Mock run_command";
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
                return "Committed and pushed";
            }

            @Override
            public ToolResult executeResult(Map<String, Object> args) {
                return new ToolResult("Committed and pushed", List.of("src/App.java"), List.of());
            }
        });
        AtomicInteger vcsVerifyRuns = new AtomicInteger();
        IndependentVerificationGate vcsVerifyGate =
            IndependentVerificationGate.create(vcsWorkspace, "ses-vcs", "把代码按照功能提交推送一下", 3, 2, (dir, cmd) -> {
                vcsVerifyRuns.incrementAndGet();
                return new IndependentVerificationGate.CommandExecution(0, "ok");
            });
        AtomicInteger vcsTurns = new AtomicInteger();
        ModelClient vcsModel = (List<Message> msgs, List<ToolDefinition> defs) -> {
            if (vcsTurns.incrementAndGet() == 1) {
                return new ModelResponse("按功能提交并推送", List.of(
                    new ToolCall("cmd1", ToolNames.RUN_COMMAND, Map.of("command", "git commit -m feat && git push"))));
            }
            return new ModelResponse("已按功能拆分提交并推送完成。", List.of());
        };
        AgentLoop vcsLoop = new AgentLoop(vcsModel, vcsTools, new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, summary, args) -> CompletableFuture.completedFuture(true),
            new AgentLoop.Config(10, 3, 5, "test-system", List::of, 60_000, true)).withLintGate(LintGate.disabled())
            .withQualityWorkspace(vcsWorkspace).withSelfReview(true).withWorkflowGuard(WorkflowGuard.disabled())
            .withIndependentVerificationGate(vcsVerifyGate);
        AgentLoop.Result vcsResult = vcsLoop.run("把代码按照功能提交推送一下", List.of(), e -> {
        });
        assertNull(vcsResult.failureCode());
        assertEquals(0, vcsVerifyRuns.get(), "纯 VCS 任务不应触发独立验证重跑");
        assertEquals(2, vcsTurns.get(), "纯 VCS 任务不应被 CompletionGate 自审或验证催办打回");

        // Sub-case D: 纯 VCS 任务仍拦截显式失败检查；且一旦发生直接代码编辑立即恢复完整验证门禁
        CompletionGate vcsGate = new CompletionGate(true, "把代码按照功能提交推送一下", LintGate.disabled(), false, true);
        vcsGate.recordOutcome(List.of("src/App.java"), List.of());
        assertNull(vcsGate.evaluate(Set.of("src/App.java"), List.of(), List.of(), List.of()));
        vcsGate.recordOutcome(List.of(), List.of("mvn test → exit 1"));
        assertTrue(vcsGate.evaluate(Set.of("src/App.java"), List.of("mvn test → exit 1"), List.of(), List.of()) != null,
            "纯 VCS 任务中主动运行检查且失败时仍必须阻断收尾");

        CompletionGate directEditGate = new CompletionGate(true, "把代码按照功能提交推送一下", LintGate.disabled(), false, true);
        directEditGate.markDirectCodeEdit();
        directEditGate.recordOutcome(List.of("src/App.java"), List.of());
        assertTrue(directEditGate.evaluate(Set.of("src/App.java"), List.of(), List.of(), List.of()) != null,
            "一旦通过编辑工具直接修改源码，必须重新启用完整验证与自审门禁");
    }

    @Test
    void fastTrackSimpleEditAndUnknownEcosystemSoftPassAndRunLedgerWorkTogether() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("script-folder"));
        Files.writeString(workspace.resolve("helper.sh"), "#!/bin/sh\necho old\n", StandardCharsets.UTF_8);

        CountDownLatch approvalEntered = new CountDownLatch(1);
        CountDownLatch releaseApproval = new CountDownLatch(1);
        WorkflowGuard nonBlocking = WorkflowGuard.enforce(workspace, "ses-lock", "复杂任务测试不持锁", (s, md, p) -> {
            approvalEntered.countDown();
            try {
                releaseApproval.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return WorkflowGuard.PlanApprovalDecision.approve();
        }, null);
        nonBlocking.recordClassification(WorkflowGuard.RequestCategory.COMPLEX_CODING, "需计划", true, List.of());
        CompletableFuture<WorkflowGuard.PlanSubmissionResult> approvalFuture =
            CompletableFuture.supplyAsync(() -> nonBlocking.submitPlanForApproval(
                new WorkflowGuard.PlanSubmission("摘要", "运行测试", List.of(new PlanItem("步骤 1", "pending", "", "运行单测")))));
        assertTrue(approvalEntered.await(2, TimeUnit.SECONDS));
        assertEquals(WorkflowGuard.Phase.AWAITING_PLAN_APPROVAL, nonBlocking.phase(),
            "等待用户审批期间不能持有 synchronized 锁阻塞状态读取");
        releaseApproval.countDown();
        assertTrue(approvalFuture.get(3, TimeUnit.SECONDS).approved());

        // SIMPLE_EDIT 快车道 + 未知无测试配置目录平滑放行 + RunLedger 记录
        WorkflowGuard fastGuard = WorkflowGuard
            .enforce(workspace, "ses-fast", "把 helper.sh 里的 old 改为 new",
                (s, md, p) -> WorkflowGuard.PlanApprovalDecision.reject("不应触发计划审批"), null)
            .withFastTrackSimpleEdit(() -> true);
        ToolRegistry tools = baseTools(workspace, fastGuard, new AtomicReference<>(List.of()));
        IndependentVerificationGate gate =
            IndependentVerificationGate.create(workspace, "ses-fast", "修改脚本", 3, 2, null);
        AtomicInteger turns = new AtomicInteger();
        ModelClient model = (msgs, defs) -> switch (turns.incrementAndGet()) {
            case 1 -> new ModelResponse("分类为简单修改", List.of(new ToolCall("c1", ToolNames.CLASSIFY_REQUEST,
                Map.of("category", "SIMPLE_EDIT", "reason", "单文件文案修改", "needsCodeChanges", true))));
            case 2 -> new ModelResponse("直接读取并编辑",
                List.of(new ToolCall("r1", ToolNames.READ_FILE, Map.of("path", "helper.sh")), new ToolCall("e1",
                    ToolNames.EDIT_FILE, Map.of("path", "helper.sh", "old_string", "old", "new_string", "new"))));
            default -> new ModelResponse("已将 helper.sh 更新为 new。", List.of());
        };
        AgentLoop loop = newLoop(model, tools, workspace, fastGuard, gate, List::of);
        AgentLoop.Result result = loop.run("把 helper.sh 里的 old 改为 new", List.of(), e -> {
        });
        assertNull(result.failureCode());
        assertEquals(List.of("helper.sh"), result.changedFiles());
        assertEquals(Set.of("helper.sh"), loop.ledger().collectChangedPaths());
        assertTrue(loop.ledger().hasPassingVerificationAfterLastEdit(), "无测试生态目录在独立验证软放行后应在 RunLedger 记录通过事实");
    }

    private static ModelResponse codingScenarioTurn(int turn, List<Message> msgs) {
        return switch (turn) {
            case 1 -> new ModelResponse("分类为简单修改", List.of(new ToolCall("c1", ToolNames.CLASSIFY_REQUEST,
                Map.of("category", "SIMPLE_EDIT", "reason", "修复单文件加法缺陷", "needsCodeChanges", true))));
            case 2 -> new ModelResponse("读源码并尝试越过计划直接编辑",
                List.of(new ToolCall("r1", ToolNames.READ_FILE, Map.of("path", "math.js")), new ToolCall("e0",
                    ToolNames.EDIT_FILE, Map.of("path", "math.js", "old_string", "a - b", "new_string", "a + b"))));
            case 3 -> {
                assertTrue(lastToolOutput(msgs).contains("计划审批卡点"), lastToolOutput(msgs));
                // 第一次提交不带 verification 应被拒
                yield new ModelResponse("提交缺验证标准的计划",
                    List.of(new ToolCall("p0", ToolNames.REQUEST_PLAN_APPROVAL, Map.of("summary", "改加法", "testStrategy",
                        "npm test", "plan", List.of(Map.of("step", "修改 math.js", "verification", ""))))));
            }
            case 4 -> {
                assertTrue(lastToolOutput(msgs).contains("verification"), lastToolOutput(msgs));
                yield new ModelResponse("提交完整计划（第一次将被用户打回）",
                    List.of(new ToolCall("p1", ToolNames.REQUEST_PLAN_APPROVAL,
                        Map.of("summary", "修复 math.js 的 add", "testStrategy", "运行 npm test", "plan",
                            List.of(Map.of("step", "修正 add 运算符", "verification", "运行 npm test 断言 add(2,3)===5"))))));
            }
            case 5 -> {
                assertTrue(lastToolOutput(msgs).contains("计划未获批准"), lastToolOutput(msgs));
                yield new ModelResponse("按反馈补充边界验证并二次提交审批",
                    List.of(new ToolCall("p2", ToolNames.REQUEST_PLAN_APPROVAL,
                        Map.of("summary", "修复 math.js 并覆盖负数边界", "testStrategy", "运行 npm test", "plan",
                            List.of(Map.of("step", "修正 add 运算符", "verification", "运行 npm test 验证正数与负数用例"))))));
            }
            case 6 -> {
                assertTrue(lastToolOutput(msgs).contains("计划已获用户批准"), lastToolOutput(msgs));
                // 第一次故意写错成 a * b，触发独立验证失败 + 自动修复循环
                yield new ModelResponse("修改 math.js", List.of(new ToolCall("e1", ToolNames.EDIT_FILE,
                    Map.of("path", "math.js", "old_string", "a - b", "new_string", "a * b"))));
            }
            case 7 -> new ModelResponse("我已经修完了！", List.of());
            case 8 -> {
                assertTrue(msgs.stream().anyMatch(m -> m.content().contains("AssertionError")), "必须注入真实测试错误输出");
                yield new ModelResponse("根据报错修正为 a + b", List.of(new ToolCall("e2", ToolNames.EDIT_FILE,
                    Map.of("path", "math.js", "old_string", "a * b", "new_string", "a + b"))));
            }
            default -> new ModelResponse("已修复 add 函数缺陷。", List.of());
        };
    }

    private static ToolRegistry baseTools(Path workspace, WorkflowGuard guard,
        AtomicReference<List<PlanItem>> planRef) {
        ToolRegistry tools = new ToolRegistry();
        PathValidator paths = new PathValidator(workspace);
        ReadTracker tracker = new ReadTracker();
        tools.register(new ReadFileTool(paths, tracker));
        tools.register(new CreateFileTool(paths, SnapshotSink.none(), tracker));
        tools.register(new EditFileTool(paths, SnapshotSink.none(), tracker));
        tools.register(new UpdatePlanTool((items, exp) -> planRef.set(items), planRef::get));
        tools.register(new ClassifyRequestTool(guard));
        tools.register(new RequestPlanApprovalTool(guard, (items, exp) -> planRef.set(items), planRef::get));
        return tools;
    }

    private static AgentLoop newLoop(ModelClient model, ToolRegistry tools, Path workspace, WorkflowGuard guard,
        IndependentVerificationGate verifyGate, Supplier<List<PlanItem>> planSupplier) {
        return new AgentLoop(model, tools, new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, summary, args) -> CompletableFuture.completedFuture(true),
            new AgentLoop.Config(20, 3, 5, "test-system", planSupplier, 60_000, true)).withLintGate(LintGate.disabled())
            .withQualityWorkspace(workspace).withSelfReview(false).withWorkflowGuard(guard)
            .withIndependentVerificationGate(verifyGate);
    }

    private static String lastToolOutput(List<Message> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if ("tool".equals(messages.get(i).role())) {
                return messages.get(i).content();
            }
        }
        return "";
    }

    private static String readUtf8(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
