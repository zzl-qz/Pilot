package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.ToolNames;
import com.pilot.server.run.EvidenceStatus;
import com.pilot.server.run.TaskControlService;

import tools.jackson.databind.json.JsonMapper;

class GoalEvidenceTest {
    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void detectsUiWebAndServerControllerRoutePathsWhileExcludingTestsAndDocs() {
        assertTrue(GoalEvidence.isUiWebOrApiPath("frontend/src/App.tsx"));
        assertTrue(GoalEvidence.isUiWebOrApiPath("web/src/client.ts"));
        assertTrue(GoalEvidence.isUiWebOrApiPath("src/components/Modal.jsx"));
        assertTrue(GoalEvidence.isUiWebOrApiPath("src/views/Dashboard.vue"));
        assertTrue(GoalEvidence.isUiWebOrApiPath("src/styles/main.css"));
        assertTrue(GoalEvidence.isUiWebOrApiPath("src/index.html"));
        assertTrue(GoalEvidence.isUiWebOrApiPath("pilot-server/src/main/java/com/pilot/OrderController.java"));
        assertTrue(GoalEvidence.isUiWebOrApiPath("server/routes/orders.py"));
        assertTrue(GoalEvidence.isUiWebOrApiPath("src/api/users.go"));
        assertTrue(GoalEvidence.isUiWebOrApiPath("src/router/index.js"));

        assertFalse(GoalEvidence.isUiWebOrApiPath("pilot-server/src/main/java/com/pilot/OrderService.java"));
        assertFalse(GoalEvidence.isUiWebOrApiPath(
            "rover-gateway-core/src/main/java/com/rover/gateway/core/route/RouteOperationStore.java"));
        assertFalse(GoalEvidence.isUiWebOrApiPath(
            "rover-gateway-core/src/main/java/com/rover/gateway/core/route/RouteInstanceIsolationStore.java"));
        assertFalse(GoalEvidence.isUiWebOrApiPath("src/main/java/com/demo/api/OrderDto.java"));
        assertFalse(GoalEvidence.isUiWebOrApiPath("src/main/java/com/demo/web/WebConfig.java"));
        assertFalse(GoalEvidence.isUiWebOrApiPath("pilot-server/src/test/java/com/pilot/OrderControllerTest.java"));
        assertFalse(GoalEvidence.isUiWebOrApiPath("frontend/src/App.test.tsx"));
        assertFalse(GoalEvidence.isUiWebOrApiPath("frontend/src/types.d.ts"));
        assertFalse(GoalEvidence.isUiWebOrApiPath("docs/overview.html"));
        assertFalse(GoalEvidence.isUiWebOrApiPath("README.md"));
        assertFalse(GoalEvidence.isUiWebOrApiPath(".tmp/debug.tsx"));
    }

    @Test
    void detectsCurrentPassingE2eTestsAndRejectsStaleOrFailingE2e() {
        assertTrue(GoalEvidence.isE2eCommand("npx playwright test → exit 0"));
        assertTrue(GoalEvidence.isE2eCommand("npm run test:e2e → exit 0"));
        assertTrue(GoalEvidence.isE2eCommand("mvn test -Dtest=CheckoutE2ETest → exit 0"));
        assertFalse(GoalEvidence.isE2eCommand("mvn test -Dtest=OrderServiceTest → exit 0"));

        var unitPass = new TaskControlService.Evidence("u1", ToolNames.RUN_COMMAND, ".", "ok", "v1",
            "mvn test -Dtest=OrderControllerTest → exit 0", EvidenceStatus.SUCCESS.name(), "v1", "v1", 10L, "cmd:u1");
        assertFalse(GoalEvidence.hasPassingCurrentE2eTest(List.of(unitPass), "v1"));

        var staleE2e = new TaskControlService.Evidence("e1", ToolNames.RUN_COMMAND, ".", "ok", "v0",
            "npx playwright test → exit 0", EvidenceStatus.SUCCESS.name(), "v0", "v0", 11L, "cmd:e1");
        assertFalse(GoalEvidence.hasPassingCurrentE2eTest(List.of(staleE2e), "v1"));

        var failedE2e = new TaskControlService.Evidence("e2", ToolNames.RUN_COMMAND, ".", "1 failed", "v1",
            "npx playwright test → exit 1", EvidenceStatus.PERMANENT_FAILURE.name(), "v1", "v1", 12L, "cmd:e2");
        assertFalse(GoalEvidence.hasPassingCurrentE2eTest(List.of(failedE2e), "v1"));

        var passedE2e = new TaskControlService.Evidence("e3", ToolNames.RUN_COMMAND, ".", "3 passed", "v1",
            "npx playwright test → exit 0", EvidenceStatus.SUCCESS.name(), "v1", "v1", 13L, "cmd:e2");
        assertTrue(GoalEvidence.hasPassingCurrentE2eTest(List.of(failedE2e, passedE2e), "v1"));
    }

