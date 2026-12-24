package com.pilot.core.tool.code;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 标准 JSON-RPC 2.0 over stdio 传输层：负责 UTF-8 字节长度帧编解码、请求匹配与超时取消、
 * 服务端推送分发及 shutdown -> exit 优雅关闭握手
 */
@Slf4j
class LspJsonRpcTransport {

    private static final int MAX_FRAME_BYTES = 16 * 1024 * 1024; // 单帧消息体大小上限（16 MiB）
    private static final long SHUTDOWN_WAIT_MILLIS = 250L; // 关闭阶段等待 shutdown 响应的超时毫秒数

    @FunctionalInterface
    interface DiagnosticsHandler {
        void onPublished(String canonicalUriKey, Integer docVersion, List<JsonNode> items);
    }

    private final ObjectMapper mapper = JsonMapper.builder().build(); // JSON-RPC 序列化映射器
    private final Path workspace; // 工作区根目录（用于应答服务端 workspaceFolders 查询）
    private final InputStream input; // 带缓冲的服务端标准输出流
    private final OutputStream output; // 写入服务端标准输入流
    private final BooleanSupplier processAlive; // 关联子进程存活探测
    private final DiagnosticsHandler diagnosticsHandler; // publishDiagnostics 推送回调
    private final Runnable onStopped; // 传输结束或关闭时的唤醒回调
    private final AtomicInteger idSeq = new AtomicInteger(1); // 递增 JSON-RPC 请求编号
    private final ConcurrentMap<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>(); // 在途请求等待表
    private final Object writeLock = new Object(); // 输出流帧写入互斥锁
    private final AtomicBoolean closed = new AtomicBoolean(false); // 传输是否已完成关闭
    private final AtomicBoolean closing = new AtomicBoolean(false); // 关闭流程防重入标记
    private final AtomicBoolean readerStopped = new AtomicBoolean(false); // 读循环线程是否已退出
    private final Thread readerThread; // 后台读取服务端消息的虚拟线程

    LspJsonRpcTransport(Path workspace, InputStream input, OutputStream output, BooleanSupplier processAlive,
        DiagnosticsHandler diagnosticsHandler, Runnable onStopped) {
        this.workspace = workspace;
        this.input = new BufferedInputStream(Checks.isNotNull(input, "输入流不能为空"));
        this.output = Checks.isNotNull(output, "输出流不能为空");
        this.processAlive = Checks.isNotNull(processAlive, "进程存活探针不能为空");
        this.diagnosticsHandler = Checks.isNotNull(diagnosticsHandler, "诊断回调不能为空");
        this.onStopped = Checks.isNotNull(onStopped, "断连回调不能为空");
        this.readerThread = Thread.ofVirtual().name("lsp-jsonrpc-reader").unstarted(this::readLoop);
    }

    void start() {
        readerThread.start();
    }

    boolean isAlive() {
        if (closed.get() || readerStopped.get()) {
            return false;
        }
        return processAlive.getAsBoolean();
    }

    /**
     * 发送带显式超时的 JSON-RPC 请求；超时后主动发送 $/cancelRequest 并移除等待表
     */
    JsonNode request(String method, Object params, Duration requestTimeout) throws IOException {
        // 必须先往 pending 表登记 Future 再写请求帧，防止极快响应在登记前到达导致永久等不到
        Checks.isTrue(isAlive(), () -> new IOException("LSP 服务器已退出"));
        int id = idSeq.getAndIncrement();
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pending.put(id, future);

        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("id", id);
        message.put("method", method);
        if (params != null) {
            message.put("params", params);
        }

        // 写帧并限时等待响应；任何超时、中断或协议错误都必须摘除 pending 项，超时补发取消通知
        try {
            writeMessage(message);
            JsonNode response = future.get(Math.max(1L, requestTimeout.toMillis()), TimeUnit.MILLISECONDS);
            if (response.has("error") && !response.get("error").isNull()) {
                JsonNode err = response.get("error");
                String msg = err.has("message") ? err.get("message").asText() : err.toString();
                throw new LspClient.LspRequestException(err.path("code").asInt(0), "LSP 请求失败（" + method + "）：" + msg);
            }
            return response.get("result");
        } catch (TimeoutException e) {
            pending.remove(id);
            cancelQuietly(id);
            throw new IOException("LSP 请求超时（" + method + "，" + requestTimeout.toMillis() + "ms）", e);
        } catch (InterruptedException e) {
            pending.remove(id);
            Thread.currentThread().interrupt();
            throw new IOException("LSP 请求被中断（" + method + "）", e);
        } catch (ExecutionException e) {
            pending.remove(id);
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            throw new IOException("LSP 请求异常（" + method + "）：" + (cause == null ? e.getMessage() : cause.getMessage()),
                cause);
        }
    }

