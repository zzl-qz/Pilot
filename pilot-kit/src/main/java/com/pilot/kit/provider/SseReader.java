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
 * 带大小上限的 SSE 流式读取工具，同时兼容“明明要流式却直接吐完整 JSON”的上游响应
 */
public final class SseReader {

    public static final int DEFAULT_MAX_LINE_CHARS = 1024 * 1024; // 单行最多 1M 字符，防止超长异常行撑爆内存
    public static final int DEFAULT_MAX_JSON_BYTES = 32 * 1024 * 1024; // 非流式 JSON 兜底响应最大 32MB
    public static final Limits DEFAULT_LIMITS = new Limits(DEFAULT_MAX_LINE_CHARS, DEFAULT_MAX_JSON_BYTES); // 默认限额组合

    /**
     * 一条完整的 SSE 事件帧（对应 event: 和多行 data: 拼出来的正文）
     */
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

    /**
     * 单行字符数和兜底整包 JSON 字节数的上限配置
     */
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

    /**
     * 上游返回超过长度或体积上限时抛出的异常
     */
    public static class LimitExceededException extends IOException {
        public LimitExceededException(String message) {
            super(message);
        }
    }

    private SseReader() {
    }

    /**
     * 判断响应头是不是纯 JSON（刻意排除 text/event-stream，避免把 SSE 流误当整包 JSON）
     */
    public static boolean isJsonContentType(HttpHeaders headers) {
        if (headers == null) return false;
        String type = headers.firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
        return type.contains("application/json") && !type.contains("text/event-stream");
    }

    /**
     * 判断响应头是不是 HTML（常用于识别网关报错页或代理拦截页）
     */
    public static boolean isHtmlContentType(HttpHeaders headers) {
        if (headers == null) return false;
        String type = headers.firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
        return type.contains("text/html");
    }

    /**
     * 按字节上限读取完整 JSON 响应体；故意多读 1 字节来立刻判断有没有超限，不用把超大响应全塞进内存
     */
    public static String readLimitedJson(InputStream body, int maxBytes) throws IOException {
        byte[] bytes = body.readNBytes(maxBytes + 1);
        Checks.isTrue(bytes.length <= maxBytes,
                () -> new LimitExceededException("响应正文超过 " + maxBytes + " 字节上限"));
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * 接着把流里剩余的行读完并拼成完整文本（用于流式接口意外直接吐完整 JSON 时的兜底）
     */
    public static String readLimitedRemaining(BufferedReader reader, int maxLineChars, int remainingChars)
            throws IOException {
        StringBuilder out = new StringBuilder();
        int cap = Math.max(0, remainingChars);
        String line;
        while ((line = readLine(reader, maxLineChars)) != null) {
            // 每读一行先算累计长度（含换行符），一旦超过剩余额度立刻停读
            Checks.isTrue(out.length() + line.length() + 1 <= cap,
                    () -> new LimitExceededException("JSON 响应超过上限"));
            if (!out.isEmpty()) out.append('\n');
            out.append(line);
        }
        return out.toString();
    }

    /**
     * 按标准换行规则（\n / \r\n / \r）逐字读一行；线程已中断或超出字符上限时立刻停读
     */
    public static String readLine(BufferedReader reader, int maxChars) throws IOException {
        // 先看线程有没有被外部取消，避免已经中断了还继续往下读
        Checks.isTrue(!Thread.currentThread().isInterrupted(),
                () -> new InterruptedIOException("SSE 读取被中断"));

        // 逐个字符读取并实时盯紧上限，遇到换行就立刻返回当前行
        StringBuilder result = new StringBuilder();
        int value;
        while ((value = reader.read()) != -1) {
            if (value == '\n') return result.toString();
            if (value == '\r') return finishCarriageReturn(reader, result);
            Checks.isTrue(result.length() < maxChars,
                    () -> new LimitExceededException("SSE 行超过 " + maxChars + " 字符上限"));
            result.append((char) value);
        }

        // 一个字符都没读到就遇到 EOF 返回 null，读了一半才到 EOF 则把已有内容返回出去
        return result.isEmpty() ? null : result.toString();
    }

    /**
     * 遇到 \r 时往前偷看一个字符：若是 \n 就一并吃掉（处理 \r\n），否则回退以免误吞下一行首字
     */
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
     * 按标准 SSE 读取流，并在收到注释心跳行（如 : ping）时顺带回调 onHeartbeat
     */
    public static <R> R readEventStream(InputStream body, Limits limits, Consumer<Frame> onFrame, Runnable onHeartbeat,
                                        Function<String, R> onBufferedJson, Supplier<R> onEnd) throws IOException {
        Limits active = limits == null ? DEFAULT_LIMITS : limits;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            return drainEventStream(reader, active, onFrame, onHeartbeat, onBufferedJson, onEnd);
        }
    }

