package com.pilot.server.ide.run;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import com.pilot.core.session.SessionService;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.util.HostOs;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.WindowsJdkLoopbackSensitive;
import com.pilot.server.security.LocalControlTestConfig;

import tools.jackson.databind.JsonNode;

@SpringBootTest(properties = {"pilot.store=memory", "pilot.runtime.provision=false", "pilot.web-search.local=false"})
@AutoConfigureMockMvc
@Import(LocalControlTestConfig.class)
@WindowsJdkLoopbackSensitive
class RunConfigurationControllerTest {
    private static final Path DATA =
        Path.of(System.getProperty("java.io.tmpdir"), "pilot-run-config-api-" + UUID.randomUUID());

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("pilot.data.dir", DATA::toString);
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    SessionService sessions;
    @Autowired
    CommandTaskManager commands;
    @TempDir
    Path workspace;

    @Test
    void listsAutoDetectedConfigsAndSupportsCustomCrudLifecycle() throws Exception {
        seedSpringAndFrontendWorkspace(workspace);
        String sessionId = sessions.createSession("IDE运行配置", workspace.toString()).id();

        mvc.perform(get("/api/sessions/{id}/ide/run-configs", sessionId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.configs[*].id", hasItem("auto:spring_boot:com.demo.demoapp")))
            .andExpect(jsonPath("$.configs[*].id", hasItem("auto:npm:frontend:dev")))
            .andExpect(jsonPath("$.configs[*].id", hasItem("auto:compound:fullstack")))
            .andExpect(jsonPath("$.activeRuns").isArray());

        String saveBody = Jsons.toJson(Map.of("id", "custom:hello", "name", "Hello Task", "kind", "shell", "command",
            "echo hello-pilot", "env", Map.of("PILOT_DEMO_FLAG", "yes")));
        mvc.perform(post("/api/sessions/{id}/ide/run-configs", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(saveBody)).andExpect(status().isOk()).andExpect(jsonPath("$.id").value("custom:hello"))
            .andExpect(jsonPath("$.autoDetected").value(false));

        mvc.perform(delete("/api/sessions/{id}/ide/run-configs/{cfg}", sessionId, "custom:hello"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.action").value("deleted"));
        mvc.perform(delete("/api/sessions/{id}/ide/run-configs/{cfg}", sessionId, "custom:hello"))
            .andExpect(status().isNotFound());
        mvc.perform(get("/api/sessions/missing-session/ide/run-configs")).andExpect(status().isNotFound());
    }

    @Test
    void rejectsCompoundCyclesInvalidEnvKeysAndWorkdirTraversal() throws Exception {
        String sessionId = sessions.createSession("校验测试", workspace.toString()).id();
        postConfig(sessionId, Map.of("id", "custom:leaf", "name", "Leaf", "kind", "shell", "command", "echo leaf"))
            .andExpect(status().isOk());
        postConfig(sessionId,
            Map.of("id", "custom:comp-a", "name", "Comp A", "kind", "compound", "compoundIds", List.of("custom:leaf")))
            .andExpect(status().isOk());
        postConfig(sessionId, Map.of("id", "custom:comp-b", "name", "Comp B", "kind", "compound", "compoundIds",
            List.of("custom:comp-a"))).andExpect(status().isOk());

        // 自环 A -> A
        postConfig(sessionId,
            Map.of("id", "custom:self", "name", "Self", "kind", "compound", "compoundIds", List.of("custom:self")))
            .andExpect(status().isBadRequest());
        // 间接环 comp-a -> comp-b -> comp-a
        postConfig(sessionId, Map.of("id", "custom:comp-a", "name", "Comp A Cycle", "kind", "compound", "compoundIds",
            List.of("custom:comp-b"))).andExpect(status().isBadRequest());
        // 非法环境变量键名
        postConfig(sessionId, Map.of("id", "custom:bad-env", "name", "Bad Env", "kind", "shell", "command", "echo x",
            "env", Map.of("BAD=KEY", "1"))).andExpect(status().isBadRequest());
        // 工作目录越界
        postConfig(sessionId, Map.of("id", "custom:escape", "name", "Escape", "kind", "shell", "command", "echo x",
            "workdir", "../outside")).andExpect(status().isBadRequest());
        // 非法调试端口与模式
        mvc.perform(post("/api/sessions/{id}/ide/run-configs/{cfg}/start", sessionId, "custom:leaf")
            .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"invalid\"}"))
            .andExpect(status().isBadRequest());
        mvc.perform(post("/api/sessions/{id}/ide/run-configs/{cfg}/start", sessionId, "custom:leaf")
            .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"debug\",\"debugPort\":80}"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void runsBeforeLaunchWithEnvAndAllocatesDebugPort() throws Exception {
        String sessionId = sessions.createSession("调试与预构建", workspace.toString()).id();
        try {
            String echoEnvCmd = HostOs.isWindows() ? "echo tag=%CUSTOM_TAG%" : "echo tag=$CUSTOM_TAG";
            postConfig(sessionId,
                Map.of("id", "custom:chain", "name", "Chain Build", "kind", "shell", "beforeLaunchCommand",
                    "echo before-launch-ok", "command", echoEnvCmd, "debugCommand", "echo debug-port={{DEBUG_PORT}}",
                    "debugKind", "java_jdi", "env", Map.of("CUSTOM_TAG", "pilot-v1")))
                .andExpect(status().isOk());

            MvcResult runResult = mvc
                .perform(post("/api/sessions/{id}/ide/run-configs/{cfg}/start", sessionId, "custom:chain")
                    .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"run\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.mode").value("run")).andReturn();
            String runTaskId = Jsons.readTree(runResult.getResponse().getContentAsString()).path("runs").get(0)
                .path("taskId").asString();
            await().atMost(Duration.ofSeconds(8))
                .until(() -> "COMPLETED".equals(commands.get(sessionId, runTaskId).status()));
            String runLogs = commands.logs(sessionId, runTaskId, 0, 16000).text();
            assertTrue(runLogs.contains("before-launch-ok"), runLogs);
            assertTrue(runLogs.contains("tag=pilot-v1"), runLogs);

            MvcResult debugResult = mvc
                .perform(post("/api/sessions/{id}/ide/run-configs/{cfg}/start", sessionId, "custom:chain")
                    .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"debug\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.mode").value("debug"))
                .andExpect(jsonPath("$.runs[0].debugKind").value("java_jdi")).andReturn();
            JsonNode debugRun = Jsons.readTree(debugResult.getResponse().getContentAsString()).path("runs").get(0);
            int allocatedPort = debugRun.path("debugPort").asInt();
            assertTrue(allocatedPort >= 1024 && allocatedPort <= 65535, "应分配本机空闲端口：" + allocatedPort);
            String debugTaskId = debugRun.path("taskId").asString();
            await().atMost(Duration.ofSeconds(8))
                .until(() -> "COMPLETED".equals(commands.get(sessionId, debugTaskId).status()));
            String debugLogs = commands.logs(sessionId, debugTaskId, 0, 16000).text();
            assertTrue(debugLogs.contains("debug-port=" + allocatedPort), debugLogs);

            // 已结束的历史任务不应被 stop 当作活跃任务返回
            mvc.perform(post("/api/sessions/{id}/ide/run-configs/{cfg}/stop", sessionId, "custom:chain"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.stoppedRuns.length()").value(0));

            // 显式指定已被活跃调试任务占用的 debugPort 应返回 409 CONFLICT
            String sleepCmd = javaSleepCommand(workspace);
            postConfig(sessionId, Map.of("id", "custom:dbg-live", "name", "Live Debug", "kind", "shell", "command",
                sleepCmd, "debugCommand", sleepCmd + " {{DEBUG_PORT}}", "debugKind", "java_jdi"))
                .andExpect(status().isOk());
            MvcResult liveDbg = mvc
                .perform(post("/api/sessions/{id}/ide/run-configs/{cfg}/start", sessionId, "custom:dbg-live")
                    .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"debug\"}"))
                .andExpect(status().isOk()).andReturn();
            int busyPort = Jsons.readTree(liveDbg.getResponse().getContentAsString()).path("runs").get(0)
                .path("debugPort").asInt();
            mvc.perform(post("/api/sessions/{id}/ide/run-configs/{cfg}/start", sessionId, "custom:dbg-live")
                .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"debug\",\"debugPort\":" + busyPort + "}"))
                .andExpect(status().isConflict());
            mvc.perform(post("/api/sessions/{id}/ide/run-configs/{cfg}/stop", sessionId, "custom:dbg-live"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.stoppedRuns.length()").value(1));
        } finally {
            commands.stopSession(sessionId);
        }
    }

    @Test
    void startsRestartsAndStopsCompoundConfigurationsConcurrently() throws Exception {
        String sessionId = sessions.createSession("复合生命周期", workspace.toString()).id();
        String sleepCmd = javaSleepCommand(workspace);
        try {
            postConfig(sessionId, Map.of("id", "custom:svc-a", "name", "Svc A", "kind", "shell", "command", sleepCmd))
                .andExpect(status().isOk());
            postConfig(sessionId, Map.of("id", "custom:svc-b", "name", "Svc B", "kind", "shell", "command", sleepCmd))
                .andExpect(status().isOk());
            postConfig(sessionId, Map.of("id", "custom:fullstack", "name", "Fullstack", "kind", "compound",
                "compoundIds", List.of("custom:svc-a", "custom:svc-b"))).andExpect(status().isOk());

            MvcResult startRes =
                mvc.perform(post("/api/sessions/{id}/ide/run-configs/{cfg}/start", sessionId, "custom:fullstack"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.runs.length()").value(2)).andReturn();
            JsonNode initialRuns = Jsons.readTree(startRes.getResponse().getContentAsString()).path("runs");
            String firstTaskA = initialRuns.get(0).path("taskId").asString();
            String firstTaskB = initialRuns.get(1).path("taskId").asString();
            assertNotNull(firstTaskA);
            assertNotNull(firstTaskB);
            await().atMost(Duration.ofSeconds(8))
                .until(() -> commands.logs(sessionId, firstTaskA, 0, 1024).text().contains("sleep-ready")
                    && commands.logs(sessionId, firstTaskB, 0, 1024).text().contains("sleep-ready"));

            mvc.perform(get("/api/sessions/{id}/ide/run-configs", sessionId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.activeRuns.length()").value(2));

            MvcResult restartRes =
                mvc.perform(post("/api/sessions/{id}/ide/run-configs/{cfg}/restart", sessionId, "custom:fullstack"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.runs.length()").value(2)).andReturn();
            JsonNode restartedRuns = Jsons.readTree(restartRes.getResponse().getContentAsString()).path("runs");
            String secondTaskA = restartedRuns.get(0).path("taskId").asString();
            String secondTaskB = restartedRuns.get(1).path("taskId").asString();
            assertNotEquals(firstTaskA, secondTaskA);
            assertNotEquals(firstTaskB, secondTaskB);
            await().atMost(Duration.ofSeconds(8))
                .until(() -> "CANCELLED".equals(commands.get(sessionId, firstTaskA).status())
                    && "CANCELLED".equals(commands.get(sessionId, firstTaskB).status()));
            await().atMost(Duration.ofSeconds(8))
                .until(() -> commands.logs(sessionId, secondTaskA, 0, 1024).text().contains("sleep-ready")
                    && commands.logs(sessionId, secondTaskB, 0, 1024).text().contains("sleep-ready"));

            mvc.perform(post("/api/sessions/{id}/ide/run-configs/{cfg}/stop", sessionId, "custom:fullstack"))
                .andExpect(status().isOk());
            await().atMost(Duration.ofSeconds(8))
                .until(() -> "CANCELLED".equals(commands.get(sessionId, secondTaskA).status())
                    && "CANCELLED".equals(commands.get(sessionId, secondTaskB).status()));

            mvc.perform(get("/api/sessions/{id}/ide/run-configs", sessionId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.activeRuns.length()").value(0));
        } finally {
            commands.stopSession(sessionId);
        }
    }

    @Test
    void buildsCrossPlatformShellCommandsAndSanitizesHostEnvironment() {
        assertEquals(List.of("cmd.exe", "/d", "/s", "/c", "mvnw.cmd test"),
            RunConfigurationService.shellCommand("mvnw.cmd test", true));
        assertEquals(List.of("cmd.exe", "/d", "/s", "/c", "\"\"C:\\Program Files\\py.exe\" \"app.py\"\""),
            RunConfigurationService.shellCommand("\"C:\\Program Files\\py.exe\" \"app.py\"", true));
        assertEquals(List.of("/bin/sh", "-c", "./mvnw test"),
            RunConfigurationService.shellCommand("./mvnw test", false));

        Map<String, String> env = new LinkedHashMap<>();
        env.put("Path", "C:\\Windows");
        env.put("OPENAI_API_KEY", "host-secret-must-drop");
        RunConfigurationService.prepareEnvironment(env, Map.of("SPRING_PROFILES_ACTIVE", "dev", "PATH", "/custom/bin"));
        assertFalse(env.containsKey("OPENAI_API_KEY"));
        assertEquals("dev", env.get("SPRING_PROFILES_ACTIVE"));
        assertEquals("/custom/bin", env.get("Path"));
        assertEquals("cat", env.get("PAGER"));
    }

    private ResultActions postConfig(String sessionId, Map<String, Object> body) throws Exception {
        return mvc.perform(post("/api/sessions/{id}/ide/run-configs", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(Jsons.toJson(body)));
    }

    private static void seedSpringAndFrontendWorkspace(Path root) throws Exception {
        Files.writeString(root.resolve("pom.xml"), "<project><modelVersion>4.0.0</modelVersion></project>");
        Path app = root.resolve("src/main/java/com/demo/DemoApp.java");
        Files.createDirectories(app.getParent());
        Files.writeString(app, "package com.demo; @SpringBootApplication public class DemoApp {}");
        Path fe = Files.createDirectories(root.resolve("frontend"));
        Files.writeString(fe.resolve("package.json"), "{\"scripts\":{\"dev\":\"vite\"}}");
    }

    private static String javaSleepCommand(Path root) throws Exception {
        Path fixture = root.resolve("SleepFixtureMain.java");
        Files.writeString(fixture, """
            public class SleepFixtureMain {
                public static void main(String[] args) throws Exception {
                    System.out.println("sleep-ready");
                    System.out.flush();
                    Thread.sleep(60_000L);
                }
            }
            """);
        String javaBin =
            Path.of(System.getProperty("java.home"), "bin", HostOs.isWindows() ? "java.exe" : "java").toString();
        String quotedJava = javaBin.contains(" ") ? "\"" + javaBin + "\"" : javaBin;
        return quotedJava + " SleepFixtureMain.java";
    }
}
