package com.pilot.server.acp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.tool.command.TerminalCommandPolicy;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.server.acp.AcpSessionBridge.TerminalCreateRequest;
import com.pilot.server.acp.AcpSessionBridge.TerminalExitStatus;
import com.pilot.server.acp.AcpSessionBridge.TerminalOutput;

/**
 * 跨平台 ACP 受控终端生命周期管理器。
 * 负责命令安全策略校验、环境变量清洗、沙箱包装、带上限的合并输出采集以及会话/服务退出时的进程树回收。
 */
class AcpTerminalManager implements AutoCloseable {

    private static final Set<String> WINDOWS_BUILTINS =
        Set.of("echo", "dir", "type", "set", "ver", "cd", "cls", "copy", "del", "mkdir", "rmdir"); // Windows cmd.exe 内置命令集合

    private final PrintStream err; // stderr 诊断输出流
    private final BooleanSupplier sandboxEnabled; // 可选沙箱开关覆写
    private final Map<String, ManagedTerminal> terminals = new ConcurrentHashMap<>(); // 活跃终端表
    private final AtomicLong terminalSeq = new AtomicLong(); // 终端标识递增序号
    private final AtomicBoolean closed = new AtomicBoolean(); // 关闭幂等标记

    AcpTerminalManager(PrintStream err, BooleanSupplier sandboxEnabled) {
        this.err = err;
        this.sandboxEnabled = sandboxEnabled;
    }

