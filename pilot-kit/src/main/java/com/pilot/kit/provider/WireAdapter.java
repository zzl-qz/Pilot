package com.pilot.kit.provider;

import com.pilot.kit.provider.model.WireFeature;
import com.pilot.kit.provider.model.WireRequest;
import com.pilot.kit.provider.model.WireResponse;
import lombok.Getter;

import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.util.Set;

/**
 * 单家模型厂商的协议翻译接口：只负责把通用请求拼成厂商 HTTP 请求、把 JSON 或 SSE 响应解回通用结果，不管网络发送和重试
 */
public interface WireAdapter {

    /** 厂商协议标识（用于日志和报错提示，如 gemini-generate-content） */
    String id();

    /** 声明该厂商支持哪些高级特性（如思考模式、图片、提示词缓存等） */
    Set<WireFeature> features();

    /** 把通用请求编码成可发出的 HTTP 请求，stream=true 时切到流式端点 */
    HttpRequest buildRequest(WireRequest request, boolean stream);

    /** 解析非流式（或流式降级）返回的整包 JSON 响应 */
    WireResponse parseJson(String rawJson, WireRequest request);

    /** 开启一次流式解码会话，边收 SSE 帧边往 sink 推增量 */
    StreamDecoder openStream(WireRequest request, WireDeltaSink sink);

    /**
     * 把非 2xx HTTP 响应转成带状态码和建议退避时间的异常，方便重试中间件决策
     */
    default WireHttpException translateHttpError(int statusCode, HttpHeaders headers, String rawBody) {
        long retryAfterMs = parseRetryAfterMs(headers);
        String bodyText = rawBody == null ? "" : rawBody.strip();
        return new WireHttpException(statusCode, retryAfterMs,
                id() + " 返回 HTTP " + statusCode + "：" + bodyText);
    }

    /**
     * 单次流式请求的帧解码器：每次收到 SSE 帧调 onFrame，流结束后调 finish 拿完整汇总结果
     */
    interface StreamDecoder {

        void onFrame(SseReader.Frame frame);

        WireResponse finish();
    }

    /**
     * 上游模型接口返回非 2xx 时抛出的异常（带上状态码和上游建议的重试等待毫秒数）
     */
    @Getter
    class WireHttpException extends RuntimeException {

        private final int statusCode; // HTTP 状态码
        private final long retryAfterMs; // 上游建议退避毫秒数（没有则返回 -1）

        public WireHttpException(int statusCode, long retryAfterMs, String message) {
            super(message);
            this.statusCode = statusCode;
            this.retryAfterMs = retryAfterMs;
        }

        /**
         * 429 限流、408 超时以及 5xx 服务端抖动属于可重试的临时错误
         */
        public boolean isRetryable() {
            return statusCode == 429 || statusCode == 408 || statusCode >= 500;
        }
    }

    /**
     * 从响应头里解析建议等待时间：优先看毫秒级 retry-after-ms，没有再看秒级 retry-after，解析不到返回 -1
     */
    static long parseRetryAfterMs(HttpHeaders headers) {
        if (headers == null) return -1L;

        long millis = parseRetryAfterMillisHeader(headers.firstValue("retry-after-ms").orElse(""));
        if (millis >= 0L) return millis;
        return parseRetryAfterSecondsHeader(headers.firstValue("retry-after").orElse(""));
    }

    /**
     * 解析毫秒级 retry-after-ms，负数钳到 0，非数字返回 -1
     */
    private static long parseRetryAfterMillisHeader(String raw) {
        if (raw.isBlank()) return -1L;
        try {
            return Math.max(0L, Long.parseLong(raw.strip()));
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    /**
     * 解析秒级 retry-after（支持小数秒并向上取整转成毫秒），非数字返回 -1
     */
    private static long parseRetryAfterSecondsHeader(String raw) {
        if (raw.isBlank()) return -1L;
        try {
            return Math.max(0L, (long) Math.ceil(Double.parseDouble(raw.strip()) * 1000.0));
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }
}