    @Test
    void browserRuntimeGateChecksCurrentVersionAndUnrecoveredLayoutConsoleNetworkFailures() {
        assertNotNull(GoalEvidence.browserRuntimeVerificationGap(mapper, List.of(), "v1"));

        // 旧版本 observe 不算数
        var staleObserve = new TaskControlService.Evidence("b0", ToolNames.BROWSER, "observe", "页面正常", "v0", null,
            EvidenceStatus.SUCCESS.name(), "v0", "v0", 1L, "b:0");
        assertNotNull(GoalEvidence.browserRuntimeVerificationGap(mapper, List.of(staleObserve), "v1"));

        // 当前版本 observe 带控制台错误 JSON -> 拦截
        var consoleErr = new TaskControlService.Evidence("b1", ToolNames.BROWSER, "observe",
            "{\"url\":\"http://localhost:3000\",\"consoleErrors\":[\"TypeError: x is undefined\"]}", "v1", null,
            EvidenceStatus.SUCCESS.name(), "v1", "v1", 2L, "b:1");
        assertTrue(GoalEvidence.hasBrowserRuntimeFailure(mapper, consoleErr));
        assertNotNull(GoalEvidence.browserRuntimeVerificationGap(mapper, List.of(consoleErr), "v1"));

        // 即使 inspect 前置拼接了“通过”摘要，只要第 2 行 JSON 存在网络错误也要检出
        var inspectWithNetErr = new TaskControlService.Evidence("b2", ToolNames.BROWSER, "inspect",
            "DOM 和运行时检查通过，未做视觉核验\n{\"layoutAudit\":{\"pass\":true},\"networkErrors\":[\"500 /api/orders\"]}", "v1",
            null, EvidenceStatus.SUCCESS.name(), "v1", "v1", 3L, "b:2");
        assertTrue(GoalEvidence.hasBrowserRuntimeFailure(mapper, inspectWithNetErr));
        assertNotNull(GoalEvidence.browserRuntimeVerificationGap(mapper, List.of(inspectWithNetErr), "v1"));

        // inspect 布局失败后，单靠普通 observe 不能掩盖布局失败
        var layoutFail = new TaskControlService.Evidence("b3", ToolNames.BROWSER, "inspect", "浏览器布局检查未通过或未完成，请重新观察页面。",
            "v1", null, EvidenceStatus.PERMANENT_FAILURE.name(), "v1", "v1", 4L, "b:3");
        var cleanObserve = new TaskControlService.Evidence("b4", ToolNames.BROWSER, "observe",
            "{\"url\":\"http://localhost:3000\",\"consoleErrors\":[],\"networkErrors\":[]}", "v1", null,
            EvidenceStatus.SUCCESS.name(), "v1", "v1", 5L, "b:4");
        assertNotNull(GoalEvidence.browserRuntimeVerificationGap(mapper, List.of(layoutFail, cleanObserve), "v1"),
            "未修复的布局失败不能被普通 observe 掩盖");

        // 后续同一版本 inspect(layout=true) 通过后才算恢复
        var cleanInspect = new TaskControlService.Evidence("b5", ToolNames.BROWSER, "inspect",
            "DOM 和运行时检查通过，未做视觉核验\n{\"layoutAudit\":{\"pass\":true,\"truncated\":false},\"consoleErrors\":[],\"networkErrors\":[]}",
            "v1", null, EvidenceStatus.SUCCESS.name(), "v1", "v1", 6L, "b:5");
        assertNull(GoalEvidence.browserRuntimeVerificationGap(mapper, List.of(layoutFail, cleanInspect), "v1"));
        assertNull(GoalEvidence.browserRuntimeVerificationGap(mapper, List.of(cleanObserve), "v1"));
    }

