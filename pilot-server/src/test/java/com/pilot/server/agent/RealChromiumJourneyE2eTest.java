package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.browser.BrowserTool;
import com.pilot.core.browser.PlaywrightBackend;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.ManageServiceTool;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.core.util.HostOs;
import com.pilot.core.verify.E2eSpecRunner;
import com.pilot.core.verify.RunE2eSpecTool;
import com.pilot.core.workspace.PathValidator;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 真实 Chromium（Playwright sidecar）全栈交互端到端验收测试：
 * <ul>
 *   <li>通过 {@code manage_service(autoPort=true, readyUrl=...)} 拉起真实回环全栈 Todo 服务（HTML + JSON API + 磁盘落盘）；</li>
 *   <li>通过 {@code run_e2e_spec} 执行跨步骤 {@code vars}/{@code extractJsonPath} + 真实 Chromium {@code fill}/{@code click}/{@code wait}/{@code reload} 持久化闭环；</li>
 *   <li>通过真实 Chromium 访问含未捕获 JS 异常与 HTTP 500 的 {@code /broken} 页面，验证反向报错拦截与 {@code CompletionGate} 硬阻断；</li>
 *   <li>验证 {@code ServiceHarness.stopByRun} 与 {@code PlaywrightBackend.close} 零泄漏回收（进程退出、端口拒绝连接）。</li>
 * </ul>
 */
class RealChromiumJourneyE2eTest {
    private static final Pattern PORT_LINE = Pattern.compile("(?m)^端口:\\s*(\\d+)");
    private static final Pattern PID_LINE = Pattern.compile("(?m)^PID:\\s*(\\d+)");
    private static final String CHROMIUM_ITEM = "E2E-Real-Chromium-Item";

    @TempDir
    Path workspace;
    @TempDir
    Path artifacts;

    private PlaywrightBackend backend;
    private String previousArtifactsDir;

    private record StartedService(int port, long pid) {
    }

    @BeforeEach
    void setUpBrowser() throws Exception {
        Path browserHome = locateBrowserHome();
        Assumptions.assumeTrue(
            browserHome != null && Files.isDirectory(browserHome.resolve("node_modules").resolve("playwright-core")),
            "当前环境未安装 playwright-core（.pilot/browser），跳过真实 Chromium E2E 测试");
        Path node = findNode();
        Assumptions.assumeTrue(node != null, "当前环境未找到 Node.js，跳过真实 Chromium E2E 测试");

        Path sidecarScript = unpackSidecarScripts(artifacts.resolve("sidecar"));
        Map<String, String> env = buildSidecarEnv(browserHome);
        backend = new PlaywrightBackend(node, sidecarScript, artifacts, new ObjectMapper(), 120_000L, env);
        Assumptions.assumeTrue(backend.probe().available(), "本机没有可用的 Chromium：" + backend.availability().reason());

        previousArtifactsDir = System.getProperty("pilot.artifacts.dir");
        System.setProperty("pilot.artifacts.dir", artifacts.toString());
    }

    @AfterEach
    void tearDownBrowser() {
        if (backend != null) {
            backend.close();
            backend = null;
        }
        if (previousArtifactsDir == null) {
            System.clearProperty("pilot.artifacts.dir");
        } else {
            System.setProperty("pilot.artifacts.dir", previousArtifactsDir);
        }
    }

