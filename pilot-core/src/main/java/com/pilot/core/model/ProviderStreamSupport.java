package com.pilot.core.model;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.pilot.core.http.BoundedHttp;
import com.pilot.kit.provider.SseReader;

/**
 * 原生协议客户端（Anthropic Messages / OpenAI Responses）共享的受限流式传输桥接（P3）。
 * 底层连接截止时间交给 {@link BoundedHttp}，SSE 拆帧与非 SSE JSON 兜底统一委托给 {@link SseReader}。
 */
final class ProviderStreamSupport {
    private static final SseReader.Limits STREAM_LIMITS =
        new SseReader.Limits(BoundedHttp.SSE_LINE_CHARS, BoundedHttp.JSON_BYTES);

    private ProviderStreamSupport() {
    }

    static ModelResponse streamEventSse(HttpClient httpClient, HttpRequest request, Duration idleTimeout,
        Consumer<SseReader.Frame> onFrame, Function<String, ModelResponse> onBufferedJson,
        Supplier<ModelResponse> onEnd) {
        try (var response = BoundedHttp.openEventStream(httpClient, request, idleTimeout, BoundedHttp.STREAM_BYTES)) {
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                response.enableByteProgress();
                String raw = new String(response.body().readNBytes(BoundedHttp.ERROR_BYTES), StandardCharsets.UTF_8);
                ModelHttp.throwNativeHttpError(response.statusCode(), response.headers(), raw);
            }
            if (SseReader.isJsonContentType(response.headers())) {
                response.enableByteProgress();
                return onBufferedJson.apply(SseReader.readLimitedJson(response.body(), BoundedHttp.JSON_BYTES));
            }
            return SseReader.readEventStream(response.body(), STREAM_LIMITS, frame -> {
                if (frame.data() != null && !frame.data().isBlank()) {
                    response.recordProgress();
                }
                onFrame.accept(frame);
            }, onBufferedJson, onEnd);
        } catch (InterruptedException e) {
            throw ModelHttp.wrapInterrupted(e);
        } catch (IOException e) {
            throw ModelHttp.wrapIo(e);
        }
    }
}
