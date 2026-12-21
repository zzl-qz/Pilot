package com.pilot.core.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.PathValidator;

class BrowserTurboBatchTest {
    @TempDir
    Path workspace;
    @TempDir
    Path artifacts;

    @Test
    void chainsLoginClickAssertConsoleNetworkAndObserveInSingleCallWithPasswordMasking() throws Exception {
        String prev = System.getProperty("pilot.artifacts.dir");
        System.setProperty("pilot.artifacts.dir", artifacts.toString());
        try {
            ScriptedBackend backend = new ScriptedBackend();
            List<BrowserEvidenceRecord> records = new ArrayList<>();
            List<BrowserTool.BrowserRuntimeHealth> healthEvents = new ArrayList<>();
            BrowserTool tool = new BrowserTool(backend, "turbo-1", new PathValidator(workspace))
                .withEvidenceRecorder(records::add).withRuntimeHealthListener(healthEvents::add);

            List<Map<String, Object>> steps =
                List.of(Map.of("action", "navigate", "url", "http://localhost:9090/dashboard"),
                    Map.of("action", "fill_form", "fields",
                        List.of(Map.of("label", "用户名", "value", "admin"),
                            Map.of("label", "密码", "value", "SuperSecret99!")),
                        "submit", true),
                    Map.of("action", "wait", "text", "刷新诊断", "ms", 5000),
                    Map.of("action", "click", "targetText", "刷新诊断"), Map.of("action", "assert_text", "text", "运行状态正常"),
                    Map.of("action", "console", "level", "error"), Map.of("action", "network", "failedOnly", true));

            ToolResult result = tool.executeResult(Map.of("action", "batch", "observeAfter", true, "steps", steps));

            assertFalse(result.text().startsWith("ERROR:"), result.text());
            assertTrue(result.text().contains("已完成批量操作 7/7 步"), result.text());
            assertTrue(result.text().contains("assert_text 通过：页面包含 \"运行状态正常\""), result.text());
            assertTrue(result.text().contains("控制台没有记录。"), result.text());
            assertTrue(result.text().contains("没有匹配的网络请求。"), result.text());
            assertTrue(result.text().contains("截图文件:"), result.text());
            assertFalse(result.text().contains("SuperSecret99!"), "密码明文绝不能出现在批量轨迹中: " + result.text());
            assertTrue(result.text().contains("***"), "应脱敏回显密码: " + result.text());
            assertEquals(1, result.images().size(), "observeAfter=true 应返回标准化截图附件");
            assertEquals(1, records.size());
            assertEquals("ok", records.getFirst().status());
            assertFalse(records.getFirst().screenshotPath().isBlank());
            assertEquals(1, healthEvents.size());
            assertTrue(healthEvents.getFirst().healthy());
            assertEquals(List.of("navigate", "fill_form", "wait", "click", "text", "console", "network", "observe"),
                backend.ops);
        } finally {
            restoreArtifactsProp(prev);
        }
    }

    @Test
    void failsFastWithStepIndexPartialTraceAndFreshViewportObservation() throws Exception {
        String prev = System.getProperty("pilot.artifacts.dir");
        System.setProperty("pilot.artifacts.dir", artifacts.toString());
        try {
            ScriptedBackend backend = new ScriptedBackend();
            backend.pageText = "当前页面仅有旧文案";
            List<BrowserEvidenceRecord> records = new ArrayList<>();
            BrowserTool tool =
                new BrowserTool(backend, "turbo-fail", new PathValidator(workspace)).withEvidenceRecorder(records::add);

            List<Map<String, Object>> steps =
                List.of(Map.of("action", "navigate", "url", "http://localhost:9090/dashboard"),
                    Map.of("action", "click", "targetText", "刷新诊断"),
                    Map.of("action", "assert_text", "text", "期望的新诊断指标"), Map.of("action", "console", "level", "error"));

            ToolResult result = tool.executeResult(Map.of("action", "batch", "steps", steps));

            assertTrue(result.text().startsWith("ERROR: 批量操作第 3/4 步 (assert_text) 失败"), result.text());
            assertTrue(result.text().contains("1. [OK] navigate"), result.text());
            assertTrue(result.text().contains("2. [OK] click"), result.text());
            assertTrue(result.text().contains("3. [FAIL] assert_text"), result.text());
            assertTrue(result.text().contains("[最新视口观测]"), result.text());
            assertEquals(1, result.images().size(), "失败短路时应附带最新视口观测截图");
            assertEquals(List.of("navigate", "click", "text", "observe"), backend.ops, "第 4 步不应再执行");
            assertEquals("error", records.getFirst().status());
        } finally {
            restoreArtifactsProp(prev);
        }
    }

