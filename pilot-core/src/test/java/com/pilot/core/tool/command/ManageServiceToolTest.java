package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.exec.SandboxMode;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.PermissionDecision;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.workspace.PathValidator;

import tools.jackson.databind.json.JsonMapper;

@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ManageServiceToolTest {
    private static final String SESSION = "session_manage_tool";

    @TempDir
    Path workspace;
    @TempDir
    Path data;

    private String previousDataDir;

    @AfterEach
    void restoreDataDir() {
        if (previousDataDir == null) {
            System.clearProperty("pilot.data.dir");
        } else {
            System.setProperty("pilot.data.dir", previousDataDir);
        }
    }

    @BeforeEach
    void writeFixture() throws Exception {
        previousDataDir = System.getProperty("pilot.data.dir");
        System.setProperty("pilot.data.dir", data.toString());
        Files.writeString(workspace.resolve("ToolServiceFixture.java"), """
            import com.sun.net.httpserver.HttpServer;
            import java.io.OutputStream;
            import java.net.InetAddress;
            import java.net.InetSocketAddress;
            import java.nio.charset.StandardCharsets;

            public class ToolServiceFixture {
                public static void main(String[] args) throws Exception {
                    String portRaw = System.getenv("PORT");
                    int port = Integer.parseInt(portRaw.trim());
                    HttpServer server = HttpServer.create(
                        new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
                    server.createContext("/health", exchange -> {
                        byte[] body = "healthy".getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, body.length);
                        try (OutputStream out = exchange.getResponseBody()) {
                            out.write(body);
                        }
                    });
                    server.start();
                    System.out.println("TOOL_SVC_STARTED:" + port);
                    System.out.flush();
                    Thread.sleep(60_000);
                }
            }
            """);
    }

    @Test
    void supportsAllSixActionsEndToEnd() {
        try (CommandTaskManager tasks = new CommandTaskManager(data, JsonMapper.builder().build());
            ServiceHarness harness = new ServiceHarness(tasks, 6, 5, 50L, 150L, 50L, 2_000L)) {
            ManageServiceTool tool = new ManageServiceTool(harness, new PathValidator(workspace), SESSION)
                .withRunId("run_tool_1").withSandboxMode(() -> SandboxMode.DANGER_FULL_ACCESS);

            assertEquals(ToolNames.MANAGE_SERVICE, tool.name());
            assertTrue(tool.execute(Map.of("action", "list")).contains("没有受管服务"));

            String started =
                tool.execute(Map.of("action", "start", "name", "web", "command", "java ToolServiceFixture.java",
                    "autoPort", true, "readyUrl", "http://127.0.0.1:${PORT}/health", "readyTimeoutSeconds", 15));
            assertFalse(started.startsWith("ERROR:"), started);
            assertTrue(started.contains("状态: READY"), started);
            assertTrue(started.contains("端口: "), started);
            assertTrue(started.contains("URL: http://127.0.0.1:"), started);

            String status = tool.execute(Map.of("action", "status", "name", "web"));
            assertTrue(status.contains("状态: READY"), status);

            String logs = tool.execute(Map.of("action", "logs", "name", "web", "offset", 0, "limit", 4000));
            assertTrue(logs.contains("TOOL_SVC_STARTED:"), logs);

            String listed = tool.execute(Map.of("action", "list"));
            assertTrue(listed.contains("web"), listed);
            assertTrue(listed.contains("READY"), listed);

            // 启动第二个服务后测试 stop 与 stop_all
            String started2 =
                tool.execute(Map.of("action", "start", "name", "api", "command", "java ToolServiceFixture.java",
                    "autoPort", true, "readyUrl", "http://127.0.0.1:${PORT}/health", "readyTimeoutSeconds", 15));
            assertFalse(started2.startsWith("ERROR:"), started2);

            String stoppedOne = tool.execute(Map.of("action", "stop", "name", "web"));
            assertFalse(stoppedOne.startsWith("ERROR:"), stoppedOne);
            assertTrue(stoppedOne.contains("状态: STOPPED"), stoppedOne);

            String stoppedAll = tool.execute(Map.of("action", "stop_all"));
            assertTrue(stoppedAll.contains("已停止当前会话的 1 个受管服务"), stoppedAll);
            assertTrue(tool.execute(Map.of("action", "list")).contains("没有受管服务"));
        }
    }

    @Test
    void enforcesPermissionPoliciesAcrossModesAndHardBlocksUnsafeCommands() {
        try (CommandTaskManager tasks = new CommandTaskManager(data, JsonMapper.builder().build());
            ServiceHarness harness = new ServiceHarness(tasks)) {
            ManageServiceTool tool = new ManageServiceTool(harness, new PathValidator(workspace), SESSION);

            ToolCall startCall = new ToolCall("c1", ToolNames.MANAGE_SERVICE,
                Map.of("action", "start", "name", "web", "command", "java ToolServiceFixture.java"));
            ToolCall stopCall = new ToolCall("c2", ToolNames.MANAGE_SERVICE, Map.of("action", "stop", "name", "web"));
            ToolCall statusCall =
                new ToolCall("c3", ToolNames.MANAGE_SERVICE, Map.of("action", "status", "name", "web"));
            ToolCall logsCall = new ToolCall("c4", ToolNames.MANAGE_SERVICE, Map.of("action", "logs", "name", "web"));
            ToolCall listCall = new ToolCall("c5", ToolNames.MANAGE_SERVICE, Map.of("action", "list"));
            ToolCall detectCall = new ToolCall("c6", ToolNames.MANAGE_SERVICE, Map.of("action", "detect"));

            assertTrue(tool.readOnly(Map.of("action", "detect")));
            assertFalse(tool.confirm(Map.of("action", "detect")));
            assertFalse(tool.hardBlocked(Map.of("action", "detect")));

            for (PermissionMode mode : PermissionMode.values()) {
                PolicyPermissionGate gate = new PolicyPermissionGate(mode);
                PermissionDecision expectedMutating = switch (mode) {
                    case READ_ONLY -> PermissionDecision.DENY;
                    case ASK, AUTO_EDIT -> PermissionDecision.ASK;
                    case AUTO -> PermissionDecision.ALLOW;
                };
                assertEquals(expectedMutating, gate.check(startCall, tool).decision(), "start in " + mode);
                assertEquals(expectedMutating, gate.check(stopCall, tool).decision(), "stop in " + mode);
                assertEquals(PermissionDecision.ALLOW, gate.check(statusCall, tool).decision(), "status in " + mode);
                assertEquals(PermissionDecision.ALLOW, gate.check(logsCall, tool).decision(), "logs in " + mode);
                assertEquals(PermissionDecision.ALLOW, gate.check(listCall, tool).decision(), "list in " + mode);
                assertEquals(PermissionDecision.ALLOW, gate.check(detectCall, tool).decision(), "detect in " + mode);
            }

            // 策略红线命令和 SSRF readyUrl 直接硬阻断（不弹无意义审批）
            Map<String, Object> sudoArgs =
                Map.of("action", "start", "name", "bad", "command", "sudo java ToolServiceFixture.java");
            assertTrue(tool.hardBlocked(sudoArgs));
            assertTrue(tool.readOnly(sudoArgs));
            assertTrue(tool.execute(sudoArgs).startsWith("ERROR:"));

            Map<String, Object> ssrfArgs = Map.of("action", "start", "name", "ssrf", "command",
                "java ToolServiceFixture.java", "readyUrl", "http://169.254.169.254/latest/meta-data");
            assertTrue(tool.hardBlocked(ssrfArgs));
            assertTrue(tool.execute(ssrfArgs).startsWith("ERROR:"));

            // 需要确认的命令（如 npm publish）触发 confirm
            Map<String, Object> publishArgs = Map.of("action", "start", "name", "pub", "command", "npm publish");
            assertTrue(tool.confirm(publishArgs));
            assertTrue(tool.approvalDescription(publishArgs).contains("publish"));
        }
    }

    @Test
    void rejectsMissingRequiredParametersAndBadActions() {
        try (CommandTaskManager tasks = new CommandTaskManager(data, JsonMapper.builder().build());
            ServiceHarness harness = new ServiceHarness(tasks)) {
            ManageServiceTool tool = new ManageServiceTool(harness, new PathValidator(workspace), SESSION);

            assertTrue(tool.execute(Map.of()).startsWith("ERROR:"));
            assertTrue(tool.execute(Map.of("action", "restart")).startsWith("ERROR:"));
            assertTrue(tool.execute(Map.of("action", "start", "name", "web")).startsWith("ERROR:"));
            assertTrue(tool.execute(Map.of("action", "start", "command", "java -version")).startsWith("ERROR:"));
            assertTrue(tool.execute(Map.of("action", "status")).startsWith("ERROR:"));
            assertTrue(tool.execute(Map.of("action", "logs")).startsWith("ERROR:"));
            assertTrue(tool.execute(Map.of("action", "stop")).startsWith("ERROR:"));
            assertTrue(tool.execute(Map.of("action", "detect", "workdir", "../outside")).startsWith("ERROR:"));
        }
    }

    @Test
    void detectsWorkspaceServicesAndProducesCopyableStartSuggestions() throws Exception {
        try (CommandTaskManager tasks = new CommandTaskManager(data, JsonMapper.builder().build());
            ServiceHarness harness = new ServiceHarness(tasks)) {
            ManageServiceTool tool = new ManageServiceTool(harness, new PathValidator(workspace), SESSION);

            String emptyOut = tool.execute(Map.of("action", "detect"));
            assertTrue(emptyOut.contains("未在工作区自动探测到可启动服务"), emptyOut);

            Path frontend = workspace.resolve("frontend");
            Path backend = workspace.resolve("backend");
            Files.createDirectories(frontend);
            Files.createDirectories(backend);
            Files.writeString(frontend.resolve("pnpm-lock.yaml"), "lockfileVersion: '9.0'\n");
            Files.writeString(frontend.resolve("package.json"), """
                {"name": "demo-fe", "scripts": {"dev": "vite"}, "devDependencies": {"vite": "^6.0.0"}}
                """);
            Files.writeString(backend.resolve("pom.xml"), """
                <project><dependencies>
                  <dependency><artifactId>spring-boot-starter-web</artifactId></dependency>
                </dependencies></project>
                """);

            String detected = tool.execute(Map.of("action", "detect"));
            assertTrue(detected.contains("检测到 2 个可启动服务"), detected);
            assertTrue(detected.contains("node-vite"), detected);
            assertTrue(detected.contains("java-spring-boot"), detected);
            assertTrue(detected.contains("SERVER_PORT"), detected);
            assertTrue(detected.contains("manage_service(action=\"start\""), detected);
            assertTrue(detected.contains("port=5173, autoPort=true"), detected);
            assertTrue(detected.contains("port=8080, autoPort=true"), detected);
            assertTrue(detected.contains("workdir=\"frontend\""), detected);
            assertTrue(detected.contains("workdir=\"backend\""), detected);

            String scoped = tool.execute(Map.of("action", "detect", "workdir", "frontend"));
            assertTrue(scoped.contains("检测到 1 个可启动服务"), scoped);
            assertTrue(scoped.contains("workdir=\"frontend\""), scoped);
        }
    }

    @Test
    void persistsVerifiedStartRecipeSoSubsequentDetectSurfacesIt() throws Exception {
        try (CommandTaskManager tasks = new CommandTaskManager(data, JsonMapper.builder().build());
            ServiceHarness harness = new ServiceHarness(tasks, 6, 5, 50L, 150L, 50L, 2_000L)) {
            ManageServiceTool tool = new ManageServiceTool(harness, new PathValidator(workspace), SESSION)
                .withRunId("run_recipe").withSandboxMode(() -> SandboxMode.DANGER_FULL_ACCESS);

            String started =
                tool.execute(Map.of("action", "start", "name", "demo-api", "command", "java ToolServiceFixture.java",
                    "autoPort", true, "readyUrl", "http://127.0.0.1:${PORT}/health", "readyTimeoutSeconds", 15));
            assertFalse(started.startsWith("ERROR:"), started);
            assertTrue(Files.isRegularFile(RuntimeServiceRecipeStore.file(workspace)), "成功启动的服务应持久化到 Pilot 数据目录");
            assertTrue(RuntimeServiceRecipeStore.file(workspace).startsWith(data.toAbsolutePath()));
            assertFalse(Files.exists(workspace.resolve(".pilot")), "不能在用户项目中创建运行记录目录");

            String detected = tool.execute(Map.of("action", "detect"));
            assertTrue(detected.contains("demo-api"), detected);
            assertTrue(detected.contains("java ToolServiceFixture.java"), detected);
            assertTrue(detected.contains("http://127.0.0.1:${PORT}/health"), detected);
            assertTrue(detected.contains(RuntimeServiceRecipeStore.SOURCE), detected);
        }
    }

    @Test
    void detectRendersRecommendedStartupOrderForMultiModuleMavenReactor() throws Exception {
        Files.writeString(workspace.resolve("pom.xml"), """
            <project><packaging>pom</packaging><modules>
              <module>rover-admin</module>
              <module>rover-gateway-bootstrap</module>
              <module>rover-nameserver-bootstrap</module>
            </modules></project>
            """);
        for (String mod : List.of("rover-nameserver-bootstrap", "rover-gateway-bootstrap", "rover-admin")) {
            Path res = Files.createDirectories(workspace.resolve(mod + "/src/main/resources"));
            Files.writeString(workspace.resolve(mod + "/pom.xml"),
                """
                    <project>
                      <parent><groupId>com.rover</groupId><artifactId>rover-suite</artifactId><version>1.0</version></parent>
                      <artifactId>%s</artifactId>
                      <build><plugins><plugin><artifactId>spring-boot-maven-plugin</artifactId></plugin></plugins></build>
                    </project>
                    """
                    .formatted(mod));
            int port = mod.contains("nameserver") ? 8889 : (mod.contains("gateway") ? 8080 : 9090);
            Files.writeString(res.resolve("application.yml"), "server:\n  port: " + port + "\n");
        }
        try (CommandTaskManager tasks = new CommandTaskManager(data, JsonMapper.builder().build());
            ServiceHarness harness = new ServiceHarness(tasks)) {
            ManageServiceTool tool = new ManageServiceTool(harness, new PathValidator(workspace), SESSION);
            String detected = tool.execute(Map.of("action", "detect"));
            assertTrue(detected.contains("检测到 3 个可启动服务"), detected);
            assertTrue(
                detected.contains("推荐启动顺序: rover-nameserver-bootstrap -> rover-gateway-bootstrap -> rover-admin"),
                detected);
            assertTrue(detected.contains("-pl rover-nameserver-bootstrap -am spring-boot:run"), detected);
            assertTrue(detected.contains("-pl rover-admin -am spring-boot:run"), detected);
        }
    }

    @Test
    void supportsRestartReusingSavedConfigAndTailGrepLogs() throws Exception {
        Files.writeString(workspace.resolve("NoisyServiceFixture.java"), """
            import java.util.stream.IntStream;

            public class NoisyServiceFixture {
                public static void main(String[] args) throws Exception {
                    for (int i = 0; i < 400; i++) {
                        System.out.println("BANNER_NOISE_LINE_" + i + "_" + "X".repeat(30));
                    }
                    System.out.println("ERROR_TAIL_STACK: NullPointerException at OrderService:42");
                    System.out.println("NOISY_SVC_READY_MARKER");
                    System.out.flush();
                    Thread.sleep(60_000);
                }
            }
            """);
        try (CommandTaskManager tasks = new CommandTaskManager(data, JsonMapper.builder().build());
            ServiceHarness harness = new ServiceHarness(tasks, 6, 5, 50L, 150L, 50L, 2_000L)) {
            ManageServiceTool turn1Tool = new ManageServiceTool(harness, new PathValidator(workspace), SESSION)
                .withRunId("run_tail_1").withSandboxMode(() -> SandboxMode.DANGER_FULL_ACCESS);

            String started = turn1Tool.execute(Map.of("action", "start", "name", "noisy", "command",
                "java NoisyServiceFixture.java", "readyPattern", "NOISY_SVC_READY_MARKER", "readyTimeoutSeconds", 15));
            assertFalse(started.startsWith("ERROR:"), started);
            assertTrue(started.contains("状态: READY"), started);

            // logs 未传 offset 时默认 tail=true，直接返回尾部最新 500 字符（包含最新报错，不含早期横幅）
            String tailLogs = turn1Tool.execute(Map.of("action", "logs", "name", "noisy", "limit", 500));
            assertTrue(tailLogs.contains("模式: tail"), tailLogs);
            assertTrue(tailLogs.contains("ERROR_TAIL_STACK"), tailLogs);
            assertTrue(tailLogs.contains("NOISY_SVC_READY_MARKER"), tailLogs);
            assertFalse(tailLogs.contains("BANNER_NOISE_LINE_0_"), tailLogs);

            // grep 过滤仅保留匹配行
            String grepLogs =
                turn1Tool.execute(Map.of("action", "logs", "name", "noisy", "tail", true, "grep", "nullpointer"));
            assertTrue(grepLogs.contains("ERROR_TAIL_STACK"), grepLogs);
            assertFalse(grepLogs.contains("BANNER_NOISE_LINE_"), grepLogs);

            // 模拟下一轮新建 ManageServiceTool 实例，仅传 action=restart + name 原地重启并更换 PID
            ManageServiceTool turn2Tool = new ManageServiceTool(harness, new PathValidator(workspace), SESSION)
                .withRunId("run_tail_2").withSandboxMode(() -> SandboxMode.DANGER_FULL_ACCESS);
            String restarted = turn2Tool.execute(Map.of("action", "restart", "name", "noisy"));
            assertFalse(restarted.startsWith("ERROR:"), restarted);
            assertTrue(restarted.contains("状态: READY"), restarted);
            assertTrue(restarted.contains("java NoisyServiceFixture.java"), restarted);

            // 未知服务 restart 返回清晰报错
            assertTrue(turn2Tool.execute(Map.of("action", "restart", "name", "unknown-svc")).startsWith("ERROR:"));
        }
    }
}
