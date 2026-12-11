package com.pilot.server.acp;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 标准 Stdio ACP（Agent Client Protocol）有状态 JSON-RPC 2.0 服务端。
 *
 * <p>主线程专门负责读取 stdin 帧与派发消息，{@code session/prompt} 在独立虚拟线程上运行，
 * 以便 Prompt 执行期间仍能实时接收客户端对 {@code session/request_permission} 的回执
 * 以及 {@code session/cancel} 取消通知，避免双向 RPC 死锁。
 */
public final class AcpServer implements AutoCloseable {
    private static final String SERVER_NAME = "pilot";
    private static final String DEFAULT_VERSION = "0.1.0";
    private static final long DEFAULT_PERMISSION_TIMEOUT_MS = 60_000L;
    private static final long EOF_DRAIN_TIMEOUT_MS = 10_000L;

    private final Path defaultWorkspace;
    private final AcpSessionBridge bridge;
    private final PrintStream err;
    private final ObjectMapper mapper = AcpProtocol.createMapper();
    private final Object writeLock = new Object();
    private final Map<String, SessionState> sessions = new ConcurrentHashMap<>();
    private final Map<String, PendingClientRequest> pendingClientRequests = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Void>> activePrompts = new ConcurrentHashMap<>();
    private final AtomicLong sessionSeq = new AtomicLong();
    private final AtomicLong serverRequestSeq = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ExecutorService promptExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final long permissionTimeoutMs;

    private volatile AcpProtocol.Framing activeFraming = AcpProtocol.Framing.NDJSON;
    private volatile boolean shutdownRequested;
    private volatile boolean eofReached;

    public AcpServer(Path defaultWorkspace, PrintStream err) {
        this(defaultWorkspace, AcpSessionBridge.local(err), err, DEFAULT_PERMISSION_TIMEOUT_MS);
    }

    public AcpServer(Path defaultWorkspace, AcpSessionBridge bridge, PrintStream err) {
        this(defaultWorkspace, bridge, err, DEFAULT_PERMISSION_TIMEOUT_MS);
    }

    public AcpServer(Path defaultWorkspace, AcpSessionBridge bridge, PrintStream err, long permissionTimeoutMs) {
        Path normalized = Objects.requireNonNull(defaultWorkspace, "defaultWorkspace").toAbsolutePath().normalize();
        Checks.isTrue(Files.isDirectory(normalized),
            () -> new IllegalArgumentException("Workspace directory does not exist: " + normalized));
        this.defaultWorkspace = toRealOrNormalized(normalized);
        this.bridge = Objects.requireNonNull(bridge, "bridge");
        this.err = err;
        this.permissionTimeoutMs = permissionTimeoutMs > 0 ? permissionTimeoutMs : DEFAULT_PERMISSION_TIMEOUT_MS;
    }

    /** 阻塞读取 stdio 帧并处理 JSON-RPC 请求与双向回调，直到收到 {@code exit} 或 stdin EOF。 */
    public void serve(InputStream in, OutputStream out) throws IOException {
        BufferedInputStream buffered =
            in instanceof BufferedInputStream existing ? existing : new BufferedInputStream(in);
        try {
            while (!closed.get()) {
                AcpProtocol.Frame frame;
                try {
                    frame = AcpProtocol.readFrame(buffered);
                } catch (AcpProtocol.RpcException e) {
                    writeSafely(out, AcpProtocol.errorResponse(null, e.code(), e.getMessage(), e.data()));
                    continue;
                }
                if (frame == null) {
                    eofReached = true;
                    break;
                }
                activeFraming = frame.framing();
                processFrame(frame.payload(), out);
            }
        } finally {
            eofReached = true;
            failAllPendingClientRequests("ACP input stream closed");
            drainActivePrompts();
            close();
        }
    }

