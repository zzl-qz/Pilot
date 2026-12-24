package com.pilot.server.acp;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;

/**
 * 默认本地 ACP 会话桥接实现。
 * 负责工作区边界校验、受控文本文件读写与列目录、可插拔 Prompt 执行，并将终端进程管理委托给 {@link AcpTerminalManager}。
 */
class AcpLocalSessionBridge implements AcpSessionBridge {

    private final PrintStream err; // stderr 诊断输出流（绝不写入 stdout 协议流）
    private final PromptExecutor promptExecutor; // Prompt 轮次执行器
    private final AcpTerminalManager terminalManager; // 跨平台受控终端进程管理器
    private final AtomicBoolean closed = new AtomicBoolean(); // 关闭幂等标记

    AcpLocalSessionBridge(PrintStream err, PromptExecutor promptExecutor, BooleanSupplier sandboxEnabled) {
        this.err = err;
        this.promptExecutor = Checks.isNotNull(promptExecutor, "promptExecutor 不能为空");
        this.terminalManager = new AcpTerminalManager(err, sandboxEnabled);
    }

    @Override
    public PromptResult executePrompt(PromptContext context) throws Exception {
        if (context.cancelled().getAsBoolean()) {
            return new PromptResult(STOP_CANCELLED);
        }
        return promptExecutor.execute(context);
    }

