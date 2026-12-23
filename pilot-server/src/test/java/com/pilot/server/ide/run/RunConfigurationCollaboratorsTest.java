package com.pilot.server.ide.run;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.session.SessionService;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.wire.Jsons;

class RunConfigurationCollaboratorsTest {

    @TempDir
    Path temp;

    @Test
    void javaScannerResolvesCrossPlatformWrappersAndEntries() throws Exception {
        Path repo = Files.createDirectories(temp.resolve("java-collab"));
        Files.writeString(repo.resolve("mvnw"), "#!/bin/sh\n");
        Files.writeString(repo.resolve("mvnw.cmd"), "@echo off\n");
        Path boot = repo.resolve("src/main/java/com/acme/App.java");
        Files.createDirectories(boot.getParent());
        Files.writeString(boot, "package com.acme; @SpringBootApplication public class App {}");
        Path main = repo.resolve("src/main/java/com/acme/Cli.java");
        Files.writeString(main, "package com.acme; public class Cli { public static void main(String[] args) {} }");

        assertEquals("mvnw.cmd",
            JavaRunConfigurationScanner.resolveWrapper(repo, true, "mvnw.cmd", "./mvnw", "mvnw", "mvn"));
        assertEquals("./mvnw",
            JavaRunConfigurationScanner.resolveWrapper(repo, false, "mvnw.cmd", "./mvnw", "mvnw", "mvn"));

        List<JavaRunConfigurationScanner.JavaEntry> entries =
            JavaRunConfigurationScanner.scanJavaEntries(repo, repo, new AtomicInteger(100));
        assertEquals(2, entries.size());
        assertTrue(entries.get(0).isSpringBoot());
        assertEquals("com.acme.App", entries.get(0).getMainClass());
        assertFalse(entries.get(1).isSpringBoot());
        assertEquals("Cli", entries.get(1).getSimpleName());
    }

    @Test
    void polyglotScannerHandlesNodeInspectorAndCrossPlatformPythonVenv() throws Exception {
        Path repo = Files.createDirectories(temp.resolve("polyglot-collab"));
        Path posixVenv = repo.resolve(".venv/bin/python");
        Files.createDirectories(posixVenv.getParent());
        Files.writeString(posixVenv, "#!/bin/sh\n");
        Path winVenv = repo.resolve(".venv/Scripts/python.exe");
        Files.createDirectories(winVenv.getParent());
        Files.writeString(winVenv, "exe");

        assertEquals(".venv/bin/python", PolyglotRunConfigurationScanner.resolvePythonExecutable(repo, false));
        assertEquals(".venv\\Scripts\\python.exe", PolyglotRunConfigurationScanner.resolvePythonExecutable(repo, true));
        assertEquals("node --inspect-brk=127.0.0.1:{{DEBUG_PORT}} dist/index.js",
            PolyglotRunConfigurationScanner.buildPureNodeDebugCommand("node dist/index.js"));
        assertEquals("", PolyglotRunConfigurationScanner.buildPureNodeDebugCommand("node a.js && node b.js"));
        assertEquals("npm", PolyglotRunConfigurationScanner.detectNodePackageManager(repo, repo));
    }