    @Test
    void executesFullStackTodoJourneyInRealChromiumAndReapsServiceCleanly() throws Exception {
        writeTodoServerSource(workspace.resolve("TodoLiveServer.java"));
        JsonMapper mapper = JsonMapper.builder().build();
        PathValidator paths = new PathValidator(workspace);
        String sessionId = "ses_real_chromium_pos";
        String runId = "run_real_chromium_pos";

        try (CommandTaskManager taskManager = new CommandTaskManager(workspace.resolve(".pilot/commands"), mapper);
            ServiceHarness harness = new ServiceHarness(taskManager)) {
            StartedService service = startTodoService(harness, paths, sessionId, runId);
            List<BrowserTool.BrowserRuntimeHealth> healthEvents = new ArrayList<>();
            E2eSpecRunner runner = new E2eSpecRunner(
                E2eRuntimeAdapters.commandExecutor(taskManager, sessionId, paths, () -> false, () -> null),
                E2eRuntimeAdapters.browserAssertionExecutor(backend, sessionId, runId, paths, null, healthEvents::add));
            RunE2eSpecTool e2eTool = new RunE2eSpecTool(workspace, sessionId, runner);

            String baseUrl = "http://127.0.0.1:" + service.port();
            ToolResult result = e2eTool.executeResult(Map.of("spec", buildPositiveJourneySpec(), "saveAs",
                "todo-live-journey", "vars", Map.of("baseUrl", baseUrl)));

            assertTrue(result.text().contains("E2E 验收结果 [todo-live-journey]: PASS（通过 4/4"), result.text());
            assertEquals(List.of("run_e2e_spec todo-live-journey → exit 0"), result.checks());
            assertFalse(healthEvents.isEmpty(), "真实 Chromium 断言必须上报结构化运行态健康事件");
            assertTrue(healthEvents.stream().allMatch(h -> h.consoleErrors() == 0 && h.failedRequests() == 0),
                "正向全栈旅程不得产生任何控制台或网络错误: " + healthEvents);

            String diskJson = Files.readString(workspace.resolve("data/todos.json"), StandardCharsets.UTF_8);
            assertTrue(diskJson.contains("Seed-API-Item") && diskJson.contains(CHROMIUM_ITEM),
                "真实 Chromium 点击提交的条目必须持久化落盘，实际内容:\n" + diskJson);
            String savedSpec =
                Files.readString(workspace.resolve(".pilot/e2e/todo-live-journey.json"), StandardCharsets.UTF_8);
            assertTrue(savedSpec.contains("{{baseUrl}}/api/todos") && !savedSpec.contains(baseUrl),
                "沉淀契约应保留 {{baseUrl}} 占位符以脱离写死端口复用");
            String reportMd =
                Files.readString(workspace.resolve(".pilot/workflows").resolve(sessionId).resolve("e2e-report.md"),
                    StandardCharsets.UTF_8);
            assertTrue(reportMd.contains("**PASS**") && reportMd.contains("提取变量: todoId"), reportMd);

            assertReapedAndPortClosed(harness, sessionId, runId, service);
        }
    }

    @Test
    void interceptsRealChromiumPageErrorAndHttp500AndBlocksCompletionGate() throws Exception {
        writeTodoServerSource(workspace.resolve("TodoBrokenServer.java"));
        JsonMapper mapper = JsonMapper.builder().build();
        PathValidator paths = new PathValidator(workspace);
        String sessionId = "ses_real_chromium_neg";
        String runId = "run_real_chromium_neg";

        try (CommandTaskManager taskManager = new CommandTaskManager(workspace.resolve(".pilot/commands"), mapper);
            ServiceHarness harness = new ServiceHarness(taskManager)) {
            StartedService service = startTodoService(harness, paths, sessionId, runId, "TodoBrokenServer.java");
            String baseUrl = "http://127.0.0.1:" + service.port();
            AtomicReference<AgentLoop> loopRef = new AtomicReference<>();
            List<BrowserTool.BrowserRuntimeHealth> healthEvents = new ArrayList<>();
            E2eSpecRunner runner = new E2eSpecRunner(
                E2eRuntimeAdapters.commandExecutor(taskManager, sessionId, paths, () -> false, () -> null),
                E2eRuntimeAdapters.browserAssertionExecutor(backend, sessionId, runId, paths, null, health -> {
                    healthEvents.add(health);
                    AgentLoop active = loopRef.get();
                    if (active != null) {
                        active.recordBrowserRuntimeHealth(health);
                    }
                }));
            RunE2eSpecTool e2eTool = new RunE2eSpecTool(workspace, sessionId, runner);

            ToolRegistry tools = new ToolRegistry();
            tools.register(e2eTool);
            Map<String, Object> brokenSpec = buildBrokenPageSpec();
            AtomicInteger turn = new AtomicInteger();
            AtomicReference<String> observedE2eOut = new AtomicReference<>("");
            ModelClient model = (messages, defs) -> {
                int step = turn.getAndIncrement();
                if (step == 0) {
                    return new ModelResponse("", List.of(new ToolCall("e2e_broken", ToolNames.RUN_E2E_SPEC,
                        Map.of("spec", brokenSpec, "vars", Map.of("baseUrl", baseUrl)))));
                }
                if (step == 1) {
                    String toolOut = messages.stream().filter(m -> "tool".equals(m.role())).map(Message::content)
                        .reduce((a, b) -> b).orElse("");
                    observedE2eOut.set(toolOut);
                }
                return new ModelResponse("声称页面已验收通过。", List.of());
            };

            AgentLoop.Config cfg =
                new AgentLoop.Config(10, 0, 5, AgentLoop.DEFAULT_SYSTEM_PROMPT, List::of, 60_000, true);
            AgentLoop loop = new AgentLoop(model, tools, new PolicyPermissionGate(PermissionMode.AUTO),
                ApprovalBroker.denyAll(), cfg).withSelfReview(false);
            loopRef.set(loop);

            AgentLoop.Result loopResult = loop.run("执行真实浏览器 E2E 验收", List.of(), ev -> {
            });

            String e2eOut = observedE2eOut.get();
            assertTrue(e2eOut.contains("E2E 验收结果 [broken-page-check]: FAIL"), e2eOut);
            assertTrue(e2eOut.contains("pageErrors="), "应精准捕获真实 Chromium 未捕获 JS pageerror：\n" + e2eOut);
            assertTrue(e2eOut.contains("failedRequests="), "应精准捕获真实 HTTP 500 失败请求：\n" + e2eOut);
            assertTrue(healthEvents.stream().anyMatch(h -> h.hasRuntimeErrors() || h.layoutFailed()),
                "真实 /broken 页面必须触发结构化失败健康信号: " + healthEvents);
            assertTrue(loopResult.failed(), "真实浏览器 E2E 失败后 CompletionGate 必须严格阻断收尾");
            assertTrue(turn.get() >= 2, "模型首次声称完成必须被 CompletionGate 拦下，实际轮数=" + turn.get());

            assertReapedAndPortClosed(harness, sessionId, runId, service);
        }
    }

