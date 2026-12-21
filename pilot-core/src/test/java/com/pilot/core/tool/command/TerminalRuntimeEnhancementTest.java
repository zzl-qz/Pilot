package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.workspace.PathValidator;

import tools.jackson.databind.json.JsonMapper;

/** 终端运行期增强测试：滚动日志不误杀进程、跨平台 PTY 能力检测、2>/dev/null、字面量 heredoc 与 SIGINT。 */
class TerminalRuntimeEnhancementTest {
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    @TempDir
    Path storage;

    @TempDir
    Path workspace;

    @Test
    void rollingLogsKeepHeadAndTailWithoutKillingVerboseProcess() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Assumptions
            .assumeTrue(CommandRuntimeEnvironment.resolveOnPath("python3", System.getenv("PATH"), false) != null);
        String script = "print('HEAD_MARKER'); " + "print('x' * 5000); " + "print('TAIL_MARKER')";
        try (CommandTaskManager manager =
            new CommandTaskManager(storage, JsonMapper.builder().build(), 1024, 4, 8, true)) {
            CommandTaskManager.Task task = manager.start("s1", "verbose",
                new ProcessBuilder("python3", "-c", script).directory(workspace.toFile()), false, 10_000);
            long deadline = System.nanoTime() + 10_000_000_000L;
            while (CommandTaskStatus.active(task.status()) && System.nanoTime() < deadline) {
                Thread.sleep(25);
                task = manager.get("s1", task.taskId());
            }
            assertEquals("COMPLETED", task.status(), "滚动日志模式不应把正常完成的长输出命令误杀成 OUTPUT_LIMIT");
            assertEquals(0, task.exitCode());
            CommandTaskManager.LogChunk logs = manager.logs("s1", task.taskId(), 0, 10_000);
            assertTrue(logs.truncated(), "发生滚动截断后 truncated 应为 true");
            assertTrue(logs.text().contains("HEAD_MARKER"), logs.text());
            assertTrue(logs.text().contains("TAIL_MARKER"), logs.text());
            assertTrue(logs.text().contains("已滚动保留开头与最新尾部"), logs.text());
            Path logFile = storage.resolve("s1").resolve(task.taskId() + ".log");
            assertTrue(Files.size(logFile) <= 1024, "落盘日志大小不得超过上限：" + Files.size(logFile));
        }
    }

    @Test
    void commandPtyDetectsPlatformCapabilitiesAndFallsBackExplicitlyOnWindows() {
        CommandPty.Wrapped win = CommandPty.wrap(List.of("node", "-i"), true, false, "");
        assertFalse(win.active());
        assertEquals(List.of("node", "-i"), win.command());
        assertTrue(win.note().contains("Windows") && win.note().contains("回退"), win.note());

        if (!WINDOWS && CommandRuntimeEnvironment.resolveOnPath("python3", System.getenv("PATH"), false) != null) {
            CommandPty.Wrapped posix = CommandPty.wrap(List.of("echo", "hi"), false, true, System.getenv("PATH"));
            assertTrue(posix.active());
            assertTrue(posix.command().getFirst().contains("python3"));
            assertTrue(posix.note().contains("PTY"), posix.note());
        }
    }

    @Test
    void supportsStderrDiscardAndSafeLiteralHeredocWithoutWeakeningShellGuards() {
        CommandChain.Parsed discardUnix = CommandChain.parse("ls missing 2>/dev/null || echo ok");
        assertNull(discardUnix.error());
        assertTrue(discardUnix.segments().getFirst().discardStderr());

        CommandChain.Parsed discardWin = CommandChain.parse("ls missing 2> NUL");
        assertNull(discardWin.error());
        assertTrue(discardWin.segments().getFirst().discardStderr());

        // 2> 普通文件支持解析；裸多行非只读命令依然拒绝
        CommandChain.Parsed stderrFile = CommandChain.parse("ls missing 2> err.log");
        assertNull(stderrFile.error());
        assertEquals("err.log", stderrFile.segments().getFirst().stderrRedirectTo());
        assertNotNull(CommandChain.parse("echo a\necho b").error());

        // 字面量 heredoc 解析
        CommandChain.Parsed heredoc = CommandChain.parse("cat <<'EOF'\nline1 $HOME $(whoami)\nline2\nEOF");
        assertNull(heredoc.error());
        assertEquals(1, heredoc.segments().size());
        assertEquals("line1 $HOME $(whoami)\nline2\n", heredoc.segments().getFirst().stdinText());

        // 多段字面量 heredoc 串联解析：前段接收字面量 stdin，后段正常串联执行
        CommandChain.Parsed chainedHeredoc = CommandChain.parse("cat <<'EOF' && echo after\nhello\nEOF");
        assertNull(chainedHeredoc.error(), String.valueOf(chainedHeredoc.error()));
        assertEquals(2, chainedHeredoc.segments().size());
        assertEquals(List.of("&&"), chainedHeredoc.operators());
        assertEquals("hello\n", chainedHeredoc.segments().get(0).stdinText());
        assertNull(chainedHeredoc.segments().get(1).stdinText());

        if (!WINDOWS) {
            RunCommandTool tool = new RunCommandTool(new PathValidator(workspace));
            String out = tool.execute(Map.of("command", "cat <<'EOF'\nhello $HOME $(whoami)\nworld\nEOF"));
            assertTrue(out.contains("退出码: 0"), out);
            assertTrue(out.contains("hello $HOME $(whoami)\nworld"), out);

            String quiet = tool.execute(Map.of("command", "ls nonexistent-xyz 2>/dev/null || echo clean"));
            assertTrue(quiet.contains("clean"), quiet);
            assertFalse(quiet.contains("No such file"), quiet);
        }
    }

    @Test
    void commandInputSignalDeliversRealSigintOnPosix() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Assumptions
            .assumeTrue(CommandRuntimeEnvironment.resolveOnPath("python3", System.getenv("PATH"), false) != null);
        String py =
            "import signal,sys,time\n" + "def h(s,f):\n" + "    print('GOT_SIGINT', flush=True)\n" + "    sys.exit(0)\n"
                + "signal.signal(signal.SIGINT, h)\n" + "print('READY', flush=True)\n" + "time.sleep(20)\n";
        try (CommandTaskManager manager = new CommandTaskManager(storage, JsonMapper.builder().build())) {
            CommandTaskManager.Task task = manager.start("s1", "sigint-test",
                new ProcessBuilder("python3", "-u", "-c", py).directory(workspace.toFile()), true, 15_000, null, true);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!manager.logs("s1", task.taskId(), 0, 500).text().contains("READY")
                && System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
            CommandInputTool inputTool = new CommandInputTool(manager, "s1");
            String sent = inputTool.execute(Map.of("taskId", task.taskId(), "signal", "SIGINT"));
            assertTrue(sent.contains("SIGINT"), sent);

            long doneDeadline = System.nanoTime() + 5_000_000_000L;
            while (CommandTaskStatus.active(manager.get("s1", task.taskId()).status())
                && System.nanoTime() < doneDeadline) {
                Thread.sleep(25);
            }
            CommandTaskManager.Task finished = manager.get("s1", task.taskId());
            assertEquals("COMPLETED", finished.status());
            assertTrue(manager.logs("s1", task.taskId(), 0, 1000).text().contains("GOT_SIGINT"));
        }
    }
}
