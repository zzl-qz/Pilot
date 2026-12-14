package com.pilot.server.acp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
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
import java.util.stream.Stream;

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.tool.command.TerminalCommandPolicy;
import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;

/**
 * ACP 会话与本地工作区能力桥接层。
 *
 * <p>抽象 Prompt 执行、受工作区边界约束的文件读写/列目录以及跨平台受控终端生命周期，
 * 保证所有路径先归一化再校验真实路径边界，且关闭时彻底清理全部子进程。
 */
public interface AcpSessionBridge extends AutoCloseable {
    String STOP_END_TURN = "end_turn";
    String STOP_CANCELLED = "cancelled";
    int DEFAULT_TERMINAL_OUTPUT_LIMIT = 256 * 1024;
    int MAX_TERMINAL_OUTPUT_LIMIT = 2 * 1024 * 1024;
    int MAX_TEXT_FILE_BYTES = 4 * 1024 * 1024;
    int MAX_DIRECTORY_ENTRIES = 1000;

    record PermissionOption(String optionId, String name, String kind) {
    }

    record PermissionRequest(String toolCallId, String title, String kind, List<PermissionOption> options) {
    }

    record PermissionDecision(boolean approved, String optionId, boolean cancelled) {
    }

    @FunctionalInterface
    interface PermissionRequester {
        PermissionDecision request(PermissionRequest request);
    }

    interface UpdateEmitter {
        void messageChunk(String text);

        void toolCall(String toolCallId, String title, String kind, String status, Map<String, Object> rawInput);

        void toolCallUpdate(String toolCallId, String status, String textOutput);
    }

    record PromptContext(String sessionId, Path workspace, String promptText, JsonNode rawPrompt,
        BooleanSupplier cancelled, UpdateEmitter updates, PermissionRequester permissions) {
    }

    record PromptResult(String stopReason) {
    }

    @FunctionalInterface
    interface PromptExecutor {
        PromptResult execute(PromptContext context) throws Exception;
    }

    record DirectoryEntry(String name, String path, String type, long size) {
    }

    record DirectoryListing(List<DirectoryEntry> entries, boolean truncated) {
    }

    record TerminalCreateRequest(String command, List<String> args, String cwd, Map<String, String> env,
        int outputByteLimit) {
    }

    record TerminalExitStatus(Integer exitCode, String signal) {
    }

    record TerminalOutput(String output, boolean truncated, TerminalExitStatus exitStatus) {
    }

    PromptResult executePrompt(PromptContext context) throws Exception;

    String readTextFile(Path workspace, String rawPath, Integer line, Integer limit) throws IOException;

    int writeTextFile(Path workspace, String rawPath, String content) throws IOException;

    DirectoryListing listDirectory(Path workspace, String rawPath) throws IOException;

    String createTerminal(String sessionId, Path workspace, TerminalCreateRequest request) throws IOException;

    TerminalOutput terminalOutput(String sessionId, String terminalId);

    TerminalExitStatus waitForTerminalExit(String sessionId, String terminalId, long timeoutMs);

    void killTerminal(String sessionId, String terminalId);

    void releaseTerminal(String sessionId, String terminalId);

    void releaseSessionTerminals(String sessionId);

    @Override
    void close();

    static AcpSessionBridge local(PrintStream err) {
        return new LocalBridge(err, LocalBridge::defaultPrompt, null);
    }

    static AcpSessionBridge local(PrintStream err, PromptExecutor promptExecutor) {
        return local(err, promptExecutor, null);
    }

    static AcpSessionBridge local(PrintStream err, PromptExecutor promptExecutor, BooleanSupplier sandboxEnabled) {
        PromptExecutor effective = promptExecutor == null ? LocalBridge::defaultPrompt : promptExecutor;
        return new LocalBridge(err, effective, sandboxEnabled);
    }

