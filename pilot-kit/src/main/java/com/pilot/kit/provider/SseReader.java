package com.pilot.kit.provider;

import com.pilot.kit.util.Checks;
import lombok.Getter;
import lombok.Setter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 受限 SSE 流读取与非 SSE JSON 兜底解析工具
 */
public final class SseReader {

    public static final int DEFAULT_MAX_LINE_CHARS = 1024 * 1024;
    public static final int DEFAULT_MAX_JSON_BYTES = 32 * 1024 * 1024;
    public static final Limits DEFAULT_LIMITS = new Limits(DEFAULT_MAX_LINE_CHARS, DEFAULT_MAX_JSON_BYTES);

    @Getter
    @Setter
    public static class Frame {
        private String event; // 事件名（来自 event: 行）
        private String data; // 事件正文（多行 data: 用换行拼接）

        public Frame() {
        }

        public Frame(String event, String data) {
            this.event = event;
            this.data = data;
        }
    }

    @Getter
    @Setter
    public static class Limits {
        private int maxLineChars; // 单行允许的最大字符数
        private int maxJsonBytes; // 完整 JSON 兜底响应的最大字节数

        public Limits() {
        }

        public Limits(int maxLineChars, int maxJsonBytes) {
            this.maxLineChars = maxLineChars;
            this.maxJsonBytes = maxJsonBytes;
        }
    }

    public static class LimitExceededException extends IOException {
        public LimitExceededException(String message) {
            super(message);
        }
    }

    private SseReader() {
    }

    public static boolean isJsonContentType(HttpHeaders headers) {
        if (headers == null) return false;
        String type = headers.firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
        return type.contains("application/json") && !type.contains("text/event-stream");
    }

    public static boolean isHtmlContentType(HttpHeaders headers) {
        if (headers == null) return false;
        String type = headers.firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
        return type.contains("text/html");
    }

    /**
     * 按字节上限读取完整 JSON 响应体
     */
    public static String readLimitedJson(InputStream body, int maxBytes) throws IOException {
        byte[] bytes = body.readNBytes(maxBytes + 1);
        Checks.isTrue(bytes.length <= maxBytes,
                () -> new LimitExceededException("响应正文超过 " + maxBytes + " 字节上限"));
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * 按字符上限读取剩余文本（用于流式接口意外返回完整 JSON 时的兜底读取）
     */
    public static String readLimitedRemaining(BufferedReader reader, int maxLineChars, int remainingChars)
            throws IOException {
        StringBuilder out = new StringBuilder();
        int cap = Math.max(0, remainingChars);
        String line;
        while ((line = readLine(reader, maxLineChars)) != null) {
            Checks.isTrue(out.length() + line.length() + 1 <= cap,
                    () -> new LimitExceededException("JSON 响应超过上限"));
            if (!out.isEmpty()) out.append('\n');
            out.append(line);
        }
        return out.toString();
    }

    /**
     * 按标准换行规则读取单行，在超过最大字符数前立即拒绝
     */
    public static String readLine(BufferedReader reader, int maxChars) throws IOException {
        Checks.isTrue(!Thread.currentThread().isInterrupted(),
                () -> new InterruptedIOException("SSE 读取被中断"));

        StringBuilder result = new StringBuilder();
        int value;
        while ((value = reader.read()) != -1) {
            if (value == '\n') return result.toString();
            if (value == '\r') return finishCarriageReturn(reader, result);
            Checks.isTrue(result.length() < maxChars,
                    () -> new LimitExceededException("SSE 行超过 " + maxChars + " 字符上限"));
            result.append((char) value);
        }
        return result.isEmpty() ? null : result.toString();
    }

    private static String finishCarriageReturn(BufferedReader reader, StringBuilder result) throws IOException {
        reader.mark(1);
        if (reader.read() != '\n') reader.reset();
        return result.toString();
    }

    /**
     * 按标准 SSE（event / data / 空行分帧）读取流；首行若以 '{' 开头则自动转交 JSON 兜底回调
     */
    public static <R> R readEventStream(InputStream body, Limits limits, Consumer<Frame> onFrame,
                                        Function<String, R> onBufferedJson, Supplier<R> onEnd) throws IOException {
        return readEventStream(body, limits, onFrame, null, onBufferedJson, onEnd);
    }

    /**
     * 按标准 SSE 读取流，并在收到注释心跳行（如 : ping）时回调 onHeartbeat
     */
    public static <R> R readEventStream(InputStream body, Limits limits, Consumer<Frame> onFrame, Runnable onHeartbeat,
                                        Function<String, R> onBufferedJson, Supplier<R> onEnd) throws IOException {
        Limits active = limits == null ? DEFAULT_LIMITS : limits;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            return drainEventStream(reader, active, onFrame, onHeartbeat, onBufferedJson, onEnd);
        }
    }

    private static <R> R drainEventStream(BufferedReader reader, Limits active, Consumer<Frame> onFrame,
                                          Runnable onHeartbeat, Function<String, R> onBufferedJson,
                                          Supplier<R> onEnd) throws IOException {
        FrameBuffer buffer = new FrameBuffer(onFrame, onHeartbeat);
        String line;
        while ((line = readLine(reader, active.getMaxLineChars())) != null) {
            // 尚未收到任何 SSE 帧前直接遇到 JSON 对象，按完整 JSON 响应兜底处理
            if (buffer.isLeadingJson(line)) return readBufferedJson(reader, active, line, onBufferedJson);
            buffer.acceptLine(line);
        }
        buffer.flushPending();
        return onEnd.get();
    }

    private static <R> R readBufferedJson(BufferedReader reader, Limits active, String firstLine,
                                          Function<String, R> onBufferedJson) throws IOException {
        int remaining = active.getMaxJsonBytes() - firstLine.length() - 1;
        String rest = readLimitedRemaining(reader, active.getMaxLineChars(), remaining);
        return onBufferedJson.apply(rest.isEmpty() ? firstLine : firstLine + "\n" + rest);
    }

    private static class FrameBuffer {

        private final Consumer<Frame> onFrame;
        private final Runnable onHeartbeat;
        private final StringBuilder data = new StringBuilder();
        private String eventName = "";
        private boolean sawFrame;

        private FrameBuffer(Consumer<Frame> onFrame, Runnable onHeartbeat) {
            this.onFrame = onFrame;
            this.onHeartbeat = onHeartbeat;
        }

        private boolean isLeadingJson(String line) {
            return data.isEmpty() && !sawFrame && line.stripLeading().startsWith("{");
        }

        private void acceptLine(String line) {
            // 空行表示一帧结束，派发当前已收集的 event + data
            if (line.isBlank()) {
                flushFrame();
                return;
            }
            // 冒号开头的注释行视为服务端心跳
            if (line.startsWith(":")) {
                notifyHeartbeat();
                return;
            }
            if (line.startsWith("event:")) {
                eventName = line.substring(6).strip();
                return;
            }
            if (!line.startsWith("data:")) return;
            if (!data.isEmpty()) data.append('\n');
            data.append(line.substring(5).stripLeading());
        }

        private void notifyHeartbeat() {
            if (onHeartbeat != null) onHeartbeat.run();
        }

        private void flushFrame() {
            flushPending();
            eventName = "";
            data.setLength(0);
        }

        private void flushPending() {
            if (data.isEmpty() && eventName.isEmpty()) return;
            sawFrame = true;
            onFrame.accept(new Frame(eventName, data.toString()));
        }
    }
}