    @Test
    void enforcesTurboStepCapAndSafetyGatesForExternalAuthAndPayment() {
        ScriptedBackend backend = new ScriptedBackend();
        BrowserTool tool = new BrowserTool(backend, "turbo-safe", new PathValidator(workspace));

        List<Map<String, Object>> twentyOneSteps = new ArrayList<>();
        twentyOneSteps.add(Map.of("action", "navigate", "url", "http://localhost:9090/"));
        twentyOneSteps.addAll(Collections.nCopies(20, Map.of("action", "wait", "ms", 10)));
        String capErr = tool.execute(Map.of("action", "batch", "steps", twentyOneSteps));
        assertTrue(capErr.startsWith("ERROR:") && capErr.contains("最多包含 20 步"), capErr);

        String externalErr = tool.execute(
            Map.of("action", "batch", "steps", List.of(Map.of("action", "navigate", "url", "https://example.com/"))));
        assertTrue(externalErr.startsWith("ERROR:"), externalErr);

        String crossOriginErr =
            tool.execute(Map.of("action", "batch", "external", true, "purpose", "校验站点", "expected_url",
                "https://example.com/a", "steps", List.of(Map.of("action", "navigate", "url", "https://example.com/a"),
                    Map.of("action", "navigate", "url", "https://evil.test/b"))));
        assertTrue(crossOriginErr.startsWith("ERROR:") && crossOriginErr.contains("越过已审批外网站点边界"), crossOriginErr);

        assertTrue(tool.confirm(Map.of("action", "batch", "steps",
            List.of(Map.of("action", "navigate", "url", "http://localhost:9090/login")))), "批量含登录页应要求确认");
        assertTrue(tool.confirm(Map.of("action", "batch", "external", true, "purpose", "查页", "expected_url",
            "https://unlisted.example.org/p", "steps",
            List.of(Map.of("action", "navigate", "url", "https://unlisted.example.org/p")))), "未加白名单外网应要求确认");

        String paymentBlocked = tool.execute(Map.of("action", "batch", "steps",
            List.of(Map.of("action", "navigate", "url", "http://localhost:9090/checkout"))));
        assertTrue(paymentBlocked.contains("handoff") && paymentBlocked.contains("payment"), paymentBlocked);
        assertTrue(backend.ops.isEmpty(), "被前置拦截的批量操作不应触达浏览器");
    }

    @Test
    void stopsCleanlyOnMidBatchUserTakeoverOrAbsentTextAssertion() {
        ScriptedBackend backend = new ScriptedBackend();
        backend.pageText = "旧报错仍存在";
        BrowserTool tool = new BrowserTool(backend, "turbo-mid", new PathValidator(workspace));

        String absentFail = tool.execute(Map.of("action", "batch", "steps",
            List.of(Map.of("action", "assert_text", "text", "旧报错", "absent", true))));
        assertTrue(absentFail.startsWith("ERROR: 批量操作第 1/1 步 (assert_text) 失败"), absentFail);

        backend.pauseAfterFirstStep = true;
        String pausedResult = tool.execute(
            Map.of("action", "batch", "steps", List.of(Map.of("action", "navigate", "url", "http://localhost:9090/"),
                Map.of("action", "click", "targetText", "提交"))));
        assertTrue(pausedResult.startsWith("用户已接管浏览器"), pausedResult);
        assertTrue(pausedResult.contains("1. [OK] navigate"), pausedResult);
        assertTrue(pausedResult.contains("2. [PAUSED] click"), pausedResult);
    }

    @Test
    void writesWorkspaceScreenshotOutputPathInsideBatchAndRecordsStructuredEvidence() throws Exception {
        String prev = System.getProperty("pilot.artifacts.dir");
        System.setProperty("pilot.artifacts.dir", artifacts.toString());
        try {
            ScriptedBackend backend = new ScriptedBackend();
            List<BrowserEvidenceRecord> records = new ArrayList<>();
            BrowserTool tool =
                new BrowserTool(backend, "turbo-shot", new PathValidator(workspace)).withEvidenceRecorder(records::add);

            ToolResult result = tool.executeResult(Map.of("action", "batch", "steps",
                List.of(Map.of("action", "navigate", "url", "http://localhost:9090/board"),
                    Map.of("action", "screenshot", "outputPath", "shots/batch-board.png"))));

            assertFalse(result.text().startsWith("ERROR:"), result.text());
            assertTrue(result.text().contains("工作区截图: shots/batch-board.png"), result.text());
            Path saved = workspace.resolve("shots/batch-board.png");
            assertTrue(Files.isRegularFile(saved), "batch 内 screenshot(outputPath) 必须真实落盘工作区");
            assertEquals(1, records.size());
            assertEquals("shots/batch-board.png", records.getFirst().outputPath());

            String unsafeErr = tool.execute(Map.of("action", "batch", "steps",
                List.of(Map.of("action", "screenshot", "outputPath", "../escape.png"))));
            assertTrue(unsafeErr.startsWith("ERROR:"), unsafeErr);
        } finally {
            restoreArtifactsProp(prev);
        }
    }

