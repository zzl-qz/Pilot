package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.browser.BrowserTool;
import com.pilot.core.lint.LintGate;
import com.pilot.core.lint.LintRunner;
import com.pilot.core.lint.SourceFiles;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.quality.IndependentCodeReviewer;
import com.pilot.core.quality.TextChange;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.file.EditFileTool;
import com.pilot.core.workspace.PathValidator;

class CompletionGateTest {
    @Test
    void policyChecksExpireOnDocumentationEditsButUnchangedCodeTestsRemainReusable() {
        var gate = new CompletionGate(true, "修改文档和代码");
        String docs = "npm run docs:check → exit 0";
        String code = "mvn test → exit 0";
        gate.recordOutcome(List.of(), List.of(docs, code));
        gate.recordOutcome(List.of("docs/example.md"), List.of());
        assertTrue(gate.currentChecks().isEmpty());
        assertEquals(List.of(code), gate.currentPassingTests());
        gate.recordOutcome(List.of(), List.of(docs));
        assertEquals(List.of(docs), gate.currentChecks());
    }

    @Test
    void openPlanNudgeExplicitlyInstructsCallingUpdatePlanForVerifiedSteps() {
        CompletionGate gate = new CompletionGate(true, "修复登录接口并跑通单测");
        List<PlanItem> plan = List.of(new PlanItem("补齐单测", PlanItem.IN_PROGRESS));

        CompletionGate.Nudge nudge =
            gate.evaluate(Set.of("src/A.java"), List.of("mvn test -> exit 0"), plan, List.of("补齐单测"));

        assertNotNull(nudge);
        assertTrue(nudge.prompt().contains("update_plan"), nudge.prompt());
        assertTrue(nudge.prompt().contains("completed"), nudge.prompt());
    }

    @Test
    void allowsFinishingWhenNothingChanged() {
        CompletionGate gate = new CompletionGate(true, "解释一下调用链");

        assertNull(gate.evaluate(Set.of(), List.of(), List.of(), List.of()));
    }

    @Test
    void actionGoalWithoutAnyChangePromptsOnceThenAllowsConfirmedNonEditReply() {
        CompletionGate gate = new CompletionGate(true, "修复登录接口的空指针");

        CompletionGate.Nudge nudge = gate.evaluate(Set.of(), List.of(), List.of(), List.of());

        assertNotNull(nudge);
        assertFalse(nudge.halt());
        assertTrue(nudge.reason().contains("动手"), nudge.reason());
        assertTrue(nudge.prompt().contains("修复登录接口的空指针"), nudge.prompt());
        assertNull(gate.evaluate(Set.of(), List.of(), List.of(), List.of()),
            "与 completion/act.md 保持一致：温和提醒一次后模型确认无需改动直接收尾应放行，而非硬标 BLOCKED");
    }

    /** 征求意见的目标不该被当成「该动手却没动手」：Codex 也不会要求把简历改成文件。 */
    @Test
    void consultationGoalWithActionWordIsNotPushedToAct() {
        for (String goal : List.of("看看怎么优化", "给我一些简历优化建议", "评估这份简历的优化空间")) {
            CompletionGate gate = new CompletionGate(true, goal);

            assertNull(gate.evaluate(Set.of(), List.of(), List.of(), List.of()), goal);
        }
    }

    @Test
    void explicitReadOnlyDeliveryDoesNotRequestRepositoryChanges() {
        for (String goal : List.of("实现与验证已完成，本轮只读收尾，请阅读报告并总结", "总结已经实现的代码，不要修改任何仓库文件",
            "Summarize the implemented changes. Do not edit any files.")) {
            CompletionGate gate = new CompletionGate(true, goal);
            assertNull(gate.evaluate(Set.of(), List.of(), List.of(), List.of()), goal);
        }
    }

    @Test
    void readOnlyHandoffDoesNotResumeOldImplementationPlanOrWaiveVerification() {
        CompletionGate gate = new CompletionGate(true, "本轮只读收尾，不要修改任何仓库文件");
        assertNull(gate.evaluate(Set.of(), List.of(), List.of(), List.of("实现登录接口")));

        CompletionGate.Nudge nudge = gate.evaluate(Set.of("src/A.java"), List.of(), List.of(), List.of());
        assertNotNull(nudge);
        assertTrue(nudge.reason().contains("未验证"));
    }

    @Test
    void implementingReadOnlyFeaturesAndProtectingSpecificFilesStillRequiresAction() {
        for (String goal : List.of("实现只读接口，不要修改测试文件", "修复读取问题，不要修改 package.json", "修复只读收尾误触发写代码的 bug",
            "Implement a read-only API. Do not edit the tests.")) {
            CompletionGate gate = new CompletionGate(true, goal);
            CompletionGate.Nudge nudge = gate.evaluate(Set.of(), List.of(), List.of(), List.of());
            assertNotNull(nudge, goal);
            assertTrue(nudge.reason().contains("动手"), goal);
        }
    }

    @Test
    void codeGoalWithActionWordStillRequiresAction() {
        for (String goal : List.of("优化首页加载性能", "修复登录接口的空指针")) {
            CompletionGate gate = new CompletionGate(true, goal);

            CompletionGate.Nudge nudge = gate.evaluate(Set.of(), List.of(), List.of(), List.of());

            assertNotNull(nudge, goal);
            assertTrue(nudge.reason().contains("动手"), goal);
        }
    }

    @Test
    void questionGoalMentioningActionWordsIsNotPushedToAct() {
        CompletionGate gate = new CompletionGate(true, "为什么这里没有修复");

        assertNull(gate.evaluate(Set.of(), List.of(), List.of(), List.of()));
    }

    @Test
    void asksForVerificationWhenCodeChangedWithoutPassingCheck() {
        CompletionGate gate = new CompletionGate(true, "修一个 bug");

        CompletionGate.Nudge nudge = gate.evaluate(Set.of("src/A.java"), List.of(), List.of(), List.of());

        assertNotNull(nudge);
        assertTrue(nudge.prompt().contains("src/A.java"), nudge.prompt());
        assertEquals(1, nudge.attempt());
    }

    @Test
    void documentationOnlyChangeDoesNotRequireBuild() {
        CompletionGate gate = new CompletionGate(true, "更新文档");

        // 第一道门（验证）跳过，但第二道门（自审）仍会问一次
        CompletionGate.Nudge nudge = gate.evaluate(Set.of("README.md"), List.of(), List.of(), List.of());

        assertNotNull(nudge);
        assertTrue(nudge.reason().contains("自审"), nudge.reason());
    }

    @Test
    void passingCheckSkipsVerificationPrompt() {
        CompletionGate gate = new CompletionGate(true, "修一个 bug");

        CompletionGate.Nudge nudge =
            gate.evaluate(Set.of("src/A.java"), List.of("mvnw test → exit 0"), List.of(), List.of());

        assertNotNull(nudge);
        assertTrue(nudge.reason().contains("自审"), nudge.reason());
    }

    @Test
    void independentReviewerAvoidsDuplicateSelfReview() {
        CompletionGate gate = new CompletionGate(true, "修一个 bug");

        assertNull(gate.evaluate(Set.of("src/A.java"), List.of("mvnw test → exit 0"), List.of(), List.of(), true));
    }

    @Test
    void independentReviewerStillRequiresCodeVerification() {
        CompletionGate gate = new CompletionGate(true, "修一个 bug");

        CompletionGate.Nudge nudge = gate.evaluate(Set.of("src/A.java"), List.of(), List.of(), List.of(), true);
        assertNotNull(nudge);
        assertTrue(nudge.reason().contains("未验证"), nudge.reason());
    }

    @Test
    void unrelatedSuccessfulCommandsDoNotVerifyCodeChanges() {
        for (String check : List.of("git status --short → exit 0", "git diff → exit 0", "node --version → exit 0",
            "java -version → exit 0", "npm --version → exit 0", "cargo metadata → exit 0")) {
            CompletionGate gate = new CompletionGate(true, "修一个 bug");

            CompletionGate.Nudge nudge = gate.evaluate(Set.of("src/A.java"), List.of(check), List.of(), List.of());

            assertNotNull(nudge, check);
            assertTrue(nudge.reason().contains("未验证"), check + ": " + nudge.reason());
        }
    }

    @Test
    void pipedTestNeedsUnmaskedExitCodeBeforeItCanVerifyChanges() {
        CompletionGate gate = new CompletionGate(true, "实现 CSV 解析并验证");
        Set<String> changed = Set.of("src/csv.js");
        CompletionGate.Nudge nudge =
            gate.evaluate(changed, List.of("node --test | tail -12 → exit 0"), List.of(), List.of());

        assertNotNull(nudge);
        assertTrue(nudge.reason().contains("未验证"));
        assertTrue(nudge.prompt().contains("管道"), nudge.prompt());
        assertTrue(nudge.prompt().contains("command_logs"), nudge.prompt());
        assertTrue(nudge.prompt().contains("node --test"), nudge.prompt());

        CompletionGate.Nudge verified = gate.evaluate(changed,
            List.of("node --test | tail -12 → exit 0", "node --test → exit 0"), List.of(), List.of());
        assertNotNull(verified);
        assertTrue(verified.reason().contains("自审"));
    }

    @Test
    void successfulBuildTestLintAndFormatChecksVerifyCodeChanges() {
        for (String check : List.of("mvnw -q test → exit 0", "gradlew :app:build → exit 0", "npm run lint → exit 0",
            "node --test → exit 0", "python3 -m pytest -q → exit 0", "cargo check → exit 0", "go vet ./... → exit 0")) {
            CompletionGate gate = new CompletionGate(true, "修一个 bug");

            CompletionGate.Nudge nudge = gate.evaluate(Set.of("src/A.java"), List.of(check), List.of(), List.of());

            assertNotNull(nudge, check);
            assertTrue(nudge.reason().contains("自审"), check + ": " + nudge.reason());
        }
    }

    @Test
    void formatOnlyCheckDoesNotVerifyCodeChanges() {
        CompletionGate gate = new CompletionGate(true, "修一个 bug");

        CompletionGate.Nudge nudge =
            gate.evaluate(Set.of("src/A.java"), List.of("git diff --check → exit 0"), List.of(), List.of());

        assertNotNull(nudge);
        assertTrue(nudge.reason().contains("未验证"), nudge.reason());
    }

    @Test
    void exitZeroInsideCommandCannotHideItsRealFailureOrUnfinishedState() {
        for (String check : List.of("node -e process.exit(1) exit 0 → exit 1",
            "node -e process.exit(1) exit 0 → RUNNING", "node -e process.exit(1) exit 0 → TIMED_OUT（进程退出码 0）")) {
            CompletionGate gate = new CompletionGate(true, "修一个 bug");
            CompletionGate.Nudge nudge = gate.evaluate(Set.of("src/A.java"), List.of(check), List.of(), List.of());
            assertNotNull(nudge, check);
            assertTrue(nudge.reason().contains("未验证"), check + ": " + nudge.reason());
        }
        CompletionGate gate = new CompletionGate(true, "修一个 bug");
        CompletionGate.Nudge passed =
            gate.evaluate(Set.of("src/A.java"), List.of("mvn -Dlabel=exit_1 test → exit 0"), List.of(), List.of());
        assertNotNull(passed);
        assertTrue(passed.reason().contains("自审"), passed.reason());
    }

    @Test
    void passingCheckWithoutALaterEditDoesNotAskToRerun() {
        CompletionGate gate = new CompletionGate(true, "修一个 bug");

        CompletionGate.Nudge nudge =
            gate.evaluate(Set.of("src/A.java"), List.of("mvn test → exit 0"), List.of(), List.of());

        assertNotNull(nudge);
        assertFalse(nudge.reason().contains("未验证"), nudge.reason());
        assertTrue(nudge.reason().contains("自审"), nudge.reason());
    }

    @Test
    void verificationIsAskedAtMostTwiceThenStopsWithoutPassingUnverifiedCode() {
        CompletionGate gate = new CompletionGate(true, "修一个 bug");
        Set<String> changed = Set.of("src/A.java");

        CompletionGate.Nudge first = gate.evaluate(changed, List.of(), List.of(), List.of());
        CompletionGate.Nudge second = gate.evaluate(changed, List.of(), List.of(), List.of());
        CompletionGate.Nudge third = gate.evaluate(changed, List.of(), List.of(), List.of());

        assertEquals(1, first.attempt());
        assertEquals(2, second.attempt());
        assertNotNull(third);
        assertTrue(third.halt());
        assertTrue(third.reason().contains("提醒上限"), third.reason());
    }

    @Test
    void readonlyResearchWithTooFewToolCallsGetsReviewed() {
        CompletionGate gate = new CompletionGate(true, "梳理一下请求调用链");
        gate.countToolCall();
        gate.countToolCall();

        CompletionGate.Nudge nudge = gate.evaluate(Set.of(), List.of(), List.of(), List.of());

        assertNotNull(nudge);
        assertTrue(nudge.reason().contains("自审"));
    }

    @Test
    void readonlyTaskThatIsNotResearchFinishesQuietly() {
        CompletionGate gate = new CompletionGate(true, "你好");
        gate.countToolCall();
        gate.countToolCall();

        assertNull(gate.evaluate(Set.of(), List.of(), List.of(), List.of()));
    }

    @Test
    void recordsInspectedPathsForReadonlyReview() {
        CompletionGate gate = new CompletionGate(true, "分析这个模块");
        gate.countToolCall();
        gate.countToolCall();
        gate.recordTarget(new ToolCall("call_1", "read_file", Map.of("path", "src/A.java")));
        gate.recordTarget(new ToolCall("call_2", "search_text", Map.of("query", "A")));

        CompletionGate.Nudge nudge = gate.evaluate(Set.of(), List.of(), List.of(), List.of());

        assertNotNull(nudge);
        assertTrue(nudge.prompt().contains("src/A.java"), nudge.prompt());
    }

    @Test
    void restoresInspectedPathsAndToolCountFromPersistedHistory() {
        CompletionGate gate = new CompletionGate(true, "分析这个模块的调用链");
        List<Message> history = List.of(Message.user("分析这个模块的调用链"),
            Message.assistant("", List.of(new ToolCall("call_1", "read_file", Map.of("path", "src/A.java")))),
            Message.tool("call_1", "class A {}"),
            Message.assistant("", List.of(new ToolCall("call_2", "read_file", Map.of("path", "src/B.java")))),
            Message.tool("call_2", "class B {}"),
            Message.assistant("", List.of(new ToolCall("call_3", "read_file", Map.of("path", "src/Skipped.java")))),
            Message.tool("call_3", "SKIPPED: 用户已纠正当前任务"));

        gate.restoreFrom(history);
        CompletionGate.Nudge nudge = gate.evaluate(Set.of(), List.of(), List.of(), List.of());

        assertNotNull(nudge);
        assertTrue(nudge.prompt().contains("src/A.java"), nudge.prompt());
        assertTrue(nudge.prompt().contains("src/B.java"), nudge.prompt());
        assertTrue(!nudge.prompt().contains("Skipped.java"), nudge.prompt());
    }