    @Test
    void launchPlannerPreparesDebugPlanValidatesConflictsAndWrapsShells() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("planner-ws"));
        PathValidator validator = new PathValidator(workspace);
        RunLaunchPlanner planner = new RunLaunchPlanner();

        RunConfiguration boot = RunConfiguration.builder().id("auto:boot").name("Boot")
            .kind(RunConfiguration.KIND_SPRING_BOOT).command("./mvnw spring-boot:run").build();
        assertTrue(RunLaunchPlanner.canRunInDebugMode(boot));
        assertTrue(RunLaunchPlanner.inferAutoDebugCommand(boot).contains(RunConfiguration.JDWP_ARG));

        RunLaunchPlanner.PreparedLaunch debugPlan =
            planner.prepare(boot, RunConfigurationService.MODE_DEBUG, 15_005, validator, null, Set::of);
        assertEquals(15_005, debugPlan.getDebugPort());
        assertEquals(RunConfiguration.DEBUG_JAVA_JDI, debugPlan.getDebugKind());
        assertTrue(debugPlan.getCommand().contains("127.0.0.1:15005"));

        ResponseStatusException conflict = assertThrows(ResponseStatusException.class,
            () -> planner.prepare(boot, RunConfigurationService.MODE_DEBUG, 15_005, validator, null,
                () -> Set.of(15_005)));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());

        assertEquals(List.of("cmd.exe", "/d", "/s", "/c", "echo ok"), RunLaunchPlanner.shellCommand("echo ok", true));
        assertEquals(List.of("/bin/sh", "-c", "echo ok"), RunLaunchPlanner.shellCommand("echo ok", false));

        Map<String, String> env = new LinkedHashMap<>();
        env.put("Path", "C:\\Windows");
        env.put("SECRET_TOKEN", "drop-me");
        RunLaunchPlanner.prepareEnvironment(env, Map.of("APP_ENV", "test", "PATH", "/bin"));
        assertFalse(env.containsKey("SECRET_TOKEN"));
        assertEquals("test", env.get("APP_ENV"));
        assertEquals("/bin", env.get("Path"));
    }

    @Test
    void executionTrackerTracksActiveRunsDebugPortsAndStopsCleanly() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("tracker-ws"));
        Path storage = Files.createDirectories(temp.resolve("tracker-tasks"));
        String sleepCmd = writeSleepFixtureCommand(workspace, "HoldMain");

        RunConfiguration config = RunConfiguration.builder().id("custom:hold").name("Hold")
            .kind(RunConfiguration.KIND_SHELL).command(sleepCmd).build();
        RunLaunchPlanner.PreparedLaunch launch = new RunLaunchPlanner.PreparedLaunch(config, "custom:compound",
            RunConfigurationService.MODE_DEBUG, config.command(), workspace, 15_123, RunConfiguration.DEBUG_JAVA_JDI);

        try (CommandTaskManager tasks = new CommandTaskManager(storage, Jsons.mapper())) {
            RunExecutionTracker tracker = new RunExecutionTracker(tasks);
            RunConfigurationService.ActiveRun started = tracker.start("sess-1", launch);
            assertEquals("custom:hold", started.configId());
            assertEquals(15_123, started.debugPort());
            await().atMost(Duration.ofSeconds(8))
                .until(() -> tasks.logs("sess-1", started.taskId(), 0, 1024).text().contains("fixture-ready"));

            assertEquals(1, tracker.activeRuns("sess-1").size());
            assertEquals(Set.of(15_123), tracker.activeDebugPorts());

            List<RunConfigurationService.ActiveRun> stopped = tracker.stop("sess-1", "custom:compound");
            assertEquals(1, stopped.size());
            tracker.awaitStopped("sess-1", stopped);
            assertTrue(tracker.activeRuns("sess-1").isEmpty());
            assertTrue(tracker.activeDebugPorts().isEmpty());
        }
    }

    @Test
    void serviceAndControllerHandleCrudCompoundLifecycleAndPortEndpointsWithoutLoopback() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("service-ws"));
        Path storage = Files.createDirectories(temp.resolve("service-tasks"));
        String sleepCmd = writeSleepFixtureCommand(workspace, "SvcHoldMain");

        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("协作单测", workspace.toString()).id();
        PortConflictResolver stubResolver = new PortConflictResolver(cmd -> {
            if ("lsof".equals(cmd.get(0))) {
                return new PortConflictResolver.CommandOutput(0, "p5555\ncnode\n");
            }
            return new PortConflictResolver.CommandOutput(0, "");
        }, false, 9999L);

        try (CommandTaskManager tasks = new CommandTaskManager(storage, Jsons.mapper())) {
            RunConfigurationService service = new RunConfigurationService(sessions, tasks,
                new RunConfigurationDetector(), new RunConfigurationStore());
            RunConfigurationController controller = new RunConfigurationController(service, stubResolver);

            // 1. 自定义保存、非法校验与环引用拦截
            controller.save(sessionId, new RunConfigurationService.SaveRequest("custom:svc-a", "Svc A", "shell",
                sleepCmd, sleepCmd + " {{DEBUG_PORT}}", "", Map.of("PILOT_FLAG", "1"), "", "", null, "", "java_jdi",
                ""));
            controller.save(sessionId, new RunConfigurationService.SaveRequest("custom:svc-b", "Svc B", "shell",
                sleepCmd, "", "", Map.of(), "", "", null, "", "", ""));
            controller.save(sessionId, new RunConfigurationService.SaveRequest("custom:stack", "Stack", "compound", "",
                "", "", Map.of(), "", "", List.of("custom:svc-a", "custom:svc-b"), "", "", ""));

            ResponseStatusException selfCycle = assertThrows(ResponseStatusException.class,
                () -> controller.save(sessionId, new RunConfigurationService.SaveRequest("custom:cycle", "Cycle",
                    "compound", "", "", "", Map.of(), "", "", List.of("custom:cycle"), "", "", "")));
            assertEquals(HttpStatus.BAD_REQUEST, selfCycle.getStatusCode());

            // 2. 端口探测与释放接口 + 异常处理器
            Map<String, Object> inspected = controller.inspectPort(sessionId, 8080);
            assertEquals(true, inspected.get("occupied"));
            assertEquals(5555L, inspected.get("pid"));
            assertTrue(controller.releasePort(sessionId, 8080).released());
            assertEquals(HttpStatus.BAD_REQUEST,
                controller.onBadRequest(new IllegalArgumentException("参数错误")).getStatusCode());

            // 3. 复合配置启动、调试端口冲突检测、重启与停止
            RunConfigurationService.StartRunResult started =
                controller.start(sessionId, "custom:stack", new RunConfigurationService.StartRequest("debug", 15_222));
            assertEquals(2, started.runs().size());
            assertEquals(15_222, started.runs().get(0).debugPort());
            String firstTaskA = started.runs().get(0).taskId();
            await().atMost(Duration.ofSeconds(8))
                .until(() -> tasks.logs(sessionId, firstTaskA, 0, 1024).text().contains("fixture-ready"));

            ResponseStatusException portBusy = assertThrows(ResponseStatusException.class, () -> controller
                .start(sessionId, "custom:svc-a", new RunConfigurationService.StartRequest("debug", 15_222)));
            assertEquals(HttpStatus.CONFLICT, portBusy.getStatusCode());

            RunConfigurationService.StartRunResult restarted = controller.restart(sessionId, "custom:stack",
                new RunConfigurationService.StartRequest("run", null));
            assertEquals(2, restarted.runs().size());
            assertNotEquals(firstTaskA, restarted.runs().get(0).taskId());

            RunConfigurationService.StopRunResult stopped = controller.stop(sessionId, "custom:stack");
            assertEquals(2, stopped.stoppedRuns().size());
            assertEquals("deleted", controller.delete(sessionId, "custom:stack", false).action());
            assertTrue(controller.list(sessionId).configs().stream().noneMatch(c -> "custom:stack".equals(c.id())));
        }
    }

    @Test
    void constructorsRejectNullDependencies() {
        assertThrows(IllegalArgumentException.class,
            () -> new RunConfigurationController(null, new PortConflictResolver()));
        assertThrows(IllegalArgumentException.class, () -> new RunConfigurationService(null, null,
            new RunConfigurationDetector(), new RunConfigurationStore()));
        assertThrows(IllegalArgumentException.class, () -> new RunExecutionTracker(null));
        assertThrows(IllegalArgumentException.class, () -> new PortConflictResolver(null, false, 1L));
    }

    private static String writeSleepFixtureCommand(Path root, String className) throws Exception {
        Path fixture = root.resolve(className + ".java");
        Files.writeString(fixture, """
            public class %s {
                public static void main(String[] args) throws Exception {
                    System.out.println("fixture-ready");
                    System.out.flush();
                    Thread.sleep(60_000L);
                }
            }
            """.formatted(className));
        String javaBin =
            Path.of(System.getProperty("java.home"), "bin", HostOs.isWindows() ? "java.exe" : "java").toString();
        String quotedJava = javaBin.contains(" ") ? "\"" + javaBin + "\"" : javaBin;
        return quotedJava + " " + className + ".java";
    }
}