    private void processFrame(byte[] payload, OutputStream out) throws IOException {
        JsonNode message;
        try {
            message = AcpProtocol.parsePayload(mapper, payload);
        } catch (AcpProtocol.RpcException e) {
            writeSafely(out, AcpProtocol.errorResponse(null, e.code(), e.getMessage(), e.data()));
            return;
        }
        if (!message.isObject()) {
            writeSafely(out, AcpProtocol.errorResponse(null, AcpProtocol.ERR_INVALID_REQUEST,
                "JSON-RPC message must be an object", null));
            return;
        }
        JsonNode version = message.get("jsonrpc");
        if (version == null || !AcpProtocol.JSONRPC_VERSION.equals(version.asText(""))) {
            writeSafely(out, AcpProtocol.errorResponse(message.get("id"), AcpProtocol.ERR_INVALID_REQUEST,
                "Unsupported or missing jsonrpc version (expected 2.0)", null));
            return;
        }
        if (AcpProtocol.isResponse(message)) {
            completeClientResponse(message);
            return;
        }
        if (!AcpProtocol.hasMethod(message)) {
            writeSafely(out, AcpProtocol.errorResponse(message.get("id"), AcpProtocol.ERR_INVALID_REQUEST,
                "Missing method in JSON-RPC request", null));
            return;
        }
        dispatchMethod(message, out);
    }

    private void dispatchMethod(JsonNode message, OutputStream out) throws IOException {
        String method = message.get("method").asText();
        JsonNode id = message.get("id");
        boolean isRequest = id != null && !id.isNull();
        JsonNode params = message.get("params");

        if ("exit".equals(method)) {
            closed.set(true);
            return;
        }
        if (shutdownRequested) {
            if (isRequest) {
                writeSafely(out,
                    AcpProtocol.errorResponse(id, AcpProtocol.ERR_INVALID_REQUEST, "Server is shutting down", null));
            }
            return;
        }
        if ("session/prompt".equals(method)) {
            if (!isRequest) {
                logErr("Ignoring session/prompt notification without id");
                return;
            }
            launchPromptAsync(id, params, out);
            return;
        }
        try {
            Object result = executeSyncMethod(method, params);
            if (isRequest) {
                writeSafely(out, AcpProtocol.response(id, result));
            }
        } catch (AcpProtocol.RpcException e) {
            if (isRequest) {
                writeSafely(out, AcpProtocol.errorResponse(id, e.code(), e.getMessage(), e.data()));
            }
        } catch (IOException e) {
            if (isRequest) {
                writeSafely(out,
                    AcpProtocol.errorResponse(id, AcpProtocol.ERR_INTERNAL, "I/O failure: " + e.getMessage(), null));
            }
        } catch (RuntimeException e) {
            logErr("Unhandled ACP error in " + method + ": " + e.getMessage());
            if (isRequest) {
                writeSafely(out,
                    AcpProtocol.errorResponse(id, AcpProtocol.ERR_INTERNAL, "Internal error: " + e.getMessage(), null));
            }
        }
    }

    private Object executeSyncMethod(String method, JsonNode params) throws IOException {
        return switch (method) {
            case "initialize" -> handleInitialize(params);
            case "initialized" -> Map.of();
            case "session/new" -> handleSessionNew(params);
            case "session/load" -> handleSessionLoad(params);
            case "session/cancel" -> handleSessionCancel(params);
            case "fs/read_text_file" -> handleFsRead(params);
            case "fs/write_text_file" -> handleFsWrite(params);
            case "fs/list_directory" -> handleFsList(params);
            case "terminal/create" -> handleTerminalCreate(params);
            case "terminal/output" -> handleTerminalOutput(params);
            case "terminal/wait_for_exit" -> handleTerminalWait(params);
            case "terminal/kill" -> handleTerminalKill(params);
            case "terminal/release" -> handleTerminalRelease(params);
            case "shutdown" -> handleShutdown();
            default ->
                throw new AcpProtocol.RpcException(AcpProtocol.ERR_METHOD_NOT_FOUND, "Method not found: " + method);
        };
    }

    private Map<String, Object> handleInitialize(JsonNode params) {
        Integer requested = AcpProtocol.optionalInt(params, "protocolVersion");
        int negotiated = (requested != null && requested >= 1) ? Math.min(requested, AcpProtocol.PROTOCOL_VERSION)
            : AcpProtocol.PROTOCOL_VERSION;
        return AcpPayloads.initializeResult(negotiated, SERVER_NAME, serverVersion());
    }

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