    @Test
    void disabledGateNeverNudges() {
        CompletionGate gate = new CompletionGate(false, "修一个 bug");
        gate.countToolCall();
        gate.countToolCall();

        assertNull(gate.evaluate(Set.of("src/A.java"), List.of(), List.of(), List.of()));
    }

    @Test
    void lintFindingsAreRecordedAndDoNotBlockByDefault() throws Exception {
        Path root = Files.createTempDirectory("lint-gate");
        Files.writeString(root.resolve("package.json"), "{\"scripts\":{\"lint\":\"node lint.js\"}}");
        LintRunner runner = (workspace, command, timeout) -> new LintRunner.LintResult(1,
            "src/main/Order.java:2 error 魔法值 86400\n", false, true);
        LintGate lint = new LintGate(true, runner);
        CompletionGate gate = new CompletionGate(true, "修复订单状态", lint);
        Map<String, TextChange> changes = Map.of("src/main/Order.java",
            new TextChange("class Order {}\n", "class Order {\n    int timeout = 86400;\n}\n"));

        CompletionGate.Nudge nudge =
            gate.evaluate(Set.of("src/main/Order.java"), List.of(), List.of(), List.of(), false, changes, root, null);

        assertNotNull(nudge);
        assertTrue(!nudge.halt());
        assertTrue(nudge.reason().contains("未验证"), nudge.reason());
        assertTrue(lint.releaseNote().contains("86400"), lint.releaseNote());
    }

    @Test
    void lintFindingsStopTheTaskWhenPolicySaysStop() throws Exception {
        Path root = Files.createTempDirectory("lint-gate-stop");
        Files.writeString(root.resolve("package.json"), "{\"scripts\":{\"lint\":\"node lint.js\"}}");
        LintRunner runner = (workspace, command, timeout) -> new LintRunner.LintResult(1,
            "src/main/Order.java:2 error 魔法值 86400\n", false, true);
        CompletionGate gate =
            new CompletionGate(true, "修复订单状态", new LintGate(true, runner, LintGate.FailurePolicy.STOP));

        CompletionGate.Nudge nudge =
            gate.evaluate(Set.of("src/main/Order.java"), List.of(), List.of(), List.of(), false, Map.of(), root, null);

        assertNotNull(nudge);
        assertTrue(nudge.halt(), nudge.reason());
        assertTrue(nudge.prompt().contains("86400"), nudge.prompt());
    }

    @Test
    void lintSwitchOffDoesNotBlockOnTheSameFinding() {
        LintRunner runner = (workspace, command, timeout) -> {
            throw new AssertionError("开关关闭时不应执行 lint");
        };
        CompletionGate gate = new CompletionGate(true, "修复订单状态", new LintGate(false, runner));

        CompletionGate.Nudge nudge = gate.evaluate(Set.of("src/main/Order.java"), List.of(), List.of(), List.of(),
            false, Map.of(), Path.of("."), null);

        assertNotNull(nudge);
        assertTrue(nudge.reason().contains("未验证"), nudge.reason());
    }

    @Test
    void refactoringAfterPassingTestRequiresFreshVerificationSoBehaviorCannotBreakSilently() {
        CompletionGate gate = new CompletionGate(true, "实现订单与退款服务");
        Set<String> changed = Set.of("src/main/OrderService.java", "src/main/RefundService.java");
        Map<String, TextChange> cleanChanges =
            Map.of("src/main/OrderService.java", new TextChange(null, "class OrderService {}\n"),
                "src/main/RefundService.java", new TextChange(null, "class RefundService {}\n"));

        // 第一步：写代码并跑通测试
        gate.recordOutcome(changed, List.of());
        gate.recordOutcome(List.of(), List.of("mvnw test → exit 0"));

        // 第二步：收尾时独立代码审查发现重复逻辑，要求精简重构
        IndependentCodeReviewer reviewer = new IndependentCodeReviewer(
            (messages, tools) -> new ModelResponse("",
                List.of(new ToolCall("r1", "submit_code_review",
                    Map.of("verdict", "REFACTOR", "issues",
                        List.of("OrderService 与 RefundService 重复计算逻辑 -> 抽离公共方法"))))),
            null, PromptLibrary.standard(), () -> false);

        CompletionGate.Nudge reviewNudge = gate.evaluate(changed, List.of("mvnw test → exit 0"), List.of(), List.of(),
            false, cleanChanges, null, reviewer);
        assertNotNull(reviewNudge);
        assertTrue(reviewNudge.reason().contains("独立代码精简审查"), reviewNudge.reason());

        // 第三步：模型按建议修改了代码，但还没重跑测试就想直接交差 -> 必须拦住重跑验证！
        gate.recordOutcome(List.of("src/main/OrderService.java"), List.of());
        CompletionGate.Nudge reverifyNudge = gate.evaluate(changed, List.of("mvnw test → exit 0"), List.of(), List.of(),
            false, cleanChanges, null, reviewer);
        assertNotNull(reverifyNudge);
        assertTrue(reverifyNudge.reason().contains("尚未重新验证"), reverifyNudge.reason());

        // 第四步：重跑测试通过后干净收尾，不再死循环
        gate.recordOutcome(List.of(), List.of("mvnw test → exit 0"));
        assertNull(gate.evaluate(changed, List.of("mvnw test → exit 0"), List.of(), List.of(), false, cleanChanges,
            null, reviewer));
    }

    @Test
    void changeAndPassingCheckFromOneToolOutcomeStillRequireIndependentVerification() {
        CompletionGate gate = new CompletionGate(true, "修复解析器");
        Set<String> changed = Set.of("src/main/Parser.java");

        gate.recordOutcome(changed, List.of("mvnw test → exit 0"));

        CompletionGate.Nudge nudge = gate.evaluate(changed, List.of("mvnw test → exit 0"), List.of(), List.of());

        assertNotNull(nudge);
        assertTrue(nudge.reason().contains("重跑测试"), nudge.reason());
    }

    @Test
    void baselinePassingCheckCannotVerifyCodeChangedDuringContinuation() {
        CompletionGate gate = new CompletionGate(true, "修复解析器");
        List<String> priorCheck = List.of("mvnw test → exit 0");
        gate.baseline(priorCheck);

        gate.recordOutcome(List.of("src/main/Parser.java"), List.of());

        CompletionGate.Nudge nudge = gate.evaluate(Set.of("src/main/Parser.java"), priorCheck, List.of(), List.of());

        assertNotNull(nudge);
        assertTrue(nudge.reason().contains("尚未重新验证"), nudge.reason());
    }

    @Test
    void exhaustedVerificationRemindersDistinguishMissingVerificationFromFailedVerification() {
        CompletionGate missingGate = new CompletionGate(true, "修复解析器");
        Set<String> changed = Set.of("src/main/Parser.java");

        assertFalse(missingGate.evaluate(changed, List.of(), List.of(), List.of()).halt());
        assertFalse(missingGate.evaluate(changed, List.of(), List.of(), List.of()).halt());
        CompletionGate.Nudge missingStop = missingGate.evaluate(changed, List.of(), List.of(), List.of());

        assertNotNull(missingStop);
        assertTrue(missingStop.halt());
        assertEquals(CompletionGate.HaltKind.VERIFICATION_MISSING, missingStop.haltKind());
        assertTrue(missingStop.reason().contains("提醒上限"), missingStop.reason());

        CompletionGate failedGate = new CompletionGate(true, "修复解析器");
        List<String> failedChecks = List.of("mvn -q test → exit 1");
        assertFalse(failedGate.evaluate(changed, failedChecks, List.of(), List.of()).halt());
        assertFalse(failedGate.evaluate(changed, failedChecks, List.of(), List.of()).halt());
        CompletionGate.Nudge failedStop = failedGate.evaluate(changed, failedChecks, List.of(), List.of());

        assertNotNull(failedStop);
        assertTrue(failedStop.halt());
        assertEquals(CompletionGate.HaltKind.VERIFICATION_FAILED, failedStop.haltKind());
    }

    @Test
    void missingLintBinaryDoesNotHardBlockDeliveryUnderRetryPolicy(@org.junit.jupiter.api.io.TempDir Path root)
        throws Exception {
        Files.writeString(root.resolve("package.json"), "{\"scripts\":{\"lint\":\"eslint .\"}}");
        LintRunner missingRunner = (workspace, command, timeout) -> new LintRunner.LintResult(127,
            "sh: eslint: command not found", false, true);
        LintGate lint = new LintGate(true, missingRunner, LintGate.FailurePolicy.RETRY);
        CompletionGate gate = new CompletionGate(true, "修复解析器", lint);
        Set<String> changed = Set.of("src/main/Parser.java");
        List<String> checks = List.of("mvnw test → exit 0");
        gate.recordOutcome(changed, List.of());
        gate.recordOutcome(List.of(), checks);

        CompletionGate.Nudge nudge = gate.evaluate(changed, checks, List.of(), List.of(), true, Map.of(), root, null);
        assertNull(nudge, "本机缺 lint 二进制不属于用户代码出错，不应硬阻断已验证交付");
        assertFalse(lint.releaseSummary().isBlank());
        assertFalse(lint.releaseSummary().contains("[lint 修正指令]"), "面向用户的摘要不得泄漏内部模型指令");
    }

    @Test
    void evaluateUnderPressureStillHaltsWhenCodeChangedAfterBaselineFailure() {
        CompletionGate gate = new CompletionGate(true, "修复解析器", LintGate.disabled());
        List<String> baselineChecks = List.of("mvnw test → exit 1");
        gate.baseline(baselineChecks);
        Set<String> changed = Set.of("src/main/Parser.java");
        gate.recordOutcome(changed, List.of());

        CompletionGate.Nudge nudge = gate.evaluateUnderPressure(changed, baselineChecks, null, null);

        assertNotNull(nudge, "存在基线失败记录但本轮改过代码未重跑验证时，高压兜底不得误放行");
        assertTrue(nudge.halt());
        assertEquals(CompletionGate.HaltKind.VERIFICATION_MISSING, nudge.haltKind());
    }

    @Test
    void passingBuildFollowedByFailingTestInvalidatesCurrentVersionAndHaltsAsFailed() {
        CompletionGate gate = new CompletionGate(true, "修复解析器", LintGate.disabled());
        Set<String> changed = Set.of("src/main/Parser.java");
        gate.recordOutcome(changed, List.of());
        gate.recordOutcome(List.of(), List.of("mvn compile → exit 0"));
        gate.recordOutcome(List.of(), List.of("mvn test → exit 1"));

        List<String> checks = List.of("mvn compile → exit 0", "mvn test → exit 1");
        assertFalse(gate.isVerifiedDelivery(changed, checks), "先编译通过后单测失败不得视为已验证交付");

        CompletionGate.Nudge pressure = gate.evaluateUnderPressure(changed, checks, null, null);
        assertNotNull(pressure, "高压兜底不得放行当前版本单测失败的改动");
        assertTrue(pressure.halt());
        assertEquals(CompletionGate.HaltKind.VERIFICATION_FAILED, pressure.haltKind());

        assertFalse(gate.evaluate(changed, checks, List.of(), List.of()).halt());
        assertFalse(gate.evaluate(changed, checks, List.of(), List.of()).halt());
        CompletionGate.Nudge stopped = gate.evaluate(changed, checks, List.of(), List.of());
        assertNotNull(stopped);
        assertTrue(stopped.halt());
        assertEquals(CompletionGate.HaltKind.VERIFICATION_FAILED, stopped.haltKind());
    }

    @Test
    void mixedBatchOutcomeDoesNotSwallowFailureAndRecoversAfterCleanPass() {
        CompletionGate gate = new CompletionGate(true, "修复解析器", LintGate.disabled(), false, false);
        Set<String> changed = Set.of("src/main/Parser.java");
        gate.recordOutcome(changed, List.of());
        gate.recordOutcome(List.of(), List.of("mvn compile → exit 0", "mvn test → exit 1"));

        List<String> mixed = List.of("mvn compile → exit 0", "mvn test → exit 1");
        assertFalse(gate.isVerifiedDelivery(changed, mixed), "同批混合通过与失败时绝不能静默吞掉失败");
        CompletionGate.Nudge nudge = gate.evaluate(changed, mixed, List.of(), List.of());
        assertNotNull(nudge);

        gate.recordOutcome(changed, List.of());
        gate.recordOutcome(List.of(), List.of("mvn test → exit 0"));
        List<String> recovered = List.of("mvn compile → exit 0", "mvn test → exit 1", "mvn test → exit 0");
        assertTrue(gate.isVerifiedDelivery(changed, recovered));
        assertNull(gate.evaluate(changed, recovered, List.of(), List.of()));
    }

    @Test
    void baselineFailureWithoutCodeEditStillHaltsAsVerificationFailed() {
        CompletionGate gate = new CompletionGate(true, "修复解析器", LintGate.disabled());
        List<String> priorFailed = List.of("mvnw test → exit 1");
        gate.baseline(priorFailed);
        // 即使续跑期间执行了只读/无关工具触发过空 outcome，也不得丢失基线失败状态
        gate.recordOutcome(List.of(), List.of());

        Set<String> changed = Set.of("src/main/Parser.java");
        CompletionGate.Nudge nudge = gate.evaluate(changed, priorFailed, List.of(), List.of());
        assertNotNull(nudge, "续跑继承失败检查且未修复时绝不可放行为已完成");
        assertTrue(nudge.halt());
        assertEquals(CompletionGate.HaltKind.VERIFICATION_FAILED, nudge.haltKind());

        CompletionGate.Nudge pressure = gate.evaluateUnderPressure(changed, priorFailed, null, null);
        assertNotNull(pressure);
        assertTrue(pressure.halt());
        assertEquals(CompletionGate.HaltKind.VERIFICATION_FAILED, pressure.haltKind());
    }

    @Test
    void scratchOnlyOrDocOnlyChangesDoNotCountAsVerifiedDelivery() {
        CompletionGate gate = new CompletionGate(true, "更新模块", LintGate.disabled());
        assertFalse(gate.isVerifiedDelivery(Set.of(".tmp-verify/a.java", "config.bak"), List.of()),
            "仅改动临时/备份文件不得被认定为已验证交付");
        assertFalse(gate.isVerifiedDelivery(Set.of("README.md"), List.of()), "仅改文档无验证检查不得绕过未完成计划");
        assertNull(VerificationCheck.scratchToken("/"), "纯分隔符路径不得触发数组越界");
        assertFalse(SourceFiles.isProductionSource(".tmp-verify/Foo.java"), "临时目录中的源码不应作为生产源码进入 LintGate");
    }