    /** 发送无需响应的 JSON-RPC 通知帧（不含 id 字段） */
    void notify(String method, Object params) throws IOException {
        Checks.isTrue(isAlive(), () -> new IOException("LSP 服务器已退出"));
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("method", method);
        if (params != null) {
            message.put("params", params);
        }
        writeMessage(message);
    }

    /**
     * 按 LSP 生命周期顺序执行 shutdown -> exit，随后关闭通信流、终止子进程并失败所有在途请求
     */
    void close(Process process) {
        if (!closing.compareAndSet(false, true)) {
            return;
        }

        // 1. 若连接仍存活，先尽量礼貌发完 shutdown -> exit，再标 closed 阻止后续新请求
        try {
            if (isAlive()) {
                sendShutdownQuietly();
                writeMessage(Map.of("jsonrpc", "2.0", "method", "exit"));
            }
        } catch (IOException error) {
            log.debug("关闭 LSP 客户端发送退出帧时连接已关闭: {}", error.getMessage());
        } finally {
            closed.set(true);
        }

        // 2. 关流、强杀进程树、打断读线程并立刻让所有在途请求快速失败，杜绝挂死或泄漏
        LspClientIo.closeQuietly(output);
        LspClientIo.closeQuietly(input);
        if (process != null) {
            ProcessSupport.terminate(process);
        }
        readerThread.interrupt();
        onStopped.run();
        failAllPending(new IOException("LSP 客户端已关闭"));
    }

    private void cancelQuietly(int id) {
        try {
            notify("$/cancelRequest", Map.of("id", id));
        } catch (IOException ignored) {
            // 连接已断开，取消通知发不出去也没有意义
        }
    }

    /** 加锁写出“Content-Length 头 + UTF-8 JSON 正文”，防止多线程并发写帧时字节交错 */
    private void writeMessage(Map<String, Object> payload) throws IOException {
        byte[] body = mapper.writeValueAsBytes(payload);
        byte[] header = ("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        synchronized (writeLock) {
            output.write(header);
            output.write(body);
            output.flush();
        }
    }

    /** 后台读循环：持续解帧直到 EOF 或出错，退出时唤醒等待者并让全部在途请求快速失败 */
    private void readLoop() {
        try {
            readFramesUntilEof();
        } catch (IOException | RuntimeException e) {
            failAllPending(new IOException("LSP 传输连接关闭：" + e.getMessage(), e));
        } finally {
            readerStopped.set(true);
            onStopped.run();
            failAllPending(new IOException("LSP 服务器连接已结束"));
        }
    }

    /** 逐帧读取 Content-Length 并严格校验 16 MiB 上限，读满字节后反序列化分发 */
    private void readFramesUntilEof() throws IOException {
        while (!closed.get()) {
            int contentLength = readContentLength();
            if (contentLength < 0) break;
            Checks.isTrue(contentLength <= MAX_FRAME_BYTES, () -> new IOException("LSP 消息体超过上限：" + contentLength));
            byte[] body = input.readNBytes(contentLength);
            if (body.length < contentLength) break;
            dispatchIncoming(mapper.readTree(body));
        }
    }

    /** 逐行读取 HTTP 风格的 LSP 帧头，提取 Content-Length 并在遇到空行时返回 */
    private int readContentLength() throws IOException {
        int contentLength = -1;
        while (true) {
            String line = readHeaderLine();
            if (line == null) return -1;
            if (line.isEmpty() && contentLength >= 0) return contentLength;
            if (line.isEmpty()) continue;
            Integer parsed = parseContentLengthHeader(line);
            if (parsed != null) contentLength = parsed;
        }
    }