    @Test
    void detectsBrowserToolUnavailabilityAndResetsOnSubsequentSuccess() {
        var unavailable = new TaskControlService.Evidence("b1", ToolNames.BROWSER, "observe",
            "ERROR: 浏览器不可用：Chromium executable doesn't exist", "v1", null, EvidenceStatus.PERMANENT_FAILURE.name(),
            "v1", "v1", 1L, "b:1");
        assertTrue(GoalEvidence.isBrowserToolUnavailable(List.of(unavailable)));

        var cdpRefused =
            new TaskControlService.Evidence("b2", ToolNames.BROWSER_AGENT, "", "CDP endpoint connection refused", "v1",
                null, EvidenceStatus.PERMANENT_FAILURE.name(), "v1", "v1", 2L, "b:2");
        assertTrue(GoalEvidence.isBrowserToolUnavailable(List.of(cdpRefused)));

        var normalAppError = new TaskControlService.Evidence("b3", ToolNames.BROWSER, "observe", "页面返回 HTTP 500 内部错误",
            "v1", null, EvidenceStatus.SUCCESS.name(), "v1", "v1", 3L, "b:3");
        assertFalse(GoalEvidence.isBrowserToolUnavailable(List.of(normalAppError)), "被测页面自身错误不算浏览器工具不可用");

        var recovered = new TaskControlService.Evidence("b4", ToolNames.BROWSER, "observe", "页面已加载正常", "v1", null,
            EvidenceStatus.SUCCESS.name(), "v1", "v1", 4L, "b:4");
        assertFalse(GoalEvidence.isBrowserToolUnavailable(List.of(unavailable, recovered)));

        // 成功执行的 browser observe 正文或 consoleErrors 中即使出现“浏览器不可用 / chromium not found”，
        // 也绝不能误判工具不可用从而绕过门禁
        var successPageMentioningUnavailable = new TaskControlService.Evidence("b5", ToolNames.BROWSER, "observe",
            "{\"title\":\"帮助文档：浏览器不可用排查\",\"consoleErrors\":[\"Chromium not found in mock banner\"]}", "v1", null,
            EvidenceStatus.SUCCESS.name(), "v1", "v1", 5L, "b:5");
        assertFalse(GoalEvidence.isBrowserToolUnavailable(List.of(successPageMentioningUnavailable)),
            "SUCCESS 状态的浏览器观测正文提及不可用关键字时不得误判工具不可用");
        assertFalse(GoalEvidence.isBrowserToolUnavailable(List.of(unavailable, successPageMentioningUnavailable)),
            "后续浏览器调用已 SUCCESS 时应清除先前的不可用标记");
        assertNotNull(
            GoalEvidence.browserRuntimeVerificationGap(mapper, List.of(successPageMentioningUnavailable), "v1"),
            "含 consoleErrors 的 SUCCESS 观测仍必须被门禁拦截");
    }

    @Test
    void recoveredSupportsCrossKindBroaderLifecycleAndRejectsNarrowerPass() {
        var compileFail = new TaskControlService.Evidence("c1", ToolNames.RUN_COMMAND, ".", "err", "v1",
            "mvn -pl mod compile → exit 1", EvidenceStatus.PERMANENT_FAILURE.name(), "v1", "v1", 10L, "cmd:c1");
        var testPass = new TaskControlService.Evidence("c2", ToolNames.RUN_COMMAND, ".", "ok", "v1",
            "mvn -pl mod -am test → exit 0", EvidenceStatus.SUCCESS.name(), "v1", "v1", 20L, "cmd:c2");
        assertTrue(GoalEvidence.recovered(compileFail, List.of(compileFail, testPass)),
            "同目录下后续通过的 mvn -pl mod -am test（Kind.TEST）应覆盖前序 mvn -pl mod compile（Kind.BUILD）失败");

        var verifyFail = new TaskControlService.Evidence("v1", ToolNames.RUN_COMMAND, ".", "checkstyle err", "v1",
            "mvn -pl mod verify → exit 1", EvidenceStatus.PERMANENT_FAILURE.name(), "v1", "v1", 10L, "cmd:v1");
        assertFalse(GoalEvidence.recovered(verifyFail, List.of(verifyFail, testPass)),
            "仅通过 mvn test 不得覆盖前序失败的 mvn verify");
    }

    @Test
    void verificationSummaryAndClipRetainCheckstyleAndAggregateTestsAcrossManyPerClassLines() {
        StringBuilder mavenLog = new StringBuilder();
        mavenLog.append("隔离：已隔离，macOS Seatbelt\n任务ID: cmd_99\n状态: COMPLETED\n")
            .append("命令: mvn -pl rover-gateway-core -am checkstyle:check test\n工作目录: /tmp/repo\n退出码: 0\n输出:\n")
            .append("[INFO] Scanning for projects...\n".repeat(40))
            .append("[INFO] You have 0 Checkstyle violations.\n");
        for (int i = 1; i <= 35; i++) {
            mavenLog.append("[INFO] Running com.rover.gateway.core.Suite").append(i).append("Test\n").append(
                "[INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.12 s -- in com.rover.gateway.core.Suite")
                .append(i).append("Test\n");
        }
        mavenLog.append("[INFO] Results:\n[INFO] Tests run: 539, Failures: 0, Errors: 0, Skipped: 0\n")
            .append("[INFO] BUILD SUCCESS\n");

        String summary = GoalEvidence.verificationSummaryLine(mavenLog.toString());
        assertTrue(summary.contains("You have 0 Checkstyle violations"), summary);
        assertTrue(summary.contains("Tests run: 539, Failures: 0, Errors: 0, Skipped: 0"), summary);
        assertTrue(summary.contains("BUILD SUCCESS"), summary);
        assertFalse(summary.contains("-- in com.rover.gateway.core.Suite"), summary);

        String clipped = GoalEvidence.clipStoredResult(ToolNames.RUN_COMMAND, mavenLog.toString(), 3_000);
        assertTrue(clipped.contains("You have 0 Checkstyle violations"), clipped);
        assertTrue(clipped.contains("Tests run: 539, Failures: 0, Errors: 0, Skipped: 0"), clipped);
        assertTrue(clipped.contains("BUILD SUCCESS"), clipped);
    }
}