    @Test
    void lintPassPolicyNeverEscalatesToBlockedAndDistinguishesTamperingFromRepeatStop(
        @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/app.js"), "export const x = 86400;\n");
        Files.writeString(root.resolve("package.json"), "{\"scripts\":{\"lint\":\"node lint.js\"}}");
        LintRunner failingRunner = (workspace, command, timeout) -> new LintRunner.LintResult(1,
            "src/app.js:1 error 魔法值 86400\n", false, true);

        LintGate passLint = new LintGate(true, failingRunner, LintGate.FailurePolicy.PASS);
        CompletionGate passGate = new CompletionGate(true, "修复功能", passLint, false, false);
        Set<String> changed = Set.of("src/app.js");
        List<String> checks = List.of("npm test → exit 0");
        passGate.recordOutcome(changed, List.of());
        passGate.recordOutcome(List.of(), checks);
        // 连续多次评估后 FailurePolicy.PASS 仍不得升级为 BLOCKED
        for (int i = 0; i < 4; i++) {
            assertNull(passGate.evaluate(changed, checks, List.of(), List.of(), false, Map.of(), root, null));
        }

        // FailurePolicy.STOP 重复超限时映射为 LINT_STOP，而非配置篡改对应的 LINT_BLOCKED
        LintGate stopLint = new LintGate(true, failingRunner, LintGate.FailurePolicy.STOP);
        CompletionGate stopGate = new CompletionGate(true, "修复功能", stopLint, false, false);
        stopGate.recordOutcome(changed, List.of());
        stopGate.recordOutcome(List.of(), checks);
        stopLint.feedbackAfterEdit(root, changed);
        stopLint.feedbackAfterEdit(root, changed);
        CompletionGate.Nudge repeatStop =
            stopGate.evaluate(changed, checks, List.of(), List.of(), false, Map.of(), root, null);
        assertNotNull(repeatStop);
        assertEquals(CompletionGate.HaltKind.LINT_STOP, repeatStop.haltKind(),
            "普通 lint 重复超限应映射为 LINT_STOP 而非 LINT_BLOCKED");

        // 新增抑制注释属于完整性违规，映射为 LINT_BLOCKED
        LintGate tamperLint = new LintGate(true, failingRunner, LintGate.FailurePolicy.RETRY);
        tamperLint.setOriginalText(path -> "export const x = 1;\n");
        Files.writeString(root.resolve("src/app.js"), "export const x = 86400; // eslint-disable-next-line\n");
        CompletionGate tamperGate = new CompletionGate(true, "修复功能", tamperLint, false, false);
        tamperGate.recordOutcome(changed, List.of());
        tamperGate.recordOutcome(List.of(), checks);
        CompletionGate.Nudge tamperStop =
            tamperGate.evaluate(changed, checks, List.of(), List.of(), false, Map.of(), root, null);
        assertNotNull(tamperStop);
        assertEquals(CompletionGate.HaltKind.LINT_BLOCKED, tamperStop.haltKind());
    }

    @Test
    void exhaustedActionReminderAllowsConfirmedReplyInsteadOfBlocking() {
        CompletionGate gate = new CompletionGate(true, "修复解析器中的空输入错误");

        assertFalse(gate.evaluate(Set.of(), List.of(), List.of(), List.of()).halt());
        assertNull(gate.evaluate(Set.of(), List.of(), List.of(), List.of()));
    }

    @Test
    void passingIndependentCodeReviewWithPassingTestsAndCompletePlanSkipsDuplicateSelfReview() {
        CompletionGate gate = new CompletionGate(true, "实现订单与退款服务");
        Set<String> changed = Set.of("src/main/OrderService.java", "src/main/RefundService.java");
        Map<String, TextChange> cleanChanges =
            Map.of("src/main/OrderService.java", new TextChange(null, "class OrderService {}\n"),
                "src/main/RefundService.java", new TextChange(null, "class RefundService {}\n"));
        gate.recordOutcome(changed, List.of());
        gate.recordOutcome(List.of(), List.of("mvnw test → exit 0"));

        IndependentCodeReviewer passingReviewer = new IndependentCodeReviewer(
            (messages, tools) -> new ModelResponse("",
                List.of(new ToolCall("r1", "submit_code_review", Map.of("verdict", "PASS", "issues", List.of())))),
            null, PromptLibrary.standard(), () -> false);

        assertNull(gate.evaluate(changed, List.of("mvnw test → exit 0"),
            List.of(new PlanItem("完成服务", PlanItem.COMPLETED)), List.of(), false, cleanChanges, null, passingReviewer));
    }

    @Test
    void planProgressAppearsInReviewPrompt() {
        CompletionGate gate = new CompletionGate(true, "做三件事");
        List<PlanItem> plan = List.of(new PlanItem("第一步", PlanItem.COMPLETED), new PlanItem("第二步", PlanItem.PENDING));

        CompletionGate.Nudge nudge =
            gate.evaluate(Set.of("src/A.java"), List.of("mvnw test → exit 0"), plan, List.of("第二步"));

        assertNotNull(nudge);
        assertTrue(nudge.prompt().contains("1/2"), nudge.prompt());
        assertTrue(nudge.prompt().contains("第二步"), nudge.prompt());
    }

    @Test
    void boundaryHardeningGoalRequiresBoundaryTestsAndReverificationBoundedToOnce() {
        CompletionGate gate = new CompletionGate(true, "完善字符串解析器的边界情况与鲁棒性");
        Map<String, TextChange> cleanChanges = Map.of("src/main/Parser.java",
            new TextChange("class Parser {}\n", "class Parser { int parse() { return 0; } }\n"));

        gate.recordOutcome(List.of("src/main/Parser.java"), List.of());
        gate.recordOutcome(List.of(), List.of("mvnw test → exit 0"));

        // 只改了生产代码没补单测 -> 证据门拦截一次
        CompletionGate.Nudge evidenceNudge = gate.evaluate(Set.of("src/main/Parser.java"),
            List.of("mvnw test → exit 0"), List.of(), List.of(), true, cleanChanges, null, null, "边界情况已全部处理完毕！");
        assertNotNull(evidenceNudge);
        assertTrue(evidenceNudge.reason().contains("硬证据不足"), evidenceNudge.reason());
        assertTrue(evidenceNudge.prompt().contains("边界单元测试"), evidenceNudge.prompt());

        // 模型补了单测文件但漏跑测试 -> dirty check 拦住要求跑通新单测
        Set<String> withTest = Set.of("src/main/Parser.java", "src/test/ParserTest.java");
        gate.recordOutcome(List.of("src/test/ParserTest.java"), List.of());
        CompletionGate.Nudge reverify = gate.evaluate(withTest, List.of("mvnw test → exit 0"), List.of(), List.of(),
            true, cleanChanges, null, null, "已补齐边界单测。");
        assertNotNull(reverify);
        assertTrue(reverify.reason().contains("尚未重新验证"), reverify.reason());

        // 跑通测试后放行，绝不无限循环
        gate.recordOutcome(List.of(), List.of("mvnw test → exit 0"));
        assertNull(gate.evaluate(withTest, List.of("mvnw test → exit 0"), List.of(), List.of(), true, cleanChanges,
            null, null, "已补齐边界单测并验证通过。"));
    }

    @Test
    void retryAsksForAStyleFixOnlyAfterTestsPassAndThenReleases() throws Exception {
        Path root = Files.createTempDirectory("lint-retry");
        Files.writeString(root.resolve("package.json"), "{\"scripts\":{\"lint\":\"node lint.js\"}}");
        LintRunner runner = (workspace, command, timeout) -> new LintRunner.LintResult(1,
            "src/main/Order.java:2 error 魔法值 86400\n", false, true);
        LintGate lint = new LintGate(true, runner, LintGate.FailurePolicy.RETRY);
        CompletionGate gate = new CompletionGate(true, "修复订单状态", lint);
        gate.recordOutcome(List.of(), List.of("mvnw test → exit 0"));
        Set<String> changed = Set.of("src/main/Order.java");
        List<String> checks = List.of("mvnw test → exit 0");

        CompletionGate.Nudge first = gate.evaluate(changed, checks, List.of(), List.of(), false, Map.of(), root, null);
        assertNotNull(first);
        assertTrue(!first.halt());
        assertTrue(first.prompt().contains("86400"), first.prompt());

        assertNotNull(gate.evaluate(changed, checks, List.of(), List.of(), false, Map.of(), root, null));
        CompletionGate.Nudge third = gate.evaluate(changed, checks, List.of(), List.of(), false, Map.of(), root, null);
        if (third != null) {
            assertTrue(!third.halt(), third.reason());
        }
        assertTrue(lint.releaseNote().contains("到上限"), lint.releaseNote());
    }

    @Test
    void retryDoesNotReleaseWhenTheCodeWasNeverVerified() throws Exception {
        Path root = Files.createTempDirectory("lint-retry-unverified");
        Files.writeString(root.resolve("package.json"), "{\"scripts\":{\"lint\":\"node lint.js\"}}");
        LintRunner runner = (workspace, command, timeout) -> new LintRunner.LintResult(1,
            "src/main/Order.java:2 error 魔法值 86400\n", false, true);
        CompletionGate gate =
            new CompletionGate(true, "修复订单状态", new LintGate(true, runner, LintGate.FailurePolicy.RETRY));

        Set<String> changed = Set.of("src/main/Order.java");
        CompletionGate.Nudge first =
            gate.evaluate(changed, List.of(), List.of(), List.of(), false, Map.of(), root, null);
        assertNotNull(first);
        assertTrue(!first.halt());
        assertTrue(first.reason().contains("未验证"), first.reason());

        gate.evaluate(changed, List.of(), List.of(), List.of(), false, Map.of(), root, null);
        CompletionGate.Nudge blocked =
            gate.evaluate(changed, List.of(), List.of(), List.of(), false, Map.of(), root, null);
        assertNotNull(blocked);
        assertTrue(blocked.halt(), blocked.reason());
        assertTrue(blocked.reason().contains("不能放行"), blocked.reason());
    }

    @Test
    void retryStillHaltsWhenTheLintRulesAreEdited() throws Exception {
        Path root = Files.createTempDirectory("lint-retry-tamper");
        Files.writeString(root.resolve("package.json"), "{\"scripts\":{\"lint\":\"node lint.js\"}}");
        Files.createDirectories(root.resolve(".pilot"));
        Files.writeString(root.resolve(".pilot/settings.json"), "{\"quality\":{\"command\":\"exit 0\"}}");
        LintRunner runner = (workspace, command, timeout) -> new LintRunner.LintResult(0, "", false, true);
        CompletionGate gate =
            new CompletionGate(true, "修复订单状态", new LintGate(true, runner, LintGate.FailurePolicy.RETRY));

        CompletionGate.Nudge nudge = gate.evaluate(Set.of(".pilot/settings.json"), List.of("mvnw test → exit 0"),
            List.of(), List.of(), false, Map.of(), root, null);
        assertNotNull(nudge);
        assertTrue(nudge.halt(), nudge.reason());
        assertTrue(nudge.prompt().contains("被改过"), nudge.prompt());
    }

    @Test
    void leftoverScratchFilesCreatedDuringRunPromptCleanupOnceWithoutDirtyingPassingTests() throws Exception {
        Path root = Files.createTempDirectory("scratch-hygiene");
        Files.createDirectories(root.resolve(".tmp-verify"));
        Path tmpFile = root.resolve(".tmp-verify/AgentLoop.java");
        Files.writeString(tmpFile, "class AgentLoop {}\n");
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/AgentLoop.java"), "class AgentLoop {}\n");

        CompletionGate gate = new CompletionGate(true, "修复 AgentLoop.java 的超时处理");
        gate.recordOutcome(List.of("src/AgentLoop.java", ".tmp-verify/AgentLoop.java"), List.of());
        gate.recordOutcome(List.of(), List.of("mvnw test → exit 0"));

        Set<String> changed = Set.of("src/AgentLoop.java", ".tmp-verify/AgentLoop.java");
        CompletionGate.Nudge nudge =
            gate.evaluate(changed, List.of("mvnw test → exit 0"), List.of(), List.of(), true, Map.of(), root, null);
        assertNotNull(nudge, "遗留 .tmp-verify 临时文件应提醒清理");
        assertFalse(nudge.halt());
        assertTrue(nudge.reason().contains("临时文件"), nudge.reason());
        assertTrue(nudge.prompt().contains(".tmp-verify/AgentLoop.java"), nudge.prompt());

        // 清理临时文件后不使已通过的测试变脏，且能干净放行
        Files.delete(tmpFile);
        gate.recordOutcome(List.of(".tmp-verify/AgentLoop.java"), List.of());
        assertNull(gate.evaluate(Set.of("src/AgentLoop.java"), List.of("mvnw test → exit 0"), List.of(), List.of(),
            true, Map.of(), root, null));
    }

    @Test
    void scratchCheckIgnoresAlreadyDeletedOrGoalRequestedFilesAndSupportsWindowsSeparators() throws Exception {
        Path root = Files.createTempDirectory("scratch-hygiene-edge");
        // 1. 磁盘上已不存在的临时文件不应误报
        CompletionGate deletedGate = new CompletionGate(true, "修复构建脚本");
        assertNull(deletedGate.evaluate(Set.of(".tmp-verify/gone.java"), List.of("mvnw test → exit 0"), List.of(),
            List.of(), true, Map.of(), root, null));

        // 2. 用户目标明确要求生成 .bak 文件时不应误报
        Files.writeString(root.resolve("config.bak"), "backup\n");
        CompletionGate requestedGate = new CompletionGate(true, "生成 config.bak 备份文件");
        assertNull(requestedGate.evaluate(Set.of("config.bak"), List.of("mvnw test → exit 0"), List.of(), List.of(),
            true, Map.of(), root, null));

        // 3. Windows 分隔符路径同样识别临时目录段与备份后缀
        assertEquals(".tmp-verify", CompletionGate.scratchToken(".tmp-verify\\AgentLoop.java"));
        assertEquals(".pilot-tmp", CompletionGate.scratchToken(".pilot-tmp\\scan-style.py"));
        assertEquals(".scratch", CompletionGate.scratchToken(".scratch\\probe.py"));
        assertEquals(".bak", CompletionGate.scratchToken("src\\main\\App.java.bak"));
        assertNull(CompletionGate.scratchToken("src/main/Template.java"));
    }

