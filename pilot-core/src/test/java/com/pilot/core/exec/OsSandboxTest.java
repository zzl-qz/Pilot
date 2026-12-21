package com.pilot.core.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.util.HostOs;

class OsSandboxTest {

    @TempDir
    Path workspace;

    @Test
    void extraProjectFoldersBecomeWritableAndKeepGitMetadataLocked() throws IOException {
        Path shared = Files.createDirectory(workspace.resolveSibling("shared-" + UUID.randomUUID()));
        try {
            Path root = workspace.toRealPath();
            Path extra = shared.toRealPath();

            List<Path> writable = OsSandbox.writableRoots(root, OsSandbox.Family.LINUX, List.of(extra));
            List<Path> locked = OsSandbox.protectedWrites(root, List.of(extra));

            assertTrue(writable.contains(extra), writable.toString());
            assertTrue(locked.contains(extra.resolve(".git/hooks")), locked.toString());
            assertTrue(locked.contains(root.resolve(".git/config")), locked.toString());
        } finally {
            Files.deleteIfExists(shared);
        }
    }

    @Test
    void seatbeltAllowsWorkspaceThenLocksGitMetadata() throws Exception {
        Path root = workspace.toRealPath();
        String profile =
            OsSandbox.seatbeltProfile(List.of(root, Path.of("/private/tmp")), OsSandbox.protectedWrites(root), true);

        // SBPL 字符串里反斜杠要转义，Windows 路径带反斜杠，比较时按同样的转义规则拼期望值。
        int workspaceAllow = profile.indexOf("(allow file-write* (subpath \"" + escaped(root) + "\"))");
        int gitDeny = profile.indexOf("(deny file-write* (subpath \"" + escaped(root.resolve(".git/config")) + "\"))");
        assertTrue(workspaceAllow >= 0, profile);
        assertTrue(gitDeny > workspaceAllow, "保护规则必须写在工作区允许之后");
        assertTrue(profile.contains("(allow network*)"));
        assertTrue(profile.contains("(allow file-map-executable)"));
        assertTrue(profile.contains("(deny default)"));
        assertTrue(profile.contains("(allow file-write* (literal \"/dev/null\"))"));
        assertTrue(profile.contains("(allow pseudo-tty)"), profile);
        assertTrue(profile.contains("(allow file-read* (literal \"/dev/ptmx\"))"), profile);
        assertTrue(profile.contains("(allow file-write* (literal \"/dev/ptmx\"))"), profile);
        assertTrue(profile.contains("(allow file-read* (regex #\"^/dev/ttys[0-9]+$\"))"), profile);
        assertTrue(profile.contains("(allow file-write* (regex #\"^/dev/ttys[0-9]+$\"))"), profile);
    }

    @Test
    void bubblewrapDevBindsPseudoTerminalDevicesWhenPresent() throws Exception {
        Path root = Files.createDirectories(workspace.resolve("bwrap-pty")).toRealPath();
        List<String> argv =
            OsSandbox.bwrapCommand(Path.of("/usr/bin/bwrap"), List.of(root), List.of(), true, List.of("true"));

        if (Files.exists(Path.of("/dev/null")) && !Files.isSymbolicLink(Path.of("/dev/null"))) {
            assertTrue(hasFlagPair(argv, "--dev-bind", "/dev/null"), argv.toString());
        }
        if (Files.exists(Path.of("/dev/ptmx")) && !Files.isSymbolicLink(Path.of("/dev/ptmx"))) {
            assertTrue(hasFlagPair(argv, "--dev-bind", "/dev/ptmx"), argv.toString());
        }
        if (Files.exists(Path.of("/dev/pts")) && !Files.isSymbolicLink(Path.of("/dev/pts"))) {
            assertTrue(hasFlagPair(argv, "--dev-bind", "/dev/pts"), argv.toString());
        }
    }

    @Test
    void seatbeltCanDenyNetwork() {
        String profile = OsSandbox.seatbeltProfile(List.of(workspace), List.of(), false);

        assertTrue(profile.contains("(deny network*)"));
        assertFalse(profile.contains("(allow network*)"));
    }

