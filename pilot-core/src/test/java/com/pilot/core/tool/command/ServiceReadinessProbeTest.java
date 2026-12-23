package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.workspace.PathValidator;
import com.sun.net.httpserver.HttpServer;

class ServiceReadinessProbeTest {

    @Test
    void fallsBackToWildcardBindWhenLoopbackBindReturnsPermissionDenied() {
        AtomicBoolean wildcardCalled = new AtomicBoolean(false);
        boolean free = ServiceReadinessProbe.isLoopbackPortFree(80, p -> false, p -> {
            throw new SocketException("Permission denied");
        }, p -> wildcardCalled.set(true));

        assertTrue(free, "127.0.0.1 报 EACCES 但 0.0.0.0 试绑成功时，端口应判定为空闲");
        assertTrue(wildcardCalled.get());
    }

    @Test
    void reportsOccupiedWhenListeningOrAddressInUseOrWildcardDenied() {
        AtomicBoolean bindCalled = new AtomicBoolean(false);
        assertFalse(ServiceReadinessProbe.isLoopbackPortFree(80, p -> true, p -> bindCalled.set(true),
            p -> bindCalled.set(true)));
        assertFalse(bindCalled.get(), "TCP 已监听时应直接判定已占用，不再试绑");

        AtomicBoolean wildcardCalled = new AtomicBoolean(false);
        assertFalse(ServiceReadinessProbe.isLoopbackPortFree(8080, p -> false, p -> {
            throw new BindException("Address already in use");
        }, p -> wildcardCalled.set(true)));
        assertFalse(wildcardCalled.get(), "Address already in use 不应降级通配试绑");

        assertFalse(ServiceReadinessProbe.isLoopbackPortFree(80, p -> false, p -> {
            throw new SocketException("Permission denied");
        }, p -> {
            throw new BindException("Address already in use");
        }));

        assertFalse(ServiceReadinessProbe.isLoopbackPortFree(80, p -> false, p -> {
            throw new SocketException("Permission denied");
        }, p -> {
            throw new SocketException("Permission denied");
        }));
    }

    @Test
    void verifiesRealLoopbackPortAvailabilityAndProtectedPorts() throws IOException {
        int protectedPort = 54_322;
        OsSandbox.protectLocalPort(protectedPort);
        try {
            assertFalse(ServiceReadinessProbe.isLoopbackPortFree(protectedPort));
        } finally {
            OsSandbox.unprotectLocalPort(protectedPort);
        }

        int freePort;
        try (ServerSocket occupied = new ServerSocket()) {
            occupied.setReuseAddress(false);
            occupied.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            freePort = occupied.getLocalPort();
            assertFalse(ServiceReadinessProbe.isLoopbackPortFree(freePort));
        }
        assertTrue(ServiceReadinessProbe.isLoopbackPortFree(freePort));
    }

    @Test
    void extractsActualBoundPortsFromCommonServerLogsAndSkipsProtectedPorts() {
        int protectedPort = 54_323;
        OsSandbox.protectLocalPort(protectedPort);
        try {
            String logs = """
                2026-12-17 INFO Rover Gateway HTTP server listening on 0.0.0.0:80
                2026-12-17 INFO Control server listening on http://127.0.0.1:%d
                2026-12-17 INFO Tomcat started on port(s): 8082 (http) with context path ''
                2026-12-17 INFO Netty started on port 9091
                2026-12-17 INFO Custom service started on ports: 7070
                2026-12-17 INFO IPv6 server listening on [::]:8443
                  ➜  Local:   http://localhost:5173/
                  ➜  Local:   http://127.0.0.1:3001/
                """.formatted(protectedPort);

            List<Integer> ports = ServiceLaunchPlanner.extractBoundPorts(logs);
            assertEquals(List.of(80, 8443, 5173, 3001, 8082, 9091, 7070), ports);
        } finally {
            OsSandbox.unprotectLocalPort(protectedPort);
        }
    }

