package com.pilot.kit.provider;

import com.pilot.kit.provider.model.WireFeature;
import com.pilot.kit.provider.model.WireRequest;
import com.pilot.kit.provider.model.WireResponse;
import lombok.Getter;

import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.util.Set;

/**
 * 单厂商模型协议适配器接口：只负责请求编码、响应解码与能力声明
 */
public interface WireAdapter {

    String id();

    Set<WireFeature> features();

    HttpRequest buildRequest(WireRequest request, boolean stream);

    WireResponse parseJson(String rawJson, WireRequest request);

    StreamDecoder openStream(WireRequest request, WireDeltaSink sink);

    /**
     * 将非 2xx HTTP 响应翻译为带状态码与退避时间的异常
     */
    default WireHttpException translateHttpError(int statusCode, HttpHeaders headers, String rawBody) {
        long retryAfterMs = parseRetryAfterMs(headers);
        String bodyText = rawBody == null ? "" : rawBody.strip();
        return new WireHttpException(statusCode, retryAfterMs,
                id() + " 返回 HTTP " + statusCode + "：" + bodyText);
    }

    interface StreamDecoder {

        void onFrame(SseReader.Frame frame);

        WireResponse finish();
    }

    /**
     * 上游 HTTP 错误异常（携带状态码与 Retry-After 毫秒数）
     */
    @Getter
    class WireHttpException extends RuntimeException {

        private final int statusCode; // HTTP 状态码
        private final long retryAfterMs; // 上游建议退避毫秒数（无则为 -1）

        public WireHttpException(int statusCode, long retryAfterMs, String message) {
            super(message);
            this.statusCode = statusCode;
            this.retryAfterMs = retryAfterMs;
        }

        public boolean isRetryable() {
            return statusCode == 429 || statusCode == 408 || statusCode >= 500;
        }
    }

    /**
     * 解析响应头中的 retry-after-ms 或秒级 retry-after，解析失败返回 -1
     */
    static long parseRetryAfterMs(HttpHeaders headers) {
        if (headers == null) {
            return -1L;
        }

        String ms = headers.firstValue("retry-after-ms").orElse("");
        if (!ms.isBlank()) {
            try {
                return Math.max(0L, Long.parseLong(ms.strip()));
            } catch (NumberFormatException ignored) {
                // 回退解析秒级 Retry-After
            }
        }

        String seconds = headers.firstValue("retry-after").orElse("");
        if (!seconds.isBlank()) {
            try {
                return Math.max(0L, (long) Math.ceil(Double.parseDouble(seconds.strip()) * 1000.0));
            } catch (NumberFormatException ignored) {
                return -1L;
            }
        }
        return -1L;
    }
}
