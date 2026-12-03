package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.code.LspClient;
import com.pilot.core.util.HostOs;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 终端运行时、进程树清理、25 MiB 滚动日志洪峰、PTY/SIGINT 并发与 LSP 并发崩溃恢复暴力压测。
 */
class RuntimeChaosStressTest {

    @TempDir
    Path tempDir;

    @Test
    void rollingLogSurvives25MiBFloodWithin10MiBDiskCap() throws Exception {
        Assumptions.assumeFalse(HostOs.isWindows(), "POSIX python3 flood test");
        Path workspace = Files.createDirectory(tempDir.resolve("ws-flood"));
        Path logDir = Files.createDirectory(tempDir.resolve("logs-flood"));
        try (CommandTaskManager manager = new CommandTaskManager(logDir, JsonMapper.builder().build())) {
            ProcessBuilder pb = new ProcessBuilder("python3", "-c",
                "import sys\n" + "print('===PILOT_FLOOD_HEAD_MARKER===', flush=True)\n"
                    + "chunk = ('X' * 1023 + '\\n') * 256\n" + "for _ in range(100): sys.stdout.write(chunk)\n"
                    + "print('===PILOT_FLOOD_TAIL_MARKER===', flush=True)\n")
                .directory(workspace.toFile()).redirectErrorStream(true);

            CommandTaskManager.Task started =
                manager.start("s-flood", "python3 flood", pb, false, 60_000L, null, false, null);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
            CommandTaskManager.Task current = started;
            while (CommandTaskStatus.active(current.status()) && System.nanoTime() < deadline) {
                Thread.sleep(50);
                current = manager.get("s-flood", started.taskId());
            }
            assertEquals("COMPLETED", current.status(), "25 MiB 日志洪峰不应把正常构建进程杀掉");
            assertEquals(0, current.exitCode());

            Path logFile = logDir.resolve("s-flood").resolve(started.taskId() + ".log");
            long diskSize = Files.size(logFile);
            assertTrue(diskSize <= 10L * 1024L * 1024L, "滚动日志磁盘占用必须严格 <= 10 MiB，实际=" + diskSize);
            String fullLog = Files.readString(logFile);
            assertTrue(fullLog.contains("===PILOT_FLOOD_HEAD_MARKER==="), "滚动日志应保留开头标记");
            assertTrue(fullLog.contains("===PILOT_FLOOD_TAIL_MARKER==="), "滚动日志应保留结尾标记");
        }
    }

