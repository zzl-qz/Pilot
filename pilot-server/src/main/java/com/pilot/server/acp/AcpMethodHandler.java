package com.pilot.server.acp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import com.pilot.kit.util.Checks;
import com.pilot.server.acp.AcpSessionBridge.DirectoryListing;
import com.pilot.server.acp.AcpSessionBridge.TerminalCreateRequest;

import lombok.Getter;
import tools.jackson.databind.JsonNode;

/**
 * ACP 同步 RPC 方法路由与会话状态注册表。
 * 负责维护会话工作区映射与轮次取消令牌，并处理 initialize、session/*、fs/* 与 terminal/* 同步方法。
 */
class AcpMethodHandler {

    private static final String SERVER_NAME = "pilot"; // 服务端对外声明名称
    private static final String DEFAULT_VERSION = "0.1.0"; // 未打包版本信息时的回退版本号

    private final Path defaultWorkspace; // 默认规范化工作区根目录
    private final AcpSessionBridge bridge; // 本地文件与终端能力桥接器
    private final Consumer<String> onSessionCancelled; // 会话取消时清理在途客户端回调的钩子
    private final Map<String, SessionState> sessions = new ConcurrentHashMap<>(); // 活跃 ACP 会话表
    private final AtomicLong sessionSeq = new AtomicLong(); // 会话标识递增序号

    AcpMethodHandler(Path defaultWorkspace, AcpSessionBridge bridge, Consumer<String> onSessionCancelled) {
        this.defaultWorkspace = Checks.isNotNull(defaultWorkspace, "defaultWorkspace 不能为空");
        this.bridge = Checks.isNotNull(bridge, "bridge 不能为空");
        this.onSessionCancelled = Checks.isNotNull(onSessionCancelled, "onSessionCancelled 不能为空");
    }

    /** 这里处理能直接给出结果的请求，提问和流式回复由服务端另外处理。 */
    Object execute(String method, JsonNode params) throws IOException {
        return switch (method) {
            case "initialize" -> handleInitialize(params);
            case "initialized" -> Map.of();
            case "session/new" -> handleSessionNew(params);
            case "session/load" -> handleSessionLoad(params);
            case "session/cancel" -> handleSessionCancel(params);
            case "fs/read_text_file" -> handleFsRead(params);
            case "fs/write_text_file" -> handleFsWrite(params);
            case "fs/list_directory" -> handleFsList(params);
            // 创建终端和后续读输出、等待、停止是几次独立请求。
            case "terminal/create" -> handleTerminalCreate(params);
            case "terminal/output" -> handleTerminalOutput(params);
            case "terminal/wait_for_exit" -> handleTerminalWait(params);
            case "terminal/kill" -> handleTerminalKill(params);
            case "terminal/release" -> handleTerminalRelease(params);
            default ->
                throw new AcpProtocol.RpcException(AcpProtocol.ERR_METHOD_NOT_FOUND, "Method not found: " + method);
        };
    }

