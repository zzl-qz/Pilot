package com.pilot.server.desktop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.pilot.core.util.HostOs;
import com.pilot.server.browser.BrowserHome;
import com.pilot.server.desktop.DesktopWindowLauncher.LaunchResult;
import com.pilot.server.security.LocalControlGuard;
import com.pilot.server.store.PilotDataDir;
import com.sun.net.httpserver.HttpServer;

class DesktopWindowLauncherTest {

    @Test
    void bundledRootRecognizesTauriPackagedLayout(@TempDir Path app) throws Exception {
        Files.createDirectories(app.resolve("pilot-desktop-tauri"));
        Files.writeString(app.resolve("pilot-server.jar"), "jar");
        assertEquals(app, DesktopWindowLauncher.bundledRoot(app.resolve("pilot-server.jar")));
        assertNull(DesktopWindowLauncher.bundledRoot(app.resolve("missing").resolve("pilot-server.jar")));
        String url =
            "jar:file:" + app.resolve("pilot-server.jar").toString().replace("\\", "/") + "!/BOOT-INF/classes!/";
        assertEquals(app, DesktopWindowLauncher.bundledRootFromUrl(url));
        String nested =
            "jar:nested:/" + app.resolve("pilot-server.jar").toString().replace("\\", "/") + "/!BOOT-INF/classes/!/";
        assertEquals(app, DesktopWindowLauncher.bundledRootFromUrl(nested));
    }

    @Test
    void findTauriBinaryDetectsPackagedAndReleaseBinariesAcrossPlatforms(@TempDir Path root) throws Exception {
        assertEquals(Optional.empty(), DesktopWindowLauncher.findTauriBinary(root, "Mac OS X"));
        assertEquals(Optional.empty(), DesktopWindowLauncher.findTauriBinary(root, "Windows 11"));
        assertEquals(Optional.empty(), DesktopWindowLauncher.findTauriBinary(root, "Linux"));

        Path macRelease = root.resolve("pilot-desktop-tauri/src-tauri/target/release/pilot-desktop-tauri");
        Files.createDirectories(macRelease.getParent());
        Files.writeString(macRelease, "#!/bin/sh\n");
        assertTrue(macRelease.toFile().setExecutable(true));
        assertEquals(Optional.of(macRelease), DesktopWindowLauncher.findTauriBinary(root, "Mac OS X"));

        // 打包后的 Pilot.app 优先级高于源码 target/release
        Path macBundle = root.resolve("pilot-desktop-tauri/Pilot.app/Contents/MacOS/pilot-desktop-tauri");
        Files.createDirectories(macBundle.getParent());
        Files.writeString(macBundle, "#!/bin/sh\n");
        assertTrue(macBundle.toFile().setExecutable(true));
        assertEquals(Optional.of(macBundle), DesktopWindowLauncher.findTauriBinary(root, "Mac OS X"));

        Path winExe = root.resolve("pilot-desktop-tauri/pilot-desktop-tauri.exe");
        Files.createDirectories(winExe.getParent());
        Files.writeString(winExe, "MZ");
        assertTrue(winExe.toFile().setExecutable(true));
        assertEquals(Optional.of(winExe), DesktopWindowLauncher.findTauriBinary(root, "Windows 11"));

        Path linuxBin = root.resolve("pilot-desktop-tauri/bin/pilot-desktop-tauri");
        Files.createDirectories(linuxBin.getParent());
        Files.writeString(linuxBin, "#!/bin/sh\n");
        assertTrue(linuxBin.toFile().setExecutable(true));
        assertEquals(Optional.of(linuxBin), DesktopWindowLauncher.findTauriBinary(root, "Linux"));
    }

    @Test
    void isDesktopShellMatchesTauriAndPackagedAppsOnly() {
        assertTrue(DesktopWindowLauncher.isDesktopShell("/Applications/Pilot.app/Contents/MacOS/Pilot"));
        assertTrue(DesktopWindowLauncher.isDesktopShell("C:\\Program Files\\Pilot\\pilot.exe"));
        assertTrue(DesktopWindowLauncher.isDesktopShell("/opt/pilot/pilot-desktop-tauri/pilot-desktop-tauri"));
        assertTrue(DesktopWindowLauncher.isDesktopShell("C:\\Pilot\\pilot-desktop-tauri\\pilot-desktop-tauri.exe"));
        assertFalse(DesktopWindowLauncher.isDesktopShell("C:\\Windows\\System32\\conhost.exe"));
        assertFalse(DesktopWindowLauncher.isDesktopShell("/usr/bin/java"));
    }

