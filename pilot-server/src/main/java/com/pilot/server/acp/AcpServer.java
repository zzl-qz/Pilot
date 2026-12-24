package com.pilot.server.acp;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

import com.pilot.kit.util.Checks;
import com.pilot.server.acp.AcpMethodHandler.SessionState;
import com.pilot.server.acp.AcpSessionBridge.PermissionDecision;
import com.pilot.server.acp.AcpSessionBridge.PermissionRequest;
import com.pilot.server.acp.AcpSessionBridge.PermissionRequester;
import com.pilot.server.acp.AcpSessionBridge.PromptContext;
import com.pilot.server.acp.AcpSessionBridge.PromptResult;
import com.pilot.server.acp.AcpSessionBridge.UpdateEmitter;

import lombok.Getter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 标准 Stdio ACP（Agent Client Protocol）有状态 JSON-RPC 2.0 服务端。
 * 主线程专门读取 stdin 帧并派发消息，session/prompt 在独立虚拟线程运行，
 * 以确保 Prompt 执行期间仍能实时接收客户端权限回执与取消通知，避免双向 RPC 死锁。
 */
public class AcpServer implements AutoCloseable {

    private static final long DEFAULT_PERMISSION_TIMEOUT_MS = 60_000L; // 客户端权限确认默认超时（毫秒）
    private static final long EOF_DRAIN_TIMEOUT_MS = 10_000L; // stdin 关闭后排空在途 Prompt 的超时（毫秒）

    private final AcpSessionBridge bridge; // 本地工作区与终端桥接器
    private final AcpMethodHandler methodHandler; // 同步方法路由与会话表
    private final PrintStream err; // stderr 诊断输出流
    private final ObjectMapper mapper = AcpProtocol.createMapper(); // JSON 编解码器
    private final Object writeLock = new Object(); // stdout 写入互斥锁
    private final Map<String, PendingClientRequest> pendingClientRequests = new ConcurrentHashMap<>(); // 在途双向请求表
    private final Map<String, CompletableFuture<Void>> activePrompts = new ConcurrentHashMap<>(); // 在途异步 Prompt 表
    private final AtomicLong serverRequestSeq = new AtomicLong(); // 服务端发起请求的递增序号
    private final AtomicBoolean closed = new AtomicBoolean(); // 服务关闭幂等标记
    private final ExecutorService promptExecutor = Executors.newVirtualThreadPerTaskExecutor(); // 异步 Prompt 虚拟线程执行器
    private final long permissionTimeoutMs; // 权限确认超时时长（毫秒）

    private volatile AcpProtocol.Framing activeFraming = AcpProtocol.Framing.NDJSON; // 当前协商的线缆帧格式
    private volatile boolean shutdownRequested; // 是否已收到 shutdown 停机指令
    private volatile boolean eofReached; // stdin 是否已到达流末尾

    public AcpServer(Path defaultWorkspace, PrintStream err) {
        this(defaultWorkspace, AcpSessionBridge.local(err), err, DEFAULT_PERMISSION_TIMEOUT_MS);
    }

    public AcpServer(Path defaultWorkspace, AcpSessionBridge bridge, PrintStream err) {
        this(defaultWorkspace, bridge, err, DEFAULT_PERMISSION_TIMEOUT_MS);
    }

    public AcpServer(Path defaultWorkspace, AcpSessionBridge bridge, PrintStream err, long permissionTimeoutMs) {
        Path resolvedWorkspace = AcpMethodHandler.resolveWorkspaceRoot(defaultWorkspace);
        this.bridge = Checks.isNotNull(bridge, "bridge 不能为空");
        this.methodHandler = new AcpMethodHandler(resolvedWorkspace, this.bridge,
            sessionId -> cancelPendingClientRequestsForSession(sessionId, "Session cancelled"));
        this.err = err;
        this.permissionTimeoutMs = permissionTimeoutMs > 0 ? permissionTimeoutMs : DEFAULT_PERMISSION_TIMEOUT_MS;
    }

    /** 阻塞读取 stdio 帧并处理 JSON-RPC 请求与双向回调，直到收到 exit 或 stdin EOF。 */
    public void serve(InputStream in, OutputStream out) throws IOException {
        BufferedInputStream buffered =
            in instanceof BufferedInputStream existing ? existing : new BufferedInputStream(in);
        try {
            serveLoop(buffered, out);
        } finally {
            eofReached = true;
            failAllPendingClientRequests("ACP input stream closed");
            drainActivePrompts();
            close();
        }
    }

