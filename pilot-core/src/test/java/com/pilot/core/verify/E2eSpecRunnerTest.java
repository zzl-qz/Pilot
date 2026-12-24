package com.pilot.core.verify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.ToolResult;
import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

class E2eSpecRunnerTest {
    @TempDir
    Path workspace;

    private HttpServer server;
    private int port;

    @BeforeEach
    void startLoopbackServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/api/orders", exchange -> {
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String resp =
                    "{\"status\":\"created\",\"order\":{\"id\":42,\"items\":[{\"sku\":\"BOOK-1\",\"qty\":2}]},\"echo\":"
                        + (body.isBlank() ? "\"\"" : body) + "}";
                send(exchange, 201, "application/json", resp);
            } else {
                send(exchange, 200, "application/json", "{\"status\":\"ok\",\"count\":3}");
            }
        });
        server.createContext("/redirect-local", exchange -> {
            exchange.getResponseHeaders().add("Location", "/api/orders");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/redirect-ssrf", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data/");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/redirect-loop", exchange -> {
            exchange.getResponseHeaders().add("Location", "/redirect-loop");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopLoopbackServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static void send(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Test
    void executesRealLoopbackHttpAssertionsAndLocalRedirect() {
        String baseUrl = "http://127.0.0.1:" + port;
        E2eAcceptanceSpec spec = new E2eAcceptanceSpec("orders-api", "订单接口回归", 30_000L, List.of(
            new E2eAcceptanceSpec.Scenario("create-order", "创建订单", E2eAcceptanceSpec.ScenarioType.HTTP, 5_000L,
                new E2eAcceptanceSpec.HttpCheck(baseUrl + "/api/orders", "POST",
                    Map.of("Content-Type", "application/json"), "{\"note\":\"e2e\"}", 201, 200, 299, List.of("BOOK-1"),
                    List.of("ERROR"), Map.of("$.status", "created", "order.id", 42, "$.order.items[0].sku", "BOOK-1"),
                    List.of("$.order.items[0].qty", "echo.note"), null, Map.of()),
                null, null, null),
            new E2eAcceptanceSpec.Scenario("local-redirect", "允许本机回环重定向", E2eAcceptanceSpec.ScenarioType.HTTP, 5_000L,
                new E2eAcceptanceSpec.HttpCheck(baseUrl + "/redirect-local", "GET", Map.of(), null, 200, null, null,
                    List.of("ok"), List.of(), Map.of("count", 3), List.of("$.status"), true, Map.of()),
                null, null, null)));

        E2eSpecReport report = new E2eSpecRunner().run(workspace, spec, "sess-http");
        assertTrue(report.allPassed(), report.toSummaryText());
        assertEquals(2, report.passedCount());
        assertEquals(0, report.failedCount());
        assertFalse(report.persistedReportPath().isBlank());
        Path reportFile = workspace.resolve(report.persistedReportPath());
        assertTrue(Files.isRegularFile(reportFile));
    }

    @Test
    void blocksSsrfTargetsOffLoopbackRedirectsAndRedirectLoops() {
        for (String badUrl : List.of("http://169.254.169.254/latest/meta-data", "https://example.com/",
            "http://0.0.0.0:8080/", "http://127.0.0.1@evil.com/", "file:///etc/passwd", "http://2130706433/")) {
            assertThrows(RuntimeException.class, () -> E2eSpecRunner.validateLoopbackUri(badUrl), badUrl);
        }
        // 合法回环全部放行
        E2eSpecRunner.validateLoopbackUri("http://127.0.0.1:" + port + "/api/orders");
        E2eSpecRunner.validateLoopbackUri("http://localhost:" + port + "/api/orders");
        E2eSpecRunner.validateLoopbackUri("http://[::1]:" + port + "/api/orders");

        String baseUrl = "http://127.0.0.1:" + port;
        E2eAcceptanceSpec spec = new E2eAcceptanceSpec("ssrf-guard", "防 SSRF 与重定向环", 30_000L, List.of(
            new E2eAcceptanceSpec.Scenario("ssrf-redirect", "拦截跳出回环重定向", E2eAcceptanceSpec.ScenarioType.HTTP, 5_000L,
                new E2eAcceptanceSpec.HttpCheck(baseUrl + "/redirect-ssrf", "GET", Map.of(), null, 200, null, null,
                    List.of(), List.of(), Map.of(), List.of(), true, Map.of()),
                null, null, null),
            new E2eAcceptanceSpec.Scenario("redirect-loop", "拦截重定向死循环", E2eAcceptanceSpec.ScenarioType.HTTP, 5_000L,
                new E2eAcceptanceSpec.HttpCheck(baseUrl + "/redirect-loop", "GET", Map.of(), null, 200, null, null,
                    List.of(), List.of(), Map.of(), List.of(), true, Map.of()),
                null, null, null)));

        E2eSpecReport report = new E2eSpecRunner().run(workspace, spec);
        assertFalse(report.allPassed());
        assertEquals(2, report.failedCount());
        assertTrue(report.results().get(0).failures().getFirst().contains("禁止重定向跳出本机回环"),
            report.results().get(0).failures().toString());
        assertTrue(report.results().get(1).failures().getFirst().contains("超过上限"),
            report.results().get(1).failures().toString());
    }

    @Test
    void executesCommandAndFilePersistenceAndRejectsShellInjectionOrPathEscape() throws IOException {
        Path dataFile = workspace.resolve("data/state.json");
        Files.createDirectories(dataFile.getParent());
        Files.writeString(dataFile, "{\"saved\":true,\"user\":{\"name\":\"alice\"}}\n");

        String javaBin =
            Path.of(System.getProperty("java.home"), "bin", HostOs.isWindows() ? "java.exe" : "java").toString();
        E2eAcceptanceSpec spec =
            new E2eAcceptanceSpec("cmd-file", "命令与落盘检查", 30_000L,
                List.of(
                    new E2eAcceptanceSpec.Scenario("java-ver", "执行无 shell 注入命令", E2eAcceptanceSpec.ScenarioType.COMMAND,
                        10_000L, null,
                        new E2eAcceptanceSpec.CommandCheck(List.of(javaBin, "-version"), "", 0, List.of("version"),
                            List.of("FATAL")),
                        null, null),
                    new E2eAcceptanceSpec.Scenario("shell-blocked", "拦截直接调用 shell",
                        E2eAcceptanceSpec.ScenarioType.COMMAND, 5_000L, null,
                        new E2eAcceptanceSpec.CommandCheck(List.of("sh", "-c", "echo pwned"), "", 0, List.of(),
                            List.of()),
                        null, null),
                    new E2eAcceptanceSpec.Scenario("file-ok", "验证数据落盘", E2eAcceptanceSpec.ScenarioType.FILE_PERSISTENCE,
                        5_000L, null, null,
                        new E2eAcceptanceSpec.FilePersistenceCheck("data/state.json", true, List.of("alice"),
                            List.of("error"), Map.of("$.saved", true, "$.user.name", "alice"), List.of("$.user")),
                        null),
                    new E2eAcceptanceSpec.Scenario("file-escape", "拦截工作区越界路径",
                        E2eAcceptanceSpec.ScenarioType.FILE_PERSISTENCE, 5_000L, null, null,
                        new E2eAcceptanceSpec.FilePersistenceCheck("../../etc/passwd", true, List.of(), List.of(),
                            Map.of(), List.of()),
                        null)));

        E2eSpecReport report = new E2eSpecRunner().run(workspace, spec);
        assertEquals(2, report.passedCount());
        assertEquals(2, report.failedCount());
        assertEquals(E2eSpecReport.Status.PASS, report.results().get(0).status());
        assertEquals(E2eSpecReport.Status.FAIL, report.results().get(1).status());
        assertTrue(report.results().get(1).failures().getFirst().contains("防止 shell 注入"));
        assertEquals(E2eSpecReport.Status.PASS, report.results().get(2).status());
        assertEquals(E2eSpecReport.Status.FAIL, report.results().get(3).status());
    }

    @Test
    void browserAssertionDegradesGracefullyByDefaultAndValidatesHealthWhenPlugged() {
        E2eAcceptanceSpec spec = new E2eAcceptanceSpec("ui-check", "浏览器运行态检查", 30_000L,
            List.of(new E2eAcceptanceSpec.Scenario("home", "首页渲染与刷新持久",
                E2eAcceptanceSpec.ScenarioType.BROWSER_ASSERTION, 10_000L, null, null, null,
                new E2eAcceptanceSpec.BrowserAssertionCheck("http://127.0.0.1:" + port + "/", List.of("Welcome"),
                    List.of("TypeError"), true, true, true, true, true))));

        E2eSpecReport defaultReport = new E2eSpecRunner().run(workspace, spec);
        assertFalse(defaultReport.allPassed());
        assertFalse(defaultReport.hasFailures());
        assertTrue(defaultReport.degradedUnavailable());
        assertEquals(1, defaultReport.unavailableCount());

        E2eSpecRunner healthyRunner =
            new E2eSpecRunner(null, (check, timeout) -> new E2eSpecRunner.BrowserAssertionResult(true, true,
                "Welcome back, Alice", 0, 0, 0, true, true, "ok"));
        E2eSpecReport healthyReport = healthyRunner.run(workspace, spec);
        assertTrue(healthyReport.allPassed(), healthyReport.toSummaryText());

        E2eSpecRunner brokenRunner =
            new E2eSpecRunner(null, (check, timeout) -> new E2eSpecRunner.BrowserAssertionResult(true, true,
                "Welcome TypeError", 2, 1, 1, false, false, "layout overflow"));
        E2eSpecReport brokenReport = brokenRunner.run(workspace, spec);
        assertTrue(brokenReport.hasFailures());
        List<String> failures = brokenReport.results().getFirst().failures();
        assertTrue(failures.stream().anyMatch(f -> f.contains("consoleErrors=2")), failures.toString());
        assertTrue(failures.stream().anyMatch(f -> f.contains("pageErrors=1")), failures.toString());
        assertTrue(failures.stream().anyMatch(f -> f.contains("failedRequests=1")), failures.toString());
        assertTrue(failures.stream().anyMatch(f -> f.contains("layoutPassed=false")), failures.toString());
        assertTrue(failures.stream().anyMatch(f -> f.contains("reloadPersisted=false")), failures.toString());
    }

    @Test
    void enforcesHardScenarioCapTimeoutClampingAndDeterministicSuiteTimeout() {
        List<E2eAcceptanceSpec.Scenario> tooMany = new ArrayList<>();
        for (int i = 0; i < E2eAcceptanceSpec.MAX_SCENARIOS + 1; i++) {
            tooMany.add(new E2eAcceptanceSpec.Scenario("s-" + i, "s", E2eAcceptanceSpec.ScenarioType.FILE_PERSISTENCE,
                1_000L, null, null, new E2eAcceptanceSpec.FilePersistenceCheck("missing.txt", false, List.of(),
                    List.of(), Map.of(), List.of()),
                null));
        }
        assertThrows(IllegalArgumentException.class,
            () -> new E2eAcceptanceSpec("too-many", "", 10_000L, tooMany).validate());

        E2eAcceptanceSpec clamped =
            new E2eAcceptanceSpec("clamp", "", 999_999L,
                List.of(new E2eAcceptanceSpec.Scenario("s1", "step1", E2eAcceptanceSpec.ScenarioType.COMMAND, 999_999L,
                    null, new E2eAcceptanceSpec.CommandCheck(List.of("tool"), "", 0, List.of(), List.of()), null, null),
                    new E2eAcceptanceSpec.Scenario("s2", "step2", E2eAcceptanceSpec.ScenarioType.COMMAND, 5_000L, null,
                        new E2eAcceptanceSpec.CommandCheck(List.of("tool"), "", 0, List.of(), List.of()), null, null)));
        assertEquals(E2eAcceptanceSpec.MAX_SUITE_TIMEOUT_MS, clamped.effectiveSuiteTimeoutMs());
        assertEquals(E2eAcceptanceSpec.MAX_STEP_TIMEOUT_MS, clamped.scenarios().getFirst().effectiveTimeoutMs());

        // 通过注入时钟确定性验证整套件超时熔断（零 sleep）
        AtomicLong clockNanos = new AtomicLong(0L);
        E2eSpecRunner timeoutRunner = new E2eSpecRunner((dir, argv, timeout) -> {
            clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(1_500L));
            return new E2eSpecRunner.CommandExecutionResult(0, "ok", "", false, "");
        }, null, clockNanos::get);
        E2eAcceptanceSpec shortSuite = new E2eAcceptanceSpec("short", "", 1_000L, clamped.scenarios());
        E2eSpecReport timedOut = timeoutRunner.run(workspace, shortSuite);
        assertTrue(timedOut.suiteTimedOut());
        assertEquals(1, timedOut.passedCount());
        assertEquals(1, timedOut.failedCount());
        assertEquals("suite_timeout", timedOut.results().get(1).failureSignature());
    }

    @Test
    void runE2eSpecToolPersistsSpecReloadsAndWritesMarkdownReport() throws IOException {
        RunE2eSpecTool tool = new RunE2eSpecTool(workspace, "sess-tool");
        assertEquals("run_e2e_spec", tool.name());
        Map<String,
            Object> inlineSpec = Map.of("name", "smoke-api", "description", "本地回环冒烟", "scenarios",
                List.of(Map.of("id", "get-orders", "name", "查询订单", "type", "http", "http",
                    Map.of("url", "http://127.0.0.1:" + port + "/api/orders", "method", "GET", "expectStatus", 200,
                        "expectJsonPathEquals", Map.of("$.status", "ok")))));

        ToolResult savedAndRun = tool.executeResult(Map.of("spec", inlineSpec, "saveAs", "smoke-api"));
        assertTrue(savedAndRun.text().contains("契约已沉淀至：.pilot/e2e/smoke-api.json"), savedAndRun.text());
        assertTrue(savedAndRun.text().contains("PASS"), savedAndRun.text());
        assertEquals(List.of("run_e2e_spec smoke-api → exit 0"), savedAndRun.checks());
        assertTrue(Files.isRegularFile(workspace.resolve(".pilot/e2e/smoke-api.json")));
        assertTrue(Files.isRegularFile(workspace.resolve(".pilot/workflows/sess-tool/e2e-report.md")));
        assertEquals(List.of(".pilot/e2e/smoke-api.json"), E2eSpecRunner.listSpecs(workspace));

        ToolResult rerunByPath = tool.executeResult(Map.of("specPath", "smoke-api"));
        assertTrue(rerunByPath.text().contains("PASS"), rerunByPath.text());
        assertEquals("run_e2e_spec smoke-api → exit 0", tool.checkSummary(null, rerunByPath.text()));
    }

    @Test
    void blocksShellWrapperBypassTrailingDotsAndSymlinkSpecEscape(@TempDir Path outsideDir) throws IOException {
        E2eAcceptanceSpec bypassSpec = new E2eAcceptanceSpec("cmd-bypass", "拦截 shell 包装与尾部点号绕过", 30_000L, List.of(
            new E2eAcceptanceSpec.Scenario("env-sh", "env 包装 sh", E2eAcceptanceSpec.ScenarioType.COMMAND, 5_000L, null,
                new E2eAcceptanceSpec.CommandCheck(List.of("env", "sh", "-c", "echo pwned"), "", 0, List.of(),
                    List.of()),
                null, null),
            new E2eAcceptanceSpec.Scenario("cmd-dot", "Windows cmd 尾部点号", E2eAcceptanceSpec.ScenarioType.COMMAND,
                5_000L, null,
                new E2eAcceptanceSpec.CommandCheck(List.of("cmd.exe.", "/c", "dir"), "", 0, List.of(), List.of()), null,
                null),
            new E2eAcceptanceSpec.Scenario("doas", "doas 提权", E2eAcceptanceSpec.ScenarioType.COMMAND, 5_000L, null,
                new E2eAcceptanceSpec.CommandCheck(List.of("doas", "id"), "", 0, List.of(), List.of()), null, null),
            new E2eAcceptanceSpec.Scenario("pkexec", "pkexec 提权", E2eAcceptanceSpec.ScenarioType.COMMAND, 5_000L, null,
                new E2eAcceptanceSpec.CommandCheck(List.of("pkexec", "id"), "", 0, List.of(), List.of()), null, null),
            new E2eAcceptanceSpec.Scenario("cmd-com", "cmd.com", E2eAcceptanceSpec.ScenarioType.COMMAND, 5_000L, null,
                new E2eAcceptanceSpec.CommandCheck(List.of("cmd.com", "/c", "dir"), "", 0, List.of(), List.of()), null,
                null)));

        E2eSpecReport bypassReport = new E2eSpecRunner().run(workspace, bypassSpec);
        assertEquals(0, bypassReport.passedCount());
        assertEquals(5, bypassReport.failedCount());
        for (E2eSpecReport.ScenarioResult r : bypassReport.results()) {
            assertTrue(r.failures().getFirst().contains("防止 shell 注入"), r.id() + ": " + r.failures());
        }

        // 1. loadSpec 越界路径必须在存在性探测前抛出 WorkspaceViolationException
        Files.createDirectories(workspace.resolve(".pilot/e2e"));
        assertThrows(WorkspaceViolationException.class,
            () -> E2eSpecRunner.loadSpec(workspace, ".pilot/e2e/../../nonexistent-outside.json"));

        // 2. .pilot/e2e 下的符号链接指向工作区外文件必须被拒绝
        Path outsideSpecFile = outsideDir.resolve("secret.json");
        Files.writeString(outsideSpecFile, "{\"name\":\"secret\",\"scenarios\":[]}\n");
        Path symlinkSpec = workspace.resolve(".pilot/e2e/evil.json");
        try {
            Files.createSymbolicLink(symlinkSpec, outsideSpecFile);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("当前环境不支持创建符号链接，跳过软链越界用例: " + e.getMessage());
        }
        assertThrows(WorkspaceViolationException.class, () -> E2eSpecRunner.loadSpec(workspace, "evil"));

        // 3. .pilot 本身为符号链接且 .pilot/e2e 尚不存在时，saveSpec 必须拒绝写入工作区外
        Path symlinkWorkspace = Files.createDirectories(workspace.resolve("sub-ws"));
        Path pilotLink = symlinkWorkspace.resolve(".pilot");
        E2eAcceptanceSpec sample = new E2eAcceptanceSpec("sample", "", 5_000L,
            List.of(new E2eAcceptanceSpec.Scenario("f1", "check", E2eAcceptanceSpec.ScenarioType.FILE_PERSISTENCE,
                1_000L, null, null,
                new E2eAcceptanceSpec.FilePersistenceCheck("a.txt", false, List.of(), List.of(), Map.of(), List.of()),
                null)));
        Files.createSymbolicLink(pilotLink, outsideDir);
        assertThrows(WorkspaceViolationException.class,
            () -> E2eSpecRunner.saveSpec(symlinkWorkspace, "escape", sample));
        assertFalse(Files.exists(outsideDir.resolve("e2e/escape.json")));
    }

    @Test
    void rejectsBlankScenarioTypeAndEmptyRunE2eSpecArgs() {
        IllegalArgumentException nullType =
            assertThrows(IllegalArgumentException.class, () -> E2eAcceptanceSpec.ScenarioType.fromWire(null));
        assertEquals("场景类型 type 不能为空", nullType.getMessage());

        IllegalArgumentException blankType =
            assertThrows(IllegalArgumentException.class, () -> E2eAcceptanceSpec.ScenarioType.fromWire("   "));
        assertEquals("场景类型 type 不能为空", blankType.getMessage());

        assertEquals(E2eAcceptanceSpec.ScenarioType.FILE_PERSISTENCE,
            E2eAcceptanceSpec.ScenarioType.fromWire(" file-persistence "));

        RunE2eSpecTool tool = new RunE2eSpecTool(workspace, "sess-empty");
        assertTrue(tool.executeResult(Map.of()).text().contains("必须提供 spec、specJson 或 specPath 参数之一"));
        assertTrue(tool.executeResult(null).text().contains("必须提供 spec、specJson 或 specPath 参数之一"));
    }
}