    @Test
    void pilotTmpCreationAndDeletionAfterPassingTestsDoNotInvalidateVerification(
        @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/Service.java"), "class Service {}\n");

        CompletionGate gate = new CompletionGate(true, "修复 Service.java 的校验逻辑", LintGate.disabled(), false, false);
        gate.recordOutcome(List.of("src/Service.java"), List.of());
        gate.recordOutcome(List.of(), List.of("mvn test → exit 0"));

        // 跑通测试后创建并删除 .pilot-tmp 临时脚本，不得把当前版本标脏或触发 VERIFICATION_MISSING
        Files.createDirectories(root.resolve(".pilot-tmp"));
        Path scanScript = root.resolve(".pilot-tmp/scan-style.py");
        Files.writeString(scanScript, "print('ok')\n");
        gate.recordOutcome(List.of(".pilot-tmp/scan-style.py"), List.of());
        Files.delete(scanScript);
        gate.recordOutcome(List.of(".pilot-tmp/scan-style.py"), List.of());

        Set<String> changed = Set.of("src/Service.java", ".pilot-tmp/scan-style.py");
        List<String> checks = List.of("mvn test → exit 0");
        assertTrue(gate.isVerifiedDelivery(changed, checks), "删除 .pilot-tmp 临时脚本不应使已通过的测试失效");
        assertNull(gate.evaluateUnderPressure(changed, checks, root, null),
            "高压门禁不应因 .pilot-tmp 误触发 VERIFICATION_MISSING");
        assertNull(gate.evaluate(changed, checks, List.of(), List.of(), false, Map.of(), root, null));
        assertFalse(SourceFiles.isProductionSource(".pilot-tmp/scan-style.py"));
        assertFalse(VerificationCheck.touchesVerifiableCode(List.of(".pilot-tmp/scan-style.py", ".scratch/probe.py")));

        // 若 .pilot-tmp 下仍有残留文件留在磁盘，应恰好提醒清理一次，且不误判为未验证
        Path leftover = root.resolve(".pilot-tmp/leftover.py");
        Files.writeString(leftover, "print('leftover')\n");
        gate.recordOutcome(List.of(".pilot-tmp/leftover.py"), List.of());
        Set<String> withLeftover = Set.of("src/Service.java", ".pilot-tmp/leftover.py");
        assertTrue(gate.isVerifiedDelivery(withLeftover, checks), "残留 .pilot-tmp 文件不应标脏已通过的测试");
        assertNull(gate.evaluateUnderPressure(withLeftover, checks, root, null));

        CompletionGate.Nudge cleanup =
            gate.evaluate(withLeftover, checks, List.of(), List.of(), false, Map.of(), root, null);
        assertNotNull(cleanup, "遗留 .pilot-tmp/leftover.py 应提醒清理一次");
        assertFalse(cleanup.halt());
        assertEquals(CompletionGate.HaltKind.NONE, cleanup.haltKind());
        assertEquals(1, cleanup.attempt());
        assertEquals(1, cleanup.max());
        assertTrue(cleanup.reason().contains("临时文件"), cleanup.reason());
        assertTrue(cleanup.prompt().contains(".pilot-tmp/leftover.py"), cleanup.prompt());

        // 提醒上限为一次，再次收尾放行且不会退化为 VERIFICATION_MISSING
        assertNull(gate.evaluate(withLeftover, checks, List.of(), List.of(), false, Map.of(), root, null));
    }

    @Test
    void readOnlySessionSkipsActionNudgeEvenWhenGoalHasActionVerbs() {
        CompletionGate planGate =
            new CompletionGate(true, "修复登录模块 bug 并重构 AuthService.java", LintGate.disabled(), true);
        assertNull(planGate.evaluate(Set.of(), List.of(), List.of(), List.of()), "显式只读/plan 模式下即使目标含修复/重构动词，也不应催促修改文件");

        CompletionGate actGate =
            new CompletionGate(true, "修复登录模块 bug 并重构 AuthService.java", LintGate.disabled(), false);
        CompletionGate.Nudge nudge = actGate.evaluate(Set.of(), List.of(), List.of(), List.of());
        assertNotNull(nudge, "act 模式下实现类目标无改动仍应催促动手");
        assertTrue(nudge.reason().contains("无任何改动"), nudge.reason());
    }

    @Test
    void metadataOnlyChangesDoNotRequireBuildVerification() {
        for (String file : List.of(".gitignore", ".editorconfig", ".env.example", "LICENSE", "docs/data.csv")) {
            CompletionGate gate = new CompletionGate(true, "更新仓库配置文件");
            CompletionGate.Nudge nudge = gate.evaluate(Set.of(file), List.of(), List.of(), List.of());
            assertNotNull(nudge, file);
            assertTrue(nudge.reason().contains("自审"), file + ": " + nudge.reason());
        }
    }

    @Test
    void disablingSelfReviewCompletesVerifiedEditsAndReadonlyResearchInOnePass() {
        CompletionGate codeGate = new CompletionGate(true, "修复登录接口", LintGate.disabled(), false, false);
        assertNotNull(codeGate.evaluate(Set.of("src/Auth.java"), List.of(), List.of(), List.of()), "未验证的代码改动仍须拦截");
        assertNull(codeGate.evaluate(Set.of("src/Auth.java"), List.of("mvn test → exit 0"), List.of(), List.of()),
            "通过验证后关闭自审时应直接交付，不再撤回草稿重跑");

        CompletionGate docGate = new CompletionGate(true, "更新文档", LintGate.disabled(), false, false);
        assertNull(docGate.evaluate(Set.of("README.md"), List.of(), List.of(), List.of()), "纯文档改动关闭自审时直接放行");

        CompletionGate researchGate = new CompletionGate(true, "梳理调用链", LintGate.disabled(), true, false);
        researchGate.countToolCall();
        researchGate.countToolCall();
        assertNull(researchGate.evaluate(Set.of(), List.of(), List.of(), List.of()), "只读调研关闭自审时直接放行");
    }

    @Test
    void dynamicSupplierEnablesGateMidRunAndIndependentReviewSkipsPlanAndActionNudges() {
        AtomicBoolean active = new AtomicBoolean(false);
        CompletionGate gate = new CompletionGate(active::get, "修复登录接口并跑通单测", LintGate.disabled(), false, false);
        List<PlanItem> plan = List.of(new PlanItem("补齐单测", PlanItem.PENDING));

        assertNull(gate.evaluate(Set.of("src/Auth.java"), List.of(), plan, List.of("补齐单测")), "默认关闭时直接放行，不催补计划或测试");

        active.set(true);
        assertNull(gate.evaluate(Set.of(), List.of(), plan, List.of("补齐单测"), true),
            "Goal 独立核验模式下不按未勾计划或动词启发式提前打断，交由 GoalExecutionPolicy 核验");
        CompletionGate.Nudge verify = gate.evaluate(Set.of("src/Auth.java"), List.of(), plan, List.of("补齐单测"), true);
        assertNotNull(verify, "Goal 模式下代码改动未验证仍须拦截");
        assertTrue(verify.reason().contains("未验证"), verify.reason());
    }

    @Test
    void nestedSandboxFailureDoesNotPolluteCurrentVersionPassingCheck() {
        Set<String> changed = Set.of("src/main/Parser.java");
        List<String> checks = List.of("mvn compile → exit 0", "mvn test → exit 1");

        // 场景一：先通过编译/定向验证，后续全量测试命中嵌套 OS 沙箱失败 -> 不得污染当前版本为失败
        CompletionGate passThenSandbox = new CompletionGate(true, "修复解析器", LintGate.disabled(), false, false);
        passThenSandbox.recordOutcome(changed, List.of());
        passThenSandbox.recordOutcome(List.of(), List.of("mvn compile → exit 0"));
        passThenSandbox.recordOutcome(List.of(), List.of("mvn test → exit 1"), true);

        assertTrue(passThenSandbox.isVerifiedDelivery(changed, checks), "已有当前版本合格通过验证时，嵌套沙箱失败不应污染验证状态");
        assertNull(passThenSandbox.evaluateUnderPressure(changed, checks, null, null));
        assertNull(passThenSandbox.evaluate(changed, checks, List.of(), List.of()));

        // 场景二：先命中嵌套 OS 沙箱失败，随后补跑定向单测通过 -> 干净放行
        List<String> sandboxThenPassChecks = List.of("mvn test → exit 1", "mvn -Dtest=ParserTest test → exit 0");
        CompletionGate sandboxThenPass = new CompletionGate(true, "修复解析器", LintGate.disabled(), false, false);
        sandboxThenPass.recordOutcome(changed, List.of());
        sandboxThenPass.recordOutcome(List.of(), List.of("mvn test → exit 1"), true);
        sandboxThenPass.recordOutcome(List.of(), List.of("mvn -Dtest=ParserTest test → exit 0"), false);

        assertTrue(sandboxThenPass.isVerifiedDelivery(changed, sandboxThenPassChecks));
        assertNull(sandboxThenPass.evaluateUnderPressure(changed, sandboxThenPassChecks, null, null));
        assertNull(sandboxThenPass.evaluate(changed, sandboxThenPassChecks, List.of(), List.of()));
    }

    @Test
    void nestedSandboxFailureAloneStillRequiresRealPassingCheckAndHaltsAsMissingNotFailed() {
        CompletionGate gate = new CompletionGate(true, "修复解析器", LintGate.disabled(), false, false);
        Set<String> changed = Set.of("src/main/Parser.java");
        List<String> sandboxOnlyChecks = List.of("mvn test → exit 1");

        gate.recordOutcome(changed, List.of());
        gate.recordOutcome(List.of(), sandboxOnlyChecks, true);

        assertFalse(gate.isVerifiedDelivery(changed, sandboxOnlyChecks), "仅有嵌套沙箱失败而无真实通过检查时绝不可放行");

        CompletionGate.Nudge pressure = gate.evaluateUnderPressure(changed, sandboxOnlyChecks, null, null);
        assertNotNull(pressure);
        assertTrue(pressure.halt());
        assertEquals(CompletionGate.HaltKind.VERIFICATION_MISSING, pressure.haltKind(),
            "嵌套沙箱受阻且无通过检查时应归类为缺少验证而非代码测试失败");

        CompletionGate.Nudge first = gate.evaluate(changed, sandboxOnlyChecks, List.of(), List.of());
        assertNotNull(first);
        assertFalse(first.halt());
        assertTrue(first.reason().contains("未验证"), first.reason());
        assertFalse(first.prompt().contains("早于最近一次代码修改"), first.prompt());

        assertFalse(gate.evaluate(changed, sandboxOnlyChecks, List.of(), List.of()).halt());
        CompletionGate.Nudge exhausted = gate.evaluate(changed, sandboxOnlyChecks, List.of(), List.of());
        assertNotNull(exhausted);
        assertTrue(exhausted.halt());
        assertEquals(CompletionGate.HaltKind.VERIFICATION_MISSING, exhausted.haltKind());
    }

    @Test
    void nestedSandboxFailureCannotClearDirtyFlagOrMaskRealCodeFailure() {
        Set<String> changed = Set.of("src/main/Parser.java");

        // 1. 嵌套沙箱失败绝不能掩盖之前已发生的真实代码失败
        CompletionGate realFailGate = new CompletionGate(true, "修复解析器", LintGate.disabled(), false, false);
        realFailGate.recordOutcome(changed, List.of());
        realFailGate.recordOutcome(List.of(), List.of("mvn -Dtest=ParserTest test → exit 1"), false);
        realFailGate.recordOutcome(List.of(), List.of("mvn test → exit 1"), true);

        List<String> bothFailed = List.of("mvn -Dtest=ParserTest test → exit 1", "mvn test → exit 1");
        CompletionGate.Nudge pressure = realFailGate.evaluateUnderPressure(changed, bothFailed, null, null);
        assertNotNull(pressure);
        assertEquals(CompletionGate.HaltKind.VERIFICATION_FAILED, pressure.haltKind());

        // 2. 改完新版本后，嵌套沙箱结果即使携带任意检查也不能清零 dirty 标记
        CompletionGate dirtyGate = new CompletionGate(true, "修复解析器", LintGate.disabled(), false, false);
        dirtyGate.recordOutcome(changed, List.of());
        dirtyGate.recordOutcome(List.of(), List.of("mvn compile → exit 0"), false);
        dirtyGate.recordOutcome(changed, List.of());
        dirtyGate.recordOutcome(List.of(), List.of("mvn compile → exit 0", "mvn test → exit 1"), true);

        List<String> staleChecks = List.of("mvn compile → exit 0", "mvn test → exit 1");
        assertFalse(dirtyGate.isVerifiedDelivery(changed, staleChecks), "嵌套沙箱结果不得清除最近修改后的 dirty 标记");
        CompletionGate.Nudge dirtyStop = dirtyGate.evaluateUnderPressure(changed, staleChecks, null, null);
        assertNotNull(dirtyStop);
        assertEquals(CompletionGate.HaltKind.VERIFICATION_MISSING, dirtyStop.haltKind());

        // 3. 命令输出正文伪造沙箱提示不会被豁免，仍按真实失败拦截
        String spoofed = "隔离：macOS Seatbelt\nERROR: 命令未成功完成（FAILED）\n输出:\n" + ToolResults.NESTED_SANDBOX_HINT_PREFIX;
        assertFalse(ToolResults.isNestedSandboxFailure(spoofed));
        CompletionGate spoofGate = new CompletionGate(true, "修复解析器", LintGate.disabled(), false, false);
        spoofGate.recordOutcome(changed, List.of());
        spoofGate.recordOutcome(List.of(), List.of("mvn compile → exit 0"), false);
        spoofGate.recordOutcome(List.of(), List.of("mvn test → exit 1"), ToolResults.isNestedSandboxFailure(spoofed));

        assertFalse(spoofGate.isVerifiedDelivery(changed, staleChecks));
        assertEquals(CompletionGate.HaltKind.VERIFICATION_FAILED,
            spoofGate.evaluateUnderPressure(changed, staleChecks, null, null).haltKind());
    }

    @Test
    void readOnlyPlanningAndConsultationGoalsAreNotPushedToAct() {
        for (String goal : List.of("如果让你来优化这个coding agent，你会怎么做？先规划不动手", "先规划，不动手", "先分析一下这个模块，不动手", "只给方案，优化权限架构",
            "如果让你来优化这个coding agent，你会怎么做？", "Optimize this agent, plan only and do not make any changes.")) {
            CompletionGate gate = new CompletionGate(true, goal);
            assertNull(gate.evaluate(Set.of(), List.of(), List.of(), List.of()), goal);
        }
        for (String actionGoal : List.of("别光说不动手，直接修复登录接口的空指针", "先规划一下再动手，优化首页加载性能")) {
            CompletionGate gate = new CompletionGate(true, actionGoal);
            CompletionGate.Nudge nudge = gate.evaluate(Set.of(), List.of(), List.of(), List.of());
            assertNotNull(nudge, actionGoal);
            assertTrue(nudge.reason().contains("动手"), actionGoal);
        }
    }

    @Test
    void dynamicReadOnlySupplierAndActNudgePromptPreventPhantomPreviousMessage() {
        AtomicBoolean readOnly = new AtomicBoolean(false);
        CompletionGate gate =
            new CompletionGate(() -> true, "优化这个模块，给我具体方案", LintGate.disabled(), readOnly::get, false);
        readOnly.set(true);
        assertNull(gate.evaluate(Set.of(), List.of(), List.of(), List.of()), "工作流锁定为只读后，收尾门不得再因动词启发式打回");

        CompletionGate actionGate = new CompletionGate(true, "修复登录接口的空指针");
        CompletionGate.Nudge nudge = actionGate.evaluate(Set.of(), List.of(), List.of(), List.of());
        assertNotNull(nudge);
        assertTrue(nudge.prompt().contains("尚未展示给用户"), nudge.prompt());
        assertTrue(nudge.prompt().contains("严禁"), nudge.prompt());
    }

