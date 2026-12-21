package com.pilot.core.verify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.pilot.core.browser.BrowserTool;
import com.pilot.core.flow.WorkflowGuard;
import com.pilot.core.flow.WorkflowRecordStore;

class CompletionVerificationChecklistTest {

    @Test
    void blocksWhenBroadModuleFailureIsOnlyFollowedBySingleNarrowTest() {
        var collision = TestFailureClassifier.classify("maven-surefire", "mvn -pl rover-admin test → exit 1",
            "java.net.BindException: Address already in use\nPort 80 was already in use.", List.of());

        CompletionVerificationChecklist.Result result =
            CompletionVerificationChecklist
                .evaluate(CompletionVerificationChecklist.Input.builder()
                    .changedFiles(Set.of("rover-admin/src/main/java/SummaryController.java"))
                    .verificationChecks(List.of("mvn -pl rover-admin test → exit 1",
                        "mvn -pl rover-admin test -Dtest=RuntimeSummaryTest → exit 0"))
                    .latestFailure(collision).build());

        assertFalse(result.passed(), "单个窄测通过绝不能掩盖先前整模块测试失败");
        String md = result.formatMarkdown();
        assertTrue(md.contains("交付前验证清单（FAIL）"), md);
        assertTrue(md.contains("后续仅通过了窄范围过滤测试"), md);
        assertTrue(md.contains("PORT_OR_SERVICE_COLLISION"), md);

        // 重跑整模块并通过后清单恢复通过
        CompletionVerificationChecklist.Result recovered =
            CompletionVerificationChecklist.evaluate(CompletionVerificationChecklist.Input.builder()
                .changedFiles(Set.of("rover-admin/src/main/java/SummaryController.java"))
                .verificationChecks(List.of("mvn -pl rover-admin test → exit 1",
                    "mvn -pl rover-admin test -Dtest=RuntimeSummaryTest → exit 0", "mvn -pl rover-admin test → exit 0"))
                .build());
        assertTrue(recovered.passed(), recovered.formatMarkdown());
    }

    @Test
    void enforcesUiZeroConsoleZeroNetworkAndScreenshotPathWhenUiTouched() {
        BrowserTool.BrowserRuntimeHealth dirty = new BrowserTool.BrowserRuntimeHealth("batch",
            "http://localhost:9090/dashboard", 1, 0, 2, null, false, false, "ok", "ok", Instant.now());

        var failedUi = CompletionVerificationChecklist.evaluate(CompletionVerificationChecklist.Input.builder()
            .changedFiles(Set.of("rover-admin/src/main/resources/static/dashboard.js",
                "rover-admin/src/main/resources/templates/index.html"))
            .verificationChecks(List.of("mvn -pl rover-admin test → exit 0")).browserHealth(dirty).build());

        assertFalse(failedUi.passed());
        assertTrue(failedUi.formatMarkdown().contains("consoleErrors=1"), failedUi.formatMarkdown());
        assertTrue(failedUi.formatMarkdown().contains("failedRequests=2"), failedUi.formatMarkdown());
        assertTrue(failedUi.formatMarkdown().contains("缺少截图证据路径"), failedUi.formatMarkdown());

        BrowserTool.BrowserRuntimeHealth clean = new BrowserTool.BrowserRuntimeHealth("batch",
            "http://localhost:9090/dashboard", 0, 0, 0, null, false, false, "ok", "ok", Instant.now());
        var passedUi = CompletionVerificationChecklist.evaluate(CompletionVerificationChecklist.Input.builder()
            .changedFiles(Set.of("rover-admin/src/main/resources/static/dashboard.js"))
            .verificationChecks(List.of("mvn -pl rover-admin test → exit 0")).browserHealth(clean)
            .screenshotPath("/tmp/artifacts/shot-1.jpg").build());

        assertTrue(passedUi.passed(), passedUi.formatMarkdown());
        assertTrue(passedUi.formatMarkdown().contains("0 控制台报错，0 页面异常，0 失败网络请求，截图证据: /tmp/artifacts/shot-1.jpg"),
            passedUi.formatMarkdown());
    }

    @Test
    void rejectsNoTestsAndIntegratesWithWorkflowGuardAndRecordStore() {
        var guard = WorkflowGuard.directExecution(null, "chk-1", "修复接口并更新仪表盘", null, null);
        WorkflowGuard.GateAction nudged = guard.evaluateCompletionChecklist(CompletionVerificationChecklist.Input
            .builder().changedFiles(Set.of("src/App.java")).verificationChecks(List.of("npm test → NO_TESTS")).build());

        assertEquals(WorkflowGuard.GateActionType.NUDGE, nudged.type());
        assertTrue(nudged.guidance().contains("交付前验证清单（FAIL）"), nudged.guidance());
        assertTrue(guard.lastCompletionChecklist().isPresent());
        assertFalse(guard.lastCompletionChecklist().get().passed());

        WorkflowGuard.GateAction allowed = guard.evaluateCompletionChecklist(CompletionVerificationChecklist.Input
            .builder().changedFiles(Set.of("src/App.java")).verificationChecks(List.of("mvn test → exit 0")).build());
        assertEquals(WorkflowGuard.GateActionType.ALLOW, allowed.type());
        assertTrue(guard.lastCompletionChecklist().get().passed());

        String md = WorkflowRecordStore.renderVerificationMarkdown(new WorkflowRecordStore.VerificationDocument("chk-1",
            "修复", "maven", "mvn test", true, List.of("src/App.java"),
            List.of(new WorkflowRecordStore.VerificationAttempt(1, "mvn test", 0, true, "", "通过", "")), "PASSED"));
        assertTrue(md.contains("### 交付前验证清单（PASS）"), md);
        assertTrue(md.contains("- [x] 测试回归：测试通过，0 未决失败"), md);
    }

    @Test
    void delegatesSupersedesForNodeGradleCargoAndIgnoresOtherKindFailures() {
        var nodeCleared = CompletionVerificationChecklist
            .evaluate(CompletionVerificationChecklist.Input.builder().changedFiles(Set.of("src/app.ts"))
                .verificationChecks(List.of("npx jest a.test.ts → exit 1", "pnpm test → exit 0")).build());
        assertTrue(nodeCleared.passed(), nodeCleared.formatMarkdown());

        var gradleCleared = CompletionVerificationChecklist
            .evaluate(CompletionVerificationChecklist.Input.builder().changedFiles(Set.of("app/src/main/kotlin/App.kt"))
                .verificationChecks(List.of("./gradlew :app:test --tests AppTest → exit 1", "./gradlew test → exit 0"))
                .build());
        assertTrue(gradleCleared.passed(), gradleCleared.formatMarkdown());

        var cargoCleared = CompletionVerificationChecklist
            .evaluate(CompletionVerificationChecklist.Input.builder().changedFiles(Set.of("crates/core/src/lib.rs"))
                .verificationChecks(List.of("cargo test -p core smoke → exit 1", "cargo test --workspace → exit 0"))
                .build());
        assertTrue(cargoCleared.passed(), cargoCleared.formatMarkdown());

        // Kind.OTHER 命令失败不得混入未决测试失败列表
        var otherIgnored = CompletionVerificationChecklist
            .evaluate(CompletionVerificationChecklist.Input.builder().changedFiles(Set.of("src/App.java"))
                .verificationChecks(List.of("git status → exit 1", "mvn test → exit 0")).build());
        assertTrue(otherIgnored.passed(), otherIgnored.formatMarkdown());
    }
}