    @Test
    void stopKillsMultiGenerationGrandchildProcessTreeWithoutOrphans() throws Exception {
        Assumptions.assumeFalse(HostOs.isWindows(), "POSIX process-tree kill test");
        Path workspace = Files.createDirectory(tempDir.resolve("ws-tree"));
        Path logDir = Files.createDirectory(tempDir.resolve("logs-tree"));
        Path pidFile = workspace.resolve("grandchild.pid");

        try (CommandTaskManager manager = new CommandTaskManager(logDir, JsonMapper.builder().build())) {
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c",
                "python3 -c \"import subprocess, time, pathlib; " + "p = subprocess.Popen(['sleep', '60']); "
                    + "pathlib.Path('" + pidFile + "').write_text(str(p.pid)); " + "time.sleep(60)\"")
                .directory(workspace.toFile()).redirectErrorStream(true);

            CommandTaskManager.Task started = manager.start("s-tree", "fork tree", pb, true, 0L, null, false, null);

            long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            String pidText = "";
            while (pidText.isEmpty() && System.nanoTime() < waitDeadline) {
                if (Files.exists(pidFile)) {
                    pidText = Files.readString(pidFile).strip();
                }
                if (pidText.isEmpty()) {
                    Thread.sleep(30);
                }
            }
            assertFalse(pidText.isEmpty(), "孙进程 PID 文件未生成或为空");
            long grandchildPid = Long.parseLong(pidText);
            assertTrue(ProcessHandle.of(grandchildPid).map(ProcessHandle::isAlive).orElse(false), "孙进程在停止前应处于存活状态");

            manager.stop("s-tree", started.taskId());

            long killDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            boolean alive = true;
            while (System.nanoTime() < killDeadline) {
                Optional<ProcessHandle> handle = ProcessHandle.of(grandchildPid);
                if (handle.isEmpty() || !handle.get().isAlive()) {
                    alive = false;
                    break;
                }
                Thread.sleep(50);
            }
            if (alive) {
                ProcessHandle.of(grandchildPid).ifPresent(ProcessHandle::destroyForcibly);
            }
            assertFalse(alive, "stop 后孙进程（PID=" + grandchildPid + "）仍残留存活！");
        }
    }

    @Test
    void concurrentPtyAndInteractiveTasksWithSigintAndStopNeverDeadlock() throws Exception {
        Assumptions.assumeFalse(HostOs.isWindows(), "POSIX PTY/SIGINT concurrency test");
        Path workspace = Files.createDirectory(tempDir.resolve("ws-pty"));
        Path logDir = Files.createDirectory(tempDir.resolve("logs-pty"));

        try (CommandTaskManager manager = new CommandTaskManager(logDir, JsonMapper.builder().build());
            ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<Callable<String>> jobs = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                final int idx = i;
                final boolean usePty = (i % 2 == 0);
                jobs.add(() -> {
                    List<String> baseCmd = List.of("python3", "-u", "-c",
                        "import signal, sys, time\n" + "signal.signal(signal.SIGINT, lambda s,f: (print('CAUGHT_SIGINT_"
                            + idx + "', flush=True), sys.exit(0)))\n" + "print('READY_" + idx + "', flush=True)\n"
                            + "line = sys.stdin.readline()\n" + "print('ECHO_' + line.strip(), flush=True)\n"
                            + "time.sleep(30)\n");
                    List<String> cmd = usePty ? CommandPty.wrap(baseCmd).command() : baseCmd;
                    ProcessBuilder pb = new ProcessBuilder(cmd).directory(workspace.toFile()).redirectErrorStream(true);
                    String sid = "s-pty-" + idx;
                    CommandTaskManager.Task task =
                        manager.start(sid, "pty-" + idx, pb, true, 20_000L, null, true, null);
                    CommandInputTool inputTool = new CommandInputTool(manager, sid);

                    long readyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    boolean ready = false;
                    while (System.nanoTime() < readyDeadline) {
                        var chunk = manager.logs(sid, task.taskId(), 0, 4096);
                        if (chunk != null && chunk.text().contains("READY_" + idx)) {
                            ready = true;
                            break;
                        }
                        Thread.sleep(40);
                    }
                    if (!ready) {
                        return "NOT_READY_" + idx;
                    }
                    String writeResp = inputTool.execute(Map.of("taskId", task.taskId(), "text", "ping-" + idx + "\n"));
                    if (writeResp.startsWith("ERROR:")) {
                        manager.stop(sid, task.taskId());
                        return "WRITE_ERR_" + idx + "_" + writeResp;
                    }
                    long echoDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                    boolean echoed = false;
                    while (System.nanoTime() < echoDeadline) {
                        var chunk = manager.logs(sid, task.taskId(), 0, 4096);
                        if (chunk != null && chunk.text().contains("ECHO_ping-" + idx)) {
                            echoed = true;
                            break;
                        }
                        Thread.sleep(40);
                    }
                    if (!echoed) {
                        manager.stop(sid, task.taskId());
                        return "NO_ECHO_" + idx;
                    }
                    inputTool.execute(Map.of("taskId", task.taskId(), "signal", "SIGINT"));
                    long exitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    CommandTaskManager.Task cur = manager.get(sid, task.taskId());
                    while (CommandTaskStatus.active(cur.status()) && System.nanoTime() < exitDeadline) {
                        Thread.sleep(40);
                        cur = manager.get(sid, task.taskId());
                    }
                    if (CommandTaskStatus.active(cur.status())) {
                        manager.stop(sid, task.taskId());
                        return "SIGINT_DID_NOT_STOP_" + idx + "_usePty=" + usePty;
                    }
                    return "OK_" + idx;
                });
            }
            List<Future<String>> futures = pool.invokeAll(jobs, 35, TimeUnit.SECONDS);
            List<String> problems = new ArrayList<>();
            for (int i = 0; i < futures.size(); i++) {
                Future<String> f = futures.get(i);
                if (f.isCancelled()) {
                    problems.add("job-" + i + " TIMED_OUT");
                } else {
                    String res = f.get();
                    if (!res.startsWith("OK_")) {
                        problems.add(res);
                    }
                }
            }
            assertTrue(problems.isEmpty(), "并发 PTY/SIGINT 压测发现问题：" + problems);
        }
    }

    @Test
    void lspClientHandles12ThreadConcurrencyAndAbruptServerCrashWithoutHanging() throws Exception {
        Assumptions.assumeFalse(HostOs.isWindows(), "POSIX mock LSP python server");
        Path workspace = Files.createDirectory(tempDir.resolve("ws-lsp"));
        Path sample = workspace.resolve("Demo.ts");
        Files.writeString(sample, "export function greet(name: string) { return 'hi ' + name; }\n");

        Path mockLsp = workspace.resolve("mock_lsp.py");
        Files.writeString(mockLsp,
            """
                import json, sys, os
                def read_msg():
                    headers = {}
                    while True:
                        line = sys.stdin.buffer.readline()
                        if not line:
                            return None
                        if line in (b'\\r\\n', b'\\n'):
                            break
                        k, _, v = line.decode('utf-8').partition(':')
                        headers[k.strip().lower()] = v.strip()
                    n = int(headers.get('content-length', '0'))
                    if n <= 0:
                        return None
                    return json.loads(sys.stdin.buffer.read(n).decode('utf-8'))

                def send_msg(obj):
                    raw = json.dumps(obj).encode('utf-8')
                    sys.stdout.buffer.write(f'Content-Length: {len(raw)}\\r\\n\\r\\n'.encode('ascii') + raw)
                    sys.stdout.buffer.flush()

                count = 0
                did_open_counts = {}
                while True:
                    msg = read_msg()
                    if msg is None:
                        break
                    mid = msg.get('id')
                    method = msg.get('method')
                    if method == 'initialize':
                        send_msg({'jsonrpc': '2.0', 'id': mid, 'result': {'capabilities': {'hoverProvider': True}}})
                    elif method == 'textDocument/didOpen':
                        uri = msg.get('params', {}).get('textDocument', {}).get('uri', '')
                        did_open_counts[uri] = did_open_counts.get(uri, 0) + 1
                    elif method == 'textDocument/hover':
                        count += 1
                        uri = msg.get('params', {}).get('textDocument', {}).get('uri', '')
                        if did_open_counts.get(uri, 0) != 1:
                            send_msg({'jsonrpc': '2.0', 'id': mid, 'error': {'code': -32602, 'message': f'duplicate didOpen={did_open_counts.get(uri, 0)}'}})
                            continue
                        if msg.get('params', {}).get('position', {}).get('character') == 99:
                            os._exit(137)
                        send_msg({'jsonrpc': '2.0', 'id': mid, 'result': {'contents': {'kind': 'markdown', 'value': f'hover-{count}'}}})
                    elif mid is not None:
                        send_msg({'jsonrpc': '2.0', 'id': mid, 'result': None})
                """);

        try (
            LspClient client =
                LspClient.startProcess(workspace, List.of("python3", mockLsp.toString()), Duration.ofSeconds(10));
            ExecutorService pool = Executors.newFixedThreadPool(12)) {
            List<Callable<String>> calls = new ArrayList<>();
            for (int i = 0; i < 24; i++) {
                calls.add(() -> {
                    JsonNode node = client.hover(sample, "typescript", 0, 16);
                    return node == null ? "" : node.toString();
                });
            }
            List<Future<String>> futures = pool.invokeAll(calls, 15, TimeUnit.SECONDS);
            for (Future<String> f : futures) {
                assertFalse(f.isCancelled(), "并发 LSP hover 不应超时");
                String val = f.get();
                assertNotNull(val);
                assertTrue(val.contains("hover-"), "LSP hover 应返回有效结果：" + val);
            }
            long crashStart = System.nanoTime();
            boolean failedFast = false;
            try {
                client.hover(sample, "typescript", 0, 99);
            } catch (Exception expected) {
                failedFast = true;
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - crashStart);
            assertTrue(failedFast, "LSP 子进程崩溃后请求应明确抛出异常而不是静默返回");
            assertTrue(elapsedMs < 5_000L, "LSP 崩溃后应快速释放等待中的 Future，而非挂死，耗时=" + elapsedMs + "ms");
        }
    }
}
