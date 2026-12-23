package com.pilot.server.desktop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.StandardEnvironment;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.server.browser.BrowserHome;
import com.pilot.server.browser.BrowserRuntime;
import com.pilot.server.desktop.DesktopEndpointClient.RunningEndpoint;
import com.pilot.server.desktop.DesktopEndpointClient.SyncOutcome;
import com.pilot.server.store.PilotDataDir;
import com.sun.net.httpserver.HttpServer;

/** 验证桌面窗口端点协作者、启动器构造断言与控制器的正常和异常分支。 */
class DesktopWindowCollaboratorsTest {

    @Test
    void readRunningEndpointParsesValidEndpointAndRejectsInvalidOnes(@TempDir Path dir) throws Exception {
        assertEquals(Optional.empty(), DesktopEndpointClient.readRunningEndpoint(null));
        assertEquals(Optional.empty(), DesktopEndpointClient.readRunningEndpoint(dir.resolve("missing.json")));

        Path valid = dir.resolve("valid.json");
        Files.writeString(valid,
            "{\"pid\":42,\"controlPort\":18888,\"token\":\"tok-1\",\"workbenchOrigin\":\"http://127.0.0.1:9999\"}");
        RunningEndpoint parsed = DesktopEndpointClient.readRunningEndpoint(valid).orElseThrow();
        assertEquals(18888, parsed.getControlPort());
        assertEquals("tok-1", parsed.getToken());
        assertEquals("http://127.0.0.1:9999", parsed.getWorkbenchOrigin());

        Path invalidPort = dir.resolve("bad-port.json");
        Files.writeString(invalidPort, "{\"controlPort\":70000,\"token\":\"tok-1\"}");
        assertEquals(Optional.empty(), DesktopEndpointClient.readRunningEndpoint(invalidPort));

        Path blankToken = dir.resolve("blank-token.json");
        Files.writeString(blankToken, "{\"controlPort\":18888,\"token\":\"   \"}");
        assertEquals(Optional.empty(), DesktopEndpointClient.readRunningEndpoint(blankToken));

        assertFalse(DesktopEndpointClient.isDesktopShell(null));
        assertFalse(DesktopEndpointClient.alreadyOpen(null));
    }

    @Test
    void syncRunningWindowUsesFocusRouteWhenGuardDisabledOrNull(@TempDir Path dir) throws Exception {
        AtomicReference<String> receivedPath = new AtomicReference<>();
        AtomicReference<String> receivedToken = new AtomicReference<>();
        AtomicReference<String> receivedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/focus", exchange -> {
            receivedPath.set(exchange.getRequestURI().getPath());
            receivedToken.set(exchange.getRequestHeaders().getFirst("X-Pilot-Token"));
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(resp);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            Path endpoint = dir.resolve("desktop-browser.json");
            Files.writeString(endpoint, "{\"pid\":1,\"controlPort\":" + port
                + ",\"token\":\"focus-token\",\"workbenchOrigin\":\"http://127.0.0.1:9999/\"}");

            SyncOutcome outcome = DesktopEndpointClient.syncRunningWindow(endpoint, "http://127.0.0.1:9999", null);
            assertEquals(SyncOutcome.SYNCED, outcome);
            assertEquals("/focus", receivedPath.get());
            assertEquals("focus-token", receivedToken.get());
            assertEquals("{}", receivedBody.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void launcherConstructorValidatesRequiredDependencies(@TempDir Path dir) {
        BrowserHome home = new BrowserHome(new PilotDataDir(""), dir.toString());
        assertThrows(IllegalArgumentException.class, () -> new DesktopWindowLauncher(null, home, null));
        assertThrows(IllegalArgumentException.class,
            () -> new DesktopWindowLauncher(new StandardEnvironment(), null, null));
    }

    @Test
    void controllerValidatesBrowserAndTranslatesSuccessAndErrors() {
        assertThrows(IllegalArgumentException.class, () -> new DesktopWindowController(null));

        BrowserRuntime runtime = mock(BrowserRuntime.class);
        DesktopWindowController controller = new DesktopWindowController(runtime);

        when(runtime.execute(eq("user-window"), eq(Map.of("op", "open_window")), any()))
            .thenReturn(new BrowserBackend.Reply("窗口已就绪", null));
        assertEquals(Map.of("ok", true, "message", "窗口已就绪"), controller.browserWindow());

        when(runtime.execute(eq("user-window"), eq(Map.of("op", "open_window")), any()))
            .thenReturn(new BrowserBackend.Reply(null, null));
        assertEquals(Map.of("ok", true, "message", "已打开浏览器窗口。"), controller.browserWindow());

        when(runtime.execute(eq("user-window"), eq(Map.of("op", "open_window")), any()))
            .thenThrow(new IllegalStateException("未安装 Chromium"));
        assertEquals(Map.of("ok", false, "message", "未安装 Chromium"), controller.browserWindow());

        when(runtime.execute(eq("user-window"), eq(Map.of("op", "open_window")), any()))
            .thenThrow(new IllegalStateException());
        assertEquals(Map.of("ok", false, "message", "没能打开浏览器窗口"), controller.browserWindow());
    }
}
