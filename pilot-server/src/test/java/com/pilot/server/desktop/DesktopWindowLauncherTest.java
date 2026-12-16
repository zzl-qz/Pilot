package com.pilot.server.desktop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.pilot.core.util.HostOs;
import com.pilot.core.util.Sha256;
import com.pilot.server.browser.BrowserHome;
import com.pilot.server.desktop.DesktopWindowLauncher.LaunchResult;
import com.pilot.server.runtime.RuntimeMirrors;
import com.pilot.server.store.PilotDataDir;

class DesktopWindowLauncherTest {

    private static final String WINDOWS_SHELL = "C:\\repo\\pilot-desktop\\node_modules\\electron\\dist\\electron.exe";
    private static final String MAC_SHELL = "/Applications/Pilot.app/Contents/MacOS/Pilot";
    private static final String LINUX_SHELL = "/repo/pilot-desktop/node_modules/electron/dist/electron";

    @Test
    void bundledRootRecognizesPackagedLayout(@TempDir Path app) throws Exception {
        Files.createDirectories(app.resolve("pilot-desktop"));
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
    void electronBinaryPointsAtThePlatformExecutable() {
        Path binary = DesktopWindowLauncher.electronBinary(Path.of("/repo"));
        String name = binary.getFileName().toString();
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("mac")) {
            assertEquals("Electron", name);
        } else if (os.contains("win")) {
            assertEquals("electron.exe", name);
        } else {
            assertEquals("electron", name);
        }
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void preparesPilotUsingElectronNodeWithoutDependingOnIdeaNodePath(@TempDir Path temp) throws Exception {
        Path root = DesktopWindowLauncher.repositoryRoot();
        assumeTrue(root != null);
        Path electron = DesktopWindowLauncher.electronBinary(root);
        assumeTrue(Files.isExecutable(electron));
        // 独立缓存模拟首次从 IDEA 启动，确保实际使用 Electron 的 Node 完成复制和签名。
        Path fixture = Files.createDirectories(temp.resolve("pilot-desktop"));
        Path source = root.resolve("pilot-desktop");
        Files.copy(source.resolve("brand-host.mjs"), fixture.resolve("brand-host.mjs"));
        Files.createSymbolicLink(fixture.resolve("node_modules"), source.resolve("node_modules"));
        Files.createSymbolicLink(fixture.resolve("assets"), source.resolve("assets"));
        Path log = temp.resolve("prepare.log");
        Path pilot = DesktopWindowLauncher.prepareDesktopBinary(temp, electron, log);
        assertTrue(Files.isExecutable(pilot));
        assertTrue(pilot.toString().contains("Pilot.app/Contents/MacOS/Pilot"));

        // 第二次命中只读缓存：必须直接返回同一产物，且完全不触发 brand-host 子进程
        AtomicInteger fallbackCalls = new AtomicInteger();
        Path cached = DesktopWindowLauncher.prepareDesktopBinary(temp, electron, log, HostOs.name(), (r, e, l) -> {
            fallbackCalls.incrementAndGet();
            return e;
        });
        assertEquals(pilot, cached);
        assertEquals(0, fallbackCalls.get(), "缓存有效时必须跳过同步 brand-host 子进程");

        // 脚本变更导致指纹失效时，必须回退执行准备器
        Files.writeString(fixture.resolve("brand-host.mjs"),
            Files.readString(fixture.resolve("brand-host.mjs")) + "\n// version bump\n");
        DesktopWindowLauncher.prepareDesktopBinary(temp, electron, log, HostOs.name(), (r, e, l) -> {
            fallbackCalls.incrementAndGet();
            return pilot;
        });
        assertEquals(1, fallbackCalls.get(), "brand-host.mjs 内容变更后必须回退重建");
    }

    @Test
    void formatJsNumberMatchesEcmascriptTimestampFormatting() {
        assertEquals("0", DesktopWindowLauncher.formatJsNumber(0.0));
        assertEquals("0", DesktopWindowLauncher.formatJsNumber(-0.0));
        assertEquals("1700000000000", DesktopWindowLauncher.formatJsNumber(1_700_000_000_000.0));
        assertEquals("1796693523095.496", DesktopWindowLauncher.formatJsNumber(1_796_693_523_095.496));
        assertThrows(IllegalArgumentException.class, () -> DesktopWindowLauncher.formatJsNumber(Double.NaN));
        assertThrows(IllegalArgumentException.class,
            () -> DesktopWindowLauncher.formatJsNumber(Double.POSITIVE_INFINITY));
    }

    @Test
    void macFastCacheValidationMatchesBrandHostFingerprintAndDetectsStaleOrCorruptCache(@TempDir Path root)
        throws Exception {
        Path desktop = Files.createDirectories(root.resolve("pilot-desktop"));
        Path script = desktop.resolve("brand-host.mjs");
        Files.writeString(script, "// brand-host v1");
        Path electronPkg = desktop.resolve("node_modules/electron/package.json");
        Files.createDirectories(electronPkg.getParent());
        Files.writeString(electronPkg, "{\"version\":\"45.2.1\"}");
        Path sourceBinary = desktop.resolve("node_modules/electron/dist/Electron.app/Contents/MacOS/Electron");
        Files.createDirectories(sourceBinary.getParent());
        Files.writeString(sourceBinary, "#!/bin/sh\n");
        assertTrue(sourceBinary.toFile().setExecutable(true));
        Files.setLastModifiedTime(sourceBinary, FileTime.from(Instant.ofEpochSecond(1_796_693_523L, 95_496_030)));
        Path infoPlist = desktop.resolve("node_modules/electron/dist/Electron.app/Contents/Info.plist");
        Files.writeString(infoPlist, "<plist/>");
        Path icon = desktop.resolve("assets/icon.png");
        Files.createDirectories(icon.getParent());
        Files.writeString(icon, "png-bytes");

        String fingerprint = macFingerprint(script, electronPkg, infoPlist, icon, sourceBinary);
        Path dest = desktop.resolve("out/dev-host").resolve(fingerprint);
        Path pilotBinary = dest.resolve("Pilot.app/Contents/MacOS/Pilot");
        Files.createDirectories(pilotBinary.getParent());
        Files.writeString(pilotBinary, "#!/bin/sh\n");
        assertTrue(pilotBinary.toFile().setExecutable(true));
        Path readyFile = dest.resolve("ready.json");
        Files.writeString(readyFile,
            "{\"fingerprint\":\"" + fingerprint + "\",\"appName\":\"Pilot\",\"bundleId\":\"com.pilot.desktop.dev\"}");

        AtomicInteger runnerCalls = new AtomicInteger();
        Path resolved = DesktopWindowLauncher.prepareDesktopBinary(root, sourceBinary, root.resolve("l.log"),
            "Mac OS X", (r, e, l) -> {
                runnerCalls.incrementAndGet();
                return e;
            });
        assertEquals(pilotBinary.toRealPath(), resolved);
        assertEquals(0, runnerCalls.get());

        // ready.json 损坏 -> 未命中并回退
        Files.writeString(readyFile, "{broken");
        assertEquals(Optional.empty(), DesktopWindowLauncher.findCachedDesktopBinary(root, "Mac OS X"));

        // ready.json 指纹不匹配 -> 未命中
        Files.writeString(readyFile, "{\"fingerprint\":\"00000000000000000000\"}");
        assertEquals(Optional.empty(), DesktopWindowLauncher.findCachedDesktopBinary(root, "Mac OS X"));

        // 恢复合法 ready.json 后但 Electron mtime 改变 -> 未命中
        Files.writeString(readyFile, "{\"fingerprint\":\"" + fingerprint + "\"}");
        Files.setLastModifiedTime(sourceBinary, FileTime.from(Instant.ofEpochSecond(1_796_693_999L, 123_456_789)));
        assertEquals(Optional.empty(), DesktopWindowLauncher.findCachedDesktopBinary(root, "Mac OS X"));
    }

    @Test
    void windowsFastCacheValidationMatchesIconMarkerAndShortCircuitsWithoutIcon(@TempDir Path root) throws Exception {
        Path desktop = Files.createDirectories(root.resolve("pilot-desktop"));
        Files.writeString(desktop.resolve("brand-host.mjs"), "// win");
        Path dist = Files.createDirectories(desktop.resolve("node_modules/electron/dist"));
        Path sourceBinary = dist.resolve("electron.exe");
        Files.writeString(sourceBinary, "MZ-electron");
        assertTrue(sourceBinary.toFile().setExecutable(true));
        Files.setLastModifiedTime(sourceBinary, FileTime.from(Instant.ofEpochSecond(1_796_693_523L, 500_000_000)));

        // 无 assets/icon.ico：对齐 brand-host.mjs 直接返回 electron.exe，跳过子进程
        AtomicInteger runnerCalls = new AtomicInteger();
        Path withoutIcon = DesktopWindowLauncher.prepareDesktopBinary(root, sourceBinary, root.resolve("l.log"),
            "Windows 11", (r, e, l) -> {
                runnerCalls.incrementAndGet();
                return e;
            });
        assertEquals(sourceBinary.toRealPath(), withoutIcon);
        assertEquals(0, runnerCalls.get());

        // 有 assets/icon.ico 且 Pilot.exe + Pilot.exe.icon.json 与指纹完全一致 -> 命中缓存
        Path icon = desktop.resolve("assets/icon.ico");
        Files.createDirectories(icon.getParent());
        Files.writeString(icon, "ico-v1");
        Path target = dist.resolve("Pilot.exe");
        Files.writeString(target, "MZ-pilot");
        assertTrue(target.toFile().setExecutable(true));
        Path marker = dist.resolve("Pilot.exe.icon.json");
        double mtime = DesktopWindowLauncher.mtimeMs(sourceBinary);
        Files.writeString(marker, "{\"iconHash\":\"" + Sha256.hex(icon) + "\",\"sourceMtime\":"
            + DesktopWindowLauncher.formatJsNumber(mtime) + "}");

        Path withCache = DesktopWindowLauncher.prepareDesktopBinary(root, sourceBinary, root.resolve("l.log"),
            "Windows 11", (r, e, l) -> {
                runnerCalls.incrementAndGet();
                return e;
            });
        assertEquals(target.toRealPath(), withCache);
        assertEquals(0, runnerCalls.get());

        // 图标变更 -> 未命中缓存并回退执行 brand-host.mjs
        Files.writeString(icon, "ico-v2");
        Path rebuilt = DesktopWindowLauncher.prepareDesktopBinary(root, sourceBinary, root.resolve("l.log"),
            "Windows 11", (r, e, l) -> {
                runnerCalls.incrementAndGet();
                return target;
            });
        assertEquals(target, rebuilt);
        assertEquals(1, runnerCalls.get());
    }

    @Test
    void linuxAlwaysSkipsBrandHostSubprocess(@TempDir Path root) throws Exception {
        Path electron = root.resolve("pilot-desktop/node_modules/electron/dist/electron");
        AtomicInteger runnerCalls = new AtomicInteger();
        Path resolved =
            DesktopWindowLauncher.prepareDesktopBinary(root, electron, root.resolve("l.log"), "Linux", (r, e, l) -> {
                runnerCalls.incrementAndGet();
                return e;
            });
        assertEquals(electron, resolved);
        assertEquals(0, runnerCalls.get());
    }

    private static String macFingerprint(Path script, Path pkg, Path plist, Path icon, Path sourceBinary)
        throws IOException {
        MessageDigest digest = Sha256.newDigest();
        Sha256.update(digest, script);
        Sha256.update(digest, pkg);
        Sha256.update(digest, plist);
        Sha256.update(digest, icon);
        digest.update(DesktopWindowLauncher.formatJsNumber(DesktopWindowLauncher.mtimeMs(sourceBinary))
            .getBytes(StandardCharsets.UTF_8));
        return Sha256.finishHex(digest).substring(0, 20);
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void failedPreparationDoesNotFallBackToAnElectronWindow(@TempDir Path root) throws Exception {
        Path desktop = Files.createDirectories(root.resolve("pilot-desktop"));
        Path command = desktop.resolve("failed-prepare");
        Files.writeString(command, "#!/bin/sh\necho '故意失败' >&2\nexit 1\n");
        assertTrue(command.toFile().setExecutable(true));
        Path log = root.resolve("prepare.log");
        assertThrows(IOException.class, () -> DesktopWindowLauncher.prepareDesktopBinary(root, command, log));
        assertTrue(Files.readString(log).contains("故意失败"));
    }

    @Test
    void deadPidDoesNotCountAsAnOpenWindow(@TempDir Path root) throws Exception {
        Path file = endpoint(root, endpointJson(99999999L, currentStartMillis()));
        assertFalse(DesktopWindowLauncher.alreadyOpen(endpointFile(root), pid -> WINDOWS_SHELL));
        assertFalse(Files.exists(file), "失效端点要被清理，避免每次启动都误判");
    }

    @Test
    void liveDesktopShellEndpointCountsAsAnOpenWindow(@TempDir Path root) throws Exception {
        long pid = ProcessHandle.current().pid();
        endpoint(root, endpointJson(pid, currentStartMillis()));
        assertTrue(DesktopWindowLauncher.alreadyOpen(endpointFile(root), ignored -> WINDOWS_SHELL));
    }

    @Test
    void reusedPidDoesNotCountAsAnOpenWindow(@TempDir Path root) throws Exception {
        long pid = ProcessHandle.current().pid();
        Path file = endpoint(root, endpointJson(pid, currentStartMillis()));
        assertFalse(
            DesktopWindowLauncher.alreadyOpen(endpointFile(root), ignored -> "C:\\Windows\\System32\\conhost.exe"));
        assertFalse(Files.exists(file), "PID 被系统复用时残留端点必须失效");
    }

    @Test
    void staleStartMillisDoesNotCountAsAnOpenWindow(@TempDir Path root) throws Exception {
        assumeTrue(ProcessHandle.current().info().startInstant().isPresent());
        long pid = ProcessHandle.current().pid();
        Path file = endpoint(root, endpointJson(pid, 1L));
        assertFalse(DesktopWindowLauncher.alreadyOpen(endpointFile(root), ignored -> LINUX_SHELL));
        assertFalse(Files.exists(file));
    }

    @Test
    void incompleteEndpointIsDiscarded(@TempDir Path root) throws Exception {
        long pid = ProcessHandle.current().pid();
        Path file = endpoint(root, "{\"pid\": " + pid + "}");
        assertFalse(DesktopWindowLauncher.alreadyOpen(endpointFile(root), ignored -> MAC_SHELL));
        assertFalse(Files.exists(file));
    }

    @Test
    void desktopShellCommandIsRecognizedOnAllPlatforms() {
        assertTrue(DesktopWindowLauncher.isDesktopShell(WINDOWS_SHELL));
        assertTrue(DesktopWindowLauncher.isDesktopShell(MAC_SHELL));
        assertTrue(DesktopWindowLauncher.isDesktopShell(LINUX_SHELL));
        assertTrue(DesktopWindowLauncher.isDesktopShell("C:\\Program Files\\Pilot\\pilot.exe"));
        assertTrue(DesktopWindowLauncher.isDesktopShell("/opt/pilot/pilot-desktop-tauri/pilot-desktop-tauri"));
        assertTrue(DesktopWindowLauncher.isDesktopShell("C:\\Pilot\\pilot-desktop-tauri\\pilot-desktop-tauri.exe"));
        assertFalse(DesktopWindowLauncher.isDesktopShell("C:\\Windows\\System32\\conhost.exe"));
        assertFalse(DesktopWindowLauncher.isDesktopShell("/usr/bin/java"));
    }

    @Test
    void desktopRuntimeModeSupportsAutoTauriElectronAndDefaultsInvalidToAuto() {
        assertEquals("auto", DesktopWindowLauncher.desktopRuntimeMode(null));
        assertEquals("auto", DesktopWindowLauncher.desktopRuntimeMode(new StandardEnvironment()));

        ConfigurableEnvironment tauriEnv = new StandardEnvironment();
        tauriEnv.getPropertySources().addFirst(new MapPropertySource("test", Map.of("pilot.desktop.runtime", " TAURI ")));
        assertEquals("tauri", DesktopWindowLauncher.desktopRuntimeMode(tauriEnv));

        ConfigurableEnvironment electronEnv = new StandardEnvironment();
        electronEnv.getPropertySources()
            .addFirst(new MapPropertySource("test", Map.of("pilot.desktop.runtime", "electron")));
        assertEquals("electron", DesktopWindowLauncher.desktopRuntimeMode(electronEnv));

        ConfigurableEnvironment invalidEnv = new StandardEnvironment();
        invalidEnv.getPropertySources().addFirst(new MapPropertySource("test", Map.of("pilot.desktop.runtime", "bogus")));
        assertEquals("auto", DesktopWindowLauncher.desktopRuntimeMode(invalidEnv));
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
    void bundledRootAcceptsTauriOnlyPackagedLayout(@TempDir Path app) throws Exception {
        Files.createDirectories(app.resolve("pilot-desktop-tauri"));
        Files.writeString(app.resolve("pilot-server.jar"), "jar");
        assertEquals(app, DesktopWindowLauncher.bundledRoot(app.resolve("pilot-server.jar")));
    }

    @Test
    void tauriModeFailsGracefullyWhenBinaryIsMissingAndAutoPrefersTauriWhenPresent(@TempDir Path root)
        throws Exception {
        ConfigurableEnvironment tauriOnly = new StandardEnvironment();
        tauriOnly.getPropertySources().addFirst(
            new MapPropertySource("test", Map.of("local.server.port", "10002", "pilot.desktop.runtime", "tauri")));
        DesktopWindowLauncher tauriLauncher = new DesktopWindowLauncher(tauriOnly,
            new DesktopShellInstaller(false, (dir, cmd, env, log, timeout) -> 1, RuntimeMirrors.defaults()),
            browserHome(root.resolve("browser-missing").toString()));
        LaunchResult missing = tauriLauncher.launch(() -> true, root, builder -> {
            throw new AssertionError("missing Tauri binary must not start any process");
        });
        assertEquals("unavailable", missing.status());
        assertTrue(missing.message().contains("pilot.desktop.runtime=tauri"));

        // 放一个可执行的模拟 Tauri 占位文件，通过注入 ProcessStarter 跨平台验证拉起命令与环境变量（Windows 不执行伪 PE）
        Path fakeTauri = HostOs.isWindows(HostOs.name())
            ? root.resolve("pilot-desktop-tauri/pilot-desktop-tauri.exe")
            : root.resolve("pilot-desktop-tauri/pilot-desktop-tauri");
        Files.createDirectories(fakeTauri.getParent());
        Files.writeString(fakeTauri, "placeholder-tauri-binary");
        assertTrue(fakeTauri.toFile().setExecutable(true));

        ConfigurableEnvironment autoEnv = new StandardEnvironment();
        autoEnv.getPropertySources().addFirst(new MapPropertySource("test", Map.of("local.server.port", "10003")));
        DesktopWindowLauncher autoLauncher = new DesktopWindowLauncher(autoEnv,
            new DesktopShellInstaller(false, (dir, cmd, env, log, timeout) -> 1, RuntimeMirrors.defaults()),
            browserHome(root.resolve("browser-auto").toString()));
        AtomicReference<List<String>> capturedCommand = new AtomicReference<>();
        AtomicReference<Map<String, String>> capturedEnv = new AtomicReference<>();
        try {
            LaunchResult started = autoLauncher.launch(() -> true, root, builder -> {
                capturedCommand.set(List.copyOf(builder.command()));
                capturedEnv.set(Map.copyOf(builder.environment()));
                return stubExitedProcess();
            });
            assertEquals("started", started.status());
            assertTrue(started.message().contains("Tauri"));
            assertEquals(List.of(fakeTauri.toString(), "--url", "http://127.0.0.1:10003"), capturedCommand.get());
            assertEquals("http://127.0.0.1:10003", capturedEnv.get().get("PILOT_URL"));
        } finally {
            autoLauncher.destroy();
        }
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

    @Test
    void noDesktopSessionFallsBackToWebWorkbench() {
        ConfigurableEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", Map.of("local.server.port", "10001")));
        DesktopWindowLauncher launcher = new DesktopWindowLauncher(environment,
            new DesktopShellInstaller(false, (dir, cmd, env, log, timeout) -> 1, RuntimeMirrors.defaults()),
            browserHome(null));
        LaunchResult result = launcher.launch(() -> false);
        assertEquals("unavailable", result.status());
        assertTrue(result.message().contains("http://127.0.0.1:10001"));
        assertTrue(result.message().contains("Web 工作台"));
        assertFalse(result.message().contains("不是从源码启动"), "官方脚本 / fat jar 不应再被路径嗅探拦截");
    }

    @Test
    void applyCdpEnvironmentEnablesLoopbackCdpByDefaultAndHonorsOptOut() {
        HashMap<String, String> defaultEnv = new HashMap<>();
        DesktopWindowLauncher.applyCdpEnvironment(defaultEnv, new StandardEnvironment());
        assertEquals("1", defaultEnv.get("PILOT_DESKTOP_ENABLE_CDP"));

        ConfigurableEnvironment disabledProp = new StandardEnvironment();
        disabledProp.getPropertySources()
            .addFirst(new MapPropertySource("test", Map.of("pilot.desktop.cdp.enabled", "false")));
        HashMap<String, String> propOptOut = new HashMap<>();
        DesktopWindowLauncher.applyCdpEnvironment(propOptOut, disabledProp);
        assertFalse(propOptOut.containsKey("PILOT_DESKTOP_ENABLE_CDP"));

        HashMap<String, String> envOptOut = new HashMap<>();
        envOptOut.put("PILOT_DESKTOP_DISABLE_CDP", "1");
        DesktopWindowLauncher.applyCdpEnvironment(envOptOut, new StandardEnvironment());
        assertFalse(envOptOut.containsKey("PILOT_DESKTOP_ENABLE_CDP"));
    }

    private static long currentStartMillis() {
        return ProcessHandle.current().info().startInstant().map(Instant::toEpochMilli).orElse(0L);
    }

    private static String endpointJson(long pid, long startMillis) {
        return "{\"pid\": " + pid + ", \"startMillis\": " + startMillis
            + ", \"cdpPort\": 42756, \"controlPort\": 63187, \"token\": \"secret-token\"}";
    }

    private static Path endpoint(Path root, String json) throws IOException {
        Path file = endpointFile(root);
        Files.createDirectories(file.getParent());
        Files.writeString(file, json);
        return file;
    }

    private static Path endpointFile(Path root) {
        return browserHome(root.resolve("browser runtime").toString()).desktopEndpoint();
    }

    private static BrowserHome browserHome(String configured) {
        return new BrowserHome(new PilotDataDir(null), configured);
    }
}
