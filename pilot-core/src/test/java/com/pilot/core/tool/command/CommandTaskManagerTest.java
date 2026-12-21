package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.json.JsonMapper;

class CommandTaskManagerTest {
    @TempDir
    Path storage;
    @TempDir
    Path workspace;

    @Test
    void completionListenersReceiveBackgroundCompletionOnceWithTailOutput() throws Exception {
        try (CommandTaskManager manager = manager()) {
            assertTrue(new CommandStatusTool(manager, "session_a").parallelSafe());
            assertTrue(new CommandLogsTool(manager, "session_a").parallelSafe());

            CopyOnWriteArrayList<CommandTaskManager.CompletionEvent> events = new CopyOnWriteArrayList<>();
            manager.setCompletionListener(event -> {
                throw new IllegalStateException("broken listener must not break others");
            });
            try (AutoCloseable handle = manager.addCompletionListener(events::add)) {
                CommandTaskManager.Task started = manager.start("session_a", "bg-done", process("done"), true, 10_000);
                awaitDone(manager, "session_a", started.taskId());
                waitUntil(() -> !events.isEmpty());
                assertEquals(1, events.size());
                assertEquals(started.taskId(), events.getFirst().task().taskId());
                assertEquals("COMPLETED", events.getFirst().task().status());
                assertTrue(events.getFirst().task().background());
                assertEquals("done", events.getFirst().tailOutput());
            }
            // 移除监听后不再触发
            CommandTaskManager.Task second = manager.start("session_a", "bg-done-2", process("done"), true, 10_000);
            awaitDone(manager, "session_a", second.taskId());
            assertEquals(1, events.size());
        }
    }

    @Test
    void managedTestUsesOnlyReportsWrittenForTheSelectedModule() throws Exception {
        Path reports = Files.createDirectories(workspace.resolve("api/target/surefire-reports"));
        Path report = reports.resolve("TEST-Api.xml");
        Files.writeString(report, "<testsuite tests='2' failures='0' errors='0' skipped='0'/>");
        Path other = Files.createDirectories(workspace.resolve("desktop/target/surefire-reports"));
        Files.writeString(other.resolve("TEST-Desktop.xml"),
            "<testsuite tests='1' failures='1' errors='0' skipped='0'/>");
        try (var manager = manager()) {
            for (String kind : List.of("fail", "pass", "skip", "other", "none")) {
                var task = manager.start("session_a", "mvn -q -pl api test", process("report", kind), false, 10_000);
                var finished = awaitDone(manager, "session_a", task.taskId());
                assertEquals("COMPLETED", finished.status());
                String check = CommandToolSupport.checkSummary(manager, "session_a",
                    CommandToolSupport.render(finished), workspace.toRealPath());
                if (kind.equals("fail")) {
                    assertTrue(check.contains("TEST_REPORT_FAILED"), check);
                } else if (kind.equals("pass")) {
                    assertTrue(check.endsWith("→ exit 0"), check);
                } else {
                    assertTrue(check.contains("NO_TESTS"), kind + " " + check);
                }
            }
        }
    }

    @Test
    void rollingUtf8LogPreservesWholeCharactersAndBothEnds() throws Exception {
        try (var manager = new CommandTaskManager(storage, JsonMapper.builder().build(), 1025, 1, 2, true)) {
            var task = manager.start("session_a", "unicode", process("rolling"), true, 20_000);
            assertEquals("COMPLETED", awaitDone(manager, "session_a", task.taskId()).status());
            Path log = storage.resolve("session_a").resolve(task.taskId() + ".log");
            assertTrue(Files.size(log) <= 1025);
            String output = Files.readString(log);
            assertTrue(output.startsWith("开始🔍"));
            assertTrue(output.endsWith("结束✅"), output);
            assertFalse(output.contains("�"));
        }
    }

