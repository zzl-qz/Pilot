package com.pilot.kit.ext;

import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.RpcError;
import com.pilot.kit.wire.RpcRequest;
import com.pilot.kit.wire.RpcResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 跨平台 stdio JSON-RPC 2.0 子进程传输层
 * <p>
 * 以单行 UTF-8 JSON 帧收发请求与响应，提供单帧上限保护、超时中断、stderr 诊断收集与崩溃隔离。
 */
public class PluginProcess implements AutoCloseable {

    private static final int MAX_LINE_CHARS = 4 * 1024 * 1024;
    private static final int MAX_STDERR_LINES = 20;

    private final String pluginId;
    private final ObjectMapper mapper;
    private final Process process;
    private final BufferedWriter stdin;
    private final AtomicLong seq = new AtomicLong(1);
    private final Map<String, CompletableFuture<RpcResponse>> pending = new ConcurrentHashMap<>();
    private final Deque<String> stderrTail = new ArrayDeque<>();
    private final Object writeLock = new Object();
    private volatile boolean closed;

    private PluginProcess(String pluginId, ObjectMapper mapper, Process process) {
        this.pluginId = pluginId;
        this.mapper = mapper;
        this.process = process;
        this.stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        Thread.ofVirtual().name("plugin-stdout-" + pluginId).start(this::readStdoutLoop);
        Thread.ofVirtual().name("plugin-stderr-" + pluginId).start(this::readStderrLoop);
    }

    /**
     * 直接以参数数组（不经 shell）启动插件子进程
     */
    public static PluginProcess start(PluginManifest manifest, Path workdir, ObjectMapper mapper) throws IOException {
        return start(manifest, workdir, mapper, null);
    }

    /**
     * 启动插件子进程，并可选用脱敏后的宿主环境变量替换默认继承环境
     */
    public static PluginProcess start(PluginManifest manifest, Path workdir, ObjectMapper mapper,
                                      Map<String, String> sanitizedHostEnv) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(manifest.getCommand());
        if (workdir != null) pb.directory(workdir.toFile());

        Map<String, String> env = pb.environment();
        replaceHostEnv(env, sanitizedHostEnv);
        env.putAll(manifest.getEnv());
        env.put("PILOT_PLUGIN_ID", manifest.getId());