    /** 即使只取几行也要先检查整个文件大小，因为下面会把全文读进来。 */
    @Override
    public String readTextFile(Path workspace, String rawPath, Integer line, Integer limit) throws IOException {
        Path target = resolveWorkspacePath(workspace, rawPath, false);
        Checks.isTrue(Files.exists(target),
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_RESOURCE_NOT_FOUND, "File not found: " + rawPath));
        Checks.isTrue(Files.isRegularFile(target),
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "Path is not a file: " + rawPath));
        long size = Files.size(target);
        Checks.isTrue(size <= MAX_TEXT_FILE_BYTES, () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
            "File exceeds max text size (" + MAX_TEXT_FILE_BYTES + " bytes): " + rawPath));
        String content = Files.readString(target, StandardCharsets.UTF_8);
        return sliceLines(content, line, limit);
    }

    /** 限制和返回值都按写入磁盘的字节数算，中文字符不能按一个字节算。 */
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

    /** 每次只列一层，目录太大时告诉编辑器还有内容没列出。 */
    @Override
    public DirectoryListing listDirectory(Path workspace, String rawPath) throws IOException {
        Path root = canonicalRoot(workspace);
        String effective = (rawPath == null || rawPath.isBlank()) ? "." : rawPath;
        Path dir = resolveWorkspacePath(root, effective, false);
        Checks.isTrue(Files.exists(dir), () -> new AcpProtocol.RpcException(AcpProtocol.ERR_RESOURCE_NOT_FOUND,
            "Directory not found: " + effective));
        Checks.isTrue(Files.isDirectory(dir), () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
            "Path is not a directory: " + effective));
        // 先排好序再取前面一批，同一目录反复打开能看到相同的顺序。
        List<Path> sorted;
        try (Stream<Path> stream = Files.list(dir)) {
            sorted = stream.sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        }
        List<DirectoryEntry> entries = new ArrayList<>();
        boolean truncated = false;
        for (Path entry : sorted) {
            // 真有下一项才标记截断，刚好达到上限也算列完了。
            if (entries.size() >= MAX_DIRECTORY_ENTRIES) {
                truncated = true;
                break;
            }
            entries.add(toDirectoryEntry(root, entry));
        }
        return new DirectoryListing(List.copyOf(entries), truncated);
    }

    @Override
    public String createTerminal(String sessionId, Path workspace, TerminalCreateRequest request) throws IOException {
        return terminalManager.createTerminal(sessionId, workspace, request);
    }

    @Override
    public TerminalOutput terminalOutput(String sessionId, String terminalId) {
        return terminalManager.terminalOutput(sessionId, terminalId);
    }

    @Override
    public TerminalExitStatus waitForTerminalExit(String sessionId, String terminalId, long timeoutMs) {
        return terminalManager.waitForTerminalExit(sessionId, terminalId, timeoutMs);
    }

    @Override
    public void killTerminal(String sessionId, String terminalId) {
        terminalManager.killTerminal(sessionId, terminalId);
    }

    @Override
    public void releaseTerminal(String sessionId, String terminalId) {
        terminalManager.releaseTerminal(sessionId, terminalId);
    }

    @Override
    public void releaseSessionTerminals(String sessionId) {
        terminalManager.releaseSessionTerminals(sessionId);
    }

    /** 同一个会话可能从正常结束和进程退出两处关闭，只清理一次。 */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        terminalManager.close();
        if (!(promptExecutor instanceof AutoCloseable closeable)) return;
        try {
            closeable.close();
        } catch (Exception e) {
            logErr("Failed to close prompt executor: " + e.getMessage());
        }
    }

    /** 没配模型时回显收到的问题，方便确认编辑器和工作区已经连通。 */
    static PromptResult defaultPrompt(PromptContext context) {
        if (context.cancelled().getAsBoolean()) {
            return new PromptResult(STOP_CANCELLED);
        }
        String callId = "inspect-" + context.sessionId();
        context.updates().toolCall(callId, "Inspect workspace", "read", "in_progress",
            Map.of("workspace", context.workspace().toString()));
        String workspaceName = context.workspace().getFileName() == null ? context.workspace().toString()
            : context.workspace().getFileName().toString();
        context.updates().toolCallUpdate(callId, "completed", "Workspace ready: " + workspaceName);
        // 报告工作区就绪期间也可能收到取消消息。
        if (context.cancelled().getAsBoolean()) {
            return new PromptResult(STOP_CANCELLED);
        }
        String reply = "Pilot ACP session [" + context.sessionId() + "] received prompt in " + workspaceName + ": "
            + context.promptText();
        context.updates().messageChunk(reply);
        return new PromptResult(STOP_END_TURN);
    }

    /** 读和写都要限制在工作区内，写入还要检查目标是否允许改动。 */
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
        // 先用规范化前缀阻断路径穿越，再交由 PathValidator 拦截符号链接逃逸与受保护目录
        Path normalized = (given.isAbsolute() ? given : root.resolve(given)).normalize();
        Checks.isTrue(normalized.startsWith(root), () -> new AcpProtocol.RpcException(
            AcpProtocol.ERR_WORKSPACE_VIOLATION, "Path escapes workspace: " + trimmed));
        try {
            PathValidator validator = new PathValidator(root);
            return writable ? validator.resolveWritable(trimmed) : validator.resolve(trimmed);
        } catch (WorkspaceViolationException e) {
            throw new AcpProtocol.RpcException(AcpProtocol.ERR_WORKSPACE_VIOLATION, e.getMessage());
        } catch (IllegalArgumentException e) {
            throw new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, e.getMessage());
        }
    }

    /** 后续都拿真实目录做比较，工作区本身也可能是个链接。 */
    static Path canonicalRoot(Path workspace) {
        Path absolute = workspace.toAbsolutePath().normalize();
        try {
            return absolute.toRealPath();
        } catch (IOException e) {
            throw new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
                "Workspace directory is not accessible: " + absolute);
        }
    }

    /** 编辑器按第 1 行开始计数，超出末尾就返回空文本。 */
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
        // 保留结尾换行产生的空行，否则最后一行会消失。
        String[] lines = content.split("\\R", -1);
        int startIndex = Math.min(startLine - 1, lines.length);
        // 没指定行数时上限已是整数最大值，先转成长整数再加起点。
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

    /** 返回相对工作区的路径。拿不到某个文件的大小也要保留这一项。 */
    private DirectoryEntry toDirectoryEntry(Path root, Path entry) {
        String name = entry.getFileName().toString();
        String relative = root.relativize(entry).toString().replace('\\', '/');
        String type = Files.isDirectory(entry) ? "directory" : (Files.isSymbolicLink(entry) ? "symlink" : "file");
        if (!"file".equals(type)) return new DirectoryEntry(name, relative, type, 0L);
        long size = 0L;
        try {
            size = Files.size(entry);
        } catch (IOException e) {
            logErr("Failed to read file size for " + entry + ": " + e.getMessage());
        }
        return new DirectoryEntry(name, relative, type, size);
    }

    private void logErr(String message) {
        if (err != null) {
            err.println("[pilot-acp] " + message);
        }
    }
}