    @Test
    void logsArriveBeforeExitWithoutNewlinesAndUnicodePaginationPreservesTrailingOutput() throws Exception {
        Path release = workspace.resolve("release");
        String id;
        try (CommandTaskManager manager = manager()) {
            CommandTaskManager.Task task =
                manager.start("session_a", "live unicode", process("live", release.toString()), true, 10_000);
            id = task.taskId();
            waitUntil(() -> manager.logs("session_a", id, 0, 100).text().contains("你好🧪live"));
            assertEquals("RUNNING", manager.get("session_a", id).status());
            assertTrue(manager.hasRunningInWorkspace(workspace));
            assertEquals(id, manager.runningInWorkspace(workspace).getFirst().taskId());
            CommandTaskManager.LogChunk first = manager.logs("session_a", id, 0, 3);
            assertEquals("你好🧪", first.text());
            assertEquals(3, first.nextOffset());
            assertFalse(first.eof());
            Files.createFile(release);
            CommandTaskManager.Task completed = awaitDone(manager, "session_a", id);
            assertEquals("COMPLETED", completed.status());
            assertEquals(0, completed.exitCode());
            CommandTaskManager.LogChunk last = manager.logs("session_a", id, first.nextOffset(), 100);

            assertEquals("live尾部完成", last.text());
            assertTrue(last.eof());
            assertFalse(last.truncated());
            assertFalse(manager.hasRunningInWorkspace(workspace));
        }
        try (CommandTaskManager reloaded = manager()) {
            assertEquals("COMPLETED", reloaded.get("session_a", id).status());
            assertEquals("你好🧪live尾部完成", reloaded.logs("session_a", id, 0, 100).text());
        }
    }

    @Test
    void explicitFailureAndStartFailureRetainTerminalEvidence() throws Exception {
        try (CommandTaskManager manager = manager()) {
            CommandTaskManager.Task task = manager.start("session_a", "fails", process("failure"), false, 10_000);
            CommandTaskManager.Task result = awaitDone(manager, "session_a", task.taskId());
            assertEquals("FAILED", result.status());
            assertEquals(7, result.exitCode());
            assertEquals("failed-tail", manager.logs("session_a", task.taskId(), 0, 100).text());
            CommandTaskManager.Task missing = manager.start("session_a", "missing",
                new ProcessBuilder(workspace.resolve("missing-program").toString()).directory(workspace.toFile()),
                false, 1_000);
            assertEquals("FAILED", missing.status());
            assertNull(missing.pid());
            assertNotNull(missing.finishedAt());
        }
    }

    @Test
    void gbkConsoleOutputIsDecodedWithFallbackInsteadOfMojibake() throws Exception {
        // 中文 Windows 子进程默认按控制台编码（GBK）输出；管理器严格 UTF-8 解码失败后必须回退 GBK，
        // 中文不能全部变成替换符。这是老 RunCommandTool 已解决、CommandTaskManager 曾经缺失的一处回归。
        var command = new ArrayList<>(List.of(javaBinary(), "-Dstdout.encoding=GBK", "-cp",
            System.getProperty("java.class.path"), Child.class.getName(), "gbk"));
        try (var manager = manager()) {
            var task = manager.start("session_a", "gbk console",
                new ProcessBuilder(command).directory(workspace.toFile()), false, 10_000);
            assertEquals("COMPLETED", awaitDone(manager, "session_a", task.taskId()).status());
            String text = manager.logs("session_a", task.taskId(), 0, 100).text();
            assertTrue(text.contains("你好GBK输出"), text);
        }
    }

    @Test
    void timeoutStopsTreeAndManualStopIsSessionScoped() throws Exception {
        try (CommandTaskManager manager = manager()) {
            CommandTaskManager.Task timed = manager.start("session_a", "timeout", process("hold"), true, 400);
            assertEquals("TIMED_OUT", awaitDone(manager, "session_a", timed.taskId()).status());
            assertFalse(ProcessHandle.of(timed.pid()).map(ProcessHandle::isAlive).orElse(false));
            Path childPidFile = workspace.resolve("child.pid");
            CommandTaskManager.Task tree =
                manager.start("session_a", "tree", process("tree", childPidFile.toString()), true, 10_000);
            waitUntil(() -> hasContent(childPidFile));
            long childPid = Long.parseLong(Files.readString(childPidFile).strip());
            assertTrue(ProcessHandle.of(childPid).orElseThrow().isAlive());
            assertNull(manager.get("session_b", tree.taskId()));
            assertNull(manager.logs("session_b", tree.taskId(), 0, 100));
            assertNull(manager.stop("session_b", tree.taskId()));
            assertEquals(List.of(), manager.list("session_b"));
            assertEquals("RUNNING", manager.get("session_a", tree.taskId()).status());
            Thread.sleep(100); // allow the descendant tracker to observe the newly-created child
            assertEquals("STOPPING", manager.stop("session_a", tree.taskId()).status());
            assertEquals("CANCELLED", awaitDone(manager, "session_a", tree.taskId()).status());
            waitUntil(() -> !ProcessHandle.of(childPid).map(CommandTaskManager::isProcessRunning).orElse(false));
            assertFalse(ProcessHandle.of(tree.pid()).map(ProcessHandle::isAlive).orElse(false));
        }
    }