    private StartedService startTodoService(ServiceHarness harness, PathValidator paths, String sessionId, String runId)
        throws Exception {
        return startTodoService(harness, paths, sessionId, runId, "TodoLiveServer.java");
    }

    private StartedService startTodoService(ServiceHarness harness, PathValidator paths, String sessionId, String runId,
        String sourceFile) {
        ManageServiceTool manageService =
            new ManageServiceTool(harness, paths, sessionId).withRunId(runId).withSandboxEnabled(() -> false);
        String javaBin =
            Path.of(System.getProperty("java.home"), "bin", HostOs.isWindows() ? "java.exe" : "java").toString();
        String out = manageService.execute(new ManageServiceTool.Args("start", "todo-live", javaBin + " " + sourceFile,
            null, null, true, "PORT", null, "http://127.0.0.1:${PORT}/health", null, null, 25, null, null, null, null));
        assertFalse(out.startsWith("ERROR:"), out);
        assertTrue(out.contains("状态: READY"), out);
        int port = extractInt(PORT_LINE, out);
        long pid = extractLong(PID_LINE, out);
        assertTrue(port > 0 && pid > 0, out);
        return new StartedService(port, pid);
    }

    private static Map<String, Object> buildPositiveJourneySpec() {
        return Map.of("name", "todo-live-journey", "description", "真实 Chromium 全栈 Todo 交互与刷新持久化验收", "scenarios",
            List.of(
                Map.of("id", "create-todo", "name", "API 写入种子待办并提取 ID", "type", "http", "http",
                    Map.of("url", "{{baseUrl}}/api/todos", "method", "POST", "headers",
                        Map.of("Content-Type", "application/json"), "body", "{\"title\":\"Seed-API-Item\"}",
                        "expectStatus", 201, "extractJsonPath", Map.of("todoId", "$.id"))),
                Map.of("id", "get-todo", "name", "按提取 ID 查询待办", "type", "http", "http",
                    Map.of("url", "{{baseUrl}}/api/todos/{{todoId}}", "method", "GET", "expectStatus", 200,
                        "expectJsonPathEquals", Map.of("$.id", "{{todoId}}", "$.title", "Seed-API-Item"))),
                Map.of("id", "disk-persist", "name", "验证 JSON 落盘持久化", "type", "file_persistence", "filePersistence",
                    Map.of("path", "data/todos.json", "expectExists", true, "expectContains",
                        List.of("{{todoId}}", "Seed-API-Item"), "expectJsonPathEquals",
                        Map.of("$.todos[0].title", "Seed-API-Item"))),
                Map.of("id", "chromium-journey", "name", "真实 Chromium 填表提交与刷新持久化", "type", "browser_assertion",
                    "browserAssertion",
                    Map.of("url", "{{baseUrl}}/", "actions",
                        List.of(Map.of("action", "fill", "selector", "#todo-input", "text", CHROMIUM_ITEM),
                            Map.of("action", "click", "selector", "#add-todo"),
                            Map.of("action", "wait", "text", CHROMIUM_ITEM, "state", "visible", "ms", 5000)),
                        "expectVisibleText", List.of("Pilot Todo E2E", "Seed-API-Item", CHROMIUM_ITEM),
                        "requireZeroConsoleErrors", true, "requireZeroPageErrors", true, "requireZeroFailedRequests",
                        true, "requireLayoutPassed", true, "verifyReloadPersistence", true))));
    }

