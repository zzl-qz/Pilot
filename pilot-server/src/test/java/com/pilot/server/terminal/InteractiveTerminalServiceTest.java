package com.pilot.server.terminal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.util.HostOs;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.terminal.InteractiveTerminalService.OutputChunk;
import com.pilot.server.terminal.InteractiveTerminalService.TerminalInfo;

class InteractiveTerminalServiceTest {
    private InteractiveTerminalService service;

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdown();
        }
    }

    @Test
    void executesRealInteractiveShellCommand(@TempDir Path workspace) throws Exception {
        service = new InteractiveTerminalService();
        TerminalInfo term = service.create("sess-real", workspace, 100, 30, null);
        assertTrue(term.alive());
        assertEquals("sess-real", term.sessionId());
        assertEquals(workspace.toAbsolutePath().normalize().toString(), term.workspace());
        assertEquals(1, service.list("sess-real").size());

        String newline = HostOs.isWindows() ? "\r\n" : "\n";
        service.writeInput(term.id(), "echo PILOT_PTY_OK" + newline);
        boolean found = await(Duration.ofSeconds(10), () -> collectOutput(term.id()).contains("PILOT_PTY_OK"));
        assertTrue(found, "实际交互终端输出应包含 PILOT_PTY_OK，实际输出：" + collectOutput(term.id()));
    }

    @Test
    void updatesDynamicTitleFromOsc0AndOsc2(@TempDir Path workspace) throws Exception {
        StringBuilder carry = new StringBuilder();
        assertEquals(List.of("TitleZero"),
            InteractiveTerminalService.extractOscTitles("\u001b]0;TitleZero\u0007", carry));
        assertEquals(List.of("TitleTwo"),
            InteractiveTerminalService.extractOscTitles("\u001b]2;TitleTwo\u0007", carry));
        assertEquals(List.of("TitleST"),
            InteractiveTerminalService.extractOscTitles("\u001b]2;TitleST\u001b\\", carry));
        assertEquals(List.of(), InteractiveTerminalService.extractOscTitles("\u001b]7;file:///tmp\u0007", carry));
        assertEquals(List.of(), InteractiveTerminalService.extractOscTitles("prefix \u001b]0;Split", carry));
        assertEquals(List.of("SplitTitle"), InteractiveTerminalService.extractOscTitles("Title\u0007 suffix", carry));

        service = new InteractiveTerminalService();
        TerminalInfo term = service.create("sess-osc", workspace, 100, 30, "initial");
        assertEquals("initial", term.title());

        String command = HostOs.isWindows()
            ? "[Console]::Write(\"$([char]27)]0;MyCustomTool$([char]7)\"); Start-Sleep -Seconds 2\r\n"
            : "printf '\\033]0;MyCustomTool\\007'; sleep 2\n";
        service.writeInput(term.id(), command);

        boolean updated = await(Duration.ofSeconds(10),
            () -> "MyCustomTool".equals(service.get(term.id()).map(TerminalInfo::title).orElse("")));
        assertTrue(updated, "终端标题应通过 OSC 0 动态更新为 MyCustomTool，当前标题："
            + service.get(term.id()).map(TerminalInfo::title).orElse("<missing>"));
    }

    @Test
    void resizesExitsAndClosesLifecycle(@TempDir Path workspace) throws Exception {
        service = new InteractiveTerminalService();
        TerminalInfo term = service.create("sess-life", workspace, 80, 24, null);
        assertEquals(80, term.cols());
        assertEquals(24, term.rows());

        TerminalInfo resized = service.resize(term.id(), 140, 42);
        assertEquals(140, resized.cols());
        assertEquals(42, resized.rows());
        assertNotNull(service.stream(term.id(), 0));
        String newline = HostOs.isWindows() ? "\r\n" : "\n";
        if (TerminalPtyLauncher.MODE_PTY.equals(term.ptyMode())) {
            String sizeQuery = sizeQueryCommand(term.shell());
            if (sizeQuery != null) {
                service.writeInput(term.id(), sizeQuery);
                boolean kernelResized =
                    await(Duration.ofSeconds(10), () -> collectOutput(term.id()).contains("42 140"));
                assertTrue(kernelResized, "PTY 内核尺寸应同步为 42 140，实际输出：" + collectOutput(term.id()));
            }
        }

        TerminalInfo clamped = service.resize(term.id(), 5, 999);
        assertEquals(InteractiveTerminalService.MIN_COLS, clamped.cols());
        assertEquals(InteractiveTerminalService.MAX_ROWS, clamped.rows());

        service.writeInput(term.id(), "exit" + newline);
        boolean exited =
            await(Duration.ofSeconds(10), () -> !service.get(term.id()).map(TerminalInfo::alive).orElse(true));
        assertTrue(exited, "发送 exit 后终端进程应自然退出");
        TerminalInfo dead = service.get(term.id()).orElseThrow();
        assertFalse(dead.alive());
        assertNotNull(dead.exitCode());
        assertThrows(IllegalStateException.class, () -> service.writeInput(term.id(), "echo nope\n"));

        assertTrue(service.close(term.id()));
        assertFalse(service.close(term.id()));
        assertTrue(service.list("sess-life").isEmpty());
    }

    @Test
    void enforcesPerSessionAndGlobalLimits(@TempDir Path workspace) throws Exception {
        TerminalPtyLauncher stubLauncher = new TerminalPtyLauncher() {
            @Override
            public LaunchResult launch(Path ws, int cols, int rows) throws IOException {
                Path fakeResize = Files.createTempFile(workspace, "resize-", ".txt");
                return new LaunchResult(new StubProcess(), "/bin/sh", MODE_PTY, fakeResize, null);
            }
        };
        service = new InteractiveTerminalService(stubLauncher);

        for (int i = 0; i < InteractiveTerminalService.MAX_PER_SESSION; i++) {
            service.create("sess-a", workspace, 80, 24, "tab-" + i);
        }
        assertThrows(IllegalStateException.class, () -> service.create("sess-a", workspace, 80, 24, "overflow"));

        for (int i = 0; i < InteractiveTerminalService.MAX_PER_SESSION; i++) {
            service.create("sess-b", workspace, 80, 24, "b-" + i);
        }
        int remaining = InteractiveTerminalService.MAX_GLOBAL - 2 * InteractiveTerminalService.MAX_PER_SESSION;
        for (int i = 0; i < remaining; i++) {
            service.create("sess-c", workspace, 80, 24, "c-" + i);
        }
        assertThrows(IllegalStateException.class, () -> service.create("sess-d", workspace, 80, 24, "global-overflow"));

        String firstId = service.list("sess-a").get(0).id();
        assertTrue(service.close(firstId));
        TerminalInfo replacement = service.create("sess-d", workspace, 80, 24, "reclaimed");
        assertNotNull(replacement.id());
    }

    @Test
    void resolvesCrossPlatformSpecsAndSanitizesSecrets(@TempDir Path workspace) {
        TerminalPtyLauncher launcher = new TerminalPtyLauncher();
        Path dummyResize = workspace.resolve("resize.txt");

        var pwsh = launcher.resolveCommandSpec(true, "C:\\Program Files\\PowerShell\\7\\pwsh.exe", "", 100, 30, null);
        assertEquals(TerminalPtyLauncher.MODE_WINDOWS_PIPE, pwsh.getPtyMode());
        assertTrue(pwsh.getCommand().contains("-NoLogo"));
        assertNotNull(pwsh.getInitInput());

        var cmd = launcher.resolveCommandSpec(true, "cmd.exe", "", 100, 30, null);
        assertEquals(TerminalPtyLauncher.MODE_WINDOWS_PIPE, cmd.getPtyMode());
        assertTrue(cmd.getCommand().stream().anyMatch(arg -> arg.contains("65001")));

        var pty = launcher.resolveCommandSpec(false, "/bin/zsh", "/usr/bin/python3", 100, 30, dummyResize);
        assertEquals(TerminalPtyLauncher.MODE_PTY, pty.getPtyMode());

        var pipe = launcher.resolveCommandSpec(false, "/bin/sh", "", 100, 30, null);
        assertEquals(TerminalPtyLauncher.MODE_PIPE, pipe.getPtyMode());

        // 原生 pty4j 跨平台命令构造（Windows ConPTY PowerShell/cmd 与 POSIX interactive shell）
        assertEquals(List.of("C:\\Program Files\\PowerShell\\7\\pwsh.exe", "-NoLogo"),
            List.of(TerminalPtyLauncher.nativePtyCommand(true, "C:\\Program Files\\PowerShell\\7\\pwsh.exe")));
        assertEquals(List.of("cmd.exe"), List.of(TerminalPtyLauncher.nativePtyCommand(true, "cmd.exe")));
        assertEquals(List.of("/bin/zsh", "-i"), List.of(TerminalPtyLauncher.nativePtyCommand(false, "/bin/zsh")));

        // 降级路径 resize(LaunchResult) 安全写入控制文件且支持 null 保护
        launcher.resize((TerminalPtyLauncher.LaunchResult)null, 120, 40);
        launcher.resize(new TerminalPtyLauncher.LaunchResult(new StubProcess(), "/bin/sh", TerminalPtyLauncher.MODE_PTY,
            dummyResize, null), 132, 36);
        assertTrue(Files.exists(dummyResize));

        Map<String, String> env = launcher.sanitizeEnvironment(Map.of("PATH", "/usr/bin", "HOME", "/tmp/home",
            "OPENAI_API_KEY", "sk-secret", "PILOT_AUTH_TOKEN", "tok-123", "DB_PASSWORD", "pwd"), 120, 40);
        assertEquals("xterm-256color", env.get("TERM"));
        assertEquals("truecolor", env.get("COLORTERM"));
        assertEquals("120", env.get("COLUMNS"));
        assertEquals("40", env.get("LINES"));
        assertEquals("/usr/bin", env.get("PATH"));
        assertFalse(env.containsKey("OPENAI_API_KEY"));
        assertFalse(env.containsKey("PILOT_AUTH_TOKEN"));
        assertFalse(env.containsKey("DB_PASSWORD"));
    }

    @Test
    void preservesSseWireKeysAndCrossPlatformOutputParsing() {
        TerminalInfo info = new TerminalInfo("term-1", "global", "/tmp", "/bin/zsh", TerminalPtyLauncher.MODE_PTY,
            "zsh", 100, 30, true, null, 123L, 2L);
        var initJson = Jsons.readTree(
            Jsons.toJson(new TerminalSession.InitEvent(info, List.of(new OutputChunk(2L, "hello")), 2L)));
        assertEquals("term-1", initJson.path("terminal").path("id").asString());
        assertEquals(1, initJson.path("chunks").size());
        assertEquals(2L, initJson.path("lastSeq").asLong());

        var exitJson = Jsons.readTree(Jsons.toJson(new TerminalSession.ExitEvent("term-1", 0, false)));
        assertEquals("term-1", exitJson.path("id").asString());
        assertEquals(0, exitJson.path("exitCode").asInt());
        assertFalse(exitJson.path("alive").asBoolean());

        assertEquals("pwsh", TerminalOutputParser.defaultTitle("C:\\Program Files\\PowerShell\\7\\pwsh.exe"));
        assertEquals("zsh", TerminalOutputParser.defaultTitle("/bin/zsh"));
        assertEquals(2, TerminalOutputParser.trailingIncompleteUtf8(new byte[] {'a', (byte)0xE4, (byte)0xB8}));
        assertEquals(0, TerminalOutputParser.trailingIncompleteUtf8(new byte[] {'a', (byte)0xE4, (byte)0xB8, (byte)0xAD}));
    }

    private static String sizeQueryCommand(String shell) {
        if (!HostOs.isWindows()) {
            return "sleep 0.25; stty size\n";
        }
        String lower = shell == null ? "" : shell.toLowerCase(Locale.ROOT);
        if (lower.endsWith("pwsh.exe") || lower.endsWith("powershell.exe")) {
            return "Start-Sleep -Milliseconds 250; Write-Output \"$([Console]::WindowHeight) $([Console]::WindowWidth)\"\r\n";
        }
        return null;
    }

    private String collectOutput(String termId) {
        StringBuilder sb = new StringBuilder();
        for (OutputChunk chunk : service.readBuffer(termId, 0)) {
            sb.append(chunk.data());
        }
        return sb.toString();
    }

    private static boolean await(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(40);
        }
        return condition.getAsBoolean();
    }

    private static final class StubProcess extends Process {
        private final CountDownLatch done = new CountDownLatch(1);
        private final OutputStream out = new ByteArrayOutputStream();
        private final InputStream in = new InputStream() {
            @Override
            public int read() throws IOException {
                try {
                    done.await();
                    return -1;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
            }
        };

        @Override
        public OutputStream getOutputStream() {
            return out;
        }

        @Override
        public InputStream getInputStream() {
            return in;
        }

        @Override
        public InputStream getErrorStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public int waitFor() throws InterruptedException {
            done.await();
            return 0;
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            return done.await(timeout, unit);
        }

        @Override
        public int exitValue() {
            if (done.getCount() > 0) {
                throw new IllegalThreadStateException("still running");
            }
            return 0;
        }

        @Override
        public boolean isAlive() {
            return done.getCount() > 0;
        }

        @Override
        public void destroy() {
            done.countDown();
        }

        @Override
        public Process destroyForcibly() {
            done.countDown();
            return this;
        }
    }
}