    SessionState requireSession(String sessionId) {
        SessionState session = sessions.get(sessionId);
        return Checks.isNotNull(session,
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_SESSION_NOT_FOUND, "Unknown sessionId: " + sessionId));
    }

    void cancelAllTurns() {
        sessions.values().forEach(SessionState::cancelActiveTurn);
    }

    void releaseAllSessionTerminals() {
        sessions.keySet().forEach(bridge::releaseSessionTerminals);
    }

    static Path resolveWorkspaceRoot(Path defaultWorkspace) {
        Path normalized = Checks.isNotNull(defaultWorkspace, "defaultWorkspace 不能为空").toAbsolutePath().normalize();
        Checks.isTrue(Files.isDirectory(normalized),
            () -> new IllegalArgumentException("Workspace directory does not exist: " + normalized));
        return toRealOrNormalized(normalized);
    }

    /** 客户端报的版本比服务端新时，双方用服务端能理解的最高版本。 */
    private Map<String, Object> handleInitialize(JsonNode params) {
        Integer requested = AcpProtocol.optionalInt(params, "protocolVersion");
        int negotiated = (requested != null && requested >= 1) ? Math.min(requested, AcpProtocol.PROTOCOL_VERSION)
            : AcpProtocol.PROTOCOL_VERSION;
        return AcpPayloads.initializeResult(negotiated, SERVER_NAME, serverVersion());
    }

    /** 工作目录跟会话一起记下，后续文件请求就不用再带目录了。 */
    private Map<String, Object> handleSessionNew(JsonNode params) {
        String rawCwd = AcpProtocol.optionalString(params, "cwd", null);
        Path workspace = resolveSessionCwd(rawCwd);
        String sessionId = "acp-sess-" + sessionSeq.incrementAndGet();
        sessions.put(sessionId, new SessionState(sessionId, workspace));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessionId", sessionId);
        result.put("cwd", workspace.toString());
        return result;
    }

    /** 加载已有会话只认创建时的工作目录。 */
    private Map<String, Object> handleSessionLoad(JsonNode params) {
        String sessionId = AcpProtocol.requireString(params, "sessionId");
        SessionState session = requireSession(sessionId);
        String rawCwd = AcpProtocol.optionalString(params, "cwd", null);
        // 客户端可以省略目录，传了就得核对，不能借加载会话切换项目。
        if (rawCwd != null && !rawCwd.isBlank()) {
            Path resolved = resolveSessionCwd(rawCwd);
            Checks.isTrue(resolved.equals(session.getWorkspace()),
                () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
                    "Session cwd mismatch for " + sessionId));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessionId", session.getSessionId());
        result.put("cwd", session.getWorkspace().toString());
        result.put("loaded", true);
        return result;
    }

    /** 既要让正在跑的任务停下，也得唤醒等用户确认的调用。 */
    private Map<String, Object> handleSessionCancel(JsonNode params) {
        String sessionId = AcpProtocol.requireString(params, "sessionId");
        SessionState session = requireSession(sessionId);
        session.cancelActiveTurn();
        onSessionCancelled.accept(sessionId);
        return Map.of("cancelled", true);
    }

    private Map<String, Object> handleFsRead(JsonNode params) throws IOException {
        Path workspace = workspaceForParams(params);
        String path = AcpProtocol.requireString(params, "path");
        Integer line = AcpProtocol.optionalInt(params, "line");
        Integer limit = AcpProtocol.optionalInt(params, "limit");
        return Map.of("content", bridge.readTextFile(workspace, path, line, limit));
    }

    /** 空字符串可以用来清空文件，缺少 content 则不能按空字符串处理。 */
    private Map<String, Object> handleFsWrite(JsonNode params) throws IOException {
        Path workspace = workspaceForParams(params);
        String path = AcpProtocol.requireString(params, "path");
        Checks.isTrue(params != null && params.has("content") && params.get("content").isTextual(),
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
                "Missing required string parameter: content"));
        return Map.of("writtenBytes", bridge.writeTextFile(workspace, path, params.get("content").asText()));
    }

    private Map<String, Object> handleFsList(JsonNode params) throws IOException {
        Path workspace = workspaceForParams(params);
        String path = AcpProtocol.optionalString(params, "path", ".");
        DirectoryListing listing = bridge.listDirectory(workspace, path);
        List<Map<String, Object>> entries = listing.entries().stream().map(AcpSessionBridge::formatEntry).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("entries", entries);
        result.put("truncated", listing.truncated());
        return result;
    }

    /** 命令和参数分别传下去，路径里有空格也能保留为一个参数。 */
    private Map<String, Object> handleTerminalCreate(JsonNode params) throws IOException {
        String sessionId = AcpProtocol.optionalString(params, "sessionId", null);
        Path workspace = workspaceForParams(params);
        String command = AcpProtocol.requireString(params, "command");
        List<String> args = AcpPayloads.parseStringList(params.get("args"));
        String cwd = AcpProtocol.optionalString(params, "cwd", null);
        Map<String, String> env = AcpPayloads.parseEnvMap(params.get("env"));
        Integer limit = AcpProtocol.optionalInt(params, "outputByteLimit");
        TerminalCreateRequest request =
            new TerminalCreateRequest(command, args, cwd, env, limit == null ? 0 : limit);
        return Map.of("terminalId", bridge.createTerminal(sessionId, workspace, request));
    }

    private Map<String, Object> handleTerminalOutput(JsonNode params) {
        String sessionId = AcpProtocol.optionalString(params, "sessionId", null);
        String terminalId = AcpProtocol.requireString(params, "terminalId");
        return AcpPayloads.terminalOutputResult(bridge.terminalOutput(sessionId, terminalId));
    }

    private Map<String, Object> handleTerminalWait(JsonNode params) {
        String sessionId = AcpProtocol.optionalString(params, "sessionId", null);
        String terminalId = AcpProtocol.requireString(params, "terminalId");
        Integer timeoutMs = AcpProtocol.optionalInt(params, "timeoutMs");
        return AcpPayloads.terminalExitResult(
            bridge.waitForTerminalExit(sessionId, terminalId, timeoutMs == null ? 0L : timeoutMs.longValue()));
    }

    private Map<String, Object> handleTerminalKill(JsonNode params) {
        bridge.killTerminal(AcpProtocol.optionalString(params, "sessionId", null),
            AcpProtocol.requireString(params, "terminalId"));
        return Map.of();
    }

    private Map<String, Object> handleTerminalRelease(JsonNode params) {
        bridge.releaseTerminal(AcpProtocol.optionalString(params, "sessionId", null),
            AcpProtocol.requireString(params, "terminalId"));
        return Map.of();
    }

    /** 有会话时以它打开的目录为准，没带会话才用默认工作区。 */
    private Path workspaceForParams(JsonNode params) {
        String sessionId = AcpProtocol.optionalString(params, "sessionId", null);
        return (sessionId == null || sessionId.isBlank()) ? defaultWorkspace : requireSession(sessionId).getWorkspace();
    }

    /** 编辑器可以直接指定绝对目录，也可以从默认工作区往下选。 */
    private Path resolveSessionCwd(String rawCwd) {
        if (rawCwd == null || rawCwd.isBlank()) {
            return defaultWorkspace;
        }
        Path candidate;
        try {
            Path given = Path.of(rawCwd.strip());
            if (given.isAbsolute()) {
                candidate = given.normalize();
            } else {
                // 相对路径不能用 .. 退到默认目录外面。
                candidate = defaultWorkspace.resolve(given).normalize();
                Checks.isTrue(candidate.startsWith(defaultWorkspace),
                    () -> new AcpProtocol.RpcException(AcpProtocol.ERR_WORKSPACE_VIOLATION,
                        "Relative cwd escapes workspace: " + rawCwd));
            }
        } catch (InvalidPathException e) {
            throw new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "Invalid cwd: " + rawCwd);
        }
        // 新会话只能打开已有目录，拼错路径时不要悄悄建个空项目。
        Checks.isTrue(Files.isDirectory(candidate), () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
            "cwd is not an existing directory: " + candidate));
        return toRealOrNormalized(candidate);
    }

    private static Path toRealOrNormalized(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    private static String serverVersion() {
        Package pkg = AcpServer.class.getPackage();
        String version = pkg == null ? null : pkg.getImplementationVersion();
        return (version == null || version.isBlank()) ? DEFAULT_VERSION : version;
    }

    /** 单个 ACP 会话状态，记录绑定工作区与当前执行轮次的取消令牌。 */
    @Getter
    static class SessionState {

        private final String sessionId; // 会话唯一标识
        private final Path workspace; // 规范化工作区路径
        private final AtomicReference<AtomicBoolean> activeTurn = new AtomicReference<>(); // 当前运行中轮次的取消令牌

        SessionState(String sessionId, Path workspace) {
            this.sessionId = sessionId;
            this.workspace = workspace;
        }

        /** 同一个会话一次只跑一轮，已有任务时返回空，让上层提示正忙。 */
        AtomicBoolean beginTurn() {
            AtomicBoolean token = new AtomicBoolean(false);
            return activeTurn.compareAndSet(null, token) ? token : null;
        }

        void endTurn(AtomicBoolean token) {
            activeTurn.compareAndSet(token, null);
        }

        /** 这里只打取消标记，等原来的任务退出后才能接下一轮。 */
        void cancelActiveTurn() {
            AtomicBoolean token = activeTurn.get();
            if (token != null) {
                token.set(true);
            }
        }
    }
}