    private static Map<String, Object> buildBrokenPageSpec() {
        return Map.of("name", "broken-page-check", "description", "真实 Chromium 反向拦截 JS 异常与 500 失败请求", "scenarios",
            List.of(Map.of("id", "broken-ui", "name", "访问故障页触发 pageerror 与 500", "type", "browser_assertion",
                "browserAssertion",
                Map.of("url", "{{baseUrl}}/broken", "actions", List.of(Map.of("action", "wait", "ms", 300)),
                    "expectVisibleText", List.of("Broken Page"), "requireZeroConsoleErrors", true,
                    "requireZeroPageErrors", true, "requireZeroFailedRequests", true, "requireLayoutPassed", true,
                    "verifyReloadPersistence", false))));
    }

    private static void assertReapedAndPortClosed(ServiceHarness harness, String sessionId, String runId,
        StartedService service) throws InterruptedException {
        assertEquals(1, harness.stopByRun(sessionId, runId));
        assertTrue(harness.list(sessionId).isEmpty(), "stopByRun 后服务列表必须清空");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (!ProcessHandle.of(service.pid()).map(ProcessHandle::isAlive).orElse(false)) {
                break;
            }
            Thread.sleep(50L);
        }
        assertFalse(ProcessHandle.of(service.pid()).map(ProcessHandle::isAlive).orElse(false),
            "受管服务子进程 PID=" + service.pid() + " 回收后仍存活");
        assertThrows(IOException.class, () -> {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", service.port()), 500);
            }
        }, "受管服务回收后端口 " + service.port() + " 必须拒绝连接");
    }

    private Path unpackSidecarScripts(Path sidecarDir) throws IOException {
        Files.createDirectories(sidecarDir);
        List<String> files = new ArrayList<>();
        files.add("browser-sidecar.mjs");
        files.addAll(PlaywrightBackend.SIDECAR_SUPPORT_FILES);
        for (String name : files) {
            try (InputStream in = PlaywrightBackend.class.getResourceAsStream("/browser/" + name)) {
                Assumptions.assumeTrue(in != null, "缺少内置 sidecar 资源: /browser/" + name);
                Files.copy(in, sidecarDir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        return sidecarDir.resolve("browser-sidecar.mjs");
    }

    private Map<String, String> buildSidecarEnv(Path browserHome) {
        String nodeModules = browserHome.resolve("node_modules").toAbsolutePath().normalize().toString();
        String existingNodePath = System.getenv("NODE_PATH");
        String nodePath = existingNodePath == null || existingNodePath.isBlank() ? nodeModules
            : nodeModules + File.pathSeparator + existingNodePath;
        Map<String, String> env = new LinkedHashMap<>();
        env.put("NODE_PATH", nodePath);
        env.put("PILOT_DESKTOP_ENDPOINT", artifacts.resolve("no-desktop.json").toString());
        env.put("PILOT_BROWSER_PREFER_BUNDLED", "false");
        env.put("PILOT_BROWSER_HEADLESS", "true");
        env.put("PILOT_BROWSER_SAVE_ROOTS", workspace.toAbsolutePath().normalize().toString());
        Path browsersDir = browserHome.resolve("browsers");
        if (Files.isDirectory(browsersDir)) {
            env.put("PLAYWRIGHT_BROWSERS_PATH", browsersDir.toAbsolutePath().normalize().toString());
        }
        return env;
    }

    private static Path locateBrowserHome() {
        String configured = System.getProperty("pilot.browser.home", System.getenv("PILOT_BROWSER_HOME"));
        if (configured != null && !configured.isBlank()) {
            Path p = Path.of(configured).toAbsolutePath().normalize();
            if (hasPlaywrightCore(p)) {
                return p;
            }
        }
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        for (int i = 0; i < 6 && dir != null; i++) {
            Path candidate = dir.resolve(".pilot").resolve("browser");
            if (hasPlaywrightCore(candidate)) {
                return candidate;
            }
            Path worktreeMain = resolveMainRepoFromGitWorktree(dir);
            if (worktreeMain != null && hasPlaywrightCore(worktreeMain.resolve(".pilot").resolve("browser"))) {
                return worktreeMain.resolve(".pilot").resolve("browser");
            }
            dir = dir.getParent();
        }
        return null;
    }

    private static boolean hasPlaywrightCore(Path home) {
        return home != null && Files.isDirectory(home.resolve("node_modules").resolve("playwright-core"));
    }

    private static Path resolveMainRepoFromGitWorktree(Path repoDir) {
        Path dotGit = repoDir.resolve(".git");
        if (!Files.isRegularFile(dotGit)) {
            return null;
        }
        try {
            String content = Files.readString(dotGit, StandardCharsets.UTF_8).strip();
            if (!content.startsWith("gitdir:")) {
                return null;
            }
            Path gitDir = Path.of(content.substring("gitdir:".length()).strip());
            if (!gitDir.isAbsolute()) {
                gitDir = repoDir.resolve(gitDir).normalize();
            }
            Path parent = gitDir.getParent();
            if (parent != null && "worktrees".equals(parent.getFileName().toString())) {
                Path dotGitDir = parent.getParent();
                return dotGitDir == null ? null : dotGitDir.getParent();
            }
            return null;
        } catch (IOException e) {
            return null;
        }
    }

    private static Path findNode() {
        String runtime = System.getProperty("pilot.runtime.bin", "");
        String pathEnv = System.getenv("PATH") == null ? "" : System.getenv("PATH");
        List<String> dirs = new ArrayList<>();
        for (String dir : (runtime + File.pathSeparator + pathEnv).split(File.pathSeparator)) {
            if (!dir.isBlank()) {
                dirs.add(dir);
            }
        }
        dirs.addAll(List.of("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin"));
        for (String dir : dirs) {
            for (String name : List.of("node", "node.exe")) {
                Path candidate = Path.of(dir, name);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private static int extractInt(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        assertTrue(m.find(), "未匹配到整数模式 " + pattern + "，原文：\n" + text);
        return Integer.parseInt(m.group(1));
    }

    private static long extractLong(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        assertTrue(m.find(), "未匹配到长整数模式 " + pattern + "，原文：\n" + text);
        return Long.parseLong(m.group(1));
    }

    private static final String TODO_SERVER_TEMPLATE =
        """
            import com.sun.net.httpserver.HttpExchange;
            import com.sun.net.httpserver.HttpServer;
            import java.io.IOException;
            import java.io.OutputStream;
            import java.net.InetSocketAddress;
            import java.nio.charset.StandardCharsets;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.util.ArrayList;
            import java.util.List;
            import java.util.regex.Matcher;
            import java.util.regex.Pattern;

            public class %s {
                private static final Pattern TITLE_RE = Pattern.compile("\\"title\\"\\s*:\\s*\\"([^\\"]*)\\"");
                private static final List<String[]> TODOS = new ArrayList<>();
                private static final Path DATA_FILE = Path.of("data", "todos.json");

                public static void main(String[] args) throws Exception {
                    int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "0"));
                    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
                    server.createContext("/health", ex -> send(ex, 200, "application/json", "{\\"status\\":\\"ok\\"}"));
                    server.createContext("/api/fail", ex -> send(ex, 500, "application/json", "{\\"error\\":\\"server_boom\\"}"));
                    server.createContext("/api/todos", %s::handleTodos);
                    server.createContext("/broken", ex -> send(ex, 200, "text/html; charset=utf-8", brokenHtml()));
                    server.createContext("/", ex -> send(ex, 200, "text/html; charset=utf-8", indexHtml()));
                    server.start();
                    Thread.sleep(600_000L);
                }

                private static synchronized void handleTodos(HttpExchange ex) throws IOException {
                    String method = ex.getRequestMethod();
                    String path = ex.getRequestURI().getPath();
                    if ("POST".equalsIgnoreCase(method)) {
                        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                        Matcher m = TITLE_RE.matcher(body);
                        String title = m.find() ? m.group(1) : "untitled";
                        String id = "todo-" + (TODOS.size() + 1);
                        TODOS.add(new String[] {id, title});
                        persistDisk();
                        send(ex, 201, "application/json",
                            "{\\"id\\":\\"" + esc(id) + "\\",\\"title\\":\\"" + esc(title) + "\\"}");
                        return;
                    }
                    if (path.startsWith("/api/todos/") && path.length() > "/api/todos/".length()) {
                        String id = path.substring("/api/todos/".length());
                        for (String[] item : TODOS) {
                            if (item[0].equals(id)) {
                                send(ex, 200, "application/json",
                                    "{\\"id\\":\\"" + esc(item[0]) + "\\",\\"title\\":\\"" + esc(item[1]) + "\\"}");
                                return;
                            }
                        }
                        send(ex, 404, "application/json", "{\\"error\\":\\"not_found\\"}");
                        return;
                    }
                    send(ex, 200, "application/json", serializeTodos());
                }

                private static void persistDisk() throws IOException {
                    Files.createDirectories(DATA_FILE.getParent());
                    Files.writeString(DATA_FILE, serializeTodos(), StandardCharsets.UTF_8);
                }

                private static String serializeTodos() {
                    StringBuilder sb = new StringBuilder("{\\"todos\\":[");
                    for (int i = 0; i < TODOS.size(); i++) {
                        if (i > 0) sb.append(',');
                        sb.append("{\\"id\\":\\"").append(esc(TODOS.get(i)[0]))
                            .append("\\",\\"title\\":\\"").append(esc(TODOS.get(i)[1])).append("\\"}");
                    }
                    return sb.append("]}").toString();
                }

                private static String esc(String raw) {
                    return raw.replace("\\\\", "\\\\\\\\").replace("\\"", "\\\\\\"");
                }

                private static void send(HttpExchange ex, int status, String contentType, String text) throws IOException {
                    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", contentType);
                    ex.sendResponseHeaders(status, bytes.length);
                    try (OutputStream out = ex.getResponseBody()) {
                        out.write(bytes);
                    }
                }

                private static String indexHtml() {
                    return "<!doctype html><html lang=\\"zh-CN\\"><head><meta charset=\\"utf-8\\"><title>Pilot Todo E2E</title>"
                        + "<style>body{font-family:sans-serif;background:#fff;color:#111;margin:24px;}"
                        + "main{max-width:640px;}input{padding:8px;border:1px solid #444;color:#111;background:#fff;}"
                        + "button{padding:8px 16px;margin-left:8px;background:#111;color:#fff;border:none;cursor:pointer;}"
                        + "li{margin:8px 0;}</style></head><body><main><h1>Pilot Todo E2E</h1>"
                        + "<div><input id=\\"todo-input\\" placeholder=\\"输入待办事项\\">"
                        + "<button id=\\"add-todo\\" type=\\"button\\">添加待办</button></div>"
                        + "<ul id=\\"todo-list\\"></ul></main><script>"
                        + "const list=document.getElementById('todo-list');"
                        + "function render(items){list.innerHTML='';for(const t of items){const li=document.createElement('li');li.textContent=t.id+': '+t.title;list.appendChild(li);}}"
                        + "async function load(){const r=await fetch('/api/todos');const d=await r.json();render(d.todos||[]);}"
                        + "document.getElementById('add-todo').onclick=async()=>{const inp=document.getElementById('todo-input');const title=inp.value.trim();if(!title)return;"
                        + "await fetch('/api/todos',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({title})});inp.value='';await load();};"
                        + "load();</script></body></html>";
                }

                private static String brokenHtml() {
                    return "<!doctype html><html lang=\\"zh-CN\\"><head><meta charset=\\"utf-8\\"><title>Broken Page</title></head>"
                        + "<body style=\\"background:#fff;color:#111;margin:24px;\\"><main><h1>Broken Page</h1></main>"
                        + "<script>fetch('/api/fail');throw new Error('boom');</script></body></html>";
                }
            }
            """;

    private static void writeTodoServerSource(Path file) throws IOException {
        String className = file.getFileName().toString().replace(".java", "");
        Files.writeString(file, TODO_SERVER_TEMPLATE.formatted(className, className), StandardCharsets.UTF_8);
    }
}