    @Test
    void rewritesReadyUrlPortPreservingPathQueryAndLoopbackSafety() {
        ServiceReadinessProbe.ValidatedReadyUrl orig =
            ServiceReadinessProbe.validateLoopbackReadyUrl("http://127.0.0.1:60783/_manage/health?detail=1");
        ServiceReadinessProbe.ValidatedReadyUrl rewritten = ServiceLaunchPlanner.rewriteReadyUrlPort(orig, 80);
        assertNotNull(rewritten);
        assertEquals(80, rewritten.getPort());
        assertEquals("http://127.0.0.1:80/_manage/health?detail=1", rewritten.getUri().toString());

        ServiceReadinessProbe.ValidatedReadyUrl ipv6 =
            ServiceReadinessProbe.validateLoopbackReadyUrl("http://[::1]:60783/health");
        ServiceReadinessProbe.ValidatedReadyUrl rewrittenV6 = ServiceLaunchPlanner.rewriteReadyUrlPort(ipv6, 8080);
        assertNotNull(rewrittenV6);
        assertEquals("http://[::1]:8080/health", rewrittenV6.getUri().toString());

        assertNull(ServiceLaunchPlanner.rewriteReadyUrlPort(orig, 0));
    }

    @Test
    void treatsBareRoot4xxAsReadyWhileKeeping5xxAndExplicitPath404NotReady() throws IOException {
        AtomicInteger rootStatus = new AtomicInteger(404);
        AtomicInteger healthStatus = new AtomicInteger(404);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/health", exchange -> {
            exchange.sendResponseHeaders(healthStatus.get(), -1);
            exchange.close();
        });
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(rootStatus.get(), -1);
            exchange.close();
        });
        server.start();
        int port = server.getAddress().getPort();
        try (ServiceReadinessProbe probe = new ServiceReadinessProbe()) {
            ServiceReadinessProbe.ValidatedReadyUrl bareRootSlash =
                ServiceReadinessProbe.validateLoopbackReadyUrl("http://127.0.0.1:" + port + "/");
            ServiceReadinessProbe.ValidatedReadyUrl bareRootEmpty =
                ServiceReadinessProbe.validateLoopbackReadyUrl("http://127.0.0.1:" + port);
            ServiceReadinessProbe.ValidatedReadyUrl explicitHealth =
                ServiceReadinessProbe.validateLoopbackReadyUrl("http://127.0.0.1:" + port + "/health");

            // 裸根路径返回 404 / 401（如 API 网关或鉴权控制台）应判定为 HTTP 服务就绪
            rootStatus.set(404);
            assertEquals(ServiceReadinessProbe.ProbeState.READY,
                probe.probeHttpLoopback(bareRootSlash, 2_000L).getState());
            assertEquals(ServiceReadinessProbe.ProbeState.READY,
                probe.probeHttpLoopback(bareRootEmpty, 2_000L).getState());

            rootStatus.set(401);
            assertEquals(ServiceReadinessProbe.ProbeState.READY,
                probe.probeHttpLoopback(bareRootSlash, 2_000L).getState());

            // 裸根路径返回 500 仍应判定为未就绪，继续重试
            rootStatus.set(500);
            ServiceReadinessProbe.ProbeResult root500 = probe.probeHttpLoopback(bareRootSlash, 2_000L);
            assertEquals(ServiceReadinessProbe.ProbeState.NOT_READY, root500.getState());
            assertTrue(root500.getReason().contains("HTTP 500"), root500.getReason());

            // 显式健康路径返回 404 必须仍判定为未就绪，返回 200 才就绪
            healthStatus.set(404);
            ServiceReadinessProbe.ProbeResult health404 = probe.probeHttpLoopback(explicitHealth, 2_000L);
            assertEquals(ServiceReadinessProbe.ProbeState.NOT_READY, health404.getState());
            assertTrue(health404.getReason().contains("HTTP 404"), health404.getReason());

            healthStatus.set(200);
            assertEquals(ServiceReadinessProbe.ProbeState.READY,
                probe.probeHttpLoopback(explicitHealth, 2_000L).getState());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void usesHttp11WithoutH2cUpgradeForPlaintextLoopbackReadinessProbe() throws Exception {
        AtomicReference<String> requestLine = new AtomicReference<>("");
        AtomicBoolean sawUpgradeHeader = new AtomicBoolean(false);
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int port = server.getLocalPort();
            Thread acceptThread = Thread.ofVirtual().start(() -> {
                try (Socket client = server.accept();
                    BufferedReader reader =
                        new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                    OutputStream output = client.getOutputStream()) {
                    String line = reader.readLine();
                    requestLine.set(line == null ? "" : line);
                    while (line != null && !line.isEmpty()) {
                        line = reader.readLine();
                        if (line != null && line.toLowerCase().startsWith("upgrade:")) {
                            sawUpgradeHeader.set(true);
                        }
                    }
                    String response = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK";
                    output.write(response.getBytes(StandardCharsets.US_ASCII));
                    output.flush();
                } catch (IOException ioError) {
                    requestLine.set("ERR:" + ioError.getMessage());
                }
            });
            try (ServiceReadinessProbe probe = new ServiceReadinessProbe()) {
                ServiceReadinessProbe.ValidatedReadyUrl target =
                    ServiceReadinessProbe.validateLoopbackReadyUrl("http://127.0.0.1:" + port + "/");
                ServiceReadinessProbe.ProbeResult result = probe.probeHttpLoopback(target, 2_000L);
                acceptThread.join(2_000L);
                assertEquals(ServiceReadinessProbe.ProbeState.READY, result.getState(), result.getReason());
                assertTrue(requestLine.get().endsWith("HTTP/1.1"), requestLine.get());
                assertFalse(sawUpgradeHeader.get(), "回环明文探活不应携带 h2c Upgrade 头");
            }
        }
    }

    @Test
    void parsesCrossPlatformPortOwnersAndDiagnosesLivePortConflict() throws Exception {
        var lsof = ServiceReadinessProbe.parseLsofOutput("p4321\ncjava\nn127.0.0.1:8080\n");
        assertEquals("java", lsof.get(4321L));

        var ss = ServiceReadinessProbe
            .parseSsOutput("LISTEN 0 128 127.0.0.1:8080 0.0.0.0:* users:((\"node\",pid=9876,fd=21))\n");
        assertEquals("node", ss.get(9876L));

        var netstat = ServiceReadinessProbe
            .parseNetstatOutput("  TCP    127.0.0.1:8080         0.0.0.0:0              LISTENING       5544\r\n"
                + "  TCP    127.0.0.1:9090         0.0.0.0:0              LISTENING       7788\r\n", 8080);
        assertEquals(1, netstat.size());
        assertTrue(netstat.containsKey(5544L));

        try (ServerSocket occupied = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int busyPort = occupied.getLocalPort();
            IllegalStateException conflict = Assertions.assertThrows(IllegalStateException.class,
                () -> ServiceReadinessProbe.resolveServicePort(busyPort, false));
            assertTrue(conflict.getMessage().contains("端口 " + busyPort + " 已被占用"), conflict.getMessage());
            // 在具备 lsof/ss/netstat 的宿主机上能识别到当前测试 JVM PID
            long myPid = ProcessHandle.current().pid();
            String owner = ServiceReadinessProbe.diagnosePortOwner(busyPort);
            if (!owner.isEmpty()) {
                assertTrue(conflict.getMessage().contains("PID " + myPid), conflict.getMessage());
            }
        }
    }

    @Test
    void injectsServerPortAndRewritesSpringBootOrJavaJarPortFlags(@TempDir Path dir)
        throws Exception {
        Files.writeString(dir.resolve("pom.xml"), """
            <project><dependencies>
              <dependency><artifactId>spring-boot-starter-web</artifactId></dependency>
            </dependencies></project>
            """);
        var paths = new PathValidator(dir);
        var req = new ServiceHarness.StartRequest("sess_sb", "run_1", "api", "java -jar app.jar --server.port=8080",
            paths, null, 8080, true, null, Map.of(), null, null, null, 10, null, () -> SandboxMode.DANGER_FULL_ACCESS);
        var validated = ServiceLaunchPlanner.validateStartRequest(req);
        assertEquals(null, validated.getError(), String.valueOf(validated.getError()));
        var plan = ServiceLaunchPlanner.prepare(validated);
        assertEquals(null, plan.getError(), String.valueOf(plan.getError()));
        assertNotNull(plan.getResolvedPort());
        assertEquals(String.valueOf(plan.getResolvedPort()), plan.getInjectedEnv().get("SERVER_PORT"),
            "即使显式传了 port 且未传 portEnv，Spring Boot / java -jar 也必须自动注入 SERVER_PORT");
        assertTrue(plan.getEffectiveCommand().contains("--server.port=" + plan.getResolvedPort()),
            "应改写 --server.port 为实际分配端口：" + plan.getEffectiveCommand());

        // mvn spring-boot:run 带 -Dspring-boot.run.arguments=--server.port=8080 同样改写
        List<String> rewrittenMvn = ServiceLaunchPlanner.applyAllocatedPort(
            List.of("./mvnw", "spring-boot:run", "-Dspring-boot.run.arguments=--server.port=8080"), dir, 19091);
        assertTrue(rewrittenMvn.contains("-Dspring-boot.run.arguments=--server.port=19091"), rewrittenMvn.toString());
    }
}