    @Test
    void seatbeltProfileIsStoredPrivatelyAndDeniedToSandboxWrites() throws Exception {
        Path home = Files.createDirectory(workspace.resolve("private-home"));
        String previous = System.getProperty("user.home");
        String previousTemp = System.getProperty("java.io.tmpdir");
        Path privateTemp = Files.createDirectory(workspace.resolve("private-temp"));
        System.setProperty("user.home", home.toString());
        System.setProperty("java.io.tmpdir", privateTemp.toString());
        try {
            String profileText = OsSandbox.seatbeltProfile(List.of(home), List.of(), false);
            Path file = OsSandbox.profileFile(profileText);
            String profile = Files.readString(file);
            assertTrue(file.startsWith(OsSandbox.profileDirectory()), file.toString());
            assertTrue(
                profile.contains("(deny file-write* (subpath \"" + escaped(OsSandbox.profileDirectory()) + "\"))"),
                profile);
            if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                assertEquals("rwx------",
                    PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent())));
                assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
            }
        } finally {
            if (previous == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", previous);
            }
            if (previousTemp == null) {
                System.clearProperty("java.io.tmpdir");
            } else {
                System.setProperty("java.io.tmpdir", previousTemp);
            }
        }
    }

    @Test
    void bubblewrapStartsReadOnlyAndReopensWritableRoots() throws Exception {
        Path root = Files.createDirectories(workspace.resolve("repo")).toRealPath();
        Files.createDirectories(root.resolve(".git"));
        Files.createDirectories(root.resolve(".git/hooks"));
        Files.writeString(root.resolve(".git/config"), "seed\n");
        Path bwrap = Path.of("/usr/bin/bwrap");

        List<String> argv =
            OsSandbox.bwrapCommand(bwrap, List.of(root), OsSandbox.protectedWrites(root), false, List.of("mvn", "-v"));

        assertEquals(bwrap.toString(), argv.get(0));
        assertTrue(argv.contains("--die-with-parent"));
        assertTrue(argv.contains("--new-session"), "Linux bwrap 必须默认开启 --new-session 防 TIOCSTI");
        assertTrue(argv.contains("--unshare-net"));
        assertTrue(argv.contains("--ro-bind"));
        assertTrue(argv.contains("--bind"));
        int bind = argv.indexOf("--bind");
        assertEquals(root.toString(), argv.get(bind + 1));
        int locked = argv.lastIndexOf("--ro-bind");
        assertEquals(root.resolve(".git/hooks").toString(), argv.get(locked + 1));
        assertEquals(List.of("mvn", "-v"), argv.subList(argv.indexOf("--") + 1, argv.size()));
    }

    @Test
    void bubblewrapLocksGitHooksWhenHooksDirectoryDoesNotExist() throws Exception {
        Path root = Files.createDirectories(workspace.resolve("repo-no-hooks")).toRealPath();
        Files.createDirectory(root.resolve(".git"));
        List<Path> protectedWrites = OsSandbox.protectedWrites(root);
        Path hooks = root.resolve(".git/hooks");
        assertTrue(protectedWrites.contains(hooks), protectedWrites.toString());
        List<String> argv = OsSandbox.bwrapCommand(Path.of("/usr/bin/bwrap"), List.of(root), protectedWrites, true,
            List.of("git", "status"));
        int tmpfs = argv.indexOf("--tmpfs");
        int remount = argv.indexOf("--remount-ro");
        assertTrue(tmpfs >= 0 && hooks.toString().equals(argv.get(tmpfs + 1)), argv.toString());
        assertTrue(remount > tmpfs && hooks.toString().equals(argv.get(remount + 1)), argv.toString());
    }

    @Test
    void bubblewrapLocksWorktreeGitDirectoryAndHooks() throws Exception {
        Path commonGit = Files.createDirectories(workspace.resolve("repo-main/.git"));
        Path mainGit = Files.createDirectories(commonGit.resolve("worktrees/feature"));
        Files.writeString(mainGit.resolve("commondir"), "../..\n");
        Path root = Files.createDirectories(workspace.resolve("repo-worktree")).toRealPath();
        Path gitDir = mainGit.toRealPath();
        Path commonReal = commonGit.toRealPath();
        Files.writeString(root.resolve(".git"), "gitdir: " + root.relativize(gitDir) + "\n");
        List<Path> protectedWrites = OsSandbox.protectedWrites(root);
        assertFalse(protectedWrites.contains(gitDir), "不应锁死整个 .git 目录以免阻断正常 git 写入：" + protectedWrites);
        assertTrue(protectedWrites.contains(gitDir.resolve("config")), protectedWrites.toString());
        assertTrue(protectedWrites.contains(gitDir.resolve("hooks")), protectedWrites.toString());
        assertTrue(protectedWrites.contains(gitDir.resolve("info")), protectedWrites.toString());
        assertTrue(protectedWrites.contains(commonReal.resolve("hooks")),
            "worktree commondir hooks 必须只读：" + protectedWrites);
        assertTrue(protectedWrites.contains(commonReal.resolve("config")),
            "worktree commondir config 必须只读：" + protectedWrites);
        assertTrue(protectedWrites.contains(root.resolve(".pilot")), "工作区 .pilot 目录必须只读：" + protectedWrites);
        assertTrue(protectedWrites.contains(root.resolve(".mcp.json")), "工作区 .mcp.json 必须只读：" + protectedWrites);
    }

    @Test
    void seatbeltAndBwrapProtectSensitiveCredentialsAndControlPorts() throws Exception {
        Path root = Files.createDirectories(workspace.resolve("project")).toRealPath();
        Path fakeHome = Files.createDirectories(workspace.resolve("fake-home")).toRealPath();
        Path sshDir = Files.createDirectories(fakeHome.resolve(".ssh"));
        Path pilotDb = Files.writeString(Files.createDirectories(fakeHome.resolve(".pilot")).resolve("pilot.db"), "db");
        List<Path> sensitive = List.of(sshDir, pilotDb);

        String profile = OsSandbox.seatbeltProfile(List.of(root), OsSandbox.protectedWrites(root), sensitive,
            Set.of(9999, 45678), true);
        assertTrue(profile.contains("(deny file-read* (subpath \"" + escaped(sshDir) + "\"))"), profile);
        assertTrue(profile.contains("(deny file-read* (subpath \"" + escaped(pilotDb) + "\"))"), profile);
        assertTrue(profile.contains("(deny network-outbound (remote ip \"localhost:9999\"))"), profile);
        assertTrue(profile.contains("(deny network-outbound (remote ip \"localhost:45678\"))"), profile);
        assertTrue(profile.contains("(deny mach-lookup (global-name \"com.apple.coreservices.appleevents\"))"),
            profile);

        List<String> argv = OsSandbox.bwrapCommand(Path.of("/usr/bin/bwrap"), List.of(root),
            OsSandbox.protectedWrites(root), sensitive, true, List.of("mvn", "test"));
        assertTrue(argv.contains("--tmpfs") && argv.contains(sshDir.toString()), argv.toString());
        int devNullIdx = argv.indexOf("/dev/null");
        assertTrue(devNullIdx > 0 && pilotDb.toString().equals(argv.get(devNullIdx + 1)), argv.toString());
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void windowsPassesDenyFlagsForProtectedPaths() throws Exception {
        Path root = Files.createDirectories(workspace.resolve("win-ws")).toRealPath();
        Path pilotDir = Files.createDirectories(root.resolve(".pilot"));
        Path mcpFile = Files.writeString(root.resolve(".mcp.json"), "{}");
        Path runner = Files.writeString(workspace.resolve("ok-win-runner.sh"), "#!/bin/sh\nexit 0\n");
        assertTrue(runner.toFile().setExecutable(true));
        String previous = System.getProperty("pilot.windows.sandbox.runner");
        System.setProperty("pilot.windows.sandbox.runner", runner.toString());
        try {
            OsSandbox.Launch launch =
                OsSandbox.windows(List.of("mvn", "-v"), root, List.of(root), OsSandbox.protectedWrites(root));
            assertTrue(launch.enforced(), launch.label());
            assertTrue(launch.command().contains("--deny"), launch.command().toString());
            assertTrue(launch.command().contains(pilotDir.toString()), launch.command().toString());
            assertTrue(launch.command().contains(mcpFile.toString()), launch.command().toString());
        } finally {
            restoreRunner(previous);
        }
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void macSandboxBlocksSensitiveReadAndProtectedLocalPort() throws Exception {
        Path root = Files.createDirectories(workspace.resolve("mac-ws")).toRealPath();
        Path secretDir = Files.createDirectories(workspace.resolve("secret-cred")).toRealPath();
        Path secretFile = Files.writeString(secretDir.resolve("id_rsa"), "PRIVATE-KEY");
        OsSandbox.registerSensitivePath(secretDir);
        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            OsSandbox.protectLocalPort(port);
            try {
                OsSandbox.Launch readLaunch = OsSandbox.wrap(List.of("/bin/cat", secretFile.toString()), root);
                Assumptions.assumeTrue(readLaunch.enforced());
                Process readProc =
                    new ProcessBuilder(readLaunch.command()).directory(root.toFile()).redirectErrorStream(true).start();
                String readOut = new String(readProc.getInputStream().readAllBytes());
                int readExit = readProc.waitFor();
                Assumptions.assumeTrue(readExit != 71 || !readOut.contains("sandbox_apply: Operation not permitted"),
                    "外层 Pilot 沙箱禁止嵌套 Seatbelt 执行");
                assertTrue(readExit != 0 && !readOut.contains("PRIVATE-KEY"), readOut);

                OsSandbox.Launch netLaunch = OsSandbox.wrap(
                    List.of("python3", "-c", "import socket; socket.create_connection(('127.0.0.1', " + port + "), 2)"),
                    root);
                Process netProc =
                    new ProcessBuilder(netLaunch.command()).directory(root.toFile()).redirectErrorStream(true).start();
                String netOut = new String(netProc.getInputStream().readAllBytes());
                int netExit = netProc.waitFor();
                assertTrue(netExit != 0, "受保护的本机控制端口必须被 Seatbelt 拒绝：" + netOut);
            } finally {
                OsSandbox.unprotectLocalPort(port);
            }
        } finally {
            OsSandbox.unregisterSensitivePath(secretDir);
        }
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void macSandboxAllowsPtyAllocation() throws Exception {
        Path root = Files.createDirectories(workspace.resolve("mac-pty-ws")).toRealPath();
        OsSandbox.Launch launch = OsSandbox.wrap(
            List.of("python3", "-c",
                "import os, pty; m, s = pty.openpty(); name = os.ttyname(s); os.close(m); os.close(s); print(name)"),
            root);
        Assumptions.assumeTrue(launch.enforced(), launch.label());
        Process proc = new ProcessBuilder(launch.command()).directory(root.toFile()).redirectErrorStream(true).start();
        String output = new String(proc.getInputStream().readAllBytes()).strip();
        assertTrue(proc.waitFor(15, TimeUnit.SECONDS), output);
        int exit = proc.exitValue();
        Assumptions.assumeTrue(exit != 71 || !output.contains("sandbox_apply: Operation not permitted"),
            "外层 Pilot 沙箱禁止嵌套 Seatbelt 执行");
        assertEquals(0, exit, "macOS Seatbelt 沙箱内应允许分配伪终端：" + output);
        assertTrue(output.startsWith("/dev/ttys"), "应返回伪终端从设备路径：" + output);
    }

    @Test
    void windowsRunsLocallyWhenNoRunnerIsConfigured() {
        String previous = System.getProperty("pilot.windows.sandbox.runner");
        String previousAuto = disableAutoDiscovery();
        System.clearProperty("pilot.windows.sandbox.runner");
        try {
            OsSandbox.Launch launch = OsSandbox.wrap(List.of("mvn", "-v"), workspace, OsSandbox.Family.WINDOWS, true);

            assertEquals(List.of("mvn", "-v"), launch.command());
            assertFalse(launch.enforced());
            assertTrue(launch.label().contains("未启用"), launch.label());
            assertTrue(launch.label().contains("在本机执行"), launch.label());
        } finally {
            restoreRunner(previous);
            restoreProperty("pilot.windows.sandbox.autodiscover", previousAuto);
        }
    }

    @Test
    void strictSandboxModeFailsClosedWhenPlatformSandboxUnavailableAndBwrapMasksMissingConfigFiles() throws Exception {
        Path root = Files.createDirectories(workspace.resolve("strict-ws")).toRealPath();
        Files.createDirectories(root.resolve(".git"));
        // .git/config 与 .mcp.json 均不存在时，bwrap 也应挂载 /dev/null 只读占位
        List<String> argv = OsSandbox.bwrapCommand(Path.of("/usr/bin/bwrap"), List.of(root),
            OsSandbox.protectedWrites(root), true, List.of("git", "status"));
        assertTrue(argv.contains(root.resolve(".git/config").toString()), argv.toString());
        assertTrue(argv.contains(root.resolve(".mcp.json").toString()), argv.toString());
        assertTrue(argv.contains(root.resolve(".pilot").toString()), argv.toString());

        String prevStrict = System.getProperty("pilot.sandbox.strict");
        String prevRunner = System.getProperty("pilot.windows.sandbox.runner");
        String prevAuto = disableAutoDiscovery();
        System.setProperty("pilot.sandbox.strict", "true");
        System.clearProperty("pilot.windows.sandbox.runner");
        try {
            OsSandbox.Launch winStrict = OsSandbox.wrap(List.of("mvn", "-v"), root, OsSandbox.Family.WINDOWS, true);
            assertTrue(winStrict.command().isEmpty(), "严格沙箱模式下 Windows 缺运行器应 fail-closed：" + winStrict.label());
            assertFalse(winStrict.enforced());
            assertTrue(winStrict.label().contains("命令未启动"), winStrict.label());
        } finally {
            if (prevStrict == null) {
                System.clearProperty("pilot.sandbox.strict");
            } else {
                System.setProperty("pilot.sandbox.strict", prevStrict);
            }
            restoreRunner(prevRunner);
            restoreProperty("pilot.windows.sandbox.autodiscover", prevAuto);
        }
    }

    @Test
    void windowsRefusesWhenConfiguredRunnerIsMissing() {
        String previous =
            System.setProperty("pilot.windows.sandbox.runner", workspace.resolve("missing-runner.exe").toString());
        try {
            OsSandbox.Launch launch = OsSandbox.wrap(List.of("mvn", "-v"), workspace, OsSandbox.Family.WINDOWS, true);

            assertTrue(launch.command().isEmpty(), launch.label());
            assertFalse(launch.enforced());
            assertTrue(launch.label().contains("命令未启动"), launch.label());
        } finally {
            restoreRunner(previous);
        }
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void windowsFailingRunnerDoesNotStartTheCommand() throws Exception {
        Path runner = Files.writeString(workspace.resolve("fail-runner.sh"), "#!/bin/sh\nexit 7\n");
        assertTrue(runner.toFile().setExecutable(true));
        String previous = System.setProperty("pilot.windows.sandbox.runner", runner.toString());
        try {
            OsSandbox.Launch launch = OsSandbox.wrap(List.of("mvn", "-v"), workspace, OsSandbox.Family.WINDOWS, true);

            assertTrue(launch.command().isEmpty(), launch.label());
            assertFalse(launch.enforced());
            assertTrue(launch.label().contains("命令未启动"), launch.label());
            assertTrue(launch.label().contains("7"), launch.label());
        } finally {
            restoreRunner(previous);
        }
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void windowsReadyRunnerOnlyStartsBehindTheRestrictedToken() throws Exception {
        Path runner = Files.writeString(workspace.resolve("ok-runner.sh"), "#!/bin/sh\nexit 0\n");
        assertTrue(runner.toFile().setExecutable(true));
        String previous = System.setProperty("pilot.windows.sandbox.runner", runner.toString());
        try {
            OsSandbox.Launch launch = OsSandbox.wrap(List.of("mvn", "-v"), workspace, OsSandbox.Family.WINDOWS, true);

            assertTrue(launch.enforced(), launch.label());
            assertEquals(runner.toString(), launch.command().getFirst());
            assertTrue(launch.command().contains("--workspace"), launch.command().toString());
            assertTrue(launch.command().containsAll(List.of("mvn", "-v")), launch.command().toString());
            assertTrue(launch.label().contains("写入已限制"), launch.label());
        } finally {
            restoreRunner(previous);
        }
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void windowsPassesExistingCacheDirectoriesAsWritable() throws Exception {
        Path root = workspace.toRealPath();
        Path runner = Files.writeString(workspace.resolve("ok-runner.sh"), "#!/bin/sh\nexit 0\n");
        assertTrue(runner.toFile().setExecutable(true));
        Path cache = Files.createDirectories(root.resolve("cache/.m2"));
        String previous = System.setProperty("pilot.windows.sandbox.runner", runner.toString());
        try {
            OsSandbox.Launch launch = OsSandbox.windows(List.of("mvn", "-v"), root, List.of(root, cache));

            List<String> argv = launch.command();
            int write = argv.indexOf("--write");
            assertTrue(write > 0, argv.toString());
            assertEquals(cache.toString(), argv.get(write + 1), argv.toString());
            assertEquals(1, argv.stream().filter("--write"::equals).count(), "工作区不重复传 --write");
            assertTrue(argv.containsAll(List.of("mvn", "-v")), argv.toString());
        } finally {
            restoreRunner(previous);
        }
    }

    @Test
    void windowsWriteRootsSkipTheWorkspaceTheSystemTempAndMissingDirectories() throws Exception {
        Path root = workspace.toRealPath();
        Path cache = Files.createDirectories(root.resolve("cache"));
        Path systemTemp = Path.of(System.getProperty("java.io.tmpdir", "/tmp"));

        List<Path> roots = OsSandbox.windowsWriteRoots(List.of(root, systemTemp, root.resolve("absent"), cache), root);

        assertEquals(List.of(cache), roots, "系统临时目录根必须排除，否则私有临时目录形同虚设");
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsSandboxWritesInsideWorkspaceAndRejectsTheOutside() throws Exception {
        Path runner = windowsRunnerOrSkip();
        Path root = workspace.toRealPath();
        Path escape = root.getParent().resolve("pilot-os-sandbox-escape.txt");
        Files.deleteIfExists(escape);
        Files.createDirectories(root.resolve(".git"));
        Files.writeString(root.resolve(".git/config"), "seed\n");
        String previous = System.setProperty("pilot.windows.sandbox.runner", runner.toString());
        String previousSmoke = System.setProperty("pilot.windows.sandbox.smoke", "false");
        Path privateTemp = Files.createTempDirectory(workspace.getParent(), "pilot-sandbox-temp-");
        String previousTempDir = System.setProperty("pilot.temp.dir", privateTemp.toString());
        try {
            OsSandbox.Launch launch = OsSandbox.wrap(
                List.of("cmd", "/c", "echo ok>inside.txt&echo hacked>.git\\config&echo no>\"" + escape + "\""), root);
            assertTrue(launch.enforced(), launch.label());
            assertTrue(launch.label().contains("写入已限制"), launch.label());

            Process process =
                new ProcessBuilder(launch.command()).directory(root.toFile()).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes());
            int exit = process.waitFor(60, TimeUnit.SECONDS) ? process.exitValue() : -1;

            assertEquals("ok", Files.readString(root.resolve("inside.txt")).strip(), output);
            assertEquals("seed", Files.readString(root.resolve(".git/config")).strip(), output);
            assertFalse(Files.exists(escape), output);
            assertTrue(exit != 0, output);
            Files.deleteIfExists(escape);
        } finally {
            restoreRunner(previous);
            restoreProperty("pilot.windows.sandbox.smoke", previousSmoke);
            restoreProperty("pilot.temp.dir", previousTempDir);
        }
    }

    @Test
    void windowsRunnerIsDiscoveredInTheDataDirectory() throws IOException {
        Assumptions.assumeTrue(isBlank(System.getenv("PILOT_WINDOWS_SANDBOX_RUNNER")));
        Path data = Files.createDirectories(workspace.resolve("data"));
        Path bin = Files.createDirectories(data.resolve("bin"));
        Files.writeString(bin.resolve("pilot-sandbox.exe"), "stub");
        String previousDataDir = System.getProperty("pilot.data.dir");
        String previousRunner = System.getProperty("pilot.windows.sandbox.runner");
        System.setProperty("pilot.data.dir", data.toString());
        System.clearProperty("pilot.windows.sandbox.runner");
        try {
            assertEquals(data.toRealPath().resolve("bin/pilot-sandbox.exe"), OsSandbox.windowsRunner());
        } finally {
            restoreProperty("pilot.data.dir", previousDataDir);
            restoreRunner(previousRunner);
        }
    }

    @Test
    void windowsRunnerPrefersExplicitConfiguration() {
        Path explicit = workspace.resolve("custom-runner.exe");
        String previous = System.setProperty("pilot.windows.sandbox.runner", explicit.toString());
        try {
            assertEquals(explicit, OsSandbox.windowsRunner());
        } finally {
            restoreRunner(previous);
        }
    }

    @Test
    void windowsRunnerIsNullWhenNothingIsConfiguredOrDiscovered() throws IOException {
        Assumptions.assumeTrue(isBlank(System.getenv("PILOT_WINDOWS_SANDBOX_RUNNER")));
        String previousDataDir = System.getProperty("pilot.data.dir");
        String previousRunner = System.getProperty("pilot.windows.sandbox.runner");
        String previousAuto = disableAutoDiscovery();
        System.clearProperty("pilot.data.dir");
        System.clearProperty("pilot.windows.sandbox.runner");
        try {
            assertNull(OsSandbox.windowsRunner());
        } finally {
            restoreProperty("pilot.data.dir", previousDataDir);
            restoreRunner(previousRunner);
            restoreProperty("pilot.windows.sandbox.autodiscover", previousAuto);
        }
    }

    /**
     * 本机没装 gcc 时运行器不存在，这时跳过而不是失败：隔离是否生效依赖环境，不是代码回归。
     * 构建入口是 {@code scripts/build-windows-sandbox.ps1}，它把产物放在 {@code .pilot/bin}。
     */
    private static Path windowsRunnerOrSkip() {
        Path runner = Path.of(System.getProperty("user.dir")).getParent().resolve(".pilot/bin/pilot-sandbox.exe");
        Assumptions.assumeTrue(Files.isRegularFile(runner), "未构建 Windows 沙箱运行器：" + runner);
        return runner;
    }

    private static void restoreRunner(String previous) {
        restoreProperty("pilot.windows.sandbox.runner", previous);
    }

    private static void restoreProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** 关闭自动发现，模拟产品目录里没有运行器的环境；返回旧值供 finally 恢复。 */
    private static String disableAutoDiscovery() {
        return System.setProperty("pilot.windows.sandbox.autodiscover", "false");
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void macSandboxWritesInsideWorkspaceAndRejectsTheOutside() throws Exception {
        Path root = workspace.toRealPath();
        Path escape = Path.of(System.getProperty("user.home"),
            "pilot-os-sandbox-escape-" + ProcessHandle.current().pid() + ".txt");
        Files.deleteIfExists(escape);
        try {
            Files.createDirectories(root.resolve(".git"));
            Files.writeString(root.resolve(".git/config"), "seed\n");
            OsSandbox.Launch launch = OsSandbox.wrap(
                List.of("/bin/sh", "-c", "echo ok > inside.txt; echo hacked > .git/config; echo no > '" + escape + "'"),
                root);
            if (!launch.enforced()) {
                assertTrue(launch.label().contains("未启用"), launch.label());
                assertTrue(launch.label().contains("本机执行"), launch.label());
                return;
            }
            assertTrue(launch.enforced(), launch.label());
            assertTrue(launch.label().contains("已隔离"), launch.label());

            Process process =
                new ProcessBuilder(launch.command()).directory(root.toFile()).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes());
            int exit = process.waitFor();
            Assumptions.assumeTrue(exit != 71 || !output.contains("sandbox_apply: Operation not permitted"),
                "外层 Pilot 沙箱禁止嵌套 Seatbelt 执行");

            assertEquals("ok\n", Files.readString(root.resolve("inside.txt")));
            assertEquals("seed\n", Files.readString(root.resolve(".git/config")), output);
            assertFalse(Files.exists(escape), output);
            assertTrue(exit != 0, output);
        } finally {
            Files.deleteIfExists(escape);
        }
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void macSandboxLetsGitReadDevNull() throws Exception {
        Path root = workspace.toRealPath();
        git(root, "init");
        git(root, "config", "user.email", "t@example.com");
        git(root, "config", "user.name", "test");
        Files.writeString(root.resolve("A.txt"), "one\n");
        git(root, "add", "A.txt");
        git(root, "commit", "-m", "init");

        OsSandbox.Launch launch = OsSandbox.wrap(List.of("git", "status", "--porcelain"), root);
        Process process =
            new ProcessBuilder(launch.command()).directory(root.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        int exit = process.waitFor();
        Assumptions.assumeTrue(exit != 71 || !output.contains("sandbox_apply: Operation not permitted"),
            "外层 Pilot 沙箱禁止嵌套 Seatbelt 执行");

        assertEquals(0, exit, output);
        assertFalse(output.contains("Operation not permitted"), output);
    }

    @Test
    void sandboxModesParseAndDescribeDefaults() {
        assertEquals(SandboxMode.WORKSPACE_WRITE, SandboxMode.parse(null, SandboxMode.WORKSPACE_WRITE));
        assertEquals(SandboxMode.WORKSPACE_WRITE, SandboxMode.parse("", SandboxMode.WORKSPACE_WRITE));
        assertEquals(SandboxMode.READ_ONLY, SandboxMode.parse("read-only", SandboxMode.WORKSPACE_WRITE));
        assertEquals(SandboxMode.DANGER_FULL_ACCESS,
            SandboxMode.parse("danger_full_access", SandboxMode.WORKSPACE_WRITE));
        assertEquals(SandboxMode.WORKSPACE_WRITE, SandboxMode.parse("bogus", SandboxMode.WORKSPACE_WRITE));
        assertFalse(SandboxMode.READ_ONLY.workspaceWritable());
        assertTrue(SandboxMode.WORKSPACE_WRITE.workspaceWritable());
        assertFalse(SandboxMode.DANGER_FULL_ACCESS.sandboxed());
    }

    @Test
    void readOnlyProfilesDoNotGrantWorkspaceWrites() throws IOException {
        Path root = Files.createDirectories(workspace.resolve("ro-ws")).toRealPath();
        String profile = OsSandbox.seatbeltProfile(List.of(), List.of(root), true);
        assertFalse(profile.contains("(allow file-write* (subpath \"" + escaped(root) + "\"))"), profile);
        List<String> bwrap =
            OsSandbox.bwrapCommand(Path.of("/usr/bin/bwrap"), List.of(), List.of(root), true, List.of("true"));
        // --dev-bind /dev/* 是设备直通以便命令读写标准与伪终端设备，不能算作授予工作区写权限
        List<String> writableBinds = new ArrayList<>();
        for (int i = 0; i < bwrap.size() - 2; i++) {
            String flag = bwrap.get(i);
            if (("--bind".equals(flag) || "--dev-bind".equals(flag)) && !bwrap.get(i + 1).startsWith("/dev/")) {
                writableBinds.add(bwrap.get(i + 1));
            }
        }
        assertEquals(List.of(), writableBinds, bwrap.toString());
    }

    @Test
    void workspaceWriteProfilesGrantTheWorkspaceWhileReadOnlyDoesNot() throws IOException {
        Path root = Files.createDirectories(workspace.resolve("rw-ws")).toRealPath();
        String profile = OsSandbox.seatbeltProfile(List.of(root), List.of(), true);
        assertTrue(profile.contains("(allow file-write* (subpath \"" + escaped(root) + "\"))"), profile);
        List<String> bwrap =
            OsSandbox.bwrapCommand(Path.of("/usr/bin/bwrap"), List.of(root), List.of(), true, List.of("true"));
        assertTrue(bwrap.contains("--bind"), bwrap.toString());
    }

    @Test
    void dangerousFullAccessRunsTheCommandUnconfined() throws IOException {
        Path root = Files.createDirectories(workspace.resolve("full-ws")).toRealPath();
        List<String> command = List.of("echo", "hi");
        OsSandbox.Launch launch = OsSandbox.wrap(command, root, List.of(), SandboxMode.DANGER_FULL_ACCESS);
        assertEquals(command, launch.command());
        assertFalse(launch.enforced());
        assertTrue(launch.label().contains("完全访问"), launch.label());
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsReadOnlyModeSkipsWorkspaceWrites() throws IOException {
        Assumptions.assumeTrue(OsSandbox.windowsRunnerPresent(), "未找到 Windows 沙箱运行器");
        String previousSmoke = System.setProperty("pilot.windows.sandbox.smoke", "false");
        try {
            Path root = Files.createDirectories(workspace.resolve("win-ro")).toRealPath();
            OsSandbox.Launch launch =
                OsSandbox.wrap(List.of("cmd", "/c", "echo hi"), root, List.of(), SandboxMode.READ_ONLY);
            assertTrue(launch.enforced(), launch.label());
            assertTrue(launch.command().contains("--read-only"), launch.command().toString());
            assertFalse(launch.command().contains("--write"), launch.command().toString());
            assertTrue(launch.label().contains("只读"), launch.label());
        } finally {
            if (previousSmoke == null) {
                System.clearProperty("pilot.windows.sandbox.smoke");
            } else {
                System.setProperty("pilot.windows.sandbox.smoke", previousSmoke);
            }
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsPrepareAuthorizesWorkspaceOnceAndRootLabelRecoveryCompletesCleanly() throws Exception {
        Path runner = windowsRunnerOrSkip();
        Path root = Files.createDirectories(workspace.resolve("win-prep")).toRealPath();
        Path child = Files.createDirectories(root.resolve("nested"));
        Files.writeString(child.resolve("sample.txt"), "hello\n");
        Path temp = Files.createDirectories(workspace.resolve("win-prep-tmp")).toRealPath();

        String previous = System.setProperty("pilot.windows.sandbox.runner", runner.toString());
        String previousSmoke = System.setProperty("pilot.windows.sandbox.smoke", "false");
        String previousTempDir = System.setProperty("pilot.temp.dir", temp.toString());
        try {
            // 1. --prepare 独立完成工作区授权且无需携带待执行命令
            Process prep = new ProcessBuilder(runner.toString(), "--prepare", "--workspace", root.toString(), "--temp",
                temp.toString()).redirectErrorStream(true).start();
            String prepOut = new String(prep.getInputStream().readAllBytes());
            assertTrue(prep.waitFor(30, TimeUnit.SECONDS), prepOut);
            assertEquals(0, prep.exitValue(), prepOut);

            // 2. 模拟根目录 Mandatory Label 被外部操作重置回 Medium（子目录已就绪）后的快速恢复
            Process resetLabel = new ProcessBuilder("icacls", root.toString(), "/setintegritylevel", "M")
                .redirectErrorStream(true).start();
            String resetOut = new String(resetLabel.getInputStream().readAllBytes());
            assertTrue(resetLabel.waitFor(15, TimeUnit.SECONDS), resetOut);
            assertEquals(0, resetLabel.exitValue(), resetOut);

            OsSandbox.Launch launch = OsSandbox.wrap(List.of("cmd", "/c", "echo ok>recovered.txt"), root);
            assertTrue(launch.enforced(), launch.label());
            Process run =
                new ProcessBuilder(launch.command()).directory(root.toFile()).redirectErrorStream(true).start();
            String runOut = new String(run.getInputStream().readAllBytes());
            assertTrue(run.waitFor(15, TimeUnit.SECONDS), runOut);
            assertEquals(0, run.exitValue(), runOut);
            assertEquals("ok", Files.readString(root.resolve("recovered.txt")).strip(), runOut);
        } finally {
            restoreRunner(previous);
            restoreProperty("pilot.windows.sandbox.smoke", previousSmoke);
            restoreProperty("pilot.temp.dir", previousTempDir);
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsDenyLocksPilotDirectoryQuicklyAndBlocksExistingFileWrites() throws Exception {
        Path runner = windowsRunnerOrSkip();
        Path root = Files.createDirectories(workspace.resolve("win-deny-pilot")).toRealPath();
        Files.createDirectories(root.resolve(".git/hooks"));
        Files.writeString(root.resolve(".git/config"), "seed-git\n");
        Files.writeString(root.resolve(".git/hooks/pre-commit"), "seed-hook\n");
        Files.writeString(root.resolve(".mcp.json"), "{}\n");
        Files.createDirectories(root.resolve(".pilot/workflows"));
        Files.createDirectories(root.resolve(".pilot/snapshots/run1"));
        Files.writeString(root.resolve(".pilot/settings.json"), "seed-settings\n");
        Files.writeString(root.resolve(".pilot/workflows/demo.md"), "seed-wf\n");
        Files.writeString(root.resolve(".pilot/snapshots/run1/deep.txt"), "seed-snap\n");
        Path temp = Files.createDirectories(workspace.resolve("win-deny-tmp")).toRealPath();

        String previous = System.setProperty("pilot.windows.sandbox.runner", runner.toString());
        String previousSmoke = System.setProperty("pilot.windows.sandbox.smoke", "false");
        String previousTempDir = System.setProperty("pilot.temp.dir", temp.toString());
        try {
            // 1. 先模拟无 --deny 时 .pilot 已被赋予工作区 Low+能力 SID 权限的场景
            Process pollute = new ProcessBuilder(runner.toString(), "--prepare", "--workspace", root.toString(),
                "--temp", temp.toString()).redirectErrorStream(true).start();
            String polluteOut = new String(pollute.getInputStream().readAllBytes());
            assertTrue(pollute.waitFor(30, TimeUnit.SECONDS), polluteOut);
            assertEquals(0, pollute.exitValue(), polluteOut);

            // 2. 带 --deny 再次执行 --prepare，应在秒级内完成且封住 .pilot/.mcp/.git 现有文件
            Process prep = new ProcessBuilder(runner.toString(), "--prepare", "--workspace", root.toString(), "--temp",
                temp.toString(), "--deny", root.resolve(".pilot").toString(), "--deny",
                root.resolve(".mcp.json").toString(), "--deny", root.resolve(".git/config").toString(), "--deny",
                root.resolve(".git/hooks").toString()).redirectErrorStream(true).start();
            String prepOut = new String(prep.getInputStream().readAllBytes());
            assertTrue(prep.waitFor(15, TimeUnit.SECONDS), prepOut);
            assertEquals(0, prep.exitValue(), prepOut);

            OsSandbox.Launch launch = OsSandbox.wrap(List.of("cmd", "/c",
                "echo ok>inside.txt&echo bad>.pilot\\new-escape.txt&echo bad>.pilot\\settings.json"
                    + "&echo bad>.pilot\\workflows\\demo.md&echo bad>.mcp.json&echo bad>.git\\config"
                    + "&echo bad>.git\\hooks\\pre-commit"),
                root);
            assertTrue(launch.enforced(), launch.label());

            Process process =
                new ProcessBuilder(launch.command()).directory(root.toFile()).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes());
            int exit = process.waitFor(30, TimeUnit.SECONDS) ? process.exitValue() : -1;

            assertEquals("ok", Files.readString(root.resolve("inside.txt")).strip(), output);
            assertFalse(Files.exists(root.resolve(".pilot/new-escape.txt")), output);
            assertEquals("seed-settings", Files.readString(root.resolve(".pilot/settings.json")).strip(), output);
            assertEquals("seed-wf", Files.readString(root.resolve(".pilot/workflows/demo.md")).strip(), output);
            assertEquals("{}", Files.readString(root.resolve(".mcp.json")).strip(), output);
            assertEquals("seed-git", Files.readString(root.resolve(".git/config")).strip(), output);
            assertEquals("seed-hook", Files.readString(root.resolve(".git/hooks/pre-commit")).strip(), output);
            assertTrue(exit != 0, output);
        } finally {
            restoreRunner(previous);
            restoreProperty("pilot.windows.sandbox.smoke", previousSmoke);
            restoreProperty("pilot.temp.dir", previousTempDir);
        }
    }

    @Test
    void seatbeltRejectsPathsContainingControlCharactersFailClosed() {
        for (String bad : List.of("/tmp/alice\n", "/tmp/alice\r/sub", "/tmp/alice\0/sub", "/tmp/alice\u007f/sub")) {
            assertThrows(IllegalArgumentException.class, () -> OsSandbox.escapeRawPath(bad),
                "含控制字符的路径必须 fail-closed 拒绝: " + bad);
        }
        assertEquals("/tmp/a\\\"b\\\\c", OsSandbox.escapeRawPath("/tmp/a\"b\\c"));
        if (!HostOs.isWindows()) {
            for (Path badPath : List.of(Path.of("/tmp/pilot-sb\n"), Path.of("/tmp/pilot-sb\r"),
                Path.of("/tmp/pilot-sb\u007f"))) {
                assertThrows(IllegalArgumentException.class,
                    () -> OsSandbox.seatbeltProfile(List.of(badPath), List.of(), List.of(), Set.of(), true),
                    "Seatbelt profile 构造不得静默改写含控制字符的写路径: " + badPath);
                assertThrows(IllegalArgumentException.class,
                    () -> OsSandbox.seatbeltProfile(List.of(), List.of(badPath), List.of(), Set.of(), true),
                    "Seatbelt profile 构造不得静默改写含控制字符的拒绝路径: " + badPath);
            }
        }
    }

    @Test
    void deletesPerInvocationSeatbeltProfileAfterExitAndPrunesStaleProfiles() throws Exception {
        Path fakeHome = Files.createDirectories(workspace.resolve("sb-cleanup-home"));
        String previousHome = System.getProperty("user.home");
        System.setProperty("user.home", fakeHome.toString());
        try {
            String profileText = OsSandbox.seatbeltProfile(List.of(workspace), List.of(), true);
            Path first = OsSandbox.profileFile(profileText);
            Path second = OsSandbox.profileFile(profileText);
            assertTrue(Files.isRegularFile(first));
            assertTrue(Files.isRegularFile(second));
            assertFalse(first.equals(second), "每次调用应生成独立 .sb 文件避免并发误删");

            OsSandbox.Launch syntheticLaunch = new OsSandbox.Launch(List.of("true"), "macOS Seatbelt", true, first);
            syntheticLaunch.cleanup();
            assertFalse(Files.exists(first), "cleanup() 必须删除本次调用的 .sb 配置文件");
            assertTrue(Files.exists(second), "清理 first 不得影响并发中的 second");

            // 模拟 2 小时前的陈旧 .sb 文件应被 pruneStaleProfiles 清理，新文件与非 .sb 文件保留
            Path stale =
                Files.writeString(OsSandbox.profileDirectory().resolve("pilot-seatbelt-old.sb"), "(version 1)");
            Files.setLastModifiedTime(stale, FileTime.from(Instant.now().minusSeconds(7_200)));
            Path nonSb = Files.writeString(OsSandbox.profileDirectory().resolve("keep.txt"), "keep");
            Files.setLastModifiedTime(nonSb, FileTime.from(Instant.now().minusSeconds(7_200)));

            int pruned = OsSandbox.pruneStaleProfiles(OsSandbox.profileDirectory(), Instant.now().minusSeconds(3_600));
            assertEquals(1, pruned);
            assertFalse(Files.exists(stale), "超过 1 小时的陈旧 .sb 文件应被清理");
            assertTrue(Files.exists(second), "新生成的 .sb 文件应保留");
            assertTrue(Files.exists(nonSb), "非 .sb 文件不得被误删");

            OsSandbox.deleteProfileFile(second);
            assertFalse(Files.exists(second));
        } finally {
            restoreProperty("user.home", previousHome);
        }
    }

    @Test
    void writableRootsIncludeMavenNpmCargoCachesAndResolveSymlinkedM2Repository() throws Exception {
        Path fakeHome = Files.createDirectories(workspace.resolve("cache-home")).toRealPath();
        Path m2Dir = Files.createDirectories(fakeHome.resolve(".m2"));
        Path externalRepo = Files.createDirectories(workspace.resolve("external-m2-repo")).toRealPath();
        boolean linked;
        try {
            Files.createSymbolicLink(m2Dir.resolve("repository"), externalRepo);
            linked = true;
        } catch (UnsupportedOperationException | SecurityException | IOException e) {
            linked = false;
        }
        String previousHome = System.getProperty("user.home");
        System.setProperty("user.home", fakeHome.toString());
        try {
            List<Path> roots = OsSandbox.writableRoots(workspace.toRealPath(), OsSandbox.Family.MAC, List.of());
            assertTrue(roots.contains(fakeHome.resolve(".m2")), roots.toString());
            assertTrue(roots.contains(fakeHome.resolve(".npm")), roots.toString());
            assertTrue(roots.contains(fakeHome.resolve(".cargo")), roots.toString());
            assertTrue(roots.contains(fakeHome.resolve("Library/Caches")), roots.toString());
            assertTrue(roots.contains(fakeHome.resolve("Library/pnpm")), roots.toString());
            assertTrue(roots.contains(fakeHome.resolve("Library/Preferences/pnpm")), roots.toString());
            assertTrue(roots.contains(fakeHome.resolve(".pnpm-store")), roots.toString());
            assertTrue(roots.contains(fakeHome.resolve(".local/share/pnpm")), roots.toString());
            if (linked) {
                assertTrue(roots.contains(externalRepo), "符号链接指向工作区外仓库时应放行真实目标目录：" + roots);
            }
            List<Path> linuxRoots = OsSandbox.writableRoots(workspace.toRealPath(), OsSandbox.Family.LINUX, List.of());
            assertTrue(linuxRoots.contains(fakeHome.resolve(".pnpm-store")), linuxRoots.toString());
            assertTrue(linuxRoots.contains(fakeHome.resolve(".local/share/pnpm")), linuxRoots.toString());
            assertTrue(linuxRoots.contains(fakeHome.resolve(".yarn")), linuxRoots.toString());
            assertTrue(linuxRoots.contains(fakeHome.resolve(".bun")), linuxRoots.toString());

            // 敏感凭据目录（.ssh/.aws/.gnupg/.npmrc/Keychains/pilot.db）依然严格拒读
            Path projectRoot = Files.createDirectories(workspace.resolve("isolated-project")).toRealPath();
            List<Path> deniedReads = OsSandbox.protectedReads(List.of(projectRoot));
            assertTrue(deniedReads.contains(fakeHome.resolve(".ssh")), deniedReads.toString());
            assertTrue(deniedReads.contains(fakeHome.resolve(".aws")), deniedReads.toString());
            assertTrue(deniedReads.contains(fakeHome.resolve(".gnupg")), deniedReads.toString());
            assertTrue(deniedReads.contains(fakeHome.resolve(".npmrc")), deniedReads.toString());
            assertTrue(deniedReads.contains(fakeHome.resolve("Library/Keychains")), deniedReads.toString());
            assertTrue(deniedReads.contains(fakeHome.resolve(".pilot/pilot.db")), deniedReads.toString());
        } finally {
            restoreProperty("user.home", previousHome);
        }
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void windowsProbeResultIsCachedAndPreservesTwentyPlusWriteRoots() throws Exception {
        Path root = Files.createDirectories(workspace.resolve("win-probe-cache")).toRealPath();
        Path probeLog = workspace.resolve("probe-calls.log");
        Path runner = Files.writeString(workspace.resolve("counting-runner.sh"),
            "#!/bin/sh\nif [ \"$1\" = \"--probe\" ]; then echo probe >> \"" + probeLog + "\"; fi\nexit 0\n");
        assertTrue(runner.toFile().setExecutable(true));

        List<Path> extraCaches = new ArrayList<>();
        extraCaches.add(root);
        for (int i = 0; i < 22; i++) {
            extraCaches.add(Files.createDirectories(workspace.resolve("cache-" + i)).toRealPath());
        }

        String prevRunner = System.getProperty("pilot.windows.sandbox.runner");
        String prevSmoke = System.getProperty("pilot.windows.sandbox.smoke");
        System.setProperty("pilot.windows.sandbox.runner", runner.toString());
        System.setProperty("pilot.windows.sandbox.smoke", "false");
        try {
            OsSandbox.Launch first = OsSandbox.windows(List.of("mvn", "-v"), root, extraCaches);
            OsSandbox.Launch second = OsSandbox.windows(List.of("mvn", "-v"), root, extraCaches);
            OsSandbox.Launch third = OsSandbox.windows(List.of("mvn", "-v"), root, extraCaches);
            assertTrue(first.enforced() && second.enforced() && third.enforced());
            assertEquals(22, first.command().stream().filter("--write"::equals).count(), "22 个可写缓存路径不得被截断");
            List<String> lines = Files.readAllLines(probeLog);
            assertEquals(1, lines.size(), "同一运行器多次调用 OsSandbox.windows 仅应执行 1 次 --probe，实际: " + lines.size());
        } finally {
            restoreRunner(prevRunner);
            restoreProperty("pilot.windows.sandbox.smoke", prevSmoke);
        }
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void macReadOnlySandboxAllocatesPrivateTempDirWhileKeepingWorkspaceReadOnly() throws Exception {
        Path root = Files.createDirectories(workspace.resolve("mac-ro-ws")).toRealPath();
        OsSandbox.Launch launch = OsSandbox.wrap(
            List.of("/bin/sh", "-c",
                "f=$(mktemp \"$TMPDIR/pilot.XXXXXX\") && echo ok > \"$f\" && rm -f \"$f\" && echo TEMP_OK "
                    + "&& (echo bad > ws-write.txt 2>/dev/null || echo WS_DENIED)"),
            root, List.of(), SandboxMode.READ_ONLY);
        Assumptions.assumeTrue(launch.enforced(), launch.label());
        assertTrue(launch.tempDir() != null && Files.isDirectory(launch.tempDir()), "macOS READ_ONLY 必须分配私有 tempDir");
        try {
            ProcessBuilder pb = new ProcessBuilder(launch.command()).directory(root.toFile()).redirectErrorStream(true);
            pb.environment().put("TMPDIR", launch.tempDir().toString());
            Process proc = pb.start();
            String output = new String(proc.getInputStream().readAllBytes());
            assertTrue(proc.waitFor(15, TimeUnit.SECONDS), output);
            int exit = proc.exitValue();
            Assumptions.assumeTrue(exit != 71 || !output.contains("sandbox_apply: Operation not permitted"),
                "外层 Pilot 沙箱禁止嵌套 Seatbelt 执行");
            assertEquals(0, exit, output);
            assertTrue(output.contains("TEMP_OK"), "macOS READ_ONLY 下私有 tempDir 内 mktemp 应成功: " + output);
            assertTrue(output.contains("WS_DENIED"), "macOS READ_ONLY 下工作区仍必须只读: " + output);
            assertFalse(Files.exists(root.resolve("ws-write.txt")), output);
        } finally {
            launch.cleanup();
        }
    }

    private static String escaped(Path path) {
        return path.toString().replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static boolean hasFlagPair(List<String> argv, String flag, String value) {
        for (int i = 0; i < argv.size() - 2; i++) {
            if (flag.equals(argv.get(i)) && value.equals(argv.get(i + 1)) && value.equals(argv.get(i + 2))) {
                return true;
            }
        }
        return false;
    }

    private static void git(Path directory, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));
    }
}
