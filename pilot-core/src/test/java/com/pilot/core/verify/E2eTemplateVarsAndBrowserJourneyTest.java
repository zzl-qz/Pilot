package com.pilot.core.verify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.ToolResult;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * 覆盖跨步骤变量提取/插值、单遍非递归安全边界、插值后安全复核、ReDoS 防护与多步浏览器交互旅程 Schema。
 */
class E2eTemplateVarsAndBrowserJourneyTest {
    @TempDir
    Path workspace;

    private HttpServer server;
    private int port;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/api/orders", exchange -> {
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String resp = """
                    {
                      "status": "created",
                      "token": "tok_secret_987",
                      "order": {
                        "id": 108,
                        "code": "ORD-108",
                        "items": [{"sku": "BOOK-42", "qty": 1}]
                      }
                    }
                    """;
                send(exchange, 201, resp);
            } else {
                String path = exchange.getRequestURI().getPath();
                String auth = exchange.getRequestHeaders().getFirst("Authorization");
                if ("/api/orders/108".equals(path) && "Bearer tok_secret_987".equals(auth)) {
                    send(exchange, 200, "{\"id\":108,\"code\":\"ORD-108\",\"sku\":\"BOOK-42\",\"authorized\":true}");
                } else {
                    send(exchange, 401, "{\"error\":\"unauthorized\"}");
                }
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Test
    void chainsVarsAcrossHttpFileCommandAndBrowserJourneyAndSupportsRuntimeVarOverride() throws IOException {
        Path persistedOrder = workspace.resolve("data/order-108.json");
        Files.createDirectories(persistedOrder.getParent());
        Files.writeString(persistedOrder, "{\"code\":\"ORD-108\",\"sku\":\"BOOK-42\",\"checksum\":\"chk_abc123\"}\n",
            StandardCharsets.UTF_8);

        AtomicReference<List<String>> capturedArgv = new AtomicReference<>();
        AtomicReference<E2eAcceptanceSpec.BrowserAssertionCheck> capturedBrowserCheck = new AtomicReference<>();
        E2eSpecRunner runner = new E2eSpecRunner((dir, argv, timeout) -> {
            capturedArgv.set(argv);
            return new E2eSpecRunner.CommandExecutionResult(0,
                "verify checksum=" + argv.getLast() + "\nbuild_tag=REL-2026-108\n", "", false, "");
        }, (check, timeout) -> {
            capturedBrowserCheck.set(check);
            return new E2eSpecRunner.BrowserAssertionResult(true, true, "Order ORD-108 Ready tag=REL-2026-108", 0, 0, 0,
                true, true, "journey ok");
        });

        RunE2eSpecTool tool = new RunE2eSpecTool(workspace, "sess-vars", runner);
        assertTrue(tool.parameters().toString().contains("vars"));

        String runtimeBaseUrl = "http://127.0.0.1:" + port;
        ToolResult savedRun = tool.executeResult(Map.of("specJson", PORTABLE_CHECKOUT_SPEC_JSON, "saveAs",
            "portable-checkout", "vars", Map.of("baseUrl", runtimeBaseUrl)));
        assertTrue(savedRun.text().contains("PASS（通过 5/5"), savedRun.text());
        assertEquals(List.of("run_e2e_spec portable-checkout → exit 0"), savedRun.checks());

        // 沉淀的 .pilot/e2e/portable-checkout.json 必须保持未展开的 {{baseUrl}} 占位符
        String persistedSpecJson =
            Files.readString(workspace.resolve(".pilot/e2e/portable-checkout.json"), StandardCharsets.UTF_8);
        assertTrue(persistedSpecJson.contains("{{baseUrl}}/api/orders"), persistedSpecJson);
        assertFalse(persistedSpecJson.contains(runtimeBaseUrl), "落盘回归套件不应固化运行时端口");

        // 确认报告不泄漏提取出的敏感变量值
        String reportMd =
            Files.readString(workspace.resolve(".pilot/workflows/sess-vars/e2e-report.md"), StandardCharsets.UTF_8);
        assertTrue(reportMd.contains("提取变量: orderId, orderCode, sku, authToken"), reportMd);
        assertFalse(reportMd.contains("tok_secret_987"), "验收报告不应打印变量值以防敏感令牌泄漏");

        // 确认命令参数与多步浏览器动作均已插值且 wait.ms 已钳制
        assertEquals(List.of("my-verifier", "--checksum", "chk_abc123"), capturedArgv.get());
        assertInterpolatedBrowserJourney(capturedBrowserCheck.get(), runtimeBaseUrl);

        // 通过 specPath 重新加载并传入运行时 vars 复跑回归
        ToolResult rerun =
            tool.executeResult(Map.of("specPath", "portable-checkout", "vars", Map.of("baseUrl", runtimeBaseUrl)));
        assertTrue(rerun.text().contains("PASS（通过 5/5"), rerun.text());
    }

    private static void assertInterpolatedBrowserJourney(E2eAcceptanceSpec.BrowserAssertionCheck resolvedBrowser,
        String runtimeBaseUrl) {
        assertNotNull(resolvedBrowser);
        assertEquals(runtimeBaseUrl + "/orders/108", resolvedBrowser.url());
        assertEquals(List.of("Order ORD-108 Ready", "tag=REL-2026-108"), resolvedBrowser.expectVisibleText());
        assertEquals(List.of("ERR-BOOK-42"), resolvedBrowser.expectAbsentText());
        assertEquals(6, resolvedBrowser.actions().size());
        assertEquals("Code=ORD-108", resolvedBrowser.actions().get(0).text());
        assertEquals(List.of("REL-2026-108"), resolvedBrowser.actions().get(1).values());
        assertEquals("确认 ORD-108", resolvedBrowser.actions().get(2).targetText());
        assertEquals("Enter", resolvedBrowser.actions().get(3).key());
        assertEquals(E2eAcceptanceSpec.MAX_BROWSER_WAIT_MS, resolvedBrowser.actions().get(4).ms());
        assertEquals(runtimeBaseUrl + "/orders/108/done", resolvedBrowser.actions().get(5).url());
    }

    private static final String PORTABLE_CHECKOUT_SPEC_JSON = """
        {
          "name": "portable-checkout",
          "description": "脱离写死端口的端到端跨步骤回归套件",
          "vars": {
            "baseUrl": "http://127.0.0.1:1",
            "expectedSku": "BOOK-42"
          },
          "scenarios": [
            {
              "id": "create-order",
              "name": "创建订单并提取令牌与订单号",
              "type": "http",
              "http": {
                "url": "{{baseUrl}}/api/orders",
                "method": "POST",
                "headers": {"Content-Type": "application/json"},
                "body": "{\\"sku\\":\\"{{expectedSku}}\\"}",
                "expectStatus": 201,
                "extractJsonPath": {
                  "orderId": "$.order.id",
                  "orderCode": "$.order.code",
                  "sku": "$.order.items[0].sku",
                  "authToken": "$.token"
                }
              }
            },
            {
              "id": "fetch-order",
              "name": "使用提取的订单号和令牌查询订单",
              "type": "http",
              "http": {
                "url": "{{baseUrl}}/api/orders/{{orderId}}",
                "method": "GET",
                "headers": {"Authorization": "Bearer {{authToken}}"},
                "expectStatus": 200,
                "expectBodyContains": ["{{sku}}"],
                "expectJsonPathEquals": {"$.code": "{{orderCode}}", "$.sku": "{{sku}}"}
              }
            },
            {
              "id": "check-disk",
              "name": "校验落盘文件并提取校验和",
              "type": "file_persistence",
              "filePersistence": {
                "path": "data/order-{{orderId}}.json",
                "expectExists": true,
                "expectContains": ["{{orderCode}}"],
                "expectJsonPathEquals": {"$.sku": "{{sku}}"},
                "extractJsonPath": {"checksum": "$.checksum"}
              }
            },
            {
              "id": "verify-cli",
              "name": "执行受限命令并正则提取发布标签",
              "type": "command",
              "command": {
                "argv": ["my-verifier", "--checksum", "{{checksum}}"],
                "expectExitCode": 0,
                "expectStdoutContains": ["verify checksum={{checksum}}"],
                "extractRegex": {
                  "releaseTag": "build_tag=([A-Z0-9-]+)",
                  "fullLine": "build_tag=[A-Z0-9-]+"
                }
              }
            },
            {
              "id": "browser-journey",
              "name": "多步浏览器交互旅程插值透传",
              "type": "browser_assertion",
              "browserAssertion": {
                "url": "{{baseUrl}}/orders/{{orderId}}",
                "actions": [
                  {"action": "fill", "selector": "#note", "text": "Code={{orderCode}}"},
                  {"action": "select", "selector": "#tag", "values": ["{{releaseTag}}"]},
                  {"action": "click", "target_text": "确认 {{orderCode}}", "role": "button", "exact": true},
                  {"action": "press", "key": "Enter"},
                  {"action": "wait", "ms": 999999},
                  {"action": "navigate", "url": "{{baseUrl}}/orders/{{orderId}}/done"}
                ],
                "expectVisibleText": ["Order {{orderCode}} Ready", "tag={{releaseTag}}"],
                "expectAbsentText": ["ERR-{{sku}}"],
                "verifyReloadPersistence": true
              }
            }
          ]
        }
        """;

    @Test
    void enforcesSinglePassNonRecursiveInterpolationLimitsAndFailFast() {
        // 1. 严格单遍非递归：a -> {{b}}、b -> {{a}} 绝不递归展开
        Map<String, String> cyclic = Map.of("a", "{{b}}", "b", "{{a}}", "special", "$1\\$0{{a}}");
        assertEquals("{{b}}", E2eTemplateVars.interpolate("{{a}}", cyclic));
        assertEquals("prefix-{{b}}-$1\\$0{{a}}", E2eTemplateVars.interpolate("prefix-{{a}}-{{special}}", cyclic));
        // 普通 JSON 含 }} 但无 {{ 保持原样
        assertEquals("{\"outer\":{\"inner\":1}}", E2eTemplateVars.interpolate("{\"outer\":{\"inner\":1}}", cyclic));

        // 2. 未定义/非法/未闭合占位符立即 fail-fast
        assertThrows(IllegalArgumentException.class,
            () -> E2eTemplateVars.interpolate("http://127.0.0.1:{{missing}}", cyclic));
        assertThrows(IllegalArgumentException.class, () -> E2eTemplateVars.interpolate("{{bad var}}", cyclic));
        assertThrows(IllegalArgumentException.class, () -> E2eTemplateVars.interpolate("{{unclosed", cyclic));

        // 3. 变量名规则与数量/单值长度/展开总长硬上限
        assertThrows(IllegalArgumentException.class, () -> E2eTemplateVars.validateVarName("1bad", "vars"));
        assertThrows(IllegalArgumentException.class, () -> E2eTemplateVars.validateVarName("a/b", "vars"));
        assertThrows(IllegalArgumentException.class, () -> E2eTemplateVars.validateVarName("a".repeat(65), "vars"));
        assertThrows(IllegalArgumentException.class, () -> E2eTemplateVars
            .validateVarMap(Map.of("tooLong", "x".repeat(E2eTemplateVars.MAX_VAR_LENGTH + 1)), "vars"));

        Map<String, String> exactCap = new LinkedHashMap<>();
        for (int i = 0; i < E2eTemplateVars.MAX_VARS; i++) {
            exactCap.put("v" + i, "val-" + i);
        }
        assertEquals(E2eTemplateVars.MAX_VARS,
            E2eTemplateVars.initialContext(exactCap, Map.of("v0", "override")).size());
        assertThrows(IllegalArgumentException.class,
            () -> E2eTemplateVars.initialContext(exactCap, Map.of("extraVar", "boom")));

        // 模板炸弹防 OOM：重复展开超大变量触发 MAX_INTERPOLATED_LENGTH 硬上限
        Map<String, String> bombVars = Map.of("chunk", "A".repeat(E2eTemplateVars.MAX_VAR_LENGTH));
        String bombTemplate =
            "{{chunk}}".repeat((E2eTemplateVars.MAX_INTERPOLATED_LENGTH / E2eTemplateVars.MAX_VAR_LENGTH) + 2);
        assertThrows(IllegalArgumentException.class, () -> E2eTemplateVars.interpolate(bombTemplate, bombVars));
    }

    @Test
    void enforcesAllSecurityBoundariesAfterVariableInterpolation() {
        AtomicInteger commandInvocations = new AtomicInteger();
        AtomicInteger browserInvocations = new AtomicInteger();
        E2eSpecRunner runner = new E2eSpecRunner((dir, argv, timeout) -> {
            commandInvocations.incrementAndGet();
            return new E2eSpecRunner.CommandExecutionResult(0, "should never run", "", false, "");
        }, (check, timeout) -> {
            browserInvocations.incrementAndGet();
            return new E2eSpecRunner.BrowserAssertionResult(true, true, "should never run", 0, 0, 0, true, true, "");
        });

        Map<String, String> evilVars = Map.of("evilUrl", "http://169.254.169.254/latest/meta-data/", "shellBin", "sh",
            "wrapperBin", "env", "winCmdDot", "cmd.exe.", "escapePath", "../../etc/passwd", "escapeDir", "../../");

        E2eAcceptanceSpec spec = new E2eAcceptanceSpec(
            "post-interp-security", "插值后安全复核", 30_000L, List.of(
                new E2eAcceptanceSpec.Scenario(
                    "http-ssrf", "HTTP 插值 SSRF", E2eAcceptanceSpec.ScenarioType.HTTP, 5_000L,
                    new E2eAcceptanceSpec.HttpCheck("{{evilUrl}}", "GET", Map.of(), null, 200, null, null, List.of(),
                        List.of(), Map.of(), List.of(), false, Map.of()),
                    null, null, null),
                new E2eAcceptanceSpec.Scenario("cmd-sh", "命令插值 sh", E2eAcceptanceSpec.ScenarioType.COMMAND, 5_000L,
                    null,
                    new E2eAcceptanceSpec.CommandCheck(List.of("{{shellBin}}", "-c", "echo pwned"), "", 0, List.of(),
                        List.of()),
                    null, null),
                new E2eAcceptanceSpec.Scenario("cmd-env", "命令插值 env 包装器", E2eAcceptanceSpec.ScenarioType.COMMAND,
                    5_000L, null,
                    new E2eAcceptanceSpec.CommandCheck(List.of("{{wrapperBin}}", "id"), "", 0, List.of(), List.of()),
                    null, null),
                new E2eAcceptanceSpec.Scenario("cmd-dot", "命令插值 cmd.exe.", E2eAcceptanceSpec.ScenarioType.COMMAND,
                    5_000L, null,
                    new E2eAcceptanceSpec.CommandCheck(List.of("{{winCmdDot}}", "/c", "dir"), "", 0, List.of(),
                        List.of()),
                    null, null),
                new E2eAcceptanceSpec.Scenario("cmd-workdir-escape", "命令工作目录插值越界",
                    E2eAcceptanceSpec.ScenarioType.COMMAND, 5_000L, null,
                    new E2eAcceptanceSpec.CommandCheck(List.of("my-tool"), "{{escapeDir}}", 0, List.of(),
                        List.of()),
                    null, null),
                new E2eAcceptanceSpec.Scenario("file-escape", "文件落盘路径插值越界",
                    E2eAcceptanceSpec.ScenarioType.FILE_PERSISTENCE, 5_000L, null, null,
                    new E2eAcceptanceSpec.FilePersistenceCheck("{{escapePath}}", true, List.of(), List.of(), Map.of(),
                        List.of()),
                    null),
                new E2eAcceptanceSpec.Scenario("browser-main-ssrf", "浏览器主 URL 插值 SSRF",
                    E2eAcceptanceSpec.ScenarioType.BROWSER_ASSERTION, 5_000L, null, null, null,
                    new E2eAcceptanceSpec.BrowserAssertionCheck("{{evilUrl}}", List.of(), List.of(), true, true, true,
                        true, false)),
                new E2eAcceptanceSpec.Scenario("browser-action-ssrf", "浏览器 navigate 动作插值 SSRF",
                    E2eAcceptanceSpec.ScenarioType.BROWSER_ASSERTION, 5_000L, null, null, null,
                    new E2eAcceptanceSpec.BrowserAssertionCheck("http://127.0.0.1:" + port + "/", List.of(), List.of(),
                        true, true, true, true, false, List.of(new E2eAcceptanceSpec.BrowserAction("navigate", null,
                            null, null, null, null, null, null, "{{evilUrl}}", null, null))))),
            evilVars);

        E2eSpecReport report = runner.run(workspace, spec);
        assertEquals(0, report.passedCount(), report.toSummaryText());
        assertEquals(8, report.failedCount(), report.toSummaryText());
        assertEquals(0, commandInvocations.get(), "非法插值命令必须在进入 CommandExecutor 前被拦下");
        assertEquals(0, browserInvocations.get(), "非法插值浏览器 SSRF 必须在进入 BrowserAssertionExecutor 前被拦下");
        assertTrue(report.results().get(0).failures().getFirst().contains("SSRF"));
        assertTrue(report.results().get(1).failures().getFirst().contains("防止 shell 注入"));
        assertTrue(report.results().get(2).failures().getFirst().contains("防止 shell 注入"));
        assertTrue(report.results().get(3).failures().getFirst().contains("防止 shell 注入"));
        assertTrue(report.results().get(6).failures().getFirst().contains("SSRF"));
        assertTrue(report.results().get(7).failures().getFirst().contains("SSRF"));
    }

    @Test
    void reportsClearExtractionFailuresAndBlocksCatastrophicRegexBacktracking() throws IOException {
        Path badJsonFile = workspace.resolve("data/broken.json");
        Files.createDirectories(badJsonFile.getParent());
        Files.writeString(badJsonFile,
            "{\"short\":\"ok\",\"huge\":\"" + "z".repeat(E2eTemplateVars.MAX_VAR_LENGTH + 5) + "\"}\n",
            StandardCharsets.UTF_8);

        E2eSpecRunner runner = new E2eSpecRunner(
            (dir, argv, timeout) -> new E2eSpecRunner.CommandExecutionResult(0, "a".repeat(40) + "!", "", false, ""),
            null);

        String baseUrl = "http://127.0.0.1:" + port;
        E2eAcceptanceSpec spec = new E2eAcceptanceSpec("extract-failures", "提取失败与 ReDoS 防护", 30_000L,
            List.of(
                new E2eAcceptanceSpec.Scenario("missing-jsonpath", "缺失 JSONPath 提取失败",
                    E2eAcceptanceSpec.ScenarioType.HTTP, 5_000L,
                    new E2eAcceptanceSpec.HttpCheck(baseUrl + "/api/orders", "POST", Map.of(), "{}", 201, null, null,
                        List.of(), List.of(), Map.of(), List.of(), false, Map.of("orderId", "$.order.nonexistent")),
                    null, null, null),
                new E2eAcceptanceSpec.Scenario("non-scalar-jsonpath", "非标量 JSONPath 提取失败",
                    E2eAcceptanceSpec.ScenarioType.HTTP, 5_000L,
                    new E2eAcceptanceSpec.HttpCheck(baseUrl + "/api/orders", "POST", Map.of(), "{}", 201, null, null,
                        List.of(), List.of(), Map.of(), List.of(), false, Map.of("wholeOrder", "$.order")),
                    null, null, null),
                new E2eAcceptanceSpec.Scenario("downstream-missing-var", "上游提取失败后下游未定义占位符显式报错",
                    E2eAcceptanceSpec.ScenarioType.HTTP, 5_000L,
                    new E2eAcceptanceSpec.HttpCheck(baseUrl + "/api/orders/{{orderId}}", "GET", Map.of(), null, 200,
                        null, null, List.of(), List.of(), Map.of(), List.of(), false, Map.of()),
                    null, null, null),
                new E2eAcceptanceSpec.Scenario("file-var-too-long", "文件提取变量超长拦截",
                    E2eAcceptanceSpec.ScenarioType.FILE_PERSISTENCE, 5_000L, null, null,
                    new E2eAcceptanceSpec.FilePersistenceCheck("data/broken.json", true, List.of(), List.of(), Map.of(),
                        List.of(), Map.of("hugeVal", "$.huge")),
                    null),
                new E2eAcceptanceSpec.Scenario("regex-no-match", "正则未命中失败", E2eAcceptanceSpec.ScenarioType.COMMAND,
                    5_000L, null,
                    new E2eAcceptanceSpec.CommandCheck(List.of("my-tool"), "", 0, List.of(), List.of(),
                        Map.of("ver", "version=(\\d+)")),
                    null, null),
                new E2eAcceptanceSpec.Scenario("redos-guard", "灾难性回溯正则触发步数上限", E2eAcceptanceSpec.ScenarioType.COMMAND,
                    5_000L, null, new E2eAcceptanceSpec.CommandCheck(List.of("my-tool"), "", 0, List.of(), List.of(),
                        Map.of("evil", "((a+)+)+$")),
                    null, null)));

        E2eSpecReport report = runner.run(workspace, spec);
        assertEquals(0, report.passedCount());
        assertEquals(6, report.failedCount());
        assertTrue(report.results().get(0).failures().getFirst().contains("$.order.nonexistent"),
            report.results().get(0).failures().toString());
        assertTrue(report.results().get(1).failures().getFirst().contains("标量值"),
            report.results().get(1).failures().toString());
        assertTrue(report.results().get(2).failures().getFirst().contains("未定义的模板变量: {{orderId}}"),
            report.results().get(2).failures().toString());
        assertTrue(report.results().get(3).failures().getFirst().contains("超过硬上限"),
            report.results().get(3).failures().toString());
        assertTrue(report.results().get(4).failures().getFirst().contains("未匹配正则"),
            report.results().get(4).failures().toString());
        assertTrue(report.results().get(5).failures().getFirst().contains("防 ReDoS"),
            report.results().get(5).failures().toString());
    }

    @Test
    void enforcesBrowserActionWhitelistMaxStepsAndWaitClamping() {
        // wait.ms 严格钳制在 50..15000
        E2eAcceptanceSpec.BrowserAction tooFast =
            new E2eAcceptanceSpec.BrowserAction("wait", null, null, null, null, null, null, null, null, null, 1);
        E2eAcceptanceSpec.BrowserAction tooSlow =
            new E2eAcceptanceSpec.BrowserAction("wait", null, null, null, null, null, null, null, null, null, 90_000);
        E2eAcceptanceSpec.BrowserAction defaultWait =
            new E2eAcceptanceSpec.BrowserAction("wait", null, null, null, null, null, null, null, null, null, null);
        assertEquals(50, tooFast.ms());
        assertEquals(15_000, tooSlow.ms());
        assertEquals(E2eAcceptanceSpec.DEFAULT_BROWSER_WAIT_MS, defaultWait.effectiveWaitMs());

        // 超过 MAX_BROWSER_ACTIONS (20) 步必须拒绝
        List<E2eAcceptanceSpec.BrowserAction> twentyOne = new ArrayList<>();
        for (int i = 0; i < E2eAcceptanceSpec.MAX_BROWSER_ACTIONS + 1; i++) {
            twentyOne.add(
                new E2eAcceptanceSpec.BrowserAction("wait", null, null, null, null, null, null, null, null, null, 100));
        }
        E2eAcceptanceSpec tooLongJourney = new E2eAcceptanceSpec("too-many-actions", "", 10_000L,
            List.of(new E2eAcceptanceSpec.Scenario("b1", "browser", E2eAcceptanceSpec.ScenarioType.BROWSER_ASSERTION,
                5_000L, null, null, null, new E2eAcceptanceSpec.BrowserAssertionCheck("http://127.0.0.1:8080/",
                    List.of(), List.of(), true, true, true, true, false, twentyOne))));
        assertThrows(IllegalArgumentException.class, tooLongJourney::validate);

        // 禁止循环/跳转/eval 等非白名单动作
        for (String forbidden : List.of("loop", "while", "if", "goto", "jump", "evaluate", "eval", "")) {
            E2eAcceptanceSpec bad = new E2eAcceptanceSpec("bad-action", "", 10_000L,
                List.of(new E2eAcceptanceSpec.Scenario("b1", "browser",
                    E2eAcceptanceSpec.ScenarioType.BROWSER_ASSERTION, 5_000L, null, null, null,
                    new E2eAcceptanceSpec.BrowserAssertionCheck("http://127.0.0.1:8080/", List.of(), List.of(), true,
                        true, true, true, false, List.of(new E2eAcceptanceSpec.BrowserAction(forbidden, "#x", null,
                            null, null, "v", "Enter", List.of("a"), "http://127.0.0.1:8080/", null, 100))))));
            assertThrows(IllegalArgumentException.class, bad::validate, "应拒绝动作: " + forbidden);
        }

        // 验证旧 8 参数 BrowserAssertionCheck 构造器与 9 参数行为完全兼容
        E2eAcceptanceSpec.BrowserAssertionCheck legacy = new E2eAcceptanceSpec.BrowserAssertionCheck(
            "http://127.0.0.1:4173/", List.of("Hello"), List.of("Err"), true, true, false, true, false);
        assertEquals("http://127.0.0.1:4173/", legacy.url());
        assertTrue(legacy.checkZeroConsoleErrors());
        assertTrue(legacy.checkZeroPageErrors());
        assertFalse(legacy.checkZeroFailedRequests());
        assertTrue(legacy.checkLayoutPassed());
        assertFalse(legacy.checkReloadPersistence());
        assertTrue(legacy.actions().isEmpty());
    }

    @Test
    void enforcesMaxVarsCapDuringExtractionAndRejectsInvalidRuntimeVarsBeforeSave() {
        Map<String, String> sixtyFour = new LinkedHashMap<>();
        for (int i = 0; i < E2eTemplateVars.MAX_VARS; i++) {
            sixtyFour.put("k" + i, "v" + i);
        }
        String baseUrl = "http://127.0.0.1:" + port;
        E2eAcceptanceSpec capSpec = new E2eAcceptanceSpec("var-cap", "", 10_000L, List.of(
            new E2eAcceptanceSpec.Scenario("overwrite-ok", "覆写已有键允许", E2eAcceptanceSpec.ScenarioType.HTTP, 5_000L,
                new E2eAcceptanceSpec.HttpCheck(baseUrl + "/api/orders", "POST", Map.of(), "{}", 201, null, null,
                    List.of(), List.of(), Map.of(), List.of(), false, Map.of("k0", "$.order.code")),
                null, null, null),
            new E2eAcceptanceSpec.Scenario("add-65th-fail", "新增第 65 个键拦截", E2eAcceptanceSpec.ScenarioType.HTTP, 5_000L,
                new E2eAcceptanceSpec.HttpCheck(baseUrl + "/api/orders", "POST", Map.of(), "{}", 201, null, null,
                    List.of(), List.of(), Map.of(), List.of(), false, Map.of("k65", "$.order.code")),
                null, null, null)),
            sixtyFour);
        E2eSpecReport capReport = new E2eSpecRunner().run(workspace, capSpec);
        assertEquals(E2eSpecReport.Status.PASS, capReport.results().get(0).status(), capReport.toSummaryText());
        assertEquals(E2eSpecReport.Status.FAIL, capReport.results().get(1).status(), capReport.toSummaryText());
        assertTrue(capReport.results().get(1).failures().getFirst().contains("超过硬上限"),
            capReport.results().get(1).failures().toString());

        // RunE2eSpecTool 传入非法运行时 vars 时应报错且不提前落盘 saveAs
        RunE2eSpecTool tool = new RunE2eSpecTool(workspace, "sess-bad-vars");
        Map<String, Object> inlineSpec = Map.of("name", "bad-vars", "scenarios", List.of(Map.of("id", "s1", "type",
            "http", "http", Map.of("url", baseUrl + "/api/orders", "method", "POST", "expectStatus", 201))));
        ToolResult bad = tool
            .executeResult(Map.of("spec", inlineSpec, "saveAs", "should-not-save", "vars", Map.of("1invalid", "x")));
        assertTrue(bad.text().startsWith("ERROR:"), bad.text());
        assertFalse(Files.exists(workspace.resolve(".pilot/e2e/should-not-save.json")));
    }
}