    /**
     * 逐行驱动帧缓冲器消费整条 SSE 流；读到流尾时把最后一帧没遇空行的数据也刷出去
     */
    private static <R> R drainEventStream(BufferedReader reader, Limits active, Consumer<Frame> onFrame,
                                          Runnable onHeartbeat, Function<String, R> onBufferedJson,
                                          Supplier<R> onEnd) throws IOException {
        FrameBuffer buffer = new FrameBuffer(onFrame, onHeartbeat);
        String line;
        while ((line = readLine(reader, active.getMaxLineChars())) != null) {
            // 还没收到任何 SSE 帧就撞见 '{' 开头，说明上游直接回了整包 JSON，切走兜底解析
            if (buffer.isLeadingJson(line)) return readBufferedJson(reader, active, line, onBufferedJson);
            buffer.acceptLine(line);
        }
        // 流结束时兜底刷出最后一帧，再通知上层收尾汇总
        buffer.flushPending();
        return onEnd.get();
    }

    /**
     * 把已经读出的首行和剩余字节限额内的内容拼回完整 JSON，转交给非流式解析回调
     */
    private static <R> R readBufferedJson(BufferedReader reader, Limits active, String firstLine,
                                          Function<String, R> onBufferedJson) throws IOException {
        int remaining = active.getMaxJsonBytes() - firstLine.length() - 1;
        String rest = readLimitedRemaining(reader, active.getMaxLineChars(), remaining);
        return onBufferedJson.apply(rest.isEmpty() ? firstLine : firstLine + "\n" + rest);
    }

    /**
     * 边读边拼当前 SSE 帧的内部状态机：攒 event/data，遇空行派发，遇冒号注释行当心跳
     */
    private static class FrameBuffer {

        private final Consumer<Frame> onFrame; // 攒齐一帧后的业务回调
        private final Runnable onHeartbeat; // 收到服务端注释心跳行时的可选回调
        private final StringBuilder data = new StringBuilder(); // 当前帧已收集的多行 data: 正文
        private String eventName = ""; // 当前帧的 event: 事件名
        private boolean sawFrame; // 是否已经派发过至少一帧，用来区分“首行就是 JSON”

        private FrameBuffer(Consumer<Frame> onFrame, Runnable onHeartbeat) {
            this.onFrame = onFrame;
            this.onHeartbeat = onHeartbeat;
        }

        /**
         * 判断当前行是不是“上游直接返回整包 JSON”的开头：只在还没见过任何 SSE 数据前检查
         */
        private boolean isLeadingJson(String line) {
            return data.isEmpty() && !sawFrame && line.stripLeading().startsWith("{");
        }

        /**
         * 吃进一行 SSE 原始文本：空行触发派发，冒号行当心跳，其余按 event:/data: 分别收集
         */
        private void acceptLine(String line) {
            // 空行代表这一帧结束了，把攒好的 event + data 派发出去
            if (line.isBlank()) {
                flushFrame();
                return;
            }

            // 冒号开头的属于 SSE 注释（常用作保活心跳），触发心跳回调后跳过
            if (line.startsWith(":")) {
                notifyHeartbeat();
                return;
            }

            // 记录事件名（event: 后面的内容）
            if (line.startsWith("event:")) {
                eventName = line.substring(6).strip();
                return;
            }

            // 其余只关心 data: 行，多条 data: 按 SSE 规范用换行符拼在一起
            if (!line.startsWith("data:")) return;
            if (!data.isEmpty()) data.append('\n');
            data.append(line.substring(5).stripLeading());
        }

        private void notifyHeartbeat() {
            if (onHeartbeat != null) onHeartbeat.run();
        }

        /**
         * 派发当前帧并重置缓冲，准备接下一帧
         */
        private void flushFrame() {
            flushPending();
            eventName = "";
            data.setLength(0);
        }

        /**
         * 只要攒到了 data 或 eventName 就通知上层；纯空缓冲不发空帧
         */
        private void flushPending() {
            if (data.isEmpty() && eventName.isEmpty()) return;
            sawFrame = true;
            onFrame.accept(new Frame(eventName, data.toString()));
        }
    }
}