    /** 启动前核对命令和工作目录，启动后凭终端 ID 取输出、等退出。 */
    String createTerminal(String sessionId, Path workspace, TerminalCreateRequest request) throws IOException {
        Checks.isTrue(!closed.get(),
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INTERNAL, "ACP bridge is closed"));
        Path root = AcpLocalSessionBridge.canonicalRoot(workspace);
        Path workDir = (request.cwd() == null || request.cwd().isBlank()) ? root
            : AcpLocalSessionBridge.resolveWorkspacePath(workspace, request.cwd(), false);
        Checks.isTrue(Files.isDirectory(workDir), () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
            "Terminal cwd is not a directory: " + workDir));

        // 校验终端命令安全策略并按当前操作系统构建执行命令行
        String policyError =
            TerminalCommandPolicy.validate(root, workDir, request.command(), request.args(), request.env());
        Checks.isTrue(policyError == null,
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_WORKSPACE_VIOLATION, policyError));
        int limit = clampOutputLimit(request.outputByteLimit());
        List<String> commandLine = buildCommandLine(request.command(), request.args());
        OsSandbox.Launch sandbox = OsSandbox.wrap(commandLine, root, List.of(), resolveSandboxMode(), workDir);
        Checks.isTrue(!sandbox.command().isEmpty(),
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_WORKSPACE_VIOLATION, sandbox.label()));

        // 清洗继承环境变量并合并请求显式注入项后启动子进程
        ProcessBuilder builder = new ProcessBuilder(sandbox.command());
        builder.directory(workDir.toFile());
        builder.redirectErrorStream(true);
        Map<String, String> inherited = EnvironmentSanitizer.defaults().inherit(builder.environment());
        builder.environment().clear();
        builder.environment().putAll(inherited);
        if (request.env() != null && !request.env().isEmpty()) {
            builder.environment().putAll(request.env());
        }
        Process process;
        try {
            process = builder.start();
        } catch (IOException | RuntimeException e) {
            // 进程没能启动，就不会触发退出回调，临时文件得在这里清理。
            sandbox.cleanup();
            throw e;
        }
        sandbox.cleanupOnExit(process);
        process.getOutputStream().close();

        String terminalId = "term-" + terminalSeq.incrementAndGet();
        ManagedTerminal managed = new ManagedTerminal(terminalId, sessionId, process, limit, err);
        terminals.put(terminalId, managed);
        managed.startReader();
        // 创建期间可能恰好关了服务，刚登记的进程也不能留下来。
        if (closed.get()) {
            releaseTerminal(sessionId, terminalId);
            throw new AcpProtocol.RpcException(AcpProtocol.ERR_INTERNAL,
                "ACP bridge closed during terminal creation");
        }
        return terminalId;
    }

    TerminalOutput terminalOutput(String sessionId, String terminalId) {
        return requireTerminal(sessionId, terminalId).snapshot();
    }

    TerminalExitStatus waitForTerminalExit(String sessionId, String terminalId, long timeoutMs) {
        return requireTerminal(sessionId, terminalId).awaitExit(timeoutMs);
    }

    void killTerminal(String sessionId, String terminalId) {
        requireTerminal(sessionId, terminalId).kill();
    }

    void releaseTerminal(String sessionId, String terminalId) {
        ManagedTerminal managed = requireTerminal(sessionId, terminalId);
        terminals.remove(terminalId, managed);
        managed.release();
    }

    /** 一个会话可以开多个终端，结束时只收回自己开的那些。 */
    void releaseSessionTerminals(String sessionId) {
        if (sessionId == null) {
            return;
        }
        // 先找全，再从共享的终端表里逐个摘掉。
        List<ManagedTerminal> owned = new ArrayList<>();
        terminals.values().forEach(term -> {
            if (sessionId.equals(term.sessionId)) {
                owned.add(term);
            }
        });
        for (ManagedTerminal term : owned) {
            terminals.remove(term.terminalId, term);
            term.release();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        List<ManagedTerminal> snapshot = new ArrayList<>(terminals.values());
        terminals.clear();
        for (ManagedTerminal term : snapshot) {
            term.release();
        }
    }

    /** 要求启用沙箱时，已有的限制继续用，没开才按工作区可写处理。 */
    private SandboxMode resolveSandboxMode() {
        Boolean sandboxOverride = sandboxEnabled == null ? null : sandboxEnabled.getAsBoolean();
        if (sandboxOverride == null) {
            return OsSandbox.currentMode();
        }
        if (sandboxOverride) {
            return OsSandbox.currentMode().sandboxed() ? OsSandbox.currentMode() : SandboxMode.WORKSPACE_WRITE;
        }
        return SandboxMode.DANGER_FULL_ACCESS;
    }

    /** 请求带了会话 ID 时要核对归属，避免从别的会话取走输出。 */
    private ManagedTerminal requireTerminal(String sessionId, String terminalId) {
        String key = Checks.isNotBlank(terminalId,
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "Missing terminalId"));
        ManagedTerminal managed = terminals.get(key);
        Checks.isNotNull(managed,
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_RESOURCE_NOT_FOUND, "Unknown terminalId: " + key));
        if (sessionId != null && !sessionId.isBlank() && managed.sessionId != null
            && !sessionId.equals(managed.sessionId)) {
            throw new AcpProtocol.RpcException(AcpProtocol.ERR_RESOURCE_NOT_FOUND,
                "Terminal does not belong to session: " + key);
        }
        return managed;
    }

    private static int clampOutputLimit(int requested) {
        if (requested <= 0) {
            return AcpSessionBridge.DEFAULT_TERMINAL_OUTPUT_LIMIT;
        }
        return Math.min(requested, AcpSessionBridge.MAX_TERMINAL_OUTPUT_LIMIT);
    }

    /** 传整行命令和把参数分开传，启动方式不同。 */
    private static List<String> buildCommandLine(String command, List<String> args) {
        String trimmed = Checks.isNotBlank(command,
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "Terminal command must not be blank"));
        // 整行字符串可能包含管道等语法，交给系统命令行解释。
        if (args == null || args.isEmpty()) {
            return ProcessSupport.shell(trimmed);
        }
        // Windows 的内置命令没有单独的可执行文件，得通过 cmd 调用。
        if (HostOs.isWindows() && WINDOWS_BUILTINS.contains(trimmed.toLowerCase(Locale.ROOT))) {
            List<String> cmd = new ArrayList<>(args.size() + 3);
            cmd.add("cmd.exe");
            cmd.add("/c");
            cmd.add(trimmed);
            cmd.addAll(args);
            return cmd;
        }
        // 其余情况逐项传参，带空格的路径仍是一个参数。
        List<String> direct = new ArrayList<>(args.size() + 1);
        direct.add(trimmed);
        direct.addAll(args);
        return direct;
    }

    /** 单个受管子进程终端：带容量上限的合并输出缓冲与彻底的进程树回收。 */
    private static class ManagedTerminal {

        private final String terminalId; // 终端唯一标识
        private final String sessionId; // 归属会话标识（可为空）
        private final Process process; // 受管子进程句柄
        private final int outputByteLimit; // 输出字节缓冲上限
        private final PrintStream err; // stderr 诊断输出流
        private final Object bufferLock = new Object(); // 输出缓冲并发锁
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(4096); // 合并输出字节缓冲
        private final CountDownLatch completed = new CountDownLatch(1); // 进程与输出排空完成信号
        private boolean truncated; // 输出是否因超限被截断
        private volatile TerminalExitStatus exitStatus; // 进程退出状态快照

        private ManagedTerminal(String terminalId, String sessionId, Process process, int outputByteLimit,
            PrintStream err) {
            this.terminalId = terminalId;
            this.sessionId = sessionId;
            this.process = process;
            this.outputByteLimit = outputByteLimit;
            this.err = err;
        }

        private void startReader() {
            Thread.ofVirtual().name("pilot-acp-term-" + terminalId).start(this::drainOutput);
        }

        /** 即使输出已达到保留上限也继续读，管道写满会卡住子进程。 */
        private void drainOutput() {
            try (InputStream stream = process.getInputStream()) {
                byte[] chunk = new byte[4096];
                int n;
                while ((n = stream.read(chunk)) != -1) {
                    appendBounded(chunk, n);
                }
            } catch (IOException e) {
                if (err != null && process.isAlive()) {
                    err.println("[pilot-acp] terminal " + terminalId + " read error: " + e.getMessage());
                }
            } finally {
                // 先记下退出状态，再唤醒等结果的线程。
                recordExit();
                completed.countDown();
            }
        }

        /** 只保留开头能放下的字节，多出的部分丢弃并标记为截断。 */
        private void appendBounded(byte[] chunk, int length) {
            synchronized (bufferLock) {
                int remaining = outputByteLimit - buffer.size();
                if (remaining > 0) {
                    buffer.write(chunk, 0, Math.min(length, remaining));
                }
                if (length > remaining) {
                    truncated = true;
                }
            }
        }

        private void recordExit() {
            try {
                int code = process.waitFor();
                exitStatus = new TerminalExitStatus(code, null);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                exitStatus = new TerminalExitStatus(-1, "INTERRUPTED");
            }
        }

        /** 进程退出时最后一段输出可能还在管道里，给读取线程一点收尾时间。 */
        private TerminalOutput snapshot() {
            if (!process.isAlive()) {
                awaitCompletionQuietly(100L);
            }
            byte[] copy;
            boolean wasTruncated;
            synchronized (bufferLock) {
                copy = buffer.toByteArray();
                wasTruncated = truncated;
            }
            return new TerminalOutput(ProcessSupport.decode(copy), wasTruncated, exitStatus);
        }

        /** 等到超时就把当前状态交回去，没有退出码不代表进程失败。 */
        private TerminalExitStatus awaitExit(long timeoutMs) {
            long bounded = timeoutMs <= 0 ? 30_000L : Math.min(timeoutMs, 120_000L);
            awaitCompletionQuietly(bounded);
            return exitStatus;
        }

        private void awaitCompletionQuietly(long timeoutMs) {
            try {
                completed.await(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void kill() {
            if (process.isAlive()) {
                ProcessSupport.terminateGracefully(process, Duration.ofMillis(200));
            }
            awaitCompletionQuietly(500L);
        }

        /** 先停进程再清缓冲区，避免边释放边写入。 */
        private void release() {
            kill();
            synchronized (bufferLock) {
                buffer.reset();
            }
        }
    }
}