    private Map<String, Object> handleSessionLoad(JsonNode params) {
        String sessionId = AcpProtocol.requireString(params, "sessionId");
        SessionState session = requireSession(sessionId);
        String rawCwd = AcpProtocol.optionalString(params, "cwd", null);
        if (rawCwd != null && !rawCwd.isBlank()) {
            Path resolved = resolveSessionCwd(rawCwd);
            Checks.isTrue(resolved.equals(session.workspace),
                () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
                    "Session cwd mismatch for " + sessionId));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessionId", session.sessionId);
        result.put("cwd", session.workspace.toString());
        result.put("loaded", true);
        return result;
    }

    private Map<String, Object> handleSessionCancel(JsonNode params) {
        String sessionId = AcpProtocol.requireString(params, "sessionId");
        SessionState session = requireSession(sessionId);
        session.cancelActiveTurn();
        cancelPendingClientRequestsForSession(sessionId, "Session cancelled");
        return Map.of("cancelled", true);
    }

    private void launchPromptAsync(JsonNode id, JsonNode params, OutputStream out) throws IOException {
        SessionState session;
        String promptText;
        JsonNode rawPrompt;
        try {
            String sessionId = AcpProtocol.requireString(params, "sessionId");
            session = requireSession(sessionId);
            rawPrompt = params.get("prompt");
            promptText = AcpPayloads.extractPromptText(rawPrompt);
        } catch (AcpProtocol.RpcException e) {
            writeSafely(out, AcpProtocol.errorResponse(id, e.code(), e.getMessage(), e.data()));
            return;
        }
        AtomicBoolean cancelled = session.beginTurn();
        if (cancelled == null) {
            writeSafely(out, AcpProtocol.errorResponse(id, AcpProtocol.ERR_INVALID_REQUEST,
                "Session already has an active prompt: " + session.sessionId, null));
            return;
        }
        CompletableFuture<Void> tracker = new CompletableFuture<>();
        activePrompts.put(session.sessionId, tracker);
        promptExecutor.submit(() -> runPromptTurn(id, session, promptText, rawPrompt, cancelled, out, tracker));
    }

    private void runPromptTurn(JsonNode id, SessionState session, String promptText, JsonNode rawPrompt,
        AtomicBoolean cancelled, OutputStream out, CompletableFuture<Void> tracker) {
        try {
            AcpSessionBridge.UpdateEmitter emitter = createUpdateEmitter(session.sessionId, out);
            AcpSessionBridge.PermissionRequester requester = req -> requestPermission(session.sessionId, req, out);
            AcpSessionBridge.PromptContext context = new AcpSessionBridge.PromptContext(session.sessionId,
                session.workspace, promptText, rawPrompt, () -> cancelled.get() || closed.get(), emitter, requester);
            AcpSessionBridge.PromptResult result = bridge.executePrompt(context);
            String stopReason = (result == null || result.stopReason() == null || result.stopReason().isBlank())
                ? (cancelled.get() ? AcpSessionBridge.STOP_CANCELLED : AcpSessionBridge.STOP_END_TURN)
                : result.stopReason();
            writeSafely(out, AcpProtocol.response(id, Map.of("stopReason", stopReason)));
        } catch (AcpProtocol.RpcException e) {
            writeQuietly(out, AcpProtocol.errorResponse(id, e.code(), e.getMessage(), e.data()));
        } catch (Exception e) {
            logErr("Prompt execution failed for " + session.sessionId + ": " + e.getMessage());
            writeQuietly(out, AcpProtocol.errorResponse(id, AcpProtocol.ERR_INTERNAL,
                "Prompt execution failed: " + e.getMessage(), null));
        } finally {
            session.endTurn(cancelled);
            activePrompts.remove(session.sessionId, tracker);
            tracker.complete(null);
        }
    }

