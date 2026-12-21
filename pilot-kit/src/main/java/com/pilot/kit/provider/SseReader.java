package com.pilot.kit.provider;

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

import com.pilot.kit.util.Checks;

/**
 * 统一的受限 SSE 流读取与非 SSE JSON 兜底器（P3）。
 * 被 OpenAI Chat、Anthropic Messages、OpenAI Responses 及任意自定义 {@link WireAdapter} 共同复用，
 * 避免每家客户端各自重复实现行长限制、event/data 拼接与首行 JSON 回退逻辑。
 */
public final class SseReader {
    public static final int DEFAULT_MAX_LINE_CHARS = 1024 * 1024;
    public static final int DEFAULT_MAX_JSON_BYTES = 32 * 1024 * 1024;
    public static final Limits DEFAULT_LIMITS = new Limits(DEFAULT_MAX_LINE_CHARS, DEFAULT_MAX_JSON_BYTES);

    public record Frame(String event, String data) {
    }

    public record Limits(int maxLineChars, int maxJsonBytes) {
    }

    /** 单行或兜底 JSON 超过上限时抛出的受检异常，供上层按永久性响应超限归类。 */
    public static final class LimitExceededException extends IOException {
        public LimitExceededException(String message) {
            super(message);
        }
    }

    private SseReader() {
    }

    /** 响应头明确声明为 JSON 且非 SSE 时返回 true。 */
    public static boolean isJsonContentType(HttpHeaders headers) {
        if (headers == null) {
            return false;
        }
        String type = headers.firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
        return type.contains("application/json") && !type.contains("text/event-stream");
    }

    /** 响应头为 HTML 错误页时返回 true。 */
    public static boolean isHtmlContentType(HttpHeaders headers) {
        if (headers == null) {
            return false;
        }
        String type = headers.firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
        return type.contains("text/html");
    }

    /** 按字节上限读取完整 JSON 响应体。 */
    public static String readLimitedJson(InputStream body, int maxBytes) throws IOException {
        byte[] bytes = body.readNBytes(maxBytes + 1);
        Checks.isTrue(bytes.length <= maxBytes, () -> new LimitExceededException("响应正文超过 " + maxBytes + " 字节上限"));
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /** 按字符上限读取剩余文本（用于流式接口返回完整 JSON 时的兜底读取）。 */
    public static String readLimitedRemaining(BufferedReader reader, int maxLineChars, int remainingChars)
        throws IOException {
        StringBuilder out = new StringBuilder();
        int cap = Math.max(0, remainingChars);
        String line;
        while ((line = readLine(reader, maxLineChars)) != null) {
            Checks.isTrue(out.length() + line.length() + 1 <= cap, () -> new LimitExceededException("JSON 响应超过上限"));
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append(line);
        }
        return out.toString();
    }

    /** 与 BufferedReader.readLine 一致的换行规则，但在超长行分配完成前立即拒绝。 */
    public static String readLine(BufferedReader reader, int maxChars) throws IOException {
        Checks.isTrue(!Thread.currentThread().isInterrupted(), () -> new InterruptedIOException("SSE 读取被中断"));
        StringBuilder result = new StringBuilder();
        int value;
        while ((value = reader.read()) != -1) {
            if (value == '\n') {
                return result.toString();
            }
            if (value == '\r') {
                reader.mark(1);
                if (reader.read() != '\n') {
                    reader.reset();
                }
                return result.toString();
            }
            Checks.isTrue(result.length() < maxChars,
                () -> new LimitExceededException("SSE 行超过 " + maxChars + " 字符上限"));
            result.append((char)value);
        }
        return result.isEmpty() ? null : result.toString();
    }

    /**
     * 按标准 SSE（{@code event:} / {@code data:} / 空行分帧）读取流；
     * 若尚未收到任何帧前首行以 {@code &#123;} 开头，则自动作为完整 JSON 交给 {@code onBufferedJson} 处理。
     */
    public static <R> R readEventStream(InputStream body, Limits limits, Consumer<Frame> onFrame,
        Function<String, R> onBufferedJson, Supplier<R> onEnd) throws IOException {
        return readEventStream(body, limits, onFrame, null, onBufferedJson, onEnd);
    }

    /**
     * 按标准 SSE 读取流，并在收到注释心跳行（如 {@code : ping} / {@code : keepalive}）时回调 {@code onHeartbeat}。
     */
    public static <R> R readEventStream(InputStream body, Limits limits, Consumer<Frame> onFrame, Runnable onHeartbeat,
        Function<String, R> onBufferedJson, Supplier<R> onEnd) throws IOException {
        Limits active = limits == null ? DEFAULT_LIMITS : limits;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            String eventName = "";
            StringBuilder data = new StringBuilder();
            boolean sawFrame = false;
            String line;
            while ((line = readLine(reader, active.maxLineChars())) != null) {
                if (data.isEmpty() && !sawFrame && line.stripLeading().startsWith("{")) {
                    String rest =
                        readLimitedRemaining(reader, active.maxLineChars(), active.maxJsonBytes() - line.length() - 1);
                    return onBufferedJson.apply(rest.isEmpty() ? line : line + "\n" + rest);
                }
                if (line.isBlank()) {
                    if (!data.isEmpty() || !eventName.isEmpty()) {
                        sawFrame = true;
                        onFrame.accept(new Frame(eventName, data.toString()));
                    }
                    eventName = "";
                    data.setLength(0);
                    continue;
                }
                if (line.startsWith(":")) {
                    if (onHeartbeat != null) {
                        onHeartbeat.run();
                    }
                    continue;
                }
                if (line.startsWith("event:")) {
                    eventName = line.substring(6).strip();
                } else if (line.startsWith("data:")) {
                    if (!data.isEmpty()) {
                        data.append('\n');
                    }
                    data.append(line.substring(5).stripLeading());
                }
            }
            if (!data.isEmpty() || !eventName.isEmpty()) {
                onFrame.accept(new Frame(eventName, data.toString()));
            }
        }
        return onEnd.get();
    }
}