    private void serveLoop(BufferedInputStream buffered, OutputStream out) throws IOException {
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
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        shutdownRequested = true;
        methodHandler.cancelAllTurns();
        failAllPendingClientRequests("ACP server closed");
        bridge.close();
        promptExecutor.shutdownNow();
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
        // 区分客户端回执（针对服务端权限请求）与普通方法调用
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
            Object result = "shutdown".equals(method) ? handleShutdown() : methodHandler.execute(method, params);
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

    private Map<String, Object> handleShutdown() {
        shutdownRequested = true;
        methodHandler.cancelAllTurns();
        failAllPendingClientRequests("Server shutting down");
        methodHandler.releaseAllSessionTerminals();
        bridge.close();
        return Map.of();
    }

    private void launchPromptAsync(JsonNode id, JsonNode params, OutputStream out) throws IOException {
        SessionState session;
        String promptText;
        JsonNode rawPrompt;
        try {
            String sessionId = AcpProtocol.requireString(params, "sessionId");
            session = methodHandler.requireSession(sessionId);
            rawPrompt = params.get("prompt");
            promptText = AcpPayloads.extractPromptText(rawPrompt);
        } catch (AcpProtocol.RpcException e) {
            writeSafely(out, AcpProtocol.errorResponse(id, e.code(), e.getMessage(), e.data()));
            return;
        }
        AtomicBoolean cancelled = session.beginTurn();
        if (cancelled == null) {
            writeSafely(out, AcpProtocol.errorResponse(id, AcpProtocol.ERR_INVALID_REQUEST,
                "Session already has an active prompt: " + session.getSessionId(), null));
            return;
        }
        CompletableFuture<Void> tracker = new CompletableFuture<>();
        activePrompts.put(session.getSessionId(), tracker);
        promptExecutor.submit(() -> runPromptTurn(id, session, promptText, rawPrompt, cancelled, out, tracker));
    }

    private void runPromptTurn(JsonNode id, SessionState session, String promptText, JsonNode rawPrompt,
        AtomicBoolean cancelled, OutputStream out, CompletableFuture<Void> tracker) {
        try {
            UpdateEmitter emitter = createUpdateEmitter(session.getSessionId(), out);
            PermissionRequester requester = req -> requestPermission(session.getSessionId(), req, out);
            PromptContext context = new PromptContext(session.getSessionId(), session.getWorkspace(), promptText,
                rawPrompt, () -> cancelled.get() || closed.get(), emitter, requester);
            PromptResult result = bridge.executePrompt(context);
            String stopReason = (result == null || result.stopReason() == null || result.stopReason().isBlank())
                ? (cancelled.get() ? AcpSessionBridge.STOP_CANCELLED : AcpSessionBridge.STOP_END_TURN)
                : result.stopReason();
            writeSafely(out, AcpProtocol.response(id, Map.of("stopReason", stopReason)));
        } catch (AcpProtocol.RpcException e) {
            writeQuietly(out, AcpProtocol.errorResponse(id, e.code(), e.getMessage(), e.data()));
        } catch (Exception e) {
            logErr("Prompt execution failed for " + session.getSessionId() + ": " + e.getMessage());
            writeQuietly(out, AcpProtocol.errorResponse(id, AcpProtocol.ERR_INTERNAL,
                "Prompt execution failed: " + e.getMessage(), null));
        } finally {
            session.endTurn(cancelled);
            activePrompts.remove(session.getSessionId(), tracker);
            tracker.complete(null);
        }
    }

    private UpdateEmitter createUpdateEmitter(String sessionId, OutputStream out) {
        return new UpdateEmitter() {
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

    private PermissionDecision requestPermission(String sessionId, PermissionRequest request, OutputStream out) {
        if (closed.get() || shutdownRequested || eofReached) {
            return new PermissionDecision(false, "cancelled", true);
        }
        String requestId = "acp-perm-" + serverRequestSeq.incrementAndGet();
        String key = AcpProtocol.idKey(requestId);
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pendingClientRequests.put(key, new PendingClientRequest(sessionId, future));
        if (closed.get() || shutdownRequested || eofReached) {
            pendingClientRequests.remove(key);
            return new PermissionDecision(false, "cancelled", true);
        }
        try {
            writeSafely(out, AcpProtocol.request(requestId, "session/request_permission",
                AcpPayloads.permissionRequestParams(sessionId, request)));
            JsonNode response = future.get(permissionTimeoutMs, TimeUnit.MILLISECONDS);
            return AcpPayloads.parsePermissionResponse(response);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new PermissionDecision(false, "cancelled", true);
        } catch (TimeoutException | ExecutionException | CancellationException | IOException e) {
            logErr("Permission callback failed for " + sessionId + ": " + e.getMessage());
            return new PermissionDecision(false, "cancelled", true);
        } finally {
            pendingClientRequests.remove(key);
        }
    }

    private void completeClientResponse(JsonNode message) {
        String key = AcpProtocol.idKey(message.get("id"));
        PendingClientRequest pending = pendingClientRequests.remove(key);
        if (pending != null) {
            pending.getFuture().complete(message);
        }
    }

    private void failAllPendingClientRequests(String reason) {
        List<String> keys = new ArrayList<>(pendingClientRequests.keySet());
        for (String key : keys) {
            PendingClientRequest pending = pendingClientRequests.remove(key);
            if (pending != null) {
                pending.getFuture().completeExceptionally(new IOException(reason));
            }
        }
    }

    private void cancelPendingClientRequestsForSession(String sessionId, String reason) {
        pendingClientRequests.forEach((key, pending) -> {
            if (sessionId.equals(pending.getSessionId()) && pendingClientRequests.remove(key, pending)) {
                pending.getFuture().completeExceptionally(new CancellationException(reason));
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

    private void logErr(String message) {
        if (err != null) {
            err.println("[pilot-acp] " + message);
        }
    }

    @Getter
    private static class PendingClientRequest {

        private final String sessionId; // 发起权限请求所属的会话标识
        private final CompletableFuture<JsonNode> future; // 等待客户端回执的异步句柄

        private PendingClientRequest(String sessionId, CompletableFuture<JsonNode> future) {
            this.sessionId = sessionId;
            this.future = future;
        }
    }
}