    private static Integer parseContentLengthHeader(String line) {
        int colon = line.indexOf(':');
        if (colon <= 0) return null;
        String key = line.substring(0, colon).strip().toLowerCase(Locale.ROOT);
        return "content-length".equals(key) ? Integer.parseInt(line.substring(colon + 1).strip()) : null;
    }

    private String readHeaderLine() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = input.read()) != -1) {
            if (b == '\n') return decodeHeaderLine(buf.toByteArray());
            buf.write(b);
        }
        return buf.size() == 0 ? null : buf.toString(StandardCharsets.US_ASCII);
    }

    private static String decodeHeaderLine(byte[] raw) {
        int len = raw.length;
        if (len > 0 && raw[len - 1] == '\r') len--;
        return new String(raw, 0, len, StandardCharsets.US_ASCII);
    }

    private void dispatchIncoming(JsonNode message) {
        if (message == null || !message.isObject()) {
            return;
        }
        boolean hasId = message.has("id") && !message.get("id").isNull();
        boolean hasMethod = message.has("method") && message.get("method").isTextual();

        // 1. 客户端在途请求的响应帧
        if (hasId && !hasMethod) {
            int id = message.get("id").asInt(-1);
            CompletableFuture<JsonNode> waiter = pending.remove(id);
            if (waiter != null) {
                waiter.complete(message);
            }
            return;
        }
        if (!hasMethod) {
            return;
        }

        // 2. 服务端诊断推送与服务端主动请求应答
        String method = message.get("method").asText();
        if ("textDocument/publishDiagnostics".equals(method)) {
            dispatchPublishDiagnostics(message.get("params"));
            return;
        }
        if (!hasId) return;
        // 服务端主动发来的请求（如 workspace/configuration、client/registerCapability）必须及时应答，否则服务器阻塞
        try {
            writeMessage(LspServerReplies.reply(message, method, workspace));
        } catch (IOException ignored) {
            // 连接已断开
        }
    }

    /** 拆解服务端推送的 publishDiagnostics 参数，把规范化 URI、文档版本和诊断列表转交给诊断表 */
    private void dispatchPublishDiagnostics(JsonNode params) {
        if (params == null || !params.has("uri")) {
            return;
        }

        // 取出诊断数组和可选的文档版本号，按规范 URI 写入缓存
        String uri = params.get("uri").asText("");
        List<JsonNode> items = new ArrayList<>();
        JsonNode diags = params.get("diagnostics");
        if (diags != null && diags.isArray()) {
            for (JsonNode d : diags) {
                items.add(d);
            }
        }
        JsonNode versionNode = params.get("version");
        Integer docVersion = versionNode != null && versionNode.isIntegralNumber() ? versionNode.asInt() : null;
        diagnosticsHandler.onPublished(LspClientIo.canonicalUriKey(uri), docVersion, items);
    }

    /** 断连或关闭时批量让所有挂起的请求立即失败，避免调用方一直干等超时 */
    private void failAllPending(IOException cause) {
        for (Map.Entry<Integer, CompletableFuture<JsonNode>> entry : pending.entrySet()) {
            CompletableFuture<JsonNode> removed = pending.remove(entry.getKey());
            if (removed != null) {
                removed.completeExceptionally(cause);
            }
        }
    }

    /** 限时 250ms 发送 shutdown 请求；超时或出错不抛异常，确保后续能接着发 exit 正常收尾 */
    private void sendShutdownQuietly() {
        // 先注册等待 Future 再发 shutdown，finally 必清理防止表项残留
        int id = idSeq.getAndIncrement();
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pending.put(id, future);
        try {
            writeMessage(Map.of("jsonrpc", "2.0", "id", id, "method", "shutdown"));
            future.get(SHUTDOWN_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (IOException | TimeoutException | ExecutionException error) {
            log.debug("LSP shutdown 握手未完成，直接发送 exit: {}", error.getMessage());
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            pending.remove(id);
        }
    }
}