    /**
     * 校验路径严格落在 {@code workspace} 内：先通过 {@code Path.normalize().startsWith(workspace)}
     * 阻断路径穿越，再用 {@link PathValidator} 拦截符号链接逃逸与受保护目录写入。
     */
    static Path resolveWorkspacePath(Path workspace, String rawPath, boolean writable) {
        Checks.isNotNull(workspace,
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "Missing workspace"));
        Path root = canonicalRoot(workspace);
        String trimmed = Checks.isNotBlank(rawPath,
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "Path must not be blank"));
        Path given;
        try {
            given = root.getFileSystem().getPath(trimmed);
        } catch (InvalidPathException e) {
            throw new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "Invalid path: " + trimmed);
        }
        Path normalized = (given.isAbsolute() ? given : root.resolve(given)).normalize();
        Checks.isTrue(normalized.startsWith(root),
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_WORKSPACE_VIOLATION,
                "Path escapes workspace: " + trimmed));
        try {
            PathValidator validator = new PathValidator(root);
            return writable ? validator.resolveWritable(trimmed) : validator.resolve(trimmed);
        } catch (WorkspaceViolationException e) {
            throw new AcpProtocol.RpcException(AcpProtocol.ERR_WORKSPACE_VIOLATION, e.getMessage());
        } catch (IllegalArgumentException e) {
            throw new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, e.getMessage());
        }
    }

    private static Path canonicalRoot(Path workspace) {
        Path absolute = workspace.toAbsolutePath().normalize();
        try {
            return absolute.toRealPath();
        } catch (IOException e) {
            throw new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
                "Workspace directory is not accessible: " + absolute);
        }
    }

    /** 默认本地桥接实现：提供安全文件读写、跨平台终端管理与可插拔 Prompt 执行。 */
    final class LocalBridge implements AcpSessionBridge {
        private static final Set<String> WINDOWS_BUILTINS =
            Set.of("echo", "dir", "type", "set", "ver", "cd", "cls", "copy", "del", "mkdir", "rmdir");

        private final PrintStream err;
        private final PromptExecutor promptExecutor;
        private final BooleanSupplier sandboxEnabled;
        private final Map<String, ManagedTerminal> terminals = new ConcurrentHashMap<>();
        private final AtomicLong terminalSeq = new AtomicLong();
        private final AtomicBoolean closed = new AtomicBoolean();

        private LocalBridge(PrintStream err, PromptExecutor promptExecutor, BooleanSupplier sandboxEnabled) {
            this.err = err;
            this.promptExecutor = promptExecutor;
            this.sandboxEnabled = sandboxEnabled;
        }

        @Override
        public PromptResult executePrompt(PromptContext context) throws Exception {
            if (context.cancelled().getAsBoolean()) {
                return new PromptResult(STOP_CANCELLED);
            }
            return promptExecutor.execute(context);
        }

        private static PromptResult defaultPrompt(PromptContext context) {
            if (context.cancelled().getAsBoolean()) {
                return new PromptResult(STOP_CANCELLED);
            }
            String callId = "inspect-" + context.sessionId();
            context.updates().toolCall(callId, "Inspect workspace", "read", "in_progress",
                Map.of("workspace", context.workspace().toString()));
            String workspaceName = context.workspace().getFileName() == null ? context.workspace().toString()
                : context.workspace().getFileName().toString();
            context.updates().toolCallUpdate(callId, "completed", "Workspace ready: " + workspaceName);
            if (context.cancelled().getAsBoolean()) {
                return new PromptResult(STOP_CANCELLED);
            }
            String reply = "Pilot ACP session [" + context.sessionId() + "] received prompt in " + workspaceName + ": "
                + context.promptText();
            context.updates().messageChunk(reply);
            return new PromptResult(STOP_END_TURN);
        }

        @Override
        public String readTextFile(Path workspace, String rawPath, Integer line, Integer limit) throws IOException {
            Path target = resolveWorkspacePath(workspace, rawPath, false);
            Checks.isTrue(Files.exists(target),
                () -> new AcpProtocol.RpcException(AcpProtocol.ERR_RESOURCE_NOT_FOUND, "File not found: " + rawPath));
            Checks.isTrue(Files.isRegularFile(target),
                () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "Path is not a file: " + rawPath));
            long size = Files.size(target);
            Checks.isTrue(size <= MAX_TEXT_FILE_BYTES,
                () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
                    "File exceeds max text size (" + MAX_TEXT_FILE_BYTES + " bytes): " + rawPath));
            String content = Files.readString(target, StandardCharsets.UTF_8);
            return sliceLines(content, line, limit);
        }

        private static String sliceLines(String content, Integer line, Integer limit) {
            if (line == null && limit == null) {
                return content;
            }
            int startLine = line == null ? 1 : line;
            Checks.isTrue(startLine >= 1,
                () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "line must be >= 1"));
            int maxLines = limit == null ? Integer.MAX_VALUE : limit;
            Checks.isTrue(maxLines >= 0,
                () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "limit must be >= 0"));
            String[] lines = content.split("\\R", -1);
            int startIndex = Math.min(startLine - 1, lines.length);
            int endIndex = (int)Math.min(lines.length, (long)startIndex + maxLines);
            StringBuilder out = new StringBuilder();
            for (int i = startIndex; i < endIndex; i++) {
                if (i > startIndex) {
                    out.append('\n');
                }
                out.append(lines[i]);
            }
            return out.toString();
        }

        @Override
        public int writeTextFile(Path workspace, String rawPath, String content) throws IOException {
            Path target = resolveWorkspacePath(workspace, rawPath, true);
            byte[] bytes = (content == null ? "" : content).getBytes(StandardCharsets.UTF_8);
            Checks.isTrue(bytes.length <= MAX_TEXT_FILE_BYTES,
                () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
                    "Content exceeds max text size (" + MAX_TEXT_FILE_BYTES + " bytes)"));
            Path parent = target.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            Files.write(target, bytes);
            return bytes.length;
        }

        @Override
        public DirectoryListing listDirectory(Path workspace, String rawPath) throws IOException {
            Path root = canonicalRoot(workspace);
            String effective = (rawPath == null || rawPath.isBlank()) ? "." : rawPath;
            Path dir = resolveWorkspacePath(root, effective, false);
            Checks.isTrue(Files.exists(dir), () -> new AcpProtocol.RpcException(AcpProtocol.ERR_RESOURCE_NOT_FOUND,
                "Directory not found: " + effective));
            Checks.isTrue(Files.isDirectory(dir), () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
                "Path is not a directory: " + effective));
            List<DirectoryEntry> entries = new ArrayList<>();
            boolean truncated = false;
            try (Stream<Path> stream = Files.list(dir)) {
                List<Path> sorted = stream.sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
                for (Path entry : sorted) {
                    if (entries.size() >= MAX_DIRECTORY_ENTRIES) {
                        truncated = true;
                        break;
                    }
                    entries.add(toDirectoryEntry(root, entry));
                }
            }
            return new DirectoryListing(List.copyOf(entries), truncated);
        }

        private DirectoryEntry toDirectoryEntry(Path root, Path entry) {
            String name = entry.getFileName().toString();
            String relative = root.relativize(entry).toString().replace('\\', '/');
            String type = Files.isDirectory(entry) ? "directory" : (Files.isSymbolicLink(entry) ? "symlink" : "file");
            long size = 0L;
            if ("file".equals(type)) {
                try {
                    size = Files.size(entry);
                } catch (IOException e) {
                    logErr("Failed to read file size for " + entry + ": " + e.getMessage());
                }
            }
            return new DirectoryEntry(name, relative, type, size);
        }

        @Override
        public String createTerminal(String sessionId, Path workspace, TerminalCreateRequest request)
            throws IOException {
            Checks.isTrue(!closed.get(),
                () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INTERNAL, "ACP bridge is closed"));
            Path root = canonicalRoot(workspace);
            Path workDir = (request.cwd() == null || request.cwd().isBlank()) ? root
                : resolveWorkspacePath(workspace, request.cwd(), false);
            Checks.isTrue(Files.isDirectory(workDir), () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
                "Terminal cwd is not a directory: " + workDir));
            String policyError =
                TerminalCommandPolicy.validate(root, workDir, request.command(), request.args(), request.env());
            Checks.isTrue(policyError == null,
                () -> new AcpProtocol.RpcException(AcpProtocol.ERR_WORKSPACE_VIOLATION, policyError));
            int limit = clampOutputLimit(request.outputByteLimit());
            List<String> commandLine = buildCommandLine(request.command(), request.args());
            Boolean sandboxOverride = sandboxEnabled == null ? null : sandboxEnabled.getAsBoolean();
            SandboxMode mode = sandboxOverride == null ? OsSandbox.currentMode()
                : sandboxOverride
                    ? (OsSandbox.currentMode().sandboxed() ? OsSandbox.currentMode() : SandboxMode.WORKSPACE_WRITE)
                    : SandboxMode.DANGER_FULL_ACCESS;
            OsSandbox.Launch sandbox = OsSandbox.wrap(commandLine, root, List.of(), mode);
            Checks.isTrue(!sandbox.command().isEmpty(),
                () -> new AcpProtocol.RpcException(AcpProtocol.ERR_WORKSPACE_VIOLATION, sandbox.label()));
            ProcessBuilder builder = new ProcessBuilder(sandbox.command());
            builder.directory(workDir.toFile());
            builder.redirectErrorStream(true);
            Map<String, String> inherited = EnvironmentSanitizer.defaults().inherit(builder.environment());
            builder.environment().clear();
            builder.environment().putAll(inherited);
            if (request.env() != null && !request.env().isEmpty()) {
                builder.environment().putAll(request.env());
            }
            Process process = builder.start();
            process.getOutputStream().close();
            String terminalId = "term-" + terminalSeq.incrementAndGet();
            ManagedTerminal managed = new ManagedTerminal(terminalId, sessionId, process, limit, err);
            terminals.put(terminalId, managed);
            managed.startReader();
            if (closed.get()) {
                releaseTerminal(sessionId, terminalId);
                throw new AcpProtocol.RpcException(AcpProtocol.ERR_INTERNAL,
                    "ACP bridge closed during terminal creation");
            }
            return terminalId;
        }

        private static int clampOutputLimit(int requested) {
            if (requested <= 0) {
                return DEFAULT_TERMINAL_OUTPUT_LIMIT;
            }
            return Math.min(requested, MAX_TERMINAL_OUTPUT_LIMIT);
        }

        private static List<String> buildCommandLine(String command, List<String> args) {
            String trimmed =
                Checks.isNotBlank(command, () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
                    "Terminal command must not be blank"));
            if (args == null || args.isEmpty()) {
                return ProcessSupport.shell(trimmed);
            }
            if (HostOs.isWindows() && WINDOWS_BUILTINS.contains(trimmed.toLowerCase(Locale.ROOT))) {
                List<String> cmd = new ArrayList<>(args.size() + 3);
                cmd.add("cmd.exe");
                cmd.add("/c");
                cmd.add(trimmed);
                cmd.addAll(args);
                return cmd;
            }
            List<String> direct = new ArrayList<>(args.size() + 1);
            direct.add(trimmed);
            direct.addAll(args);
            return direct;
        }

        @Override
        public TerminalOutput terminalOutput(String sessionId, String terminalId) {
            ManagedTerminal managed = requireTerminal(sessionId, terminalId);
            return managed.snapshot();
        }

        @Override
        public TerminalExitStatus waitForTerminalExit(String sessionId, String terminalId, long timeoutMs) {
            ManagedTerminal managed = requireTerminal(sessionId, terminalId);
            return managed.awaitExit(timeoutMs);
        }

        @Override
        public void killTerminal(String sessionId, String terminalId) {
            ManagedTerminal managed = requireTerminal(sessionId, terminalId);
            managed.kill();
        }

        @Override
        public void releaseTerminal(String sessionId, String terminalId) {
            ManagedTerminal managed = requireTerminal(sessionId, terminalId);
            terminals.remove(terminalId, managed);
            managed.release();
        }

        @Override
        public void releaseSessionTerminals(String sessionId) {
            if (sessionId == null) {
                return;
            }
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
            if (promptExecutor instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Exception e) {
                    logErr("Failed to close prompt executor: " + e.getMessage());
                }
            }
        }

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

        private void logErr(String message) {
            if (err != null) {
                err.println("[pilot-acp] " + message);
            }
        }
    }

    /** 单个受管子进程终端：带容量上限的合并输出缓冲与彻底的进程树回收。 */
    final class ManagedTerminal {
        private final String terminalId;
        private final String sessionId;
        private final Process process;
        private final int outputByteLimit;
        private final PrintStream err;
        private final Object bufferLock = new Object();
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(4096);
        private final CountDownLatch completed = new CountDownLatch(1);
        private boolean truncated;
        private volatile TerminalExitStatus exitStatus;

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
                recordExit();
                completed.countDown();
            }
        }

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

        private void release() {
            kill();
            synchronized (bufferLock) {
                buffer.reset();
            }
        }
    }

    static Map<String, Object> formatEntry(DirectoryEntry entry) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("name", entry.name());
        map.put("path", entry.path());
        map.put("type", entry.type());
        if ("file".equals(entry.type())) {
            map.put("size", entry.size());
        }
        return map;
    }
}
