package com.pilot.server.ide.debug;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.kit.wire.Jsons;
import com.pilot.server.ide.debug.DebugModels.BreakpointResult;
import com.pilot.server.ide.debug.DebugModels.BreakpointSpec;
import com.pilot.server.ide.debug.DebugModels.DebugSessionState;
import com.pilot.server.ide.debug.DebugModels.DebugThread;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;

import tools.jackson.databind.JsonNode;

/** 标准 DAP Stdio Content-Length 帧编解码与请求/响应/事件传输层。 */
final class DapStdioTransport {
    private static final Logger LOG = LoggerFactory.getLogger(DapStdioTransport.class);

    private final String debugId;
    private final InputStream input;
    private final OutputStream output;
    private final int timeoutMs;
    private final Object writeLock = new Object();
    private final AtomicInteger seqGen = new AtomicInteger();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ConcurrentHashMap<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final BiConsumer<String, JsonNode> onEvent;
    private final Consumer<String> onClosed;

    DapStdioTransport(String debugId, InputStream input, OutputStream output, int timeoutMs,
        BiConsumer<String, JsonNode> onEvent, Consumer<String> onClosed) {
        this.debugId = debugId;
        this.input = new BufferedInputStream(input);
        this.output = output;
        this.timeoutMs = timeoutMs <= 0 ? 10_000 : Math.min(timeoutMs, 60_000);
        this.onEvent = onEvent;
        this.onClosed = onClosed;
    }

    void startReader() {
        Thread.ofPlatform().daemon(true).name("pilot-dap-read-" + debugId).start(this::readLoop);
    }

    JsonNode sendRequest(String command, Map<String, Object> arguments) {
        return awaitResponse(command, sendRequestAsync(command, arguments));
    }

    CompletableFuture<JsonNode> sendRequestAsync(String command, Map<String, Object> arguments) {
        int seq = seqGen.incrementAndGet();
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pending.put(seq, future);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("seq", seq);
        envelope.put("type", "request");
        envelope.put("command", command);
        if (arguments != null && !arguments.isEmpty()) {
            envelope.put("arguments", arguments);
        }
        try {
            writeFrame(envelope);
        } catch (IOException e) {
            pending.remove(seq);
            future.completeExceptionally(e);
        }
        return future;
    }