    @Test
    void verificationNudgeAppendsRelatedTestHintsFromCodeGraphWithoutWeakeningGate(@TempDir Path root)
        throws IOException {
        Path source = root.resolve("src/main/java/demo/BillingEngine.java");
        Path testFile = root.resolve("src/test/java/demo/BillingEngineTest.java");
        Files.createDirectories(source.getParent());
        Files.createDirectories(testFile.getParent());
        Files.writeString(source, "package demo; public class BillingEngine { int calc() { return 1; } }\n");
        Files.writeString(testFile, "package demo; class BillingEngineTest { void ok() { new BillingEngine(); } }\n");

        CompletionGate gate = new CompletionGate(true, "修复计费逻辑", LintGate.disabled(), false, false);
        CompletionGate.Nudge nudge = gate.evaluate(Set.of("src/main/java/demo/BillingEngine.java"), List.of(),
            List.of(), List.of(), false, Map.of(), root, null);

        assertNotNull(nudge);
        assertFalse(nudge.halt());
        assertTrue(nudge.prompt().contains("src/test/java/demo/BillingEngineTest.java"), nudge.prompt());

        CompletionGate noWorkspaceGate = new CompletionGate(true, "修复计费逻辑", LintGate.disabled(), false, false);
        CompletionGate.Nudge withoutWorkspace =
            noWorkspaceGate.evaluate(Set.of("src/main/java/demo/BillingEngine.java"), List.of(), List.of(), List.of());
        assertNotNull(withoutWorkspace);
        assertFalse(withoutWorkspace.prompt().contains("关联候选测试"), withoutWorkspace.prompt());
    }

    @Test
    void browserRuntimeErrorsHardBlockCompletionAndPressureEvaluationAndInvalidateOnCodeEdit() {
        CompletionGate gate = new CompletionGate(true, "修复首页渲染", LintGate.disabled(), false, false);
        Set<String> changed = Set.of("frontend/src/App.tsx");
        List<String> unitPassed = List.of("npm test → exit 0");

        gate.recordOutcome(changed, List.of());
        gate.recordOutcome(List.of(), unitPassed);
        gate.recordBrowserRuntimeHealth(1, 0, 1, false);

        assertFalse(gate.isVerifiedDelivery(changed, unitPassed), "浏览器运行态报错时即使单测通过也不得认定为已验证交付");
        CompletionGate.Nudge pressure = gate.evaluateUnderPressure(changed, unitPassed, null, null);
        assertNotNull(pressure, "高压兜底不得放过当前版本未修复的浏览器运行态报错");
        assertTrue(pressure.halt());
        assertEquals(CompletionGate.HaltKind.VERIFICATION_FAILED, pressure.haltKind());
        assertTrue(pressure.prompt().contains("consoleErrors=1"), pressure.prompt());
        assertTrue(pressure.prompt().contains("layoutPassed=false"), pressure.prompt());

        // 有界催办最多 2 次，第 3 次硬停绝不死循环
        CompletionGate.Nudge nudge1 = gate.evaluate(changed, unitPassed, List.of(), List.of());
        assertNotNull(nudge1);
        assertFalse(nudge1.halt());
        assertTrue(nudge1.prompt().contains("consoleErrors=1"), nudge1.prompt());

        CompletionGate.Nudge nudge2 = gate.evaluate(changed, unitPassed, List.of(), List.of());
        assertNotNull(nudge2);
        assertFalse(nudge2.halt());

        CompletionGate.Nudge halt = gate.evaluate(changed, unitPassed, List.of(), List.of());
        assertNotNull(halt);
        assertTrue(halt.halt());
        assertEquals(CompletionGate.HaltKind.VERIFICATION_FAILED, halt.haltKind());

        // 改码修复后恢复健康，且再改码会使旧的浏览器通过记录自动失效
        CompletionGate recoverGate = new CompletionGate(true, "修复首页渲染", LintGate.disabled(), false, false);
        recoverGate.recordOutcome(changed, List.of());
        recoverGate.recordOutcome(List.of(), unitPassed);
        recoverGate.recordBrowserRuntimeHealth(0, 0, 0, true);
        assertTrue(recoverGate.hasCurrentBrowserHealthPass());
        assertNull(recoverGate.evaluate(changed, unitPassed, List.of(), List.of()));

        recoverGate.recordOutcome(changed, List.of());
        assertFalse(recoverGate.hasCurrentBrowserHealthPass(), "代码变更后旧的浏览器运行态通过记录必须自动失效");
    }