    @Test
    void alreadyOpenValidatesProcessIdentityStartMillisAndCleansStaleEndpoints(@TempDir Path dir) throws Exception {
        Path endpoint = dir.resolve("desktop-browser.json");
        assertFalse(DesktopWindowLauncher.alreadyOpen(endpoint));

        long pid = ProcessHandle.current().pid();
        long startMillis =
            ProcessHandle.current().info().startInstant().map(Instant::toEpochMilli).orElse(System.currentTimeMillis());

        // 完整且进程为 Tauri 桌面壳时返回 true
        Files.writeString(endpoint,
            "{\"pid\":" + pid + ",\"controlPort\":19999,\"token\":\"abc\",\"startMillis\":" + startMillis + "}");
        assertTrue(DesktopWindowLauncher.alreadyOpen(endpoint, id -> "/opt/pilot/pilot-desktop-tauri"));

        // PID 被其他进程复用时必须判定未运行并清理残留端点
        assertFalse(DesktopWindowLauncher.alreadyOpen(endpoint, id -> "/usr/bin/java"));
        assertFalse(Files.exists(endpoint));

        // 缺少 token / controlPort 时视为无效端点并清理
        Files.writeString(endpoint, "{\"pid\":" + pid + "}");
        assertFalse(DesktopWindowLauncher.alreadyOpen(endpoint, id -> "/opt/pilot/pilot-desktop-tauri"));
        assertFalse(Files.exists(endpoint));

        // 启动时间严重不匹配时视为 PID 复用并清理
        Files.writeString(endpoint, "{\"pid\":" + pid + ",\"controlPort\":19999,\"token\":\"abc\",\"startMillis\":1}");
        assertFalse(DesktopWindowLauncher.alreadyOpen(endpoint, id -> "/opt/pilot/pilot-desktop-tauri"));
        assertFalse(Files.exists(endpoint));
    }

    @Test
    void launchesTauriWithControlTokenAndFallsBackGracefullyWhenBinaryMissing(@TempDir Path root) throws Exception {
        ConfigurableEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", Map.of("local.server.port", "10003")));
        LocalControlGuard guard = new LocalControlGuard(true, false);

        DesktopWindowLauncher missingLauncher =
            new DesktopWindowLauncher(env, browserHome(root.resolve("browser-missing").toString()), guard);
        LaunchResult missing = missingLauncher.launch(() -> true, root, builder -> {
            throw new AssertionError("missing Tauri binary must not start any process");
        });
        assertEquals("unavailable", missing.status());
        assertTrue(missing.message().contains(DesktopWindowLauncher.BUILD_HINT));
        assertTrue(missing.message().contains("http://127.0.0.1:10003"));

        Path fakeTauri = HostOs.isWindows(HostOs.name()) ? root.resolve("pilot-desktop-tauri/pilot-desktop-tauri.exe")
            : root.resolve("pilot-desktop-tauri/pilot-desktop-tauri");
        Files.createDirectories(fakeTauri.getParent());
        Files.writeString(fakeTauri, "placeholder-tauri-binary");
        assertTrue(fakeTauri.toFile().setExecutable(true));

        DesktopWindowLauncher launcher =
            new DesktopWindowLauncher(env, browserHome(root.resolve("browser-auto").toString()), guard);
        AtomicReference<List<String>> capturedCommand = new AtomicReference<>();
        AtomicReference<Map<String, String>> capturedEnv = new AtomicReference<>();
        try {
            LaunchResult started = launcher.launch(() -> true, root, builder -> {
                capturedCommand.set(List.copyOf(builder.command()));
                capturedEnv.set(Map.copyOf(builder.environment()));
                return stubExitedProcess();
            });
            assertEquals("started", started.status());
            assertTrue(started.message().contains("Tauri"));
            assertEquals(List.of(fakeTauri.toString(), "--url", "http://127.0.0.1:10003"), capturedCommand.get());
            assertEquals("http://127.0.0.1:10003", capturedEnv.get().get("PILOT_URL"));
            assertEquals(guard.token(), capturedEnv.get().get(LocalControlGuard.ENV_NAME));
            assertTrue(capturedEnv.get().containsKey("PILOT_DESKTOP_ENDPOINT"));
        } finally {
            launcher.destroy();
        }
    }

    @Test
    void noDesktopSessionFallsBackToWebWorkbench() {
        ConfigurableEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", Map.of("local.server.port", "10001")));
        DesktopWindowLauncher launcher = new DesktopWindowLauncher(environment, browserHome(null));
        LaunchResult result = launcher.launch(() -> false);
        assertEquals("unavailable", result.status());
        assertTrue(result.message().contains("http://127.0.0.1:10001"));
        assertTrue(result.message().contains("Web 工作台"));
    }