    JsonNode awaitResponse(String command, CompletableFuture<JsonNode> future) {
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new IllegalStateException("DAP 命令 " + command + " 失败: " + cause.getMessage(), cause);
        }
    }

    void writeFrame(Map<String, Object> msg) throws IOException {
        byte[] payload = Jsons.toJson(msg).getBytes(StandardCharsets.UTF_8);
        byte[] header = ("Content-Length: " + payload.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        synchronized (writeLock) {
            output.write(header);
            output.write(payload);
            output.flush();
        }
    }

    static byte[] readFrame(InputStream in) throws IOException {
        int contentLength = -1;
        while (true) {
            String line = readHeaderLine(in);
            if (line == null) {
                return null;
            }
            if (line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon > 0 && "content-length".equalsIgnoreCase(line.substring(0, colon).strip())) {
                contentLength = Integer.parseInt(line.substring(colon + 1).strip());
            }
        }
        if (contentLength <= 0) {
            return null;
        }
        byte[] body = in.readNBytes(contentLength);
        return body.length == contentLength ? body : null;
    }

    void close(String reason) {
        closed.set(true);
        failPending(reason);
        closeQuietly();
    }

    private void readLoop() {
        try {
            while (!closed.get()) {
                byte[] frame = readFrame(input);
                if (frame == null) {
                    break;
                }
                handleIncoming(new String(frame, StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            LOG.debug("DAP 读取流结束 debugId={}: {}", debugId, e.getMessage());
        } finally {
            closed.set(true);
            failPending("exited");
            onClosed.accept("exited");
        }
    }

    private void handleIncoming(String json) {
        JsonNode msg;
        try {
            msg = Jsons.readTree(json);
        } catch (RuntimeException e) {
            LOG.debug("忽略非法 DAP JSON 消息: {}", e.getMessage());
            return;
        }
        switch (msg.path("type").asString("")) {
            case "response" -> handleResponse(msg);
            case "event" -> onEvent.accept(msg.path("event").asString(""), msg.path("body"));
            case "request" -> replyUnsupportedReverseRequest(msg);
            default -> LOG.trace("忽略未知 DAP 消息类型: {}", msg.path("type").asString(""));
        }
    }

    private void handleResponse(JsonNode msg) {
        CompletableFuture<JsonNode> future = pending.remove(msg.path("request_seq").asInt(-1));
        if (future == null) {
            return;
        }
        if (msg.path("success").asBoolean(false)) {
            future.complete(msg.path("body"));
        } else {
            future.completeExceptionally(new IllegalStateException(msg.path("message").asString("DAP 请求被拒绝")));
        }
    }

    private void replyUnsupportedReverseRequest(JsonNode req) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("seq", seqGen.incrementAndGet());
        resp.put("type", "response");
        resp.put("request_seq", req.path("seq").asInt(0));
        resp.put("command", req.path("command").asString(""));
        resp.put("success", false);
        resp.put("message", "Unsupported reverse request");
        try {
            writeFrame(resp);
        } catch (IOException e) {
            LOG.debug("回复 DAP 反向请求失败: {}", e.getMessage());
        }
    }

    private void failPending(String reason) {
        IllegalStateException err = new IllegalStateException("DAP 会话已结束: " + reason);
        pending.forEach((seq, future) -> {
            pending.remove(seq);
            future.completeExceptionally(err);
        });
    }

    private void closeQuietly() {
        try {
            output.close();
        } catch (IOException e) {
            LOG.debug("关闭 DAP 输出流异常: {}", e.getMessage());
        }
        try {
            input.close();
        } catch (IOException e) {
            LOG.debug("关闭 DAP 输入流异常: {}", e.getMessage());
        }
    }

    private static String readHeaderLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                byte[] bytes = buf.toByteArray();
                int len = bytes.length > 0 && bytes[bytes.length - 1] == '\r' ? bytes.length - 1 : bytes.length;
                return new String(bytes, 0, len, StandardCharsets.US_ASCII);
            }
            buf.write(b);
        }
        return buf.size() == 0 ? null : buf.toString(StandardCharsets.US_ASCII);
    }

    record ScopeRef(String name, int variablesReference, boolean expensive) {
    }

    static List<BreakpointResult> mapBreakpointResults(String normRel, List<BreakpointSpec> enabled, JsonNode returned,
        List<BreakpointResult> seed) {
        List<BreakpointResult> out = new ArrayList<>(seed);
        for (int i = 0; i < enabled.size(); i++) {
            BreakpointSpec spec = enabled.get(i);
            JsonNode node = returned.isArray() && i < returned.size() ? returned.get(i) : null;
            String id = node != null && !node.path("id").isMissingNode() ? node.path("id").asString("dap-bp-" + i)
                : "dap-bp-" + normRel + ":" + spec.line();
            int line = node != null ? node.path("line").asInt(spec.line()) : spec.line();
            boolean verified = node == null || node.path("verified").asBoolean(true);
            String msg = node != null ? node.path("message").asString(null) : null;
            out.add(new BreakpointResult(id, normRel, line, verified, msg));
        }
        return List.copyOf(out);
    }

    static List<DebugThread> mapThreads(JsonNode arr, int pausedThreadId, DebugSessionState state) {
        if (!arr.isArray()) {
            return List.of();
        }
        List<DebugThread> out = new ArrayList<>(arr.size());
        for (JsonNode t : arr) {
            int id = t.path("id").asInt(1);
            boolean current = id == pausedThreadId;
            out.add(new DebugThread(String.valueOf(id), t.path("name").asString("thread-" + id), state.wire(),
                state == DebugSessionState.PAUSED && current, current));
        }
        return List.copyOf(out);
    }

    static List<StackFrameInfo> mapFrames(JsonNode arr, Path workspaceRoot) {
        if (!arr.isArray()) {
            return List.of();
        }
        List<StackFrameInfo> out = new ArrayList<>(arr.size());
        for (JsonNode sf : arr) {
            int fid = sf.path("id").asInt(0);
            String rawPath = sf.path("source").path("path").asString(sf.path("source").path("name").asString(""));
            Path resolved = DebugAdapter.fromFileUrl(rawPath);
            String rel = resolved == null ? null : DebugAdapter.toRelativePath(workspaceRoot, resolved);
            out.add(new StackFrameInfo(String.valueOf(fid), sf.path("name").asString("frame"), "",
                rel != null ? rel : rawPath, sf.path("line").asInt(0), rel != null));
        }
        return List.copyOf(out);
    }

    static List<ScopeRef> mapScopes(JsonNode arr) {
        if (!arr.isArray()) {
            return List.of();
        }
        List<ScopeRef> out = new ArrayList<>(arr.size());
        for (JsonNode s : arr) {
            out.add(new ScopeRef(s.path("name").asString("Locals"), s.path("variablesReference").asInt(0),
                s.path("expensive").asBoolean(false)));
        }
        return List.copyOf(out);
    }

    static List<VariableInfo> mapVariables(JsonNode arr) {
        if (!arr.isArray()) {
            return List.of();
        }
        List<VariableInfo> out = new ArrayList<>(arr.size());
        for (JsonNode v : arr) {
            int childRef = v.path("variablesReference").asInt(0);
            out.add(new VariableInfo(v.path("name").asString(""), v.path("value").asString(""),
                v.path("type").asString("unknown"), childRef > 0 ? String.valueOf(childRef) : null, childRef > 0));
        }
        return List.copyOf(out);
    }

    static int parseIntOrDefault(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.strip());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
