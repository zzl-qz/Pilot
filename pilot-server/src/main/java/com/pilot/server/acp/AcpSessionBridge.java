package com.pilot.server.acp;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import tools.jackson.databind.JsonNode;

/**
 * ACP 会话与本地工作区能力桥接契约。
 * 抽象 Prompt 执行、受工作区边界约束的文件读写/列目录以及跨平台受控终端生命周期，
 * 保证所有路径先归一化再校验真实路径边界，且关闭时彻底清理全部子进程。
 */
public interface AcpSessionBridge extends AutoCloseable {

    String STOP_END_TURN = "end_turn"; // 正常结束当前轮次
    String STOP_CANCELLED = "cancelled"; // 轮次被客户端或权限确认取消
    int DEFAULT_TERMINAL_OUTPUT_LIMIT = 256 * 1024; // 终端输出默认缓冲上限（256 KiB）
    int MAX_TERMINAL_OUTPUT_LIMIT = 2 * 1024 * 1024; // 终端输出最大缓冲上限（2 MiB）
    int MAX_TEXT_FILE_BYTES = 4 * 1024 * 1024; // 单次读写文本文件最大字节数（4 MiB）
    int MAX_DIRECTORY_ENTRIES = 1000; // 单次列目录返回最大条目数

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
        return new AcpLocalSessionBridge(err, AcpLocalSessionBridge::defaultPrompt, null);
    }

    static AcpSessionBridge local(PrintStream err, PromptExecutor promptExecutor) {
        return local(err, promptExecutor, null);
    }

    /** 没有提供模型执行器时用本地回显，终端仍沿用传入的沙箱设置。 */
    static AcpSessionBridge local(PrintStream err, PromptExecutor promptExecutor, BooleanSupplier sandboxEnabled) {
        PromptExecutor effective = promptExecutor == null ? AcpLocalSessionBridge::defaultPrompt : promptExecutor;
        return new AcpLocalSessionBridge(err, effective, sandboxEnabled);
    }

    /** 校验路径严格落在 workspace 内：先阻断路径穿越，再用 PathValidator 拦截符号链接逃逸与受保护目录写入。 */
    static Path resolveWorkspacePath(Path workspace, String rawPath, boolean writable) {
        return AcpLocalSessionBridge.resolveWorkspacePath(workspace, rawPath, writable);
    }

    /** 目录和链接不附带文件大小，免得界面把它们当成空文件。 */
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