    @Test
    void prunesExitedShortLivedDescendantsWhileParentStaysAlive() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"),
            "Windows 控制台宿主进程会作为后代残留，无法稳定断言 descendants 归零");
        Path childRelease = workspace.resolve("child.release");
        Path burstDone = workspace.resolve("burst.done");
        Path parentRelease = workspace.resolve("burst.release");
        try (CommandTaskManager manager = manager()) {
            CommandTaskManager.Task task = manager.start("session_a", "burst",
                process("burst", childRelease.toString(), burstDone.toString(), parentRelease.toString()), true,
                60_000);
            // 先确认 3 个存活子进程确实都已被纳入追踪，避免子进程在首次轮询前就退出导致“空测”
            waitUntil(() -> manager.trackedDescendantCount(task.taskId()) >= 3);
            System.err.println("DEBUG-TASK start count=" + manager.trackedDescendantCount(task.taskId()) + " status="
                + manager.get("session_a", task.taskId()).status());
            Files.createFile(childRelease);
            waitUntil(() -> Files.exists(burstDone));
            // 父进程继续存活期间，supervise 轮询应将全部已退出的短生命周期子进程从 descendants 回收至 0
            waitUntil(() -> manager.trackedDescendantCount(task.taskId()) == 0);
            System.err.println("DEBUG-TASK end count=" + manager.trackedDescendantCount(task.taskId()) + " status="
                + manager.get("session_a", task.taskId()).status());
            assertEquals("RUNNING", manager.get("session_a", task.taskId()).status());
            Files.createFile(parentRelease);
            assertEquals("COMPLETED", awaitDone(manager, "session_a", task.taskId()).status());
        }
    }

    @Test
    void trackedDescendantRemainsOwnedAfterParentExits() throws Exception {
        try (CommandTaskManager manager = manager()) {
            Path childPidFile = workspace.resolve("orphan.pid");
            CommandTaskManager.Task task =
                manager.start("session_a", "parent exits", process("orphan", childPidFile.toString()), true, 10_000);
            waitUntil(() -> hasContent(childPidFile));
            long childPid = Long.parseLong(Files.readString(childPidFile).strip());
            waitUntil(() -> !ProcessHandle.of(task.pid()).map(ProcessHandle::isAlive).orElse(false));
            assertEquals("RUNNING", manager.get("session_a", task.taskId()).status());
            manager.stop("session_a", task.taskId());
            assertEquals("CANCELLED", awaitDone(manager, "session_a", task.taskId()).status());
            waitUntil(() -> !ProcessHandle.of(childPid).map(CommandTaskManager::isProcessRunning).orElse(false));
        }
    }

    @Test
    void linuxZombieStateIsExitedButStoppedOrUnknownProcessesRemainLive() {
        assertTrue(CommandTaskManager.isZombieStatus("Name:\tjava\nState:\tZ (zombie)\nPid:\t42\n"));
        for (String state : List.of("R (running)", "S (sleeping)", "T (stopped)", "D (disk sleep)", "?")) {
            assertFalse(CommandTaskManager.isZombieStatus("Name:\tZ\nState:\t" + state + "\n"));
        }
        assertFalse(CommandTaskManager.isZombieStatus(""));
        assertFalse(CommandTaskManager.isZombieStatus("Name: State: Z\n"));
        assertTrue(CommandTaskManager.isProcessRunning(ProcessHandle.current()));
    }

    @Test
    void secretSplitAcrossReadsIsNeverPersistedAndMetadataIsRedacted() throws Exception {
        String secret = "split-private-credential-value";
        Path release = workspace.resolve("secret-release");
        try (CommandTaskManager manager = manager()) {
            ProcessBuilder builder = process("secret", release.toString());
            builder.environment().put("TASK_TEST_SECRET", secret);
            CommandTaskManager.Task task = manager.start("session_a", "print " + secret, builder, true, 10_000);
            assertEquals("print [REDACTED]", task.command());
            waitUntil(() -> manager.logs("session_a", task.taskId(), 0, 100).text().contains("prefix:"));
            assertEquals("prefix:", manager.logs("session_a", task.taskId(), 0, 100).text());
            Files.createFile(release);
            assertEquals("COMPLETED", awaitDone(manager, "session_a", task.taskId()).status());
            assertEquals("prefix:[REDACTED]:suffix", manager.logs("session_a", task.taskId(), 0, 100).text());
            try (Stream<Path> files = Files.walk(storage)) {
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    String text = Files.readString(file);
                    assertFalse(text.contains(secret), file.toString());
                    assertFalse(text.contains("split-private-"), file.toString());
                }
            }
        }
    }

    @Test
    void outputCapTerminatesProcessAndNeverGrowsPastConfiguredDiskLimit() throws Exception {
        try (CommandTaskManager manager = new CommandTaskManager(storage, JsonMapper.builder().build(), 1024, 2, 4)) {
            CommandTaskManager.Task task = manager.start("session_a", "noisy", process("noisy"), true, 10_000);
            assertEquals("OUTPUT_LIMIT", awaitDone(manager, "session_a", task.taskId()).status());
            CommandTaskManager.LogChunk logs = manager.logs("session_a", task.taskId(), 0, 10_000);
            assertTrue(logs.truncated());
            assertTrue(logs.eof());
            Path log = storage.resolve("session_a").resolve(task.taskId() + ".log");
            assertTrue(!Files.exists(log) || Files.size(log) <= 1024);
            assertFalse(ProcessHandle.of(task.pid()).map(ProcessHandle::isAlive).orElse(false));
        }
    }

    @Test
    void restartMarksUnownedPidInterruptedWithoutSignallingIt() throws Exception {
        JsonMapper mapper = JsonMapper.builder().build();
        Path session = Files.createDirectories(storage.resolve("session_a"));
        CommandTaskManager.Task stale = new CommandTaskManager.Task("cmd_stale", "session_a", "previous command",
            workspace.toString(), "RUNNING", ProcessHandle.current().pid(), null, Instant.now(), null, true, 60, "");
        Files.writeString(session.resolve("cmd_stale.json"), mapper.writeValueAsString(stale));
        Files.writeString(session.resolve("cmd_stale.log"), "saved🧪");
        try (CommandTaskManager manager = manager()) {
            assertEquals("INTERRUPTED", manager.get("session_a", "cmd_stale").status());
            assertTrue(ProcessHandle.current().isAlive());
            assertFalse(manager.hasRunningInWorkspace(workspace));
            assertEquals("saved🧪", manager.logs("session_a", "cmd_stale", 0, 100).text());
            assertTrue(manager.logs("session_a", "cmd_stale", 0, 100).eof());
        }
    }

    @Test
    void corruptTaskMetadataDoesNotBlockRecoveryOrNewCommands() throws Exception {
        Path session = Files.createDirectories(storage.resolve("session_a"));
        Files.writeString(session.resolve("cmd_broken.json"), "{\"taskId\":");
        Files.writeString(session.resolve("cmd_incomplete.json"), "{\"taskId\":\"cmd_incomplete\"}");
        CommandTaskManager.Task valid = new CommandTaskManager.Task("cmd_good", "session_a", "prior command",
            workspace.toString(), "COMPLETED", 123L, 0, Instant.now(), Instant.now(), true, 60, "");
        Files.writeString(session.resolve("cmd_good.json"), JsonMapper.builder().build().writeValueAsString(valid));
        try (CommandTaskManager manager = manager()) {
            assertEquals(List.of(valid), manager.list("session_a"));
            CommandTaskManager.Task fresh = manager.start("session_a", "new command", process("done"), true, 10_000);
            assertEquals("COMPLETED", awaitDone(manager, "session_a", fresh.taskId()).status());
        }
    }

    @Test
    void closingManagerStopsOwnedProcessesAndDeletedSessionCannotRestart() throws Exception {
        Long pid;
        try (CommandTaskManager manager = manager()) {
            CommandTaskManager.Task task = manager.start("session_a", "hold", process("hold"), true, 10_000);
            pid = task.pid();
            manager.stopSession("session_a");
            assertThrows(IllegalStateException.class,
                () -> manager.start("session_a", "late", process("hold"), true, 10_000));
            assertEquals("CANCELLED", awaitDone(manager, "session_a", task.taskId()).status());
            pid = manager.start("session_b", "hold", process("hold"), true, 10_000).pid();
        }
        long stopped = pid;
        waitUntil(() -> !ProcessHandle.of(stopped).map(ProcessHandle::isAlive).orElse(false));
        try (CommandTaskManager manager = manager()) {
            assertThrows(IllegalStateException.class,
                () -> manager.start("session_a", "late", process("hold"), true, 10_000));
            assertEquals("INTERRUPTED", manager.list("session_b").getFirst().status());
        }
    }

    @Test
    void backgroundZeroTimeoutRemainsRunningUntilExplicitStop() throws Exception {
        try (CommandTaskManager manager = manager()) {
            CommandTaskManager.Task task = manager.start("session_a", "persistent server", process("hold"), true, 0);
            assertEquals(0, task.timeoutSeconds());
            Thread.sleep(150);
            assertEquals("RUNNING", manager.get("session_a", task.taskId()).status());
            manager.stop("session_a", task.taskId());
            assertEquals("CANCELLED", awaitDone(manager, "session_a", task.taskId()).status());
        }
    }

    @Test
    void persistsTaskStateAndSurvivesMetadataPersistenceFailure() throws Exception {
        Path release = workspace.resolve("release-persist");
        try (CommandTaskManager manager = manager()) {
            CommandTaskManager.Task task = manager.start("session_a", "done", process("done"), true, 10_000);
            assertEquals("COMPLETED", awaitDone(manager, "session_a", task.taskId()).status());
            assertTrue(Files.isRegularFile(storage.resolve("session_a").resolve(task.taskId() + ".json")));

            // 运行中将元数据路径替换为非空目录，模拟 Windows/杀软锁文件导致的持久化 FileSystemException，
            // 进程生命周期应正常完成而不是抛异常中止。
            CommandTaskManager.Task degraded =
                manager.start("session_a", "live persist", process("live", release.toString()), true, 10_000);
            Path metadata = storage.resolve("session_a").resolve(degraded.taskId() + ".json");
            waitUntil(() -> Files.isRegularFile(metadata));
            Files.delete(metadata);
            Files.createDirectory(metadata);
            Files.writeString(metadata.resolve("lock"), "busy");
            Files.createFile(release);
            CommandTaskManager.Task done = awaitDone(manager, "session_a", degraded.taskId());
            assertEquals("COMPLETED", done.status());
            assertEquals(0, done.exitCode());
        }
    }

    @Test
    void limitsConcurrencyAndRetainedHistoryWithoutDeletingLiveTasks() throws Exception {
        try (CommandTaskManager manager = new CommandTaskManager(storage, JsonMapper.builder().build(), 1024, 1, 2)) {
            CommandTaskManager.Task first = manager.start("session_a", "hold", process("hold"), true, 10_000);
            assertThrows(IllegalStateException.class,
                () -> manager.start("session_a", "another", process("hold"), true, 10_000));
            manager.stop("session_a", first.taskId());
            awaitDone(manager, "session_a", first.taskId());
            for (int count = 0; count < 3; count++) {
                CommandTaskManager.Task task = manager.start("session_a", "done", process("done"), true, 10_000);
                awaitDone(manager, "session_a", task.taskId());
            }
            assertEquals(2, manager.list("session_a").size());
            assertNull(manager.get("session_a", first.taskId()));
        }
    }

    @Test
    void tasksRemainVisibleAndControllableAcrossSessionsByOwner() throws Exception {
        try (CommandTaskManager manager = manager()) {
            CommandTaskManager.Task held = manager.start("session_a", "hold", process("hold"), true, 10_000);
            CommandTaskManager.Task done = manager.start("session_b", "done", process("done"), true, 10_000);
            awaitDone(manager, "session_b", done.taskId());

            // 默认仍按会话隔离：别的会话查不到也不在它的列表里
            assertNull(manager.get("session_b", held.taskId()));
            assertTrue(manager.list("session_b").stream().noneMatch(task -> task.taskId().equals(held.taskId())));
            // 跨会话列表能看到全部，运行中的排在前面
            assertEquals(held.taskId(), manager.listAll().get(0).taskId());
            assertEquals("session_a", manager.listAll().get(0).sessionId());
            // 带上归属会话才能接管：查状态、读日志、停止
            assertEquals("RUNNING", manager.get("session_b", held.taskId(), "session_a").status());
            assertNotNull(manager.logs("session_b", held.taskId(), 0, 100, "session_a"));
            assertNull(manager.logs("session_b", held.taskId(), 0, 100));
            assertEquals("STOPPING", manager.stop("session_b", held.taskId(), "session_a").status());
            assertEquals("CANCELLED", awaitDone(manager, "session_a", held.taskId()).status());
        }
    }

    @Test
    void interactiveTaskAcceptsInputUntilEndInputClosesIt() throws Exception {
        try (CommandTaskManager manager = manager()) {
            CommandTaskManager.Task task =
                manager.start("session_a", "listen", process("listen"), true, 10_000, null, true);
            assertEquals("RUNNING", task.status());
            manager.input("session_a", task.taskId(), "你好\n", false, null);
            waitUntil(() -> manager.logs("session_a", task.taskId(), 0, 1024).text().contains("got:你好"));
            assertEquals("RUNNING", manager.get("session_a", task.taskId()).status(), "写入一次后仍应保持运行");

            manager.input("session_a", task.taskId(), "", true, null);
            assertEquals("COMPLETED", awaitDone(manager, "session_a", task.taskId()).status());
            assertTrue(manager.logs("session_a", task.taskId(), 0, 1024).text().contains("eof"));
            // 输入通道已关闭：再写必须报错而不是静默丢弃
            assertThrows(IllegalStateException.class,
                () -> manager.input("session_a", task.taskId(), "again", false, null));
        }
    }

    @Test
    void nonInteractiveTaskHasNoInputChannelAndWaitsForEof() throws Exception {
        try (CommandTaskManager manager = manager()) {
            // 未开 interactive：启动时立刻关掉 stdin，读输入的程序拿到 EOF 直接退出，不会挂到超时
            CommandTaskManager.Task task = manager.start("session_a", "listen", process("listen"), true, 10_000);
            assertEquals("COMPLETED", awaitDone(manager, "session_a", task.taskId()).status());
            assertTrue(manager.logs("session_a", task.taskId(), 0, 1024).text().contains("eof"));
            assertThrows(IllegalStateException.class,
                () -> manager.input("session_a", task.taskId(), "x", false, null));
        }
    }

    @Test
    void inputIsBoundedAndScopedToOwningSession() throws Exception {
        try (CommandTaskManager manager = manager()) {
            CommandTaskManager.Task task =
                manager.start("session_a", "listen", process("listen"), true, 10_000, null, true);
            assertNull(manager.input("session_b", task.taskId(), "x", false, null));
            assertEquals("RUNNING", manager.input("session_b", task.taskId(), "x", false, "session_a").status());
            String tooLong = "x".repeat(CommandTaskManager.MAX_INPUT_CHARS + 1);
            assertThrows(IllegalArgumentException.class,
                () -> manager.input("session_a", task.taskId(), tooLong, false, null));
            assertEquals("RUNNING", manager.get("session_a", task.taskId()).status());
            manager.stop("session_a", task.taskId());
            awaitDone(manager, "session_a", task.taskId());
            assertThrows(IllegalStateException.class, () -> manager.input("session_a", task.taskId(), "x", false, null),
                "结束后拒绝写入");
        }
    }

    private CommandTaskManager manager() {
        return new CommandTaskManager(storage, JsonMapper.builder().build());
    }

    private ProcessBuilder process(String... args) {
        // Windows 上子进程的 stdout/stderr 默认按本地编码输出，这里显式要求 UTF-8，
        // 否则同一条命令会混成两种编码，emoji 与分页边界都无法验证
        ArrayList<String> command =
            new ArrayList<>(List.of(javaBinary(), "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
                "-Dstderr.encoding=UTF-8", "-cp", System.getProperty("java.class.path"), Child.class.getName()));
        command.addAll(List.of(args));
        return new ProcessBuilder(command).directory(workspace.toFile());
    }

    private static String javaBinary() {
        String executable = System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", executable).toString();
    }

    private static CommandTaskManager.Task awaitDone(CommandTaskManager manager, String session, String id)
        throws Exception {
        waitUntil(() -> !List.of("RUNNING", "STOPPING").contains(manager.get(session, id).status()));
        return manager.get(session, id);
    }

    private static void waitUntil(BooleanSupplier ready) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!ready.getAsBoolean() && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertTrue(ready.getAsBoolean(), "expected command lifecycle boundary was not reached");
    }

    private static boolean hasContent(Path file) {
        try {
            return Files.isRegularFile(file) && Files.size(file) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    /** Subprocess fixture uses the same JDK as the test, requiring no shell or external interpreter. */
    public static class Child {
        public static void main(String[] args) throws Exception {
            switch (args[0]) {
                case "report" -> {
                    Path file = args[1].equals("other") ? Path.of("desktop/target/surefire-reports/TEST-Desktop.xml")
                        : Path.of("api/target/surefire-reports/TEST-Api.xml");
                    if (!args[1].equals("none")) {
                        var time = Files.getLastModifiedTime(file);
                        Files.writeString(file, "<testsuite tests='2' failures='" + (args[1].equals("fail") ? 1 : 0)
                            + "' errors='0' skipped='" + (args[1].equals("skip") ? 2 : 0) + "'/>");
                        Files.setLastModifiedTime(file, time);
                    }
                }
                case "rolling" -> System.out.print("开始🔍" + "点击🙂x".repeat(32_768) + "结束✅");
                case "live" -> {
                    System.out.print("你好🧪live");
                    System.out.flush();
                    untilFile(args[1]);
                    System.err.print("尾部完成");
                    System.err.flush();
                }
                case "failure" -> {
                    System.out.print("failed-tail");
                    System.exit(7);
                }
                case "secret" -> {
                    String secret = System.getenv("TASK_TEST_SECRET");
                    System.out.print("prefix:" + secret.substring(0, 14));
                    System.out.flush();
                    untilFile(args[1]);
                    System.out.print(secret.substring(14) + ":suffix");
                    System.out.flush();
                }
                case "tree", "orphan" -> {
                    Process child = new ProcessBuilder(javaBinary(), "-cp", System.getProperty("java.class.path"),
                        Child.class.getName(), "hold").inheritIO().start();
                    Files.writeString(Path.of(args[1]), String.valueOf(child.pid()));
                    if (args[0].equals("orphan")) {
                        Thread.sleep(300);
                    } else {
                        child.waitFor();
                    }
                }
                case "burst" -> {
                    List<Process> children = new ArrayList<>();
                    for (int i = 0; i < 3; i++) {
                        children.add(new ProcessBuilder(javaBinary(), "-cp", System.getProperty("java.class.path"),
                            Child.class.getName(), "wait", args[1]).start());
                    }
                    for (Process child : children) {
                        child.waitFor();
                    }
                    Files.writeString(Path.of(args[2]), "burst-done");
                    untilFile(args[3]);
                }
                case "wait" -> untilFile(args[1]);
                case "noisy" -> {
                    String output = "x".repeat(256);
                    while (true) {
                        System.out.print(output);
                        System.out.flush();
                        Thread.sleep(1);
                    }
                }
                case "hold" -> Thread.sleep(30_000);
                case "listen" -> {
                    // 读到一行就回显，读到 EOF 就输出 eof 并退出：非交互启动时应立刻收到 EOF。
                    var reader = new BufferedReader(new InputStreamReader(System.in));
                    String line;
                    while ((line = reader.readLine()) != null) {
                        System.out.print("got:" + line + "\n");
                        System.out.flush();
                    }
                    System.out.print("eof");
                    System.out.flush();
                }
                case "done" -> System.out.print("done");
                case "gbk" -> System.out.print("你好GBK输出");
                default -> throw new IllegalArgumentException(args[0]);
            }
        }

        private static void untilFile(String path) throws Exception {
            while (!Files.exists(Path.of(path))) {
                Thread.sleep(10);
            }
        }
    }
}