        Process proc = pb.start();
        return new PluginProcess(manifest.getId(), mapper, proc);
    }

    private static void replaceHostEnv(Map<String, String> env, Map<String, String> sanitizedHostEnv) {
        if (sanitizedHostEnv == null) return;
        env.clear();
        env.putAll(sanitizedHostEnv);
    }

    public boolean isAlive() {
        return !closed && process.isAlive();
    }

    /**
     * 发送 JSON-RPC 2.0 请求并在指定超时时间内等待响应
     */
    public RpcResponse call(String method, Map<String, Object> params, Duration timeout) {
        Checks.isTrue(!closed && process.isAlive(),
                () -> new IllegalStateException("插件 " + pluginId + " 进程未运行" + stderrSummary()));

        String requestId = String.valueOf(seq.getAndIncrement());
        CompletableFuture<RpcResponse> future = new CompletableFuture<>();
        pending.put(requestId, future);

        try {
            RpcRequest request = RpcRequest.call(requestId, method, params == null ? Map.of() : params);
            writeJsonLine(mapper.writeValueAsString(request));
            return future.get(Math.max(1L, timeout.toMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            pending.remove(requestId);
            throw new IllegalStateException(
                    "插件 " + pluginId + " 调用 " + method + " 超时（" + timeout.toMillis() + "ms）", e);
        } catch (InterruptedException e) {
            pending.remove(requestId);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("插件 " + pluginId + " 调用被中断", e);
        } catch (ExecutionException e) {
            pending.remove(requestId);
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new IllegalStateException("插件 " + pluginId + " 调用失败：" + cause.getMessage(), cause);
        } catch (IOException e) {
            pending.remove(requestId);
            throw new IllegalStateException(
                    "向插件 " + pluginId + " 写入请求失败：" + e.getMessage() + stderrSummary(), e);
        }
    }

    private void writeJsonLine(String line) throws IOException {
        synchronized (writeLock) {
            stdin.write(line);
            stdin.newLine();
            stdin.flush();
        }
    }

    private void readStdoutLoop() {
        try (BufferedReader reader =
                     new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            drainStdout(reader);
        } catch (IOException e) {
            failAllPending("插件 " + pluginId + " 输出读取异常：" + e.getMessage());
            return;
        }
        failAllPending("插件 " + pluginId + " 进程已退出" + stderrSummary());
    }

    private void drainStdout(BufferedReader reader) throws IOException {
        String line;
        while ((line = readBoundedLine(reader)) != null) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) continue;
            dispatchLine(trimmed);
        }
    }

    private String readBoundedLine(BufferedReader reader) throws IOException {
        StringBuilder sb = new StringBuilder();
        int ch;
        while ((ch = reader.read()) != -1) {
            if (ch == '\n') return sb.toString();
            if (ch == '\r') continue;
            Checks.isTrue(sb.length() < MAX_LINE_CHARS,
                    () -> new IOException("单帧超过 " + MAX_LINE_CHARS + " 字符上限"));
            sb.append((char) ch);
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    private void dispatchLine(String line) {
        JsonNode root;
        try {
            root = mapper.readTree(line);
        } catch (RuntimeException ignored) {
            // 忽略插件打印的非 JSON 杂项输出行
            return;
        }
        if (root == null || !root.isObject() || !root.has("id") || root.get("id").isNull()) {
            return;
        }

        String id = root.get("id").isString() ? root.get("id").asString() : root.get("id").toString();
        CompletableFuture<RpcResponse> future = pending.remove(id);
        if (future == null) return;

        future.complete(buildResponse(id, root));
    }

    private RpcResponse buildResponse(String id, JsonNode root) {
        JsonNode errNode = root.get("error");
        if (errNode != null && errNode.isObject()) return RpcResponse.fail(id, parseRpcError(errNode));

        Object result = root.has("result") ? mapper.convertValue(root.get("result"), Object.class) : Map.of();
        return RpcResponse.ok(id, result);
    }

    private static RpcError parseRpcError(JsonNode errNode) {
        return new RpcError(
                errNode.path("code").asInt(RpcError.INTERNAL_ERROR),
                errNode.path("message").asString("插件返回错误"),
                errNode.get("data"));
    }

    private void readStderrLoop() {
        try (BufferedReader reader =
                     new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            drainStderr(reader);
        } catch (IOException ignored) {
            // 进程关闭后 stderr 流自然结束
        }
    }

    private void drainStderr(BufferedReader reader) throws IOException {
        String line;
        while ((line = reader.readLine()) != null) {
            recordStderrLine(line);
        }
    }

    private void recordStderrLine(String line) {
        synchronized (stderrTail) {
            if (stderrTail.size() >= MAX_STDERR_LINES) stderrTail.pollFirst();
            stderrTail.addLast(line);
        }
    }

    private void failAllPending(String reason) {
        IllegalStateException failure = new IllegalStateException(reason);
        for (Map.Entry<String, CompletableFuture<RpcResponse>> entry : pending.entrySet()) {
            if (!pending.remove(entry.getKey(), entry.getValue())) continue;
            entry.getValue().completeExceptionally(failure);
        }
    }

    private String stderrSummary() {
        synchronized (stderrTail) {
            if (stderrTail.isEmpty()) return "";
            return "（stderr: " + String.join(" | ", stderrTail) + "）";
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;

        sendShutdownNoticeQuietly();
        terminateProcessTree();
        failAllPending("插件 " + pluginId + " 已卸载");
    }

    private void sendShutdownNoticeQuietly() {
        try {
            Map<String, Object> notify = new LinkedHashMap<>();
            notify.put("jsonrpc", RpcRequest.VERSION);
            notify.put("method", "plugin.shutdown");
            synchronized (writeLock) {
                stdin.write(mapper.writeValueAsString(notify));
                stdin.newLine();
                stdin.flush();
                stdin.close();
            }
        } catch (IOException ignored) {
            // 子进程可能已提前退出
        }
    }

    private void terminateProcessTree() {
        try {
            if (process.waitFor(500, TimeUnit.MILLISECONDS)) return;
            process.descendants().forEach(ProcessHandle::destroy);
            process.destroy();

            if (process.waitFor(500, TimeUnit.MILLISECONDS)) return;
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }
}