    @Test
    void supportsExpanded20StepsNewAssertionsUploadSwitchTabAndSingleControlRpc() throws Exception {
        Path uploadFile = Files.writeString(workspace.resolve("report.txt"), "hello");
        ScriptedBackend backend = new ScriptedBackend();
        BrowserTool tool = new BrowserTool(backend, "turbo-20", new PathValidator(workspace));

        List<Map<String, Object>> steps = List.of(
            Map.of("action", "navigate", "url", "http://localhost:9090/form"),
            Map.of("action", "upload", "selector", "#file", "files", List.of("report.txt")),
            Map.of("action", "assert_value", "selector", "#title", "value", "草稿"),
            Map.of("action", "assert_selector", "selector", ".item", "minCount", 1),
            Map.of("action", "assert_url", "url", "/form"),
            Map.of("action", "switch_tab", "tabId", "t2"),
            Map.of("action", "assert_no_errors"));

        assertTrue(tool.confirm(Map.of("action", "batch", "steps", steps)), "batch 含 upload 仍需审批保护");
        String output = tool.execute(Map.of("action", "batch", "steps", steps));
        assertFalse(output.startsWith("ERROR:"), output);
        assertTrue(output.contains("已完成批量操作 7/7 步"), output);
        assertTrue(output.contains("assert_url 通过"), output);
        assertTrue(output.contains("assert_no_errors 通过"), output);
        assertEquals(1, backend.controlUpdates, "turbo batch 应整批合并为 1 次 setAgentControl 调用而非逐条 RPC");
        assertTrue(Files.exists(uploadFile));

        // 验证 assert_no_errors 在存在 pageErrors 时准确报错
        backend.pageErrors = 2;
        String errOut = tool.execute(Map.of("action", "batch", "steps",
            List.of(Map.of("action", "navigate", "url", "http://localhost:9090/broken"),
                Map.of("action", "assert_no_errors"))));
        assertTrue(errOut.contains("assert_no_errors 失败") && errOut.contains("pageErrors=2"), errOut);
    }

    private static void restoreArtifactsProp(String previous) {
        if (previous == null) {
            System.clearProperty("pilot.artifacts.dir");
        } else {
            System.setProperty("pilot.artifacts.dir", previous);
        }
    }

    private static final class ScriptedBackend implements BrowserBackend {
        final List<String> ops = new ArrayList<>();
        int controlUpdates;
        int pageErrors;
        String currentUrl = "";
        String pageText = "Dashboard 运行状态正常";
        boolean paused;
        boolean pauseAfterFirstStep;

        @Override
        public Availability availability() {
            return Availability.ready();
        }

        @Override
        public String currentUrl(String sessionId) {
            return currentUrl;
        }

        @Override
        public boolean interactionsPaused(String sessionId) {
            return paused;
        }

        @Override
        public void setAgentControl(String sessionId, boolean active, String status, boolean resume) {
            if (active) {
                controlUpdates++;
            }
        }

        @Override
        public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
            String op = String.valueOf(command.get("op"));
            ops.add(op);
            if ("navigate".equals(op)) {
                currentUrl = String.valueOf(command.get("url"));
                if (pauseAfterFirstStep) {
                    paused = true;
                }
                return new Reply("已打开 " + currentUrl, null, Map.of("url", currentUrl, "title", "Admin", "tabId", "t1",
                    "consoleErrors", 0, "pageErrors", pageErrors, "failedRequests", 0));
            }
            if ("fill_form".equals(op)) {
                return new Reply("已填写表单（含输入 SuperSecret99!）", null,
                    Map.of("url", currentUrl, "title", "Admin", "tabId", "t1"));
            }
            if ("text".equals(op)) {
                return new Reply(pageText, null, Map.of("url", currentUrl, "title", "Admin", "tabId", "t1"));
            }
            if ("console".equals(op)) {
                return new Reply("控制台没有记录。", null,
                    Map.of("url", currentUrl, "tabId", "t1", "consoleErrors", 0, "failedRequests", 0));
            }
            if ("network".equals(op)) {
                return new Reply("没有匹配的网络请求。", null,
                    Map.of("url", currentUrl, "tabId", "t1", "consoleErrors", 0, "failedRequests", 0));
            }
            if ("observe".equals(op) || "screenshot".equals(op)) {
                String path = String.valueOf(command.get("path"));
                writeTinyPng(Path.of(path));
                return new Reply("视口快照 [ref=e1] 刷新诊断", path, Map.of("url", currentUrl, "title", "Admin", "tabId", "t1",
                    "consoleErrors", 0, "failedRequests", 0));
            }
            return new Reply("ok:" + op, null, Map.of("url", currentUrl, "title", "Admin", "tabId", "t1"));
        }

        @Override
        public void closeSession(String sessionId) {
            currentUrl = "";
        }

        private static void writeTinyPng(Path target) {
            try {
                Files.createDirectories(target.getParent());
                BufferedImage img = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
                ImageIO.write(img, "png", target.toFile());
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
