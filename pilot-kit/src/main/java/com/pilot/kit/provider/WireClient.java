package com.pilot.kit.provider;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/**
 * 统一 Provider 传输客户端（P3）：串联中间件链、受限 HTTP / SSE 读取与任意 {@link WireAdapter}。
 */
public final class WireClient {
    private static final int ERROR_BYTES = 64 * 1024;

    private final HttpClient httpClient;
    private final WireAdapter adapter;
    private final List<WireMiddleware> middlewares;
    private final SseReader.Limits limits;

    public WireClient(HttpClient httpClient, WireAdapter adapter, List<WireMiddleware> middlewares) {
        this(httpClient, adapter, middlewares, SseReader.DEFAULT_LIMITS);
    }

    public WireClient(HttpClient httpClient, WireAdapter adapter, List<WireMiddleware> middlewares,
        SseReader.Limits limits) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.middlewares = middlewares == null ? List.of() : List.copyOf(middlewares);
        this.limits = limits == null ? SseReader.DEFAULT_LIMITS : limits;
    }

    public WireAdapter adapter() {
        return adapter;
    }

    /** 走流式通道发送请求，若端点返回 JSON 则自动降级回填增量回调。 */
    public WireResponse stream(WireRequest request, WireResponse.DeltaSink sink) {
        WireResponse.DeltaSink safeSink = sink == null ? WireResponse.DeltaSink.NOOP : sink;
        WireMiddleware.Next terminal = this::executeStream;
        for (int i = middlewares.size() - 1; i >= 0; i--) {
            WireMiddleware mw = middlewares.get(i);
            WireMiddleware.Next next = terminal;
            terminal = (req, s) -> mw.intercept(req, s, next);
        }
        return terminal.proceed(request, safeSink);
    }

    private WireResponse executeStream(WireRequest request, WireResponse.DeltaSink sink) {
        HttpRequest httpRequest = adapter.buildRequest(request, true);
        try {
            HttpResponse<InputStream> response =
                httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    String raw = new String(body.readNBytes(ERROR_BYTES), StandardCharsets.UTF_8);
                    throw adapter.translateHttpError(response.statusCode(), response.headers(), raw);
                }
                if (SseReader.isJsonContentType(response.headers())) {
                    return emitParsedJson(SseReader.readLimitedJson(body, limits.maxJsonBytes()), request, sink);
                }
                WireAdapter.StreamDecoder decoder = adapter.openStream(request, sink);
                return SseReader.readEventStream(body, limits, decoder::onFrame,
                    raw -> emitParsedJson(raw, request, sink), decoder::finish);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("模型请求被中断", e);
        } catch (IOException e) {
            throw new IllegalStateException("模型流式传输失败：" + e.getMessage(), e);
        }
    }

    private WireResponse emitParsedJson(String rawJson, WireRequest request, WireResponse.DeltaSink sink) {
        WireResponse parsed = adapter.parseJson(rawJson, request);
        sink.emitReasoning(parsed.reasoning());
        sink.emitText(parsed.content());
        return parsed;
    }
}