    private AcpSessionBridge.UpdateEmitter createUpdateEmitter(String sessionId, OutputStream out) {
        return new AcpSessionBridge.UpdateEmitter() {
            @Override
            public void messageChunk(String text) {
                sendSessionUpdate(sessionId, AcpPayloads.messageChunkUpdate(text), out);
            }

            @Override
            public void toolCall(String toolCallId, String title, String kind, String status,
                Map<String, Object> rawInput) {
                sendSessionUpdate(sessionId, AcpPayloads.toolCallUpdate(toolCallId, title, kind, status, rawInput),
                    out);
            }

            @Override
            public void toolCallUpdate(String toolCallId, String status, String textOutput) {
                sendSessionUpdate(sessionId, AcpPayloads.toolCallResultUpdate(toolCallId, status, textOutput), out);
            }
        };
    }

    private void sendSessionUpdate(String sessionId, Map<String, Object> update, OutputStream out) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("sessionId", sessionId);
        params.put("update", update);
        writeQuietly(out, AcpProtocol.notification("session/update", params));
    }

    private AcpSessionBridge.PermissionDecision requestPermission(String sessionId,
        AcpSessionBridge.PermissionRequest request, OutputStream out) {
        if (closed.get() || shutdownRequested || eofReached) {
            return new AcpSessionBridge.PermissionDecision(false, "cancelled", true);
        }
        String requestId = "acp-perm-" + serverRequestSeq.incrementAndGet();
        String key = AcpProtocol.idKey(requestId);
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pendingClientRequests.put(key, new PendingClientRequest(sessionId, future));
        if (closed.get() || shutdownRequested || eofReached) {
            pendingClientRequests.remove(key);
            return new AcpSessionBridge.PermissionDecision(false, "cancelled", true);
        }
        try {
            writeSafely(out, AcpProtocol.request(requestId, "session/request_permission",
                AcpPayloads.permissionRequestParams(sessionId, request)));
            JsonNode response = future.get(permissionTimeoutMs, TimeUnit.MILLISECONDS);
            return AcpPayloads.parsePermissionResponse(response);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new AcpSessionBridge.PermissionDecision(false, "cancelled", true);
        } catch (TimeoutException | ExecutionException | CancellationException | IOException e) {
            logErr("Permission callback failed for " + sessionId + ": " + e.getMessage());
            return new AcpSessionBridge.PermissionDecision(false, "cancelled", true);
        } finally {
            pendingClientRequests.remove(key);
        }
    }

    private void completeClientResponse(JsonNode message) {
        String key = AcpProtocol.idKey(message.get("id"));
        PendingClientRequest pending = pendingClientRequests.remove(key);
        if (pending != null) {
            pending.future.complete(message);
        }
    }

    private Map<String, Object> handleFsRead(JsonNode params) throws IOException {
        Path workspace = workspaceForParams(params);
        String path = AcpProtocol.requireString(params, "path");
        Integer line = AcpProtocol.optionalInt(params, "line");
        Integer limit = AcpProtocol.optionalInt(params, "limit");
        return Map.of("content", bridge.readTextFile(workspace, path, line, limit));
    }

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
        AcpSessionBridge.DirectoryListing listing = bridge.listDirectory(workspace, path);
        List<Map<String, Object>> entries = listing.entries().stream().map(AcpSessionBridge::formatEntry).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("entries", entries);
        result.put("truncated", listing.truncated());
        return result;
    }

    private Map<String, Object> handleTerminalCreate(JsonNode params) throws IOException {
        String sessionId = AcpProtocol.optionalString(params, "sessionId", null);
        Path workspace = workspaceForParams(params);
        String command = AcpProtocol.requireString(params, "command");
        List<String> args = AcpPayloads.parseStringList(params.get("args"));
        String cwd = AcpProtocol.optionalString(params, "cwd", null);
        Map<String, String> env = AcpPayloads.parseEnvMap(params.get("env"));
        Integer limit = AcpProtocol.optionalInt(params, "outputByteLimit");
        AcpSessionBridge.TerminalCreateRequest request =
            new AcpSessionBridge.TerminalCreateRequest(command, args, cwd, env, limit == null ? 0 : limit);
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

    private Map<String, Object> handleShutdown() {
        shutdownRequested = true;
        sessions.values().forEach(SessionState::cancelActiveTurn);
        failAllPendingClientRequests("Server shutting down");
        sessions.keySet().forEach(bridge::releaseSessionTerminals);
        bridge.close();
        return Map.of();
    }

    private Path workspaceForParams(JsonNode params) {
        String sessionId = AcpProtocol.optionalString(params, "sessionId", null);
        return (sessionId == null || sessionId.isBlank()) ? defaultWorkspace : requireSession(sessionId).workspace;
    }

    private SessionState requireSession(String sessionId) {
        SessionState session = sessions.get(sessionId);
        return Checks.isNotNull(session,
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_SESSION_NOT_FOUND, "Unknown sessionId: " + sessionId));
    }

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
                candidate = defaultWorkspace.resolve(given).normalize();
                Checks.isTrue(candidate.startsWith(defaultWorkspace),
                    () -> new AcpProtocol.RpcException(AcpProtocol.ERR_WORKSPACE_VIOLATION,
                        "Relative cwd escapes workspace: " + rawCwd));
            }
        } catch (InvalidPathException e) {
            throw new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "Invalid cwd: " + rawCwd);
        }
        Checks.isTrue(Files.isDirectory(candidate), () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
            "cwd is not an existing directory: " + candidate));
        return toRealOrNormalized(candidate);
    }

    private void writeSafely(OutputStream out, Object payload) throws IOException {
        synchronized (writeLock) {
            AcpProtocol.writeMessage(out, mapper, payload, activeFraming);
        }
    }

    private void writeQuietly(OutputStream out, Object payload) {
        try {
            writeSafely(out, payload);
        } catch (IOException e) {
            logErr("Failed to write ACP output: " + e.getMessage());
        }
    }

    private void failAllPendingClientRequests(String reason) {
        List<String> keys = new ArrayList<>(pendingClientRequests.keySet());
        for (String key : keys) {
            PendingClientRequest pending = pendingClientRequests.remove(key);
            if (pending != null) {
                pending.future.completeExceptionally(new IOException(reason));
            }
        }
    }

    private void cancelPendingClientRequestsForSession(String sessionId, String reason) {
        pendingClientRequests.forEach((key, pending) -> {
            if (sessionId.equals(pending.sessionId) && pendingClientRequests.remove(key, pending)) {
                pending.future.completeExceptionally(new CancellationException(reason));
            }
        });
    }

    private void drainActivePrompts() {
        List<CompletableFuture<Void>> pending = new ArrayList<>(activePrompts.values());
        if (pending.isEmpty()) {
            return;
        }
        try {
            CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new)).get(EOF_DRAIN_TIMEOUT_MS,
                TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logErr("Interrupted while draining active ACP prompts");
        } catch (ExecutionException | TimeoutException e) {
            logErr("Timed out draining active ACP prompts: " + e.getMessage());
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        shutdownRequested = true;
        sessions.values().forEach(SessionState::cancelActiveTurn);
        failAllPendingClientRequests("ACP server closed");
        bridge.close();
        promptExecutor.shutdownNow();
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

    private void logErr(String message) {
        if (err != null) {
            err.println("[pilot-acp] " + message);
        }
    }

    private record PendingClientRequest(String sessionId, CompletableFuture<JsonNode> future) {
    }

    private static final class SessionState {
        private final String sessionId;
        private final Path workspace;
        private final AtomicReference<AtomicBoolean> activeTurn = new AtomicReference<>();

        private SessionState(String sessionId, Path workspace) {
            this.sessionId = sessionId;
            this.workspace = workspace;
        }

        private AtomicBoolean beginTurn() {
            AtomicBoolean token = new AtomicBoolean(false);
            return activeTurn.compareAndSet(null, token) ? token : null;
        }

        private void endTurn(AtomicBoolean token) {
            activeTurn.compareAndSet(token, null);
        }

        private void cancelActiveTurn() {
            AtomicBoolean token = activeTurn.get();
            if (token != null) {
                token.set(true);
            }
        }
    }
}
