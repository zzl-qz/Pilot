package com.pilot.server.ide.debug;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import com.pilot.kit.wire.Jsons;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

/**
 * 标准 DAP Stdio Content-Length 帧编解码与请求/响应/事件传输层。
 */
@Slf4j
class DapStdioTransport {

    private static final int DEFAULT_TIMEOUT_MS = 10_000; // 默认单次请求超时毫秒数
    private static final int MAX_TIMEOUT_MS = 60_000; // 最大单次请求超时毫秒数

    private final String debugId; // 归属调试会话 ID
    private final InputStream input; // 来自外部适配器的缓冲输入流
    private final OutputStream output; // 写往外部适配器的输出流
    private final int timeoutMs; // 同步等待响应上限
    private final Object writeLock = new Object(); // 帧写入互斥锁
    private final AtomicInteger seqGen = new AtomicInteger(); // 递增报文序号
    private final AtomicBoolean closed = new AtomicBoolean(false); // 传输关闭标记
    private final ConcurrentHashMap<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>(); // 在途请求表
    private final BiConsumer<String, JsonNode> onEvent; // DAP 事件回调
    private final Consumer<String> onClosed; // 读取结束关闭回调

    DapStdioTransport(String debugId, InputStream input, OutputStream output, int timeoutMs,
        BiConsumer<String, JsonNode> onEvent, Consumer<String> onClosed) {
        this.debugId = debugId;
        this.input = new BufferedInputStream(input);
        this.output = output;
        this.timeoutMs = timeoutMs <= 0 ? DEFAULT_TIMEOUT_MS : Math.min(timeoutMs, MAX_TIMEOUT_MS);
        this.onEvent = onEvent;
        this.onClosed = onClosed;
    }

    void startReader() {
        Thread.ofPlatform().daemon(true).name("pilot-dap-read-" + debugId).start(this::readLoop);
    }

    JsonNode sendRequest(String command, Map<String, Object> arguments) {
        return awaitResponse(command, sendRequestAsync(command, arguments));
    }

    /** 发出调试命令后先返回等待结果的对象，允许初始化期间继续发送配置请求。 */
    CompletableFuture<JsonNode> sendRequestAsync(String command, Map<String, Object> arguments) {
        int seq = seqGen.incrementAndGet();
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        // 先登记再写管道，避免对面回得太快找不到这条命令。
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
            // 请求都没发出去，不能继续留在等待列表里。
            pending.remove(seq);
            future.completeExceptionally(e);
        }
        return future;
    }

    /** 等待超时或对方拒绝时带上命令名，方便判断卡在调试的哪一步。 */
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

    /** 正文长度按编码后的字节数计算，消息头和正文要在同一把锁里写完。 */
    void writeFrame(Map<String, Object> msg) throws IOException {
        byte[] payload = Jsons.toJson(msg).getBytes(StandardCharsets.UTF_8);
        byte[] header = ("Content-Length: " + payload.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        synchronized (writeLock) {
            output.write(header);
            output.write(payload);
            output.flush();
        }
    }

    /** 每次只从管道读一条消息，后面可能紧接着下一条的头部。 */
    static byte[] readFrame(InputStream in) throws IOException {
        int contentLength = -1;
        while (true) {
            String line = readHeaderLine(in);
            if (line == null) {
                return null;
            }
            // 空行把头部和正文分开，不属于正文长度。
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
        // 对面中途退出可能只留下半条消息，不能把它当完整 JSON。
        byte[] body = in.readNBytes(contentLength);
        return body.length == contentLength ? body : null;
    }

    void close(String reason) {
        closed.set(true);
        failPending(reason);
        closeQuietly();
    }

    /** 管道读完时要通知还在等回包的调用方，一起结束会话。 */
    private void readLoop() {
        try {
            drainIncomingFrames();
        } catch (IOException e) {
            log.debug("DAP 读取流结束 debugId={}: {}", debugId, e.getMessage());
        } finally {
            closed.set(true);
            failPending("exited");
            onClosed.accept("exited");
        }
    }

    private void drainIncomingFrames() throws IOException {
        while (!closed.get()) {
            byte[] frame = readFrame(input);
            if (frame == null) break;
            handleIncoming(new String(frame, StandardCharsets.UTF_8));
        }
    }

    /** 同一条管道里既有命令结果，也有对方主动发来的暂停等事件。 */
    private void handleIncoming(String json) {
        JsonNode msg;
        try {
            msg = Jsons.readTree(json);
        } catch (RuntimeException e) {
            log.debug("忽略非法 DAP JSON 消息: {}", e.getMessage());
            return;
        }
        // 调试器也能反向发请求，不支持时要回失败消息，不能让它一直等。
        switch (msg.path("type").asString("")) {
            case "response" -> handleResponse(msg);
            case "event" -> onEvent.accept(msg.path("event").asString(""), msg.path("body"));
            case "request" -> replyUnsupportedReverseRequest(msg);
            default -> log.trace("忽略未知 DAP 消息类型: {}", msg.path("type").asString(""));
        }
    }

    /** 回包有自己的序号，找原请求要看 request_seq。 */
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

    /** 明确拒绝尚未支持的反向请求，回复要带上原命令和它的序号。 */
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
            log.debug("回复 DAP 反向请求失败: {}", e.getMessage());
        }
    }

    /** 连接已经关闭，剩下的请求不必逐个等到超时。 */
    private void failPending(String reason) {
        IllegalStateException err = new IllegalStateException("DAP 会话已结束: " + reason);
        pending.forEach((seq, future) -> {
            pending.remove(seq);
            future.completeExceptionally(err);
        });
    }

    /** 即使一端关闭失败，另一端也要尝试关闭。 */
    private void closeQuietly() {
        try {
            output.close();
        } catch (IOException e) {
            log.debug("关闭 DAP 输出流异常: {}", e.getMessage());
        }
        try {
            input.close();
        } catch (IOException e) {
            log.debug("关闭 DAP 输入流异常: {}", e.getMessage());
        }
    }

    /** 同时接受 LF 和 CRLF，空行表示头部结束，没读到任何字节才表示输入结束。 */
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
}