    @Test
    void e2eFailureHardBlocksAndConvergenceGuardHaltsOscillationAndStagnationImmediately() {
        // 1. E2E 失败阻断普通收尾与高压兜底，改码后旧 E2E 通过记录自动失效
        CompletionGate e2eGate = new CompletionGate(true, "实现订单创建端到端流程", LintGate.disabled(), false, false);
        Set<String> changed = Set.of("src/OrderController.java");
        List<String> unitPassed = List.of("mvn test → exit 0");

        e2eGate.recordOutcome(changed, List.of());
        e2eGate.recordOutcome(List.of(), unitPassed);
        e2eGate.recordE2eOutcome(true, "", "");
        assertTrue(e2eGate.hasCurrentE2ePass());

        e2eGate.recordOutcome(changed, List.of());
        assertFalse(e2eGate.hasCurrentE2ePass(), "代码变更后旧的 E2E 通过记录必须自动失效");
        e2eGate.recordOutcome(List.of(), unitPassed);
        e2eGate.recordE2eOutcome(false, "POST /api/orders 期望 201 实际 500", "e2e:order-500");

        assertFalse(e2eGate.isVerifiedDelivery(changed, unitPassed));
        CompletionGate.Nudge pressure = e2eGate.evaluateUnderPressure(changed, unitPassed, null, null);
        assertNotNull(pressure);
        assertTrue(pressure.halt());
        assertEquals(CompletionGate.HaltKind.VERIFICATION_FAILED, pressure.haltKind());

        // 2. A -> B -> A -> B 跨改码震荡触发 ConvergenceGuard 立即硬停
        CompletionGate oscGate = new CompletionGate(true, "修复订单与库存联动", LintGate.disabled(), false, false);
        oscGate.recordOutcome(changed, List.of());
        oscGate.recordOutcome(List.of(), unitPassed);
        oscGate.recordE2eOutcome(false, "订单校验失败", "sig-order");

        oscGate.recordOutcome(changed, List.of());
        oscGate.recordOutcome(List.of(), unitPassed);
        oscGate.recordE2eOutcome(false, "库存扣减失败", "sig-stock");

        oscGate.recordOutcome(changed, List.of());
        oscGate.recordOutcome(List.of(), unitPassed);
        oscGate.recordE2eOutcome(false, "订单校验失败", "sig-order");

        oscGate.recordOutcome(changed, List.of());
        oscGate.recordOutcome(List.of(), unitPassed);
        oscGate.recordE2eOutcome(false, "库存扣减失败", "sig-stock");

        assertEquals(ConvergenceGuard.Reason.OSCILLATION_CYCLE, oscGate.lastConvergenceVerdict().reason());
        CompletionGate.Nudge oscHalt = oscGate.evaluate(changed, unitPassed, List.of(), List.of());
        assertNotNull(oscHalt);
        assertTrue(oscHalt.halt(), "触发乒乓震荡环后必须立即熔断，不再浪费催办轮次");
        assertEquals(CompletionGate.HaltKind.VERIFICATION_FAILED, oscHalt.haltKind());
        assertTrue(oscHalt.reason().contains("乒乓震荡环"), oscHalt.reason());

        // 3. 通过 withConvergenceGuards 可独立注入 E2E 守卫确定性时钟：首次失败启动计时不误熔断，跨墙钟上限后的第二次失败立即熔断
        AtomicLong nanos = new AtomicLong(0L);
        CompletionGate timedGate = new CompletionGate(true, "修复接口", LintGate.disabled(), false, false)
            .withConvergenceGuards(new ConvergenceGuard(),
                new ConvergenceGuard(ConvergenceGuard.Config.forGate(2, 10, 2_000L), nanos::get));
        timedGate.recordOutcome(changed, List.of());
        timedGate.recordOutcome(List.of(), unitPassed);
        timedGate.recordE2eOutcome(false, "E2E 超时 #1", "e2e:timeout-1");
        assertEquals(ConvergenceGuard.Reason.CONTINUE, timedGate.lastConvergenceVerdict().reason());
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(3_000L));
        timedGate.recordE2eOutcome(false, "E2E 超时 #2", "e2e:timeout-2");
        assertEquals(ConvergenceGuard.Reason.WALL_CLOCK_EXCEEDED, timedGate.lastConvergenceVerdict().reason());
        CompletionGate.Nudge clockHalt = timedGate.evaluate(changed, unitPassed, List.of(), List.of());
        assertNotNull(clockHalt);
        assertTrue(clockHalt.halt());
        assertEquals(CompletionGate.HaltKind.VERIFICATION_FAILED, clockHalt.haltKind());
    }

    @Test
    void nullLayoutHealthDoesNotWhitewashLayoutFailureAndCleanObserveClearsRuntimeErrors() {
        Set<String> changed = Set.of("src/Page.tsx");
        List<String> unitPassed = List.of("npm test → exit 0");

        // 1. inspect(layout=true) 记下布局失败后，后续不带布局检查（layoutPass=null）的 observe/click 不得洗白
        CompletionGate gate = new CompletionGate(true, "修复页面布局与运行时错误", LintGate.disabled(), false, false);
        gate.recordOutcome(changed, List.of());
        gate.recordOutcome(List.of(), unitPassed);
        gate.recordBrowserRuntimeHealth(0, 0, 0, Boolean.FALSE);
        assertTrue(gate.hasBrowserRuntimeFailure());

        gate.recordBrowserRuntimeHealth(1, 0, 0, (Boolean)null);
        gate.recordBrowserRuntimeHealth(0, 0, 0, (Boolean)null);
        assertTrue(gate.hasBrowserRuntimeFailure(), "layoutPass=null 的干净 observe 绝不能洗白已记录的布局失败");
        assertNotNull(gate.evaluate(changed, unitPassed, List.of(), List.of()));

        gate.recordBrowserRuntimeHealth(0, 0, 0, Boolean.TRUE);
        assertFalse(gate.hasBrowserRuntimeFailure(), "重新执行 inspect(layout=true) 通过后才允许解除布局失败");
        assertNull(gate.evaluate(changed, unitPassed, List.of(), List.of()));

        // 2. AgentLoop 透传可空 layoutPass，并允许干净的 observe/snapshot 在同版本恢复瞬态运行态报错
        var loopRef = new AtomicReference<AgentLoop>();
        var turn = new AtomicInteger();
        var loop = new AgentLoop((messages, defs) -> {
            int step = turn.getAndIncrement();
            if (step == 0) {
                loopRef.get().recordBrowserRuntimeHealth(new BrowserTool.BrowserRuntimeHealth("observe",
                    "http://127.0.0.1:4173/", 1, 0, 0, null, false, false, "ok", "err", Instant.now()));
                return new ModelResponse("尝试收尾", List.of());
            }
            loopRef.get().recordBrowserRuntimeHealth(new BrowserTool.BrowserRuntimeHealth("observe",
                "http://127.0.0.1:4173/", 0, 0, 0, null, false, false, "ok", "clean", Instant.now()));
            return new ModelResponse("服务已恢复，页面零报错", List.of());
        }, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
            new AgentLoop.Config(6, 0, 4, AgentLoop.DEFAULT_SYSTEM_PROMPT, List::of, 60_000, true))
            .withSelfReview(false);
        loopRef.set(loop);

        AgentLoop.Result result = loop.run("检查页面健康状态", List.of(), ev -> {
        });
        assertFalse(result.failed(), "干净的 observe 信号应能恢复瞬态 consoleErrors，避免门禁死卡: " + result.failureCode());
        assertEquals(2, turn.get(), "第 1 轮应因 consoleErrors=1 被门禁阻断，第 2 轮干净 observe 后放行");
    }

    @Test
    void nudgesDeferredContinuationCommentaryEvenWhenStrictGateIsDisabled() {
        List<PlanItem> openPlan =
            List.of(new PlanItem("定位代码", PlanItem.COMPLETED), new PlanItem("实现非对称验签", PlanItem.IN_PROGRESS));
        List<String> openSteps = List.of("实现非对称验签");

        // 1. 默认关闭严格门禁时，口头说“当前还没有修改文件；我会继续完成改动”必须自动续推，不得直接结束
        CompletionGate gate =
            new CompletionGate(false, "帮我给网关加上 RS256/ES256 验签并跑测试", LintGate.disabled(), false, false);
        CompletionGate.Nudge first = gate.evaluate(Set.of(), List.of(), openPlan, openSteps, false, Map.of(), null,
            null, "当前还没有修改文件或运行测试；我会继续完成改动，并以测试结果报告通过或未完成项。");
        assertNotNull(first, "默认关闭严格门禁时，未调用工具却承诺继续执行必须自动续推");
        assertFalse(first.halt());
        assertEquals(1, first.attempt());
        assertTrue(first.prompt().contains("实现非对称验签"), first.prompt());

        // 2. 最多续推 2 次，第 3 次放行，避免死循环
        assertNotNull(gate.evaluate(Set.of(), List.of(), openPlan, openSteps, false, Map.of(), null, null,
            "接下来我会修改 JwtAuthPluginFactory 并跑测试。"));
        assertNull(
            gate.evaluate(Set.of(), List.of(), openPlan, openSteps, false, Map.of(), null, null, "接下来我会继续完成改动。"));

        // 3. 明确外部环境阻塞、向用户提问、或只读会话均不得误触发
        CompletionGate plainGate = new CompletionGate(false, "修复网关验签", LintGate.disabled(), false, false);
        assertNull(plainGate.evaluate(Set.of(), List.of(), openPlan, openSteps, false, Map.of(), null, null,
            "由于缺少外部证书无法继续，当前还没有修改任何文件。"));
        assertNull(plainGate.evaluate(Set.of(), List.of(), openPlan, openSteps, false, Map.of(), null, null,
            "我准备继续修改，是否继续执行？"));
        assertNull(plainGate.evaluate(Set.of(), List.of(), openPlan, openSteps, false, Map.of(), null, null,
            "当前还没有修改文件，请提供环境凭据后再处理。"));
        // 未遇外部阻塞却零改动+未完成计划退出：建设性 1-shot 续推一次，第二次尊重模型回复放行
        CompletionGate.Nudge unstartedOnce =
            plainGate.evaluate(Set.of(), List.of(), openPlan, openSteps, false, Map.of(), null, null, "先做到这里。");
        assertNotNull(unstartedOnce, "零改动且存在未完成计划且无外部阻塞时应给一次建设性续推");
        assertEquals(1, unstartedOnce.attempt());
        assertEquals(1, unstartedOnce.max());
        assertNull(plainGate.evaluate(Set.of(), List.of(), openPlan, openSteps, false, Map.of(), null, null,
            "本轮没有完成修复，目前尚未修改代码，需要架构重构后再处理。"));
        CompletionGate readOnlyGate = new CompletionGate(false, "修复网关验签", LintGate.disabled(), true, false);
        assertNull(readOnlyGate.evaluate(Set.of(), List.of(), openPlan, openSteps, false, Map.of(), null, null,
            "当前还没有修改文件；我会继续完成改动。"));

        // 4. 端到端 AgentLoop（strict gate = false）：第一轮仅发“我会继续”被自动续推，第二轮真正执行工具后完成
        var turn = new AtomicInteger();
        var loop = new AgentLoop((messages, defs) -> {
            int step = turn.getAndIncrement();
            if (step == 0) {
                return new ModelResponse("当前还没有修改文件或运行测试；我会继续完成改动。", List.of());
            }
            return new ModelResponse("已完成修改并验证通过。", List.of());
        }, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
            new AgentLoop.Config(6, 0, 4, AgentLoop.DEFAULT_SYSTEM_PROMPT, () -> openPlan, 60_000, false));
        AgentLoop.Result result = loop.run("帮我给网关加上 RS256 验签并跑测试", List.of(), ev -> {
        });
        assertFalse(result.failed());
        assertEquals(2, turn.get(), "半途口头承诺继续执行必须自动续推进入第 2 轮");
        assertEquals("已完成修改并验证通过。", result.finalText());
    }

    @Test
    void blocksStaleDownstreamMavenPlWithoutAlsoMakeUntilReverified(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"),
            "<project><artifactId>parent</artifactId><modules><module>common</module><module>gateway</module></modules></project>");
        Files.createDirectories(tempDir.resolve("common/src/main/java"));
        Files.createDirectories(tempDir.resolve("gateway/src/test/java"));
        Files.writeString(tempDir.resolve("common/pom.xml"),
            "<project><parent><artifactId>parent</artifactId></parent><artifactId>common</artifactId></project>");
        Files.writeString(tempDir.resolve("gateway/pom.xml"),
            "<project><parent><artifactId>parent</artifactId></parent><artifactId>gateway</artifactId>"
                + "<dependencies><dependency><artifactId>common</artifactId></dependency></dependencies></project>");

        CompletionGate gate = new CompletionGate(true, "修复多模块数据库路径", LintGate.disabled(), false, false);
        Set<String> changed =
            Set.of("common/src/main/java/DatabaseConfig.java", "gateway/src/test/java/StoreTest.java");
        gate.recordOutcome(changed, List.of());
        gate.recordOutcome(List.of(), List.of("mvn -pl gateway -Dtest=StoreTest test → exit 0"));

        CompletionGate.Nudge nudge = gate.evaluate(changed, List.of("mvn -pl gateway -Dtest=StoreTest test → exit 0"),
            List.of(), List.of(), false, Map.of(), tempDir, null);
        assertNotNull(nudge, "修改上游 common 后仅运行 -pl gateway 而不带 -am 必须拦截");
        assertTrue(nudge.prompt().contains("-am"), nudge.prompt());

        gate.recordOutcome(List.of(), List.of("mvn -pl gateway -am -Dtest=StoreTest test → exit 0"));
        assertNull(gate.evaluate(changed,
            List.of("mvn -pl gateway -Dtest=StoreTest test → exit 0",
                "mvn -pl gateway -am -Dtest=StoreTest test → exit 0"),
            List.of(), List.of(), false, Map.of(), tempDir, null), "补跑带 -am 的验证后应直接放行");
    }

    @Test
    void blocksUnresolvedSyntaxErrorsWithBoundedRetryAndClearsAfterDiskFix(@TempDir Path tempDir) throws Exception {
        Path brokenJava = tempDir.resolve("Broken.java");
        Files.writeString(brokenJava, "class Broken { int x = ; }\n");

        CompletionGate gate = new CompletionGate(false, "修复 Broken.java", LintGate.disabled(), false, false);
        Set<String> changed = Set.of("Broken.java");
        gate.recordOutcome(changed, List.of());
        gate.recordFileEditDiagnostics(changed,
            "已修改 Broken.java：替换 1 处\n[语法诊断] 本次新增 1 处语法错误：\nBroken.java:1:24: illegal start of expression", tempDir);

        // 二次编辑未报“新增”语法错但磁盘文件仍然破损：不得误清语法错误记录
        gate.recordFileEditDiagnostics(changed, "已修改 Broken.java：替换 1 处", tempDir);

        CompletionGate.Nudge first =
            gate.evaluate(changed, List.of(), List.of(), List.of(), false, Map.of(), tempDir, null, "已完成修改。");
        assertNotNull(first, "默认模式下存在未修复语法错误也必须拦截交付");
        assertFalse(first.halt());
        assertEquals(1, first.attempt());
        assertTrue(first.prompt().contains("Broken.java"), first.prompt());
        assertTrue(first.prompt().contains("git diff"), first.prompt());

        CompletionGate.Nudge second =
            gate.evaluate(changed, List.of(), List.of(), List.of(), false, Map.of(), tempDir, null, "已完成修改。");
        assertNotNull(second);
        assertFalse(second.halt());
        assertEquals(2, second.attempt());

        // 超过有界重试上限（2 次）后硬停并诚实标未通过，绝不死循环也不静默放行
        CompletionGate.Nudge halted =
            gate.evaluate(changed, List.of(), List.of(), List.of(), false, Map.of(), tempDir, null, "已完成修改。");
        assertNotNull(halted);
        assertTrue(halted.halt());
        assertEquals(CompletionGate.HaltKind.VERIFICATION_FAILED, halted.haltKind());

        // 磁盘语法修复后立即解除语法拦截
        Files.writeString(brokenJava, "class Broken { int x = 1; }\n");
        assertNull(gate.evaluate(changed, List.of(), List.of(), List.of(), false, Map.of(), tempDir, null, "已修复语法错误。"),
            "磁盘语法恢复合法后应立即解除语法门禁拦截");
    }

    @Test
    void blocksUnverifiedPostEditDeliveryInDefaultModeWithBoundedRetryAndHalt(@TempDir Path tempDir) {
        Set<String> changed = Set.of("src/click/_termui_impl.py");
        // 1. 默认模式（completionChecks=false）未曾跑过验证的首次编辑尊重关闭开关，不覆盖运行时开关
        CompletionGate initialDefaultGate = new CompletionGate(false, "修复分页器参数透传", LintGate.disabled(), false, false)
            .withCommandVerificationAvailable(true);
        initialDefaultGate.recordOutcome(changed, List.of());
        assertNull(initialDefaultGate.evaluate(changed, List.of(), List.of(), List.of(), false, Map.of(), tempDir, null,
            "改完了。"), "默认关闭严格收尾门禁时，未跑过验证的首次编辑应尊重开关直接放行");

        // 2. 本轮已跑通验证后又二次改码却未重跑验证：即使默认模式也必须有界拦截，防收尾重构破坏已通过验证
        CompletionGate gate = new CompletionGate(false, "修复分页器参数透传", LintGate.disabled(), false, false)
            .withCommandVerificationAvailable(true);
        List<String> priorPass = List.of("pytest -q → exit 0");
        gate.recordOutcome(List.of(), priorPass);
        gate.recordOutcome(changed, List.of());

        CompletionGate.Nudge first =
            gate.evaluate(changed, priorPass, List.of(), List.of(), false, Map.of(), tempDir, null, "改完了。");
        assertNotNull(first, "跑通验证后再次改动源码却未重新验证必须拦截");
        assertFalse(first.halt());
        assertEquals(1, first.attempt());
        assertTrue(first.prompt().contains("git diff"), first.prompt());
        assertTrue(first.prompt().contains("回归断言"), first.prompt());

        CompletionGate.Nudge second =
            gate.evaluate(changed, priorPass, List.of(), List.of(), false, Map.of(), tempDir, null, "改完了。");
        assertNotNull(second);
        assertFalse(second.halt());
        assertEquals(2, second.attempt());

        CompletionGate.Nudge halted =
            gate.evaluate(changed, priorPass, List.of(), List.of(), false, Map.of(), tempDir, null, "改完了。");
        assertNotNull(halted);
        assertTrue(halted.halt(), "超过有界重试上限后必须诚实标未验证停止，而非静默放行");
        assertEquals(CompletionGate.HaltKind.VERIFICATION_MISSING, halted.haltKind());

        // 3. 补跑当前版本的验证命令后允许交付
        CompletionGate verifiedGate = new CompletionGate(false, "修复分页器参数透传", LintGate.disabled(), false, false)
            .withCommandVerificationAvailable(true);
        verifiedGate.recordOutcome(List.of(), priorPass);
        verifiedGate.recordOutcome(changed, List.of());
        verifiedGate.recordOutcome(List.of(), priorPass);
        assertNull(verifiedGate.evaluate(changed, priorPass, List.of(), List.of(), false, Map.of(), tempDir, null,
            "已修复并通过 pytest。"));
    }

    @Test
    void agentLoopDefaultModeBlocksBrokenSyntaxAndUnverifiedCodeUntilFixedAndTested(@TempDir Path tempDir)
        throws Exception {
        Path javaFile = tempDir.resolve("Sample.java");
        Files.writeString(javaFile, "class Sample { int v = 1; }\n");

        ToolRegistry registry = new ToolRegistry();
        registry.register(new EditFileTool(new PathValidator(tempDir)));
        registry.register(new Tool() {
            @Override
            public String name() {
                return "run_command";
            }

            @Override
            public String description() {
                return "run command";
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
                return executeResult(args).text();
            }

            @Override
            public ToolResult executeResult(Map<String, Object> args) {
                return new ToolResult("命令: mvn test\n退出码: 0\n输出:\nOK", List.of(), List.of("mvn test → exit 0"));
            }
        });

        AtomicInteger turn = new AtomicInteger();
        AgentLoop loop = new AgentLoop((messages, defs) -> switch (turn.getAndIncrement()) {
            case 0 -> new ModelResponse("", List.of(new ToolCall("r0", "run_command", Map.of("command", "mvn test"))));
            case 1 -> new ModelResponse("", List.of(new ToolCall("e1", "edit_file",
                Map.of("path", "Sample.java", "old_string", "int v = 1;", "new_string", "int v = ;"))));
            case 2 -> new ModelResponse("已完成修改。", List.of());
            case 3 -> new ModelResponse("", List.of(new ToolCall("e2", "edit_file",
                Map.of("path", "Sample.java", "old_string", "int v = ;", "new_string", "int v = 2;"))));
            case 4 -> new ModelResponse("已修好语法错误。", List.of());
            case 5 -> new ModelResponse("", List.of(new ToolCall("r1", "run_command", Map.of("command", "mvn test"))));
            default -> new ModelResponse("已修复并通过 mvn test。", List.of());
        }, registry, new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
            new AgentLoop.Config(10, 0, 4, AgentLoop.DEFAULT_SYSTEM_PROMPT, List::of, 60_000, false))
            .withQualityWorkspace(tempDir).withLintGate(LintGate.disabled());

        AgentLoop.Result result = loop.run("修复 Sample.java", List.of(), ignored -> {
        });
        assertFalse(result.failed(), "修复语法并跑通验证后应顺利交付：" + result.failureCode());
        assertEquals(7, turn.get(), "第 1 次收尾应因语法错被拦截，第 2 次收尾应因已通过验证后二次改码未重验被拦截，补跑验证后第 3 次放行");
        assertTrue(Files.readString(javaFile).contains("int v = 2;"));
    }

    @Test
    void defaultModeNudgesUngroundedSelfBlockingOnceAndRespectsRealExternalBlocker() {
        List<PlanItem> selfBlockedPlan = List.of(new PlanItem("定位解析器入口", PlanItem.COMPLETED),
            new PlanItem("补齐 10 行剩余实现", PlanItem.BLOCKED, "尚未完成实现"),
            new PlanItem("运行 cargo test", PlanItem.BLOCKED, "依赖上一步实现"));

        // 1. 零外部阻塞却自标 blocked 退出 -> 建设性 1-shot 续推一次，第二次放行交由 RunFinisher 诚实标 PARTIAL
        CompletionGate gate = new CompletionGate(false, "排查一下顺便全修好", LintGate.disabled(), false, false);
        CompletionGate.Nudge nudge = gate.evaluate(Set.of("src/parser.rs"), List.of("cargo check → exit 0"),
            selfBlockedPlan, List.of(), false, Map.of(), null, null, "修复未完成，不能交付。");
        assertNotNull(nudge, "无外部阻塞却自标 blocked 时必须触发 1-shot 建设性续推");
        assertFalse(nudge.halt());
        assertEquals(1, nudge.attempt());
        assertEquals(1, nudge.max());
        assertTrue(nudge.prompt().contains("补齐 10 行剩余实现"), nudge.prompt());
        assertTrue(nudge.prompt().contains("update_plan"), nudge.prompt());

        assertNull(gate.evaluate(Set.of("src/parser.rs"), List.of("cargo check → exit 0"), selfBlockedPlan, List.of(),
            false, Map.of(), null, null, "仍无法继续。"), "1-shot 续推后不再死循环");

        // 2. 运行期间确实观测到外部权限/沙箱阻塞时，不强行续推
        CompletionGate realBlockedGate = new CompletionGate(false, "排查一下顺便全修好", LintGate.disabled(), false, false);
        realBlockedGate.recordExternalBlocker();
        assertNull(realBlockedGate.evaluate(Set.of("src/parser.rs"), List.of(), selfBlockedPlan, List.of(), false,
            Map.of(), null, null, "权限受限无法继续。"));

        // 3. 含「为什么/哪些」的口语修复提示词在默认模式与严格模式下都不被 looksLikeResearch 抵消
        CompletionGate compoundGate =
            new CompletionGate(true, "为什么接口报500，查查在哪些模块顺手处理", LintGate.disabled(), false, false);
        compoundGate.countToolCall();
        compoundGate.countToolCall();
        CompletionGate.Nudge actNudge = compoundGate.evaluate(Set.of(), List.of(), List.of(), List.of());
        assertNotNull(actNudge, "复合口语修复目标不得因包含为什么/哪些而被当成纯只读调研");
        assertTrue(actNudge.reason().contains("动手"), actNudge.reason());
    }

    @Test
    void cargoWorkspaceMemberEditWithScopedCrateTestNudgesOnceAcrossModesAndPlatforms(@TempDir Path tempDir)
        throws Exception {
        Path repo = Files.createDirectories(tempDir.resolve("ripgrep"));
        Files.createDirectories(repo.resolve("tests"));
        Files.writeString(repo.resolve("Cargo.toml"), """
            [package]
            name = "ripgrep"

            [workspace]
            members = [
              "crates/printer",
              "crates/cli",
            ]
            """);

        // 1. 默认模式（enabled=false）下修改成员 crate 且仅跑 -p 局部测试：触发 1-shot 建设性续推，第二次放行不死循环
        CompletionGate defaultGate = new CompletionGate(false, "修复 json 输出字段", LintGate.disabled(), false, false);
        Set<String> memberChanged = Set.of("crates/printer/src/json.rs");
        List<String> scopedOnly = List.of("cargo test -p grep-printer → exit 0");
        defaultGate.recordOutcome(memberChanged, List.of());
        defaultGate.recordOutcome(List.of(), scopedOnly);

        CompletionGate.Nudge nudge =
            defaultGate.evaluate(memberChanged, scopedOnly, List.of(), List.of(), false, Map.of(), repo, null, "已完成。");
        assertNotNull(nudge, "Cargo Workspace 修改成员 crate 且仅跑 -p 测试时必须触发 1-shot 续推");
        assertFalse(nudge.halt());
        assertEquals(1, nudge.attempt());
        assertEquals(1, nudge.max());
        assertTrue(nudge.prompt().contains("cargo test --workspace"), nudge.prompt());
        assertTrue(nudge.prompt().contains("tests/"), nudge.prompt());

        assertNull(
            defaultGate.evaluate(memberChanged, scopedOnly, List.of(), List.of(), false, Map.of(), repo, null, "已完成。"),
            "1-shot 续推上限为 1 次，不得死循环");

        // 2. Windows 反斜杠路径与 --package / 子目录 cd 局部测试同样命中
        for (String scopedCmd : List.of("cargo test --package grep-printer → exit 0",
            "cargo test --package=grep-printer → exit 0", "cd crates/printer && cargo test → exit 0",
            "cargo.exe test -p grep-printer -- --nocapture → exit 0")) {
            CompletionGate winGate = new CompletionGate(false, "修复 json 输出", LintGate.disabled(), false, false);
            Set<String> winChanged = Set.of("crates\\printer\\src\\json.rs");
            winGate.recordOutcome(winChanged, List.of());
            winGate.recordOutcome(List.of(), List.of(scopedCmd));
            CompletionGate.Nudge winNudge = winGate.evaluate(winChanged, List.of(scopedCmd), List.of(), List.of(),
                false, Map.of(), repo, null, "已完成。");
            assertNotNull(winNudge, "应拦截局部测试命令: " + scopedCmd);
            assertEquals(1, winNudge.attempt());
        }

        // 3. 严格模式（enabled=true）下同样触发，补跑全仓或根集成测试后立即放行
        for (String coveringCmd : List.of("cargo test --workspace → exit 0", "cargo test --all → exit 0",
            "cargo test --test json → exit 0", "cargo test → exit 0")) {
            CompletionGate strictGate = new CompletionGate(true, "修复 json 输出", LintGate.disabled(), false, false);
            strictGate.recordOutcome(memberChanged, List.of());
            strictGate.recordOutcome(List.of(), scopedOnly);
            assertNotNull(strictGate.evaluate(memberChanged, scopedOnly, List.of(), List.of(), false, Map.of(), repo,
                null, "已完成。"), "严格模式仅跑局部 -p 测试时应先提醒补跑全仓测试");

            strictGate.recordOutcome(List.of(), List.of(coveringCmd));
            assertNull(strictGate.evaluate(memberChanged, List.of(scopedOnly.getFirst(), coveringCmd), List.of(),
                List.of(), false, Map.of(), repo, null, "已完成。"), "补跑覆盖命令后应直接放行: " + coveringCmd);
        }
    }

    @Test
    void cargoWorkspaceCoverageSkipsSingleCrateRootTestsOnlyAndRespectsGlobWorkspaces(@TempDir Path tempDir)
        throws Exception {
        // 1. 单 crate Rust 仓库（无 [workspace]，即便有 root tests/）绝不误触发
        Path singleCrate = Files.createDirectories(tempDir.resolve("single-crate"));
        Files.createDirectories(singleCrate.resolve("tests"));
        Files.writeString(singleCrate.resolve("Cargo.toml"), "[package]\nname = \"demo\"\n");
        CompletionGate singleGate = new CompletionGate(false, "修复解析", LintGate.disabled(), false, false);
        singleGate.recordOutcome(Set.of("crates/sub/src/lib.rs"), List.of());
        singleGate.recordOutcome(List.of(), List.of("cargo test -p demo → exit 0"));
        assertNull(singleGate.evaluate(Set.of("crates/sub/src/lib.rs"), List.of("cargo test -p demo → exit 0"),
            List.of(), List.of(), false, Map.of(), singleCrate, null, "已完成。"));

        // 2. Cargo Workspace 仅修改根目录 tests/json.rs 时不触发成员 crate 跨回归提醒
        Path multiMember = Files.createDirectories(tempDir.resolve("multi-member"));
        Files.createDirectories(multiMember.resolve("crates/a"));
        Files.createDirectories(multiMember.resolve("crates/b"));
        Files.writeString(multiMember.resolve("Cargo.toml"), "[workspace]\nmembers = [\"crates/*\"]\n");
        CompletionGate rootTestOnlyGate = new CompletionGate(false, "更新集成测试", LintGate.disabled(), false, false);
        rootTestOnlyGate.recordOutcome(Set.of("tests/json.rs"), List.of());
        rootTestOnlyGate.recordOutcome(List.of(), List.of("cargo test -p a → exit 0"));
        assertNull(rootTestOnlyGate.evaluate(Set.of("tests/json.rs"), List.of("cargo test -p a → exit 0"), List.of(),
            List.of(), false, Map.of(), multiMember, null, "已完成。"));

        // 3. 无 root tests/ 但含多个通配符成员 crate 时，改成员 crate 且仅跑 -p 仍触发一次提醒
        CompletionGate globGate = new CompletionGate(false, "修复共享库", LintGate.disabled(), false, false);
        globGate.recordOutcome(Set.of("crates/a/src/lib.rs"), List.of());
        globGate.recordOutcome(List.of(), List.of("cargo test -p a → exit 0"));
        assertNotNull(globGate.evaluate(Set.of("crates/a/src/lib.rs"), List.of("cargo test -p a → exit 0"), List.of(),
            List.of(), false, Map.of(), multiMember, null, "已完成。"));

        // 4. 存在真实外部阻塞或只读会话时不触发
        CompletionGate blockedGate = new CompletionGate(false, "修复共享库", LintGate.disabled(), false, false);
        blockedGate.recordExternalBlocker();
        assertNull(blockedGate.evaluate(Set.of("crates/a/src/lib.rs"), List.of("cargo test -p a → exit 0"), List.of(),
            List.of(), false, Map.of(), multiMember, null, "权限受限。"));
    }

    @Test
    void diffGroundedRequirementReconciliationZeroExtraTurnsWhenCleanAndSingleShotWhenSkipped(@TempDir Path tempDir)
        throws Exception {
        Path gitRepo = Files.createDirectories(tempDir.resolve("repo"));
        Files.createDirectories(gitRepo.resolve(".git"));
        Path nonGitRepo = Files.createDirectories(tempDir.resolve("non-git"));
        Path worktreeRepo = Files.createDirectories(tempDir.resolve("worktree"));
        Files.writeString(worktreeRepo.resolve(".git"), "gitdir: /tmp/fake-gitdir\n");

        // 1. 单文件小修（中英文短目标、无未完计划）不触发（反保姆过滤）
        for (String simpleGoal : List.of("修复 UserService.java 里的拼写错误", "Fix typo in src/app.ts")) {
            CompletionGate simpleGate = new CompletionGate(false, simpleGoal, LintGate.disabled(), false, false);
            simpleGate.markDirectCodeEdit();
            simpleGate.recordOutcome(Set.of("src/App.java"), List.of());
            assertNull(simpleGate.evaluate(Set.of("src/App.java"), List.of(), List.of(), List.of(), false, Map.of(),
                gitRepo, null, "已修复。"), "单文件小修不得触发多诉求核对: " + simpleGoal);
        }

        // 2. 多文件改动 + 未查看 git_diff：默认模式触发 1 次非硬停核对，第二次直接放行绝不死循环
        String multiGoal = "1. 新增枚举值 ORDER_CANCELLED\n2. 保留 PENDING 非终态分支\n3. 补充回归测试";
        CompletionGate gate = new CompletionGate(false, multiGoal, LintGate.disabled(), false, false);
        gate.markDirectCodeEdit();
        Set<String> multiFiles = Set.of("src/OrderStatus.java", "src/OrderService.java");
        gate.recordOutcome(multiFiles, List.of());
        CompletionGate.Nudge nudge = gate.evaluate(multiFiles, List.of("mvn test → exit 0"), List.of(),
            List.of("核对枚举与非终态分支"), false, Map.of(), gitRepo, null, "已完成。");
        assertNotNull(nudge, "多文件改码未查 git_diff 时必须触发单次核对");
        assertFalse(nudge.halt());
        assertEquals(1, nudge.attempt());
        assertEquals(1, nudge.max());
        assertTrue(nudge.prompt().contains("最后一次改码后尚未查看 git_diff"), nudge.prompt());
        assertTrue(nudge.prompt().contains("核对枚举与非终态分支"), nudge.prompt());
        assertTrue(nudge.prompt().contains("ORDER_CANCELLED"), nudge.prompt());
        assertTrue(nudge.prompt().contains("git_diff"), nudge.prompt());
        assertNull(gate.evaluate(multiFiles, List.of("mvn test → exit 0"), List.of(), List.of("核对枚举与非终态分支"), false,
            Map.of(), gitRepo, null, "已核对。"), "单次核对上限为 1，第二次必须放行");

        // 3. 简单双文件目标的干净路径保持 0 额外轮次：最后一次改码后已查看 git_diff 且关闭计划项 -> 触发 0 次；若随后又改码则重新标脏
        String simpleTwoFileGoal = "更新 OrderStatus 与 OrderService 的状态映射";
        assertFalse(CompletionGate.hasExplicitMultiItemGoal(simpleTwoFileGoal));
        CompletionGate cleanGate = new CompletionGate(false, simpleTwoFileGoal, LintGate.disabled(), false, false);
        cleanGate.markDirectCodeEdit();
        cleanGate.recordOutcome(multiFiles, List.of());
        cleanGate.markDiffInspected();
        assertTrue(cleanGate.isDiffInspectedOnCurrentCode());
        assertNull(cleanGate.evaluate(multiFiles, List.of("mvn test → exit 0"), List.of(), List.of(), false, Map.of(),
            gitRepo, null, "全部完成。"), "简单任务已查 git_diff 且计划已闭环必须 0 额外轮次");

        cleanGate.recordOutcome(Set.of("src/OrderService.java"), List.of());
        assertFalse(cleanGate.isDiffInspectedOnCurrentCode(), "再次改码必须清空 diffInspectedOnCurrentCode");
        assertNotNull(cleanGate.evaluate(multiFiles, List.of(), List.of(), List.of(), false, Map.of(), worktreeRepo,
            null, "二次改完。"), "git worktree 文件形式的 .git 也应正常识别并触发单次核对");

        // 4. 非 git 目录、只读会话、外部阻塞、无 diff 工具均不误触发
        CompletionGate nonGitGate = new CompletionGate(false, multiGoal, LintGate.disabled(), false, false);
        nonGitGate.markDirectCodeEdit();
        nonGitGate.recordOutcome(multiFiles, List.of());
        assertNull(
            nonGitGate.evaluate(multiFiles, List.of(), List.of(), List.of(), false, Map.of(), nonGitRepo, null, "完成。"));

        CompletionGate noToolGate =
            new CompletionGate(false, multiGoal, LintGate.disabled(), false, false).withDiffInspectionAvailable(false);
        noToolGate.markDirectCodeEdit();
        noToolGate.recordOutcome(multiFiles, List.of());
        assertNull(
            noToolGate.evaluate(multiFiles, List.of(), List.of(), List.of(), false, Map.of(), gitRepo, null, "完成。"));
    }

    @Test
    void explicitMultiItemGoalEnforcesSingleWideContextReconciliationEvenAfterNarrowDiff(@TempDir Path tempDir)
        throws Exception {
        Path gitRepo = Files.createDirectories(tempDir.resolve("repo-wide-audit"));
        Files.createDirectories(gitRepo.resolve(".git"));
        String multiGoal = "1. 新增枚举值 ORDER_CANCELLED\n2. 保留 PENDING 非终态分支\n3. 补充回归测试";
        Set<String> multiFiles = Set.of("src/OrderStatus.java", "src/OrderService.java");

        CompletionGate explicitMultiGate = new CompletionGate(false, multiGoal, LintGate.disabled(), false, false);
        explicitMultiGate.markDirectCodeEdit();
        explicitMultiGate.recordOutcome(multiFiles, List.of());
        explicitMultiGate.markDiffInspected();

        CompletionGate.Nudge auditNudge = explicitMultiGate.evaluate(multiFiles, List.of("mvn test → exit 0"),
            List.of(new PlanItem("完成全部改动", PlanItem.COMPLETED)), List.of(), false, Map.of(), gitRepo, null, "全部完成。");
        assertNotNull(auditNudge, "显式多条款任务即使已跑窄 diff 且关闭计划，也必须触发 1 次宽上下文核对");
        assertFalse(auditNudge.halt());
        assertEquals(1, auditNudge.attempt());
        assertEquals(1, auditNudge.max());
        assertTrue(auditNudge.prompt().contains("git diff -U15"), auditNudge.prompt());
        assertTrue(auditNudge.prompt().contains("read_file"), auditNudge.prompt());
        assertTrue(auditNudge.prompt().contains("ORDER_CANCELLED"), auditNudge.prompt());
        assertNull(explicitMultiGate.evaluate(multiFiles, List.of("mvn test → exit 0"), List.of(), List.of(), false,
            Map.of(), gitRepo, null, "已对照宽上下文核对完毕。"), "宽上下文核对严格上限 1 次，绝不循环");
    }

    @Test
    void diffGroundedRequirementReconciliationGoalHeuristicsAndGoalCapping(@TempDir Path tempDir) throws Exception {
        Path gitRepo = Files.createDirectories(tempDir.resolve("repo-cap"));
        Files.createDirectories(gitRepo.resolve(".git"));

        assertTrue(CompletionGate.hasMultiRequirementGoal("更新状态枚举；保留进行中分支"));
        assertTrue(CompletionGate.hasMultiRequirementGoal("新增导出功能，同时兼容旧字段"));
        assertTrue(CompletionGate.hasMultiRequirementGoal("- 第一项\n- 第二项"));
        assertTrue(CompletionGate.hasMultiRequirementGoal("Update enum; preserve non-terminal branch"));
        assertTrue(CompletionGate.hasMultiRequirementGoal("Add retry limit; additionally log error code"));
        assertTrue(CompletionGate.hasMultiRequirementGoal("x".repeat(180)));
        assertFalse(CompletionGate.hasMultiRequirementGoal("fix missing ; in app.js"));

        // hasExplicitMultiItemGoal 仅命中真正复杂的多条款提示，排除单句、版本号与短双文件提示
        assertTrue(CompletionGate.hasExplicitMultiItemGoal("1. 第一条\n2. 第二条"));
        assertTrue(CompletionGate.hasExplicitMultiItemGoal("请按要求改造：1、禁用全部表单项；2、成功后重置 pending"));
        assertTrue(CompletionGate.hasExplicitMultiItemGoal("需求：(1) 保留非终态分支 (2) 补齐回归单测"));
        assertTrue(CompletionGate.hasExplicitMultiItemGoal("① 修正关闭逻辑 ② 补齐禁用态"));
        assertTrue(CompletionGate.hasExplicitMultiItemGoal("- A\n- B\n- C"));
        assertTrue(CompletionGate.hasExplicitMultiItemGoal("要求A；要求B；" + "详细业务背景与边界约束说明".repeat(25)));
        assertTrue(CompletionGate.hasExplicitMultiItemGoal("Clause one; clause two; " + "detailed spec ".repeat(20)));
        assertFalse(CompletionGate.hasExplicitMultiItemGoal("修复 UserService.java 里的拼写错误"));
        assertFalse(CompletionGate.hasExplicitMultiItemGoal("更新 OrderStatus 和 OrderService 的枚举映射"));
        assertFalse(CompletionGate.hasExplicitMultiItemGoal("升级 React 到 18.2.0 并兼容 Node 20.1.5"));
        assertFalse(CompletionGate.hasExplicitMultiItemGoal("修复 foo(1) 和 bar(2) 的参数校验"));
        assertFalse(CompletionGate.hasExplicitMultiItemGoal("- 第一项\n- 第二项"));
        assertFalse(CompletionGate.hasExplicitMultiItemGoal("x".repeat(300)));

        String hugeGoal = "要求A_" + "长文本描述".repeat(400) + "_TAIL_TOKEN";
        CompletionGate cappedGate = new CompletionGate(false, hugeGoal, LintGate.disabled(), false, false);
        cappedGate.markDirectCodeEdit();
        cappedGate.recordOutcome(Set.of("src/One.java"), List.of());
        CompletionGate.Nudge cappedNudge = cappedGate.evaluate(Set.of("src/One.java"), List.of(), List.of(), List.of(),
            false, Map.of(), gitRepo, null, "完成");
        assertNotNull(cappedNudge);
        assertTrue(cappedNudge.prompt().contains("…（已截断）"), cappedNudge.prompt());
        assertFalse(cappedNudge.prompt().contains("_TAIL_TOKEN"));
    }

    @Test
    void deferredContinuationIsToolAgnosticAndUnitConvergenceGuardAlignsWithVerificationTracker() {
        CompletionGate deferredGate = new CompletionGate(false, "修复服务逻辑", LintGate.disabled(), false, false);
        CompletionGate.Nudge deferred = deferredGate.evaluate(Set.of(), List.of(), List.of(), List.of("实现修复"), false,
            Map.of(), null, null, "接下来我将继续修改代码并运行测试。");
        assertNotNull(deferred);
        assertTrue(deferred.prompt().contains("文件编辑工具或 run_command"), deferred.prompt());
        assertFalse(deferred.prompt().contains("edit_file / create_file"), deferred.prompt());

        // 默认单测 ConvergenceGuard 对齐 VerificationLoopTracker（8 次才硬停），第 2 次同错签名给出停滞预警而不提前硬停
        CompletionGate verifyGate = new CompletionGate(true, "修复单测", LintGate.disabled(), false, false);
        Set<String> changed = Set.of("src/Calc.java");
        List<String> failed = List.of("mvn test → exit 1");
        verifyGate.recordOutcome(changed, List.of());
        verifyGate.recordOutcome(List.of(), failed);
        verifyGate.recordVerificationFailure("AssertionError: expected 5 got 4", "sig:calc-5");
        verifyGate.recordOutcome(changed, List.of());
        verifyGate.recordOutcome(List.of(), failed);
        verifyGate.recordVerificationFailure("AssertionError: expected 5 got 4", "sig:calc-5");

        assertEquals(ConvergenceGuard.Reason.CONTINUE, verifyGate.lastConvergenceVerdict().reason());
        CompletionGate.Nudge warn = verifyGate.evaluate(changed, failed, List.of(), List.of());
        assertNotNull(warn);
        assertFalse(warn.halt(), "第 2 次同签名失败不应被默认单测 ConvergenceGuard 提前硬停");
        assertTrue(warn.prompt().contains("同一错误签名已连续出现 2 次"), warn.prompt());
    }

    @Test
    void revertingRuntimeDataJsonAfterPassingTestsDoesNotMarkCodeDirtyWhileConfigJsonDoes(@TempDir Path tempDir)
        throws Exception {
        Path gitRepo = Files.createDirectories(tempDir.resolve("order-app"));
        Files.createDirectories(gitRepo.resolve(".git"));

        CompletionGate gate = new CompletionGate(false, "修复库存扣减逻辑并验证订单流程", LintGate.disabled(), false, false)
            .withCommandVerificationAvailable(true);
        gate.markDirectCodeEdit();
        gate.recordOutcome(List.of("src/orderService.js"), List.of());
        List<String> passed = List.of("npm test → exit 0");
        gate.recordOutcome(List.of(), passed);
        gate.markDiffInspected();

        // 跑完测试与 E2E 后把 data/store.json 还原为种子数据：不应标脏源码或清空 diffInspectedOnCurrentCode
        gate.recordOutcome(List.of("data/store.json"), List.of());
        assertTrue(gate.isDiffInspectedOnCurrentCode(), "还原 data/store.json 不应清空已查看的 diff 状态");
        assertTrue(gate.isVerifiedDelivery(Set.of("src/orderService.js", "data/store.json"), passed));
        assertNull(gate.evaluate(Set.of("src/orderService.js", "data/store.json"), passed, List.of(), List.of(), false,
            Map.of(), gitRepo, null, "已完成修改并恢复种子数据。"), "还原 runtime data JSON 后不应触发冗余重跑测试或 diff");

        // 但若修改 package.json 等配置清单，仍必须标脏并拦截未重验交付
        gate.recordOutcome(List.of("package.json"), List.of());
        assertFalse(gate.isDiffInspectedOnCurrentCode(), "修改 package.json 必须视为可验证变更并失效旧 diff");
        CompletionGate.Nudge configDirty = gate.evaluate(Set.of("src/orderService.js", "package.json"), passed,
            List.of(), List.of(), false, Map.of(), gitRepo, null, "改完 package.json 了。");
        assertNotNull(configDirty, "修改 package.json 后未重新验证必须继续拦截");
        assertTrue(configDirty.reason().contains("尚未重新验证"), configDirty.reason());
    }

    @Test
    void failedUnitTestWithSeatbeltBannerDoesNotPoisonCompletionGateExternalBlocker(@TempDir Path tempDir)
        throws Exception {
        Path gitRepo = Files.createDirectories(tempDir.resolve("frontend-repo"));
        Files.createDirectories(gitRepo.resolve(".git"));

        ToolExecutor.Outcome seatbeltUnitFail = new ToolExecutor.Outcome("run_command",
            "退出码：1\n隔离：已隔离，macOS Seatbelt (pilot-exec)\nAssertionError: expected toast timing to match", List.of(),
            List.of("pnpm test → exit 1"), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE);
        assertFalse(RuntimeGuidance.isExternalBlocker(seatbeltUnitFail));

        String multiGoal = "1. 修复写信抽屉发送成功提示时机\n2. 同步关闭确认弹窗语义\n3. 补充回归测试";
        CompletionGate gate = new CompletionGate(false, multiGoal, LintGate.disabled(), false, false);
        if (RuntimeGuidance.isExternalBlocker(seatbeltUnitFail)) {
            gate.recordExternalBlocker();
        }
        gate.markDirectCodeEdit();
        Set<String> multiFiles = Set.of("src/MailComposeDrawer.tsx", "src/useMailComposeCloseGuard.tsx");
        gate.recordOutcome(multiFiles, List.of());
        gate.recordOutcome(List.of(), List.of("pnpm test → exit 0"));

        CompletionGate.Nudge reconcileNudge = gate.evaluate(multiFiles, List.of("pnpm test → exit 0"), List.of(),
            List.of(), false, Map.of(), gitRepo, null, "已完成全部修复。");
        assertNotNull(reconcileNudge, "带 Seatbelt 状态头的普通单测失败不得毒化 CompletionGate 导致收尾核对门禁静默失效");
    }

    @Test
    void defaultModeBlocksRedLightFailureAndGivesLightweightFirstUnverifiedReminder(@TempDir Path tempDir)
        throws Exception {
        Path repo = Files.createDirectories(tempDir.resolve("maven-proj"));
        Files.writeString(repo.resolve("pom.xml"), "<project/>");
        Set<String> changed = Set.of("src/main/java/com/example/OrderService.java");

        // 1. 改码后测试红灯：默认模式必须拦截修复，达上限后以 VERIFICATION_FAILED 停止
        CompletionGate redGate = new CompletionGate(false, "修复订单校验逻辑", LintGate.disabled(), false, false)
            .withCommandVerificationAvailable(true);
        redGate.recordOutcome(changed, List.of());
        List<String> redChecks = List.of("mvn test → exit 1");
        redGate.recordOutcome(List.of(), redChecks);

        CompletionGate.Nudge red1 =
            redGate.evaluate(changed, redChecks, List.of(), List.of(), false, Map.of(), repo, null, "改完了。");
        assertNotNull(red1, "默认模式下存在未恢复红灯验证失败必须拦截");
        assertFalse(red1.halt());
        CompletionGate.Nudge red2 =
            redGate.evaluate(changed, redChecks, List.of(), List.of(), false, Map.of(), repo, null, "改完了。");
        assertNotNull(red2);
        assertFalse(red2.halt());
        CompletionGate.Nudge redHalt =
            redGate.evaluate(changed, redChecks, List.of(), List.of(), false, Map.of(), repo, null, "改完了。");
        assertNotNull(redHalt);
        assertTrue(redHalt.halt());
        assertEquals(CompletionGate.HaltKind.VERIFICATION_FAILED, redHalt.haltKind());

        // 2. 首次完全未验且工作区存在可用测试清单：给 1 次轻量非阻断提醒，第二次放行
        CompletionGate firstGate = new CompletionGate(false, "修复订单校验逻辑", LintGate.disabled(), false, false)
            .withCommandVerificationAvailable(true);
        firstGate.recordOutcome(changed, List.of());
        CompletionGate.Nudge reminder =
            firstGate.evaluate(changed, List.of(), List.of(), List.of(), false, Map.of(), repo, null, "改完了。");
        assertNotNull(reminder, "首次未验且存在可用测试清单时应给 1 次轻量验证提醒");
        assertFalse(reminder.halt());
        assertNull(
            firstGate.evaluate(changed, List.of(), List.of(), List.of(), false, Map.of(), repo, null, "无法在当前环境运行。"),
            "轻量首次提醒最多 1 次，不应无限拦截");
    }

    @Test
    void wideOrFullDiffSkipsDraftRejectionAndCrossFileDuplicatesTriggerHelperSuggestion(@TempDir Path tempDir)
        throws Exception {
        Path gitRepo = Files.createDirectories(tempDir.resolve("repo-dup"));
        Files.createDirectories(gitRepo.resolve(".git"));
        String multiGoal = "1. 表单 A 接入模板转换校验\n2. 表单 B 接入模板转换校验\n3. 表单 C 接入模板转换校验";
        Set<String> threeFiles = Set.of("src/FormA.ts", "src/FormB.ts", "src/FormC.ts");

        // 1. 已看宽上下文/全量 diff 且计划无未完成项、无跨文件重复：0 额外轮次直出不再撤稿
        CompletionGate cleanGate = new CompletionGate(false, multiGoal, LintGate.disabled(), false, false);
        cleanGate.markDirectCodeEdit();
        cleanGate.recordOutcome(threeFiles, List.of());
        cleanGate.markDiffInspected(true);
        assertNull(cleanGate.evaluate(threeFiles, List.of("pnpm test → exit 0"),
            List.of(new PlanItem("完成三个表单改造", PlanItem.COMPLETED)), List.of(), false, Map.of(), gitRepo, null, "全部完成。"),
            "已看宽上下文/全量 diff 且无未完成计划的多条目任务应 0 次撤稿直出");

        // 2. 3 个文件复制相同 >=8 行逻辑块：确定性点名文件与行号建议抽取公共 helper
        String duplicatedBlock = """
            export function validateTemplatePayload(input: Record<string, unknown>) {
              const title = String(input.title ?? '').trim();
              if (title.length < 3 || title.length > 120) {
                throw new Error('INVALID_TEMPLATE_TITLE_LENGTH');
              }
              const channel = String(input.channel ?? '').toLowerCase();
              if (!['email', 'sms', 'webhook'].includes(channel)) {
                throw new Error('UNSUPPORTED_TEMPLATE_CHANNEL');
              }
              const variables = Array.isArray(input.variables) ? input.variables : [];
              return { title, channel, variablesCount: variables.length };
            }
            """;
        Map<String,
            TextChange> changes = Map.of("src/FormA.ts", new TextChange("// old A\n", duplicatedBlock), "src/FormB.ts",
                new TextChange("// old B\n", "// header\n" + duplicatedBlock), "src/FormC.ts",
                new TextChange("// old C\n", "// header\n// line2\n" + duplicatedBlock));
        CompletionGate dupGate = new CompletionGate(false, multiGoal, LintGate.disabled(), false, false);
        dupGate.markDirectCodeEdit();
        dupGate.recordOutcome(threeFiles, List.of());
        dupGate.markDiffInspected(true);

        CompletionGate.Nudge dupNudge = dupGate.evaluate(threeFiles, List.of("pnpm test → exit 0"), List.of(),
            List.of(), false, changes, gitRepo, null, "已完成。");
        assertNotNull(dupNudge, "3 个文件新增相同 >=8 行逻辑块时必须提醒抽取公共 helper");
        assertTrue(dupNudge.prompt().contains("FormA.ts"), dupNudge.prompt());
        assertTrue(dupNudge.prompt().contains("FormB.ts"), dupNudge.prompt());
        assertTrue(dupNudge.prompt().contains("FormC.ts"), dupNudge.prompt());
        assertTrue(dupNudge.prompt().contains("helper"), dupNudge.prompt());
    }
}
