package com.pilot.kit.provider;

import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.util.Set;

/**
 * 单厂商协议适配器接口（P3）：只负责线格式编解码与特性声明，
 * 传输、SSE 拆帧、超时、重试、缓存与度量全部交给 {@link WireClient} 与 {@link SseReader}。
 */
public interface WireAdapter {
    /** 协议唯一标识（如 openai-chat / anthropic-messages / gemini-generate-content）。 */
    String id();

    /** 声明该适配器原生支持的特性集合。 */
    Set<WireFeature> features();

    /** 将协议无关请求编码为具体厂商 HTTP 请求。 */
    HttpRequest buildRequest(WireRequest request, boolean stream);

    /** 解析非流式（或流式端点兜底返回的）完整 JSON 响应。 */
    WireResponse parseJson(String rawJson, WireRequest request);

    /** 打开本次流式解码器，逐帧消费 {@link SseReader.Frame} 并产出最终 {@link WireResponse}。 */
    StreamDecoder openStream(WireRequest request, WireResponse.DeltaSink sink);

    /** 将非 2xx HTTP 响应翻译为带状态码与退避信息的异常。 */
    default WireHttpException translateHttpError(int statusCode, HttpHeaders headers, String rawBody) {
        long retryAfterMs = parseRetryAfterMs(headers);
        return new WireHttpException(statusCode, retryAfterMs,
            id() + " 返回 HTTP " + statusCode + "：" + (rawBody == null ? "" : rawBody.strip()));
    }

    interface StreamDecoder {
        void onFrame(SseReader.Frame frame);

        WireResponse finish();
    }

    final class WireHttpException extends RuntimeException {
        private final int statusCode;
        private final long retryAfterMs;

        public WireHttpException(int statusCode, long retryAfterMs, String message) {
            super(message);
            this.statusCode = statusCode;
            this.retryAfterMs = retryAfterMs;
        }

        public int statusCode() {
            return statusCode;
        }

        public long retryAfterMs() {
            return retryAfterMs;
        }

        public boolean retryable() {
            return statusCode == 429 || statusCode == 408 || statusCode >= 500;
        }
    }

    static long parseRetryAfterMs(HttpHeaders headers) {
        if (headers == null) {
            return -1L;
        }
        String ms = headers.firstValue("retry-after-ms").orElse("");
        if (!ms.isBlank()) {
            try {
                return Math.max(0L, Long.parseLong(ms.strip()));
            } catch (NumberFormatException ignored) {
                // 回退秒级 Retry-After
            }
        }
        String sec = headers.firstValue("retry-after").orElse("");
        if (!sec.isBlank()) {
            try {
                return Math.max(0L, (long)Math.ceil(Double.parseDouble(sec.strip()) * 1000.0));
            } catch (NumberFormatException ignored) {
                return -1L;
            }
        }
        return -1L;
    }
}
