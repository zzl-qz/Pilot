package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.workspace.PathValidator;

import tools.jackson.databind.json.JsonMapper;

@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ServiceHarnessTest {
    private static final String SESSION = "session_svc";
    private static final String FIXTURE_SOURCE = """
                import com.sun.net.httpserver.HttpServer;
                import java.io.OutputStream;
                import java.net.InetAddress;
                import java.net.InetSocketAddress;
                import java.net.ServerSocket;
                import java.nio.charset.StandardCharsets;
        import java.util.ArrayList;
        import java.util.concurrent.CompletableFuture;

                public class ServiceFixture {
                    public static void main(String[] args) throws Exception {
                        String mode = args.length > 0 ? args[0] : "sleep";
                        String ciEnv = System.getenv("CI");
                        System.out.println("BOOT_CI=" + (ciEnv == null ? "<unset>" : ciEnv));
                        System.out.flush();
                        String token = System.getenv("API_TOKEN");
                        if (token != null && !token.isEmpty()) {
                            System.out.println("BOOT_TOKEN=" + token);
                            System.out.flush();
                        }
                        switch (mode) {
                            case "crash" -> {
                                System.out.println("FATAL_BOOT_LINE: missing database");
                                System.out.flush();
                                System.exit(42);
                            }
                            case "pattern" -> {
                                System.out.println("BOOT_STEP_1");
                                System.out.println("SERVICE_READY_MARKER");
                                System.out.flush();
                                Thread.sleep(60_000);
                            }
                            case "burst_pattern" -> {
                                String line = "NOISE_LINE_".repeat(100);
                                for (int i = 0; i < 120; i++) {
                                    System.out.println(i + ":" + line);
                                }
                                System.out.println("BURST_READY_MARKER");
                                System.out.flush();
                                Thread.sleep(60_000);
                            }
                            case "sleep" -> {
                                System.out.println("HANGING_WITHOUT_PORT");
                                System.out.flush();
                                Thread.sleep(60_000);
                            }
                            case "tcp" -> {
                                int port = resolvePort(args.length > 1 ? args[1] : "PORT");
                                try (ServerSocket server = new ServerSocket()) {
                                    server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
                                    System.out.println("TCP_BOUND:" + port);
                                    System.out.flush();
                                    Thread.sleep(60_000);
                                }
                            }
                            case "http" -> {
                                int port = resolvePort(args.length > 1 ? args[1] : "PORT");
                                HttpServer server = HttpServer.create(
                                    new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
                                server.createContext("/health", exchange -> {
                                    byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
                                    exchange.sendResponseHeaders(200, body.length);
                                    try (OutputStream out = exchange.getResponseBody()) {
                                        out.write(body);
                                    }
                                });
                                server.start();
                                System.out.println("HTTP_BOUND:" + port);
                                System.out.flush();
                                Thread.sleep(60_000);
                            }
                            case "http_fixed" -> {
                                int fixedPort = Integer.parseInt(args[1].trim());
                                HttpServer server = HttpServer.create(
                                    new InetSocketAddress(InetAddress.getByName("127.0.0.1"), fixedPort), 0);
                                server.createContext("/health", exchange -> {
                                    byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
                                    exchange.sendResponseHeaders(200, body.length);
                                    try (OutputStream out = exchange.getResponseBody()) {
                                        out.write(body);
                                    }
                                });
                                server.start();
                                System.out.println("Rover Gateway HTTP server listening on 0.0.0.0:" + fixedPort);
                                System.out.flush();
                                Thread.sleep(60_000);
                            }
                            case "http_404" -> {
                                int port = resolvePort("PORT");
                                HttpServer server = HttpServer.create(
                                    new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
                                server.createContext("/health", exchange -> {
                                    byte[] body = "not-found".getBytes(StandardCharsets.UTF_8);
                                    exchange.sendResponseHeaders(404, body.length);
                                    try (OutputStream out = exchange.getResponseBody()) {
                                        out.write(body);
                                    }
                                });
                                server.start();
                                for (int i = 1; i <= 20; i++) {
                                    System.out.println("BOOT_LOG_LINE_" + i);
                                }
                                System.out.flush();
                                Thread.sleep(60_000);
                            }
                            case "redirect" -> {
                                int port = resolvePort("PORT");
                                String target = args.length > 1 ? args[1] : "http://169.254.169.254/latest/meta-data";
                                HttpServer server = HttpServer.create(
                                    new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
                                server.createContext("/health", exchange -> {
                                    exchange.getResponseHeaders().add("Location", target);
                                    exchange.sendResponseHeaders(302, -1);
                                    exchange.close();
                                });
                                server.start();
                                System.out.println("REDIRECT_BOUND:" + port);
                                System.out.flush();
                                Thread.sleep(60_000);
                            }
                            default -> Thread.sleep(60_000);
                        }
                    }

                    private static int resolvePort(String envName) {
                        String raw = System.getenv(envName);
                        if (raw == null || raw.isBlank()) {
                            throw new IllegalStateException("Missing env " + envName);
                        }
                        return Integer.parseInt(raw.trim());
                    }
                }
                """;

    @TempDir
    Path workspace;
    @TempDir
    Path data;

    @BeforeEach
    void writeServiceFixture() throws Exception {
        Files.writeString(workspace.resolve("ServiceFixture.java"), FIXTURE_SOURCE);
    }

    @Test
    void startsWithAutoPortAndHttpReadyUrlAndInjectsCustomPortEnv() {
        try (CommandTaskManager tasks = taskManager(); ServiceHarness harness = harness(tasks)) {
            ServiceHarness.ServiceOutcome started = harness.start(new ServiceHarness.StartRequest(SESSION, "run_1",
                "api", "java ServiceFixture.java http APP_PORT", paths(), null, null, true, "APP_PORT", Map.of(),
                "http://127.0.0.1:${APP_PORT}/health", null, null, 15, null, () -> SandboxMode.DANGER_FULL_ACCESS));

            assertTrue(started.ok(), started.message() + "\n" + started.logTail());
            ServiceHarness.ServiceInfo info = started.service();
            assertNotNull(info);
            assertEquals(ServiceHarness.ServiceStatus.READY, info.status());
            assertNotNull(info.port());
            assertTrue(info.port() > 0);
            assertEquals("APP_PORT", info.portEnv());
            assertEquals("http://127.0.0.1:" + info.port() + "/health", info.url());
            assertNotNull(info.pid());
            assertTrue(ProcessHandle.of(info.pid()).map(ProcessHandle::isAlive).orElse(false));

            ServiceHarness.ServiceOutcome stopped = harness.stop(SESSION, "api");
            assertTrue(stopped.ok(), stopped.message());
            assertEquals(ServiceHarness.ServiceStatus.STOPPED, stopped.service().status());
            assertFalse(ProcessHandle.of(info.pid()).map(ProcessHandle::isAlive).orElse(false));
        }
    }

    @Test
    void detectsPortConflictAndResolvesWhenAutoPortEnabled() throws IOException {
        try (ServerSocket occupied = new ServerSocket()) {
            occupied.setReuseAddress(false);
            occupied.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            int busyPort = occupied.getLocalPort();

            try (CommandTaskManager tasks = taskManager(); ServiceHarness harness = harness(tasks)) {
                ServiceHarness.ServiceOutcome conflict = harness.start(new ServiceHarness.StartRequest(SESSION, "run_1",
                    "api", "java ServiceFixture.java http PORT", paths(), null, busyPort, false, null, Map.of(),
                    "http://127.0.0.1:${PORT}/health", null, null, 10, null, () -> SandboxMode.DANGER_FULL_ACCESS));
                assertFalse(conflict.ok());
                assertTrue(conflict.message().contains("已被占用"), conflict.message());

                ServiceHarness.ServiceOutcome resolved = harness.start(new ServiceHarness.StartRequest(SESSION, "run_1",
                    "api", "java ServiceFixture.java http PORT", paths(), null, busyPort, true, null, Map.of(),
                    "http://127.0.0.1:${PORT}/health", null, null, 15, null, () -> SandboxMode.DANGER_FULL_ACCESS));
                assertTrue(resolved.ok(), resolved.message() + "\n" + resolved.logTail());
                assertNotEquals(busyPort, resolved.service().port());
                assertEquals(ServiceHarness.ServiceStatus.READY, resolved.service().status());
            }
        }
    }

    @Test
    void supportsTcpReadyPortAndLogReadyPatternProbes() {
        try (CommandTaskManager tasks = taskManager(); ServiceHarness harness = harness(tasks)) {
            ServiceHarness.ServiceOutcome tcp = harness.start(new ServiceHarness.StartRequest(SESSION, "run_1",
                "tcp-svc", "java ServiceFixture.java tcp PORT", paths(), null, null, true, null, Map.of(), null, null,
                null, 15, null, () -> SandboxMode.DANGER_FULL_ACCESS));
            assertTrue(tcp.ok(), tcp.message() + "\n" + tcp.logTail());
            assertEquals(ServiceHarness.ServiceStatus.READY, tcp.service().status());
            assertTrue(tcp.service().readyCheck().contains("tcp:127.0.0.1:" + tcp.service().port()));

            ServiceHarness.ServiceOutcome pattern = harness.start(new ServiceHarness.StartRequest(SESSION, "run_1",
                "worker", "java ServiceFixture.java pattern", paths(), null, null, false, null, Map.of(), null, null,
                "SERVICE_READY_MARKER", 15, null, () -> SandboxMode.DANGER_FULL_ACCESS));
            assertTrue(pattern.ok(), pattern.message() + "\n" + pattern.logTail());
            assertEquals(ServiceHarness.ServiceStatus.READY, pattern.service().status());

            ServiceHarness.ServiceOutcome badRegex = harness.start(new ServiceHarness.StartRequest(SESSION, "run_1",
                "bad-regex", "java ServiceFixture.java pattern", paths(), null, null, false, null, Map.of(), null, null,
                "[unclosed(", 10, null, () -> SandboxMode.DANGER_FULL_ACCESS));
            assertFalse(badRegex.ok());
            assertTrue(badRegex.message().contains("readyPattern"), badRegex.message());
        }
    }

    @Test
    void failsFastWhenProcessExitsBeforeReadyWithExitCodeAndLogTail() {
        try (CommandTaskManager tasks = taskManager(); ServiceHarness harness = harness(tasks)) {
            long startedAt = System.nanoTime();
            ServiceHarness.ServiceOutcome crashed = harness.start(new ServiceHarness.StartRequest(SESSION, "run_1",
                "broken", "java ServiceFixture.java crash", paths(), null, null, true, null, Map.of(),
                "http://127.0.0.1:${PORT}/health", null, null, 30, null, () -> SandboxMode.DANGER_FULL_ACCESS));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

            assertFalse(crashed.ok());
            assertTrue(elapsedMs < 10_000, "进程早退必须立即快返，不应死等 30s 超时，实际耗时 ms=" + elapsedMs);
            assertNotNull(crashed.service());
            assertEquals(ServiceHarness.ServiceStatus.FAILED, crashed.service().status());
            assertEquals(42, crashed.service().exitCode());
            assertTrue(crashed.logTail().contains("FATAL_BOOT_LINE"), crashed.logTail());
        }
    }

    @Test
    void timesOutAndReclaimsProcessTreeWhenNeverReady() {
        try (CommandTaskManager tasks = taskManager(); ServiceHarness harness = harness(tasks)) {
            ServiceHarness.ServiceOutcome timedOut = harness.start(new ServiceHarness.StartRequest(SESSION, "run_1",
                "hang", "java ServiceFixture.java sleep", paths(), null, null, true, null, Map.of(),
                "http://127.0.0.1:${PORT}/health", null, null, 1, null, () -> SandboxMode.DANGER_FULL_ACCESS));

            assertFalse(timedOut.ok());
            assertNotNull(timedOut.service());
            assertEquals(ServiceHarness.ServiceStatus.TIMED_OUT, timedOut.service().status());
            assertTrue(timedOut.logTail().contains("HANGING_WITHOUT_PORT"), timedOut.logTail());
            assertNotNull(timedOut.service().pid());
            assertFalse(ProcessHandle.of(timedOut.service().pid()).map(ProcessHandle::isAlive).orElse(false),
                "超时服务进程树必须立即回收，防止孤儿进程泄漏");
        }
    }

    @Test
    void blocksSsrfReadyUrlsAndCrossOriginOrExternalRedirects() {
        int protectedPort = 54_321;
        OsSandbox.protectLocalPort(protectedPort);
        try (CommandTaskManager tasks = taskManager(); ServiceHarness harness = harness(tasks)) {
            List<String> forbiddenUrls = List.of("https://example.com/health",
                "http://169.254.169.254/latest/meta-data", "http://10.0.0.1:8080/health", "http://192.168.1.10:3000/",
                "http://172.16.0.5:8080/", "http://0.0.0.0:8080/", "http://localhost.evil.com/",
                "http://127.0.0.1@example.com/", "file:///etc/passwd", "http://[::ffff:169.254.169.254]/",
                "http://127.0.0.1:" + protectedPort + "/health");
            for (String url : forbiddenUrls) {
                ServiceHarness.ServiceOutcome rejected = harness.start(new ServiceHarness.StartRequest(SESSION, "run_1",
                    "ssrf", "java ServiceFixture.java sleep", paths(), null, null, false, null, Map.of(), url, null,
                    null, 5, null, () -> SandboxMode.DANGER_FULL_ACCESS));
                assertFalse(rejected.ok(), "必须拒绝非回环或受保护 readyUrl: " + url);
                assertTrue(tasks.list(SESSION).isEmpty(), "SSRF 拒绝前不得启动任何进程: " + url);
            }

            // 本地服务返回 302 跳转到公网/云元数据地址：必须立即作为重定向绕过拒绝并回收服务
            ServiceHarness.ServiceOutcome externalRedirect = harness.start(new ServiceHarness.StartRequest(SESSION,
                "run_1", "redir-ext", "java ServiceFixture.java redirect http://169.254.169.254/latest/meta-data",
                paths(), null, null, true, null, Map.of(), "http://127.0.0.1:${PORT}/health", null, null, 10, null,
                () -> SandboxMode.DANGER_FULL_ACCESS));
            assertFalse(externalRedirect.ok());
            assertTrue(externalRedirect.message().contains("SSRF"), externalRedirect.message());
            assertFalse(ProcessHandle.of(externalRedirect.service().pid()).map(ProcessHandle::isAlive).orElse(false));

            // 本地服务返回 302 跳转到本机其他端口：跨端口重定向也必须拦截
            ServiceHarness.ServiceOutcome crossPortRedirect = harness.start(new ServiceHarness.StartRequest(SESSION,
                "run_1", "redir-port", "java ServiceFixture.java redirect http://127.0.0.1:9999/admin", paths(), null,
                null, true, null, Map.of(), "http://127.0.0.1:${PORT}/health", null, null, 10, null,
                () -> SandboxMode.DANGER_FULL_ACCESS));
            assertFalse(crossPortRedirect.ok());
            assertTrue(crossPortRedirect.message().contains("SSRF"), crossPortRedirect.message());

            // 本地服务返回同源相对路径 302（/health -> /app）：不跟随重定向但判定本机同源服务已响应就绪
            ServiceHarness.ServiceOutcome sameOriginRedirect =
                harness.start(new ServiceHarness.StartRequest(SESSION, "run_1", "redir-local",
                    "java ServiceFixture.java redirect /app", paths(), null, null, true, null, Map.of(),
                    "http://127.0.0.1:${PORT}/health", null, null, 15, null, () -> SandboxMode.DANGER_FULL_ACCESS));
            assertTrue(sameOriginRedirect.ok(), sameOriginRedirect.message());
            assertEquals(ServiceHarness.ServiceStatus.READY, sameOriginRedirect.service().status());
        } finally {
            OsSandbox.unprotectLocalPort(protectedPort);
        }
    }

    @Test
    void replacesSameNameIdempotentlyAndEnforcesSessionServiceLimit() {
        try (CommandTaskManager tasks = taskManager();
            ServiceHarness harness = new ServiceHarness(tasks, 2, 5, 50L, 150L, 50L, 2_000L)) {
            ServiceHarness.ServiceOutcome first = startPattern(harness, SESSION, "run_1", "svc-a");
            assertTrue(first.ok(), first.message());
            Long firstPid = first.service().pid();

            // 同名再次 start：幂等替换，旧实例进程必须被终止
            ServiceHarness.ServiceOutcome replaced = startPattern(harness, SESSION, "run_1", "svc-a");
            assertTrue(replaced.ok(), replaced.message());
            assertNotEquals(firstPid, replaced.service().pid());
            assertFalse(ProcessHandle.of(firstPid).map(ProcessHandle::isAlive).orElse(false), "旧同名实例必须先停掉");

            ServiceHarness.ServiceOutcome second = startPattern(harness, SESSION, "run_1", "svc-b");
            assertTrue(second.ok(), second.message());

            // 达到每会话活跃上限（测试设为 2）后，启动第 3 个不同名服务被拒绝
            ServiceHarness.ServiceOutcome third = startPattern(harness, SESSION, "run_1", "svc-c");
            assertFalse(third.ok());
            assertTrue(third.message().contains("已达上限"), third.message());

            // 但替换已存在的 svc-b 不应被活跃数上限误伤
            ServiceHarness.ServiceOutcome replaceB = startPattern(harness, SESSION, "run_1", "svc-b");
            assertTrue(replaceB.ok(), replaceB.message());
        }
    }

    @Test
    void enforcesPerRunRestartCapAndResetsOnlyAfterRunCleanup() {
        try (CommandTaskManager tasks = taskManager();
            ServiceHarness harness = new ServiceHarness(tasks, 6, 2, 50L, 150L, 50L, 2_000L)) {
            // 初次启动（0 次重启）
            assertTrue(startPattern(harness, SESSION, "run_loop", "web").ok());
            // 即使先 stop 再 start，也不得重置单 run 重启计数（第 1 次重启）
            assertTrue(harness.stop(SESSION, "web").ok());
            assertTrue(startPattern(harness, SESSION, "run_loop", "web").ok());
            // 第 2 次重启（达到 maxRestartsPerRunName=2）
            assertTrue(startPattern(harness, SESSION, "run_loop", "web").ok());
            // 第 3 次重启必须被防风暴上限拦下
            ServiceHarness.ServiceOutcome blocked = startPattern(harness, SESSION, "run_loop", "web");
            assertFalse(blocked.ok());
            assertTrue(blocked.message().contains("防风暴上限"), blocked.message());

            // 不同 runId 或 stopByRun 回收之后可正常重新启动
            assertTrue(startPattern(harness, SESSION, "run_other", "web-other").ok());
            assertEquals(1, harness.stopByRun(SESSION, "run_loop"));
            assertTrue(startPattern(harness, SESSION, "run_loop", "web").ok());
        }
    }

    @Test
    void reclaimsProcessesByRunBySessionAndOnCloseAndRedactsSecretEnv() {
        try (CommandTaskManager tasks = taskManager()) {
            Long pidRun1;
            Long pidRun2;
            Long pidSession2;
            try (ServiceHarness harness = harness(tasks)) {
                ServiceHarness.ServiceOutcome s1r1 = harness
                    .start(new ServiceHarness.StartRequest(SESSION, "run_1", "api", "java ServiceFixture.java pattern",
                        paths(), null, null, false, null, Map.of("API_TOKEN", "super_secret_token_9988"), null, null,
                        "SERVICE_READY_MARKER", 15, null, () -> SandboxMode.DANGER_FULL_ACCESS));
                assertTrue(s1r1.ok(), s1r1.message());
                pidRun1 = s1r1.service().pid();

                // 验证敏感环境变量值在日志中被脱敏
                ServiceHarness.ServiceLogs logs = harness.logs(SESSION, "api", 0, 4000);
                assertTrue(logs.ok());
                assertFalse(logs.text().contains("super_secret_token_9988"), "敏感凭据不得明文出现在服务日志中：" + logs.text());
                assertTrue(logs.text().contains("***") || logs.text().contains("[REDACTED]"), logs.text());

                ServiceHarness.ServiceOutcome s1r2 = startPattern(harness, SESSION, "run_2", "web");
                assertTrue(s1r2.ok(), s1r2.message());
                pidRun2 = s1r2.service().pid();

                ServiceHarness.ServiceOutcome s2 = startPattern(harness, "session_other", "run_1", "other");
                assertTrue(s2.ok(), s2.message());
                pidSession2 = s2.service().pid();

                // stopByRun 只停 run_1，不影响同会话 run_2 与其他会话
                assertEquals(1, harness.stopByRun(SESSION, "run_1"));
                assertFalse(ProcessHandle.of(pidRun1).map(ProcessHandle::isAlive).orElse(false));
                assertTrue(ProcessHandle.of(pidRun2).map(ProcessHandle::isAlive).orElse(false));
                assertTrue(ProcessHandle.of(pidSession2).map(ProcessHandle::isAlive).orElse(false));

                // stopBySession 只停当前会话
                assertEquals(1, harness.stopBySession(SESSION));
                assertFalse(ProcessHandle.of(pidRun2).map(ProcessHandle::isAlive).orElse(false));
                assertTrue(ProcessHandle.of(pidSession2).map(ProcessHandle::isAlive).orElse(false));
            }
            // close() 自动回收所有剩余托管服务
            assertFalse(ProcessHandle.of(pidSession2).map(ProcessHandle::isAlive).orElse(false));
        }
    }

    @Test
    void enforcesCommandSecurityPolicyAndBlocksDangerousEnvOverrides() {
        try (CommandTaskManager tasks = taskManager(); ServiceHarness harness = harness(tasks)) {
            for (String cmd : List.of("sudo java -version", "rm -rf /", "echo $(whoami)", "brew install jq")) {
                ServiceHarness.ServiceOutcome rejected =
                    harness.start(new ServiceHarness.StartRequest(SESSION, "run_1", "unsafe", cmd, paths(), null, null,
                        false, null, Map.of(), null, null, null, 5, null, () -> SandboxMode.DANGER_FULL_ACCESS));
                assertFalse(rejected.ok(), "危险或越界命令必须被拒绝: " + cmd);
            }
            for (String envKey : List.of("PATH", "LD_PRELOAD", "DYLD_INSERT_LIBRARIES", "PILOT_DATA_DIR")) {
                ServiceHarness.ServiceOutcome rejectedEnv = harness.start(new ServiceHarness.StartRequest(SESSION,
                    "run_1", "unsafe-env", "java ServiceFixture.java pattern", paths(), null, null, false, null,
                    Map.of(envKey, "evil"), null, null, null, 5, null, () -> SandboxMode.DANGER_FULL_ACCESS));
                assertFalse(rejectedEnv.ok(), "危险环境变量覆盖必须被拒绝: " + envKey);

                ServiceHarness.ServiceOutcome rejectedPortEnv = harness.start(new ServiceHarness.StartRequest(SESSION,
                    "run_1", "unsafe-port-env", "java ServiceFixture.java pattern", paths(), null, null, true, envKey,
                    Map.of(), null, null, null, 5, null, () -> SandboxMode.DANGER_FULL_ACCESS));
                assertFalse(rejectedPortEnv.ok(), "危险 portEnv 必须被拒绝: " + envKey);
            }
            assertTrue(tasks.list(SESSION).isEmpty(), "被安全边界拦截的调用不得启动任何进程");
        }
    }

    @Test
    void catchesUpThroughHighVolumeBootLogsForReadyPattern() {
        try (CommandTaskManager tasks = taskManager();
            ServiceHarness harness = new ServiceHarness(tasks, 6, 5, 150L, 500L, 50L, 2_000L)) {
            long startedAt = System.nanoTime();
            ServiceHarness.ServiceOutcome ready = harness.start(new ServiceHarness.StartRequest(SESSION, "run_burst",
                "burst", "java ServiceFixture.java burst_pattern", paths(), null, null, false, null, Map.of(), null,
                null, "BURST_READY_MARKER", 10, null, () -> SandboxMode.DANGER_FULL_ACCESS));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            assertTrue(ready.ok(), ready.message());
            assertEquals(ServiceHarness.ServiceStatus.READY, ready.service().status());
            assertTrue(elapsedMs < 6_000, "100KB+ 启动日志应在数轮内快速追平并就绪，实际耗时 ms=" + elapsedMs);
        }
    }

    @Test
    void enforcesMaxServicesPerSessionUnderConcurrentStartsWithoutLeakingProcesses() throws Exception {
        try (CommandTaskManager tasks = taskManager();
            ServiceHarness harness = new ServiceHarness(tasks, 2, 5, 50L, 150L, 50L, 2_000L)) {
            List<CompletableFuture<ServiceHarness.ServiceOutcome>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                String name = "conc-" + i;
                futures.add(CompletableFuture.supplyAsync(() -> startPattern(harness, SESSION, "run_conc", name)));
            }
            List<ServiceHarness.ServiceOutcome> outcomes = futures.stream().map(CompletableFuture::join).toList();
            long succeeded = outcomes.stream().filter(ServiceHarness.ServiceOutcome::ok).count();
            assertEquals(2L, succeeded, "并发启动不得突破每会话活跃服务上限 2");
            assertEquals(2, harness.list(SESSION).size());
            long runningTasks = tasks.list(SESSION).stream().filter(CommandToolSupport::running).count();
            assertEquals(2L, runningTasks, "被并发上限拒绝的进程必须立即回收，不得残留孤儿进程");
        }
    }

    @Test
    void autoPortPrefersFreeRequestedPortFallsBackWhenOccupiedAndOmitsCiEnv() throws Exception {
        int freePort;
        try (ServerSocket probe = new ServerSocket()) {
            probe.setReuseAddress(true);
            probe.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            freePort = probe.getLocalPort();
        }
        try (CommandTaskManager tasks = taskManager(); ServiceHarness harness = harness(tasks)) {
            // 1. 首选端口空闲且 autoPort=true：优先使用首选端口，并且不注入 CI=true
            ServiceHarness.ServiceOutcome preferred =
                harness.start(new ServiceHarness.StartRequest(SESSION, "run_pref", "pref-api",
                    "java ServiceFixture.java http APP_PORT", paths(), null, freePort, true, "APP_PORT", Map.of(),
                    "http://127.0.0.1:${APP_PORT}/health", null, null, 15, null, () -> SandboxMode.DANGER_FULL_ACCESS));
            assertTrue(preferred.ok(), preferred.message() + "\n" + preferred.logTail());
            assertEquals(freePort, preferred.service().port(), "首选回环端口空闲时 autoPort=true 必须优先绑定首选端口");
            ServiceHarness.ServiceLogs logs = harness.logs(SESSION, "pref-api", 0, 4000);
            assertTrue(logs.text().contains("BOOT_CI=<unset>"), "受管开发服务不得被强制注入 CI=true: " + logs.text());

            // 2. 同一端口已被上述服务占用，再启动另一个服务指定同一端口 + autoPort=true：自动回退到空闲临时端口
            ServiceHarness.ServiceOutcome fallback =
                harness.start(new ServiceHarness.StartRequest(SESSION, "run_pref", "pref-api-2",
                    "java ServiceFixture.java http APP_PORT", paths(), null, freePort, true, "APP_PORT", Map.of(),
                    "http://127.0.0.1:${APP_PORT}/health", null, null, 15, null, () -> SandboxMode.DANGER_FULL_ACCESS));
            assertTrue(fallback.ok(), fallback.message() + "\n" + fallback.logTail());
            assertNotEquals(freePort, fallback.service().port(), "首选端口被占用时 autoPort=true 应自动改用空闲端口");
        }
    }

    @Test
    void adoptsActualBoundPortFromLogsWhenProcessIgnoresAllocatedPort() throws Exception {
        int fixedPort;
        try (ServerSocket probe = new ServerSocket()) {
            probe.setReuseAddress(true);
            probe.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            fixedPort = probe.getLocalPort();
        }
        try (CommandTaskManager tasks = taskManager(); ServiceHarness harness = harness(tasks)) {
            long startedAt = System.nanoTime();
            ServiceHarness.ServiceOutcome outcome =
                harness.start(new ServiceHarness.StartRequest(SESSION, "run_adopt", "gateway",
                    "java ServiceFixture.java http_fixed " + fixedPort, paths(), null, null, true, null, Map.of(),
                    "http://127.0.0.1:${PORT}/health", null, null, 20, null, () -> SandboxMode.DANGER_FULL_ACCESS));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

            assertTrue(outcome.ok(), outcome.message() + "\n" + outcome.logTail());
            assertTrue(elapsedMs < 10_000, "从日志识别实际端口后应立即就绪，不应死等超时，实际 ms=" + elapsedMs);
            assertEquals(ServiceHarness.ServiceStatus.READY, outcome.service().status());
            assertEquals(fixedPort, outcome.service().port());
            assertEquals("http://127.0.0.1:" + fixedPort + "/health", outcome.service().url());

            ServiceHarness.ServiceOutcome status = harness.status(SESSION, "gateway");
            assertTrue(status.ok());
            assertEquals(fixedPort, status.service().port());
            assertEquals("http://127.0.0.1:" + fixedPort + "/health", status.service().url());
        }
    }

    @Test
    void retainsTimedOutServiceRecordForLogsStatusAndSurfacesHttpStatusDiagnostic() {
        try (CommandTaskManager tasks = taskManager();
            ServiceHarness harness = new ServiceHarness(tasks, 1, 5, 50L, 150L, 50L, 2_000L)) {
            ServiceHarness.ServiceOutcome timedOut = harness.start(new ServiceHarness.StartRequest(SESSION, "run_404",
                "err-404", "java ServiceFixture.java http_404", paths(), null, null, true, null, Map.of(),
                "http://127.0.0.1:${PORT}/health", null, null, 1, null, () -> SandboxMode.DANGER_FULL_ACCESS));

            assertFalse(timedOut.ok());
            assertNotNull(timedOut.service());
            assertEquals(ServiceHarness.ServiceStatus.TIMED_OUT, timedOut.service().status());
            assertTrue(timedOut.message().contains("HTTP 404"), timedOut.message());
            assertTrue(timedOut.logTail().contains("BOOT_LOG_LINE_20"), timedOut.logTail());
            assertFalse(timedOut.logTail().contains("BOOT_LOG_LINE_1\n"), "超时日志尾部应裁剪到最近 15 行：" + timedOut.logTail());
            assertFalse(ProcessHandle.of(timedOut.service().pid()).map(ProcessHandle::isAlive).orElse(false));

            // 超时终止后仍保留只读记录，status 与 logs 立即可查
            ServiceHarness.ServiceOutcome status = harness.status(SESSION, "err-404");
            assertTrue(status.ok(), status.message());
            assertEquals(ServiceHarness.ServiceStatus.TIMED_OUT, status.service().status());
            ServiceHarness.ServiceLogs logs = harness.logs(SESSION, "err-404", 0, 8_000);
            assertTrue(logs.ok(), logs.error());
            assertTrue(logs.text().contains("BOOT_LOG_LINE_20"), logs.text());

            // 保留的 TIMED_OUT 记录不得占用活跃服务上限（本测试上限=1）
            ServiceHarness.ServiceOutcome next = startPattern(harness, SESSION, "run_404", "healthy-next");
            assertTrue(next.ok(), next.message());
        }
    }

    private ServiceHarness.ServiceOutcome startPattern(ServiceHarness harness, String sessionId, String runId,
        String name) {
        return harness.start(new ServiceHarness.StartRequest(sessionId, runId, name, "java ServiceFixture.java pattern",
            paths(), null, null, false, null, Map.of(), null, null, "SERVICE_READY_MARKER", 15, null,
            () -> SandboxMode.DANGER_FULL_ACCESS));
    }

    private PathValidator paths() {
        return new PathValidator(workspace);
    }

    private CommandTaskManager taskManager() {
        return new CommandTaskManager(data, JsonMapper.builder().build());
    }

    private ServiceHarness harness(CommandTaskManager tasks) {
        return new ServiceHarness(tasks, ServiceHarness.DEFAULT_MAX_SERVICES_PER_SESSION,
            ServiceHarness.DEFAULT_MAX_RESTARTS_PER_RUN_NAME, 50L, 150L, 50L, 2_000L);
    }
}