    @Test
    void syncRunningWindowAuthPushesFreshGuardTokenToTauriControlEndpoint(@TempDir Path dir) throws Exception {
        AtomicReference<String> receivedPath = new AtomicReference<>();
        AtomicReference<String> receivedTokenHeader = new AtomicReference<>();
        AtomicReference<String> receivedBody = new AtomicReference<>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/sync-control-token", exchange -> {
            receivedPath.set(exchange.getRequestURI().getPath());
            receivedTokenHeader.set(exchange.getRequestHeaders().getFirst("X-Pilot-Token"));
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = "{\"ok\":true,\"action\":\"sync-control-token\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(resp);
            }
        });
        server.start();
        try {
            int controlPort = server.getAddress().getPort();
            Path endpoint = dir.resolve("desktop-browser.json");
            Files.writeString(endpoint, "{\"pid\":1,\"controlPort\":" + controlPort
                + ",\"token\":\"tauri-ctrl-secret\",\"startMillis\":1,\"workbenchOrigin\":\"http://127.0.0.1:9999\"}");
            ConfigurableEnvironment env = new StandardEnvironment();
            LocalControlGuard guard = new LocalControlGuard(true, true);
            DesktopWindowLauncher launcher = new DesktopWindowLauncher(env, browserHome(dir.toString()), guard);

            assertTrue(launcher.syncRunningWindowAuth(endpoint));
            assertEquals("/sync-control-token", receivedPath.get());
            assertEquals("tauri-ctrl-secret", receivedTokenHeader.get());
            assertTrue(receivedBody.get().contains(guard.token()));

            // 另一个端口的运行中桌面窗口不得被覆盖控制令牌
            receivedPath.set(null);
            ConfigurableEnvironment otherPortEnv = new StandardEnvironment();
            otherPortEnv.getPropertySources()
                .addFirst(new MapPropertySource("test", Map.of("local.server.port", "10088")));
            DesktopWindowLauncher otherLauncher =
                new DesktopWindowLauncher(otherPortEnv, browserHome(dir.toString()), guard);
            LaunchResult mismatch = otherLauncher.alreadyOpenResult(endpoint);
            assertEquals("already", mismatch.status());
            assertNull(receivedPath.get(), "跨端口不匹配时不得向旧桌面窗口推送令牌");
            assertTrue(mismatch.message().contains("http://127.0.0.1:10088"));
            assertFalse(mismatch.message().contains("已同步最新工作台令牌"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void alreadyOpenResultReportsHonestFallbackWhenControlSyncFails(@TempDir Path dir) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/sync-control-token", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        try {
            int controlPort = server.getAddress().getPort();
            Path endpoint = dir.resolve("desktop-browser.json");
            Files.writeString(endpoint, "{\"pid\":1,\"controlPort\":" + controlPort
                + ",\"token\":\"tauri-ctrl-secret\",\"startMillis\":1,\"workbenchOrigin\":\"http://127.0.0.1:9999\"}");
            ConfigurableEnvironment env = new StandardEnvironment();
            LocalControlGuard guard = new LocalControlGuard(true, true);
            DesktopWindowLauncher launcher = new DesktopWindowLauncher(env, browserHome(dir.toString()), guard);

            LaunchResult failed = launcher.alreadyOpenResult(endpoint);
            assertEquals("already", failed.status());
            assertTrue(failed.message().contains("未能自动同步"));
            assertTrue(failed.message().contains("http://127.0.0.1:9999"));
        } finally {
            server.stop(0);
        }
    }

    private static BrowserHome browserHome(String path) {
        return new BrowserHome(new PilotDataDir(""), path == null ? "" : path);
    }

    private static Process stubExitedProcess() {
        return new Process() {
            @Override
            public OutputStream getOutputStream() {
                return new ByteArrayOutputStream();
            }

            @Override
            public InputStream getInputStream() {
                return new ByteArrayInputStream(new byte[0]);
            }

            @Override
            public InputStream getErrorStream() {
                return new ByteArrayInputStream(new byte[0]);
            }

            @Override
            public int waitFor() {
                return 0;
            }

            @Override
            public int exitValue() {
                return 0;
            }

            @Override
            public boolean isAlive() {
                return false;
            }

            @Override
            public CompletableFuture<Process> onExit() {
                return CompletableFuture.completedFuture(this);
            }

            @Override
            public void destroy() {
                // no-op for stub process
            }
        };
    }
}
