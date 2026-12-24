package com.pilot.core.model;

import com.pilot.core.http.BoundedHttp;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.kit.provider.SseReader;
import lombok.EqualsAndHashCode;
import lombok.Getter;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 原生协议客户端与 Chat 客户端共享的受限流式传输桥接：
 * 提供慢推理模型两段流式超时（首字 TTFT 与帧间空闲）、SSE 心跳上限与受限事件流读取
 */
public final class ProviderStreamSupport {

    public static final long DEFAULT_FIRST_EVENT_SECONDS = 180; // 普通模型默认首字超时秒数
    public static final long REASONING_FIRST_EVENT_SECONDS = 360; // 深度推理模型默认首字超时秒数
    public static final long HIGH_EFFORT_FIRST_EVENT_SECONDS = 480; // 高档位推理首字超时秒数
    public static final long DEFAULT_HEARTBEAT_LIMIT_SECONDS = 480; // 连续心跳空转上限秒数

    private static final long PRODUCTION_IDLE_FLOOR_SECONDS = 120; // 触发生产级慢推理保底的空闲阈值秒数
    private static final Set<String> HIGH_EFFORTS = Set.of("high", "xhigh", "max");
    private static final Set<String> SLOW_REASONING_PREFIXES =
            Set.of("gpt-6", "codex", "deepseek-reasoner", "deepseek-r1", "qwq");
    private static final SseReader.Limits STREAM_LIMITS =
            new SseReader.Limits(BoundedHttp.SSE_LINE_CHARS, BoundedHttp.JSON_BYTES);

    /**
     * 解析后的两段流式超时与心跳总上限
     */
    @Getter
    @EqualsAndHashCode
    public static class StreamTimeouts {
        private final Duration firstEventTimeout; // 首字事件等待上限
        private final Duration interEventIdleTimeout; // 帧间空闲等待上限
        private final Duration heartbeatLimit; // 连续心跳无进展上限

        // 封装解析好的首字超时、帧间空闲超时和连续心跳上限
        public StreamTimeouts(Duration firstEventTimeout, Duration interEventIdleTimeout, Duration heartbeatLimit) {
            this.firstEventTimeout = firstEventTimeout;
            this.interEventIdleTimeout = interEventIdleTimeout;
            this.heartbeatLimit = heartbeatLimit;
        }

        public Duration firstEventTimeout() {
            return firstEventTimeout;
        }

        public Duration interEventIdleTimeout() {
            return interEventIdleTimeout;
        }

        public Duration heartbeatLimit() {
            return heartbeatLimit;
        }
    }

    private ProviderStreamSupport() {
    }

    /**
     * 判断模型是否属于首字思考耗时长的深度推理家族（gpt-6/codex/o1-o4/thinking/reasoner/r1/qwq）
     */
    public static boolean isSlowReasoningModel(String model) {
        String normalized = stripVendorPrefix(model);
        if (normalized.isEmpty()) {
            return false;
        }

        // 匹配首字思考普遍偏慢的深度推理系列（gpt-6、codex、r1/reasoner、qwq、gpt-5-pro 与 o1/o3/o4）
        for (String prefix : SLOW_REASONING_PREFIXES) {
            if (normalized.startsWith(prefix)) {
                return true;
            }
        }
        if (normalized.contains("-codex") || normalized.contains("thinking")) {
            return true;
        }
        if (normalized.startsWith("gpt-5") && normalized.contains("pro")) {
            return true;
        }
        return isOpenAiOSeries(normalized);
    }

    // 去掉中转厂商路径前缀（如 openai/）并转小写
    private static String stripVendorPrefix(String model) {
        if (model == null || model.isBlank()) {
            return "";
        }
        String normalized = model.strip().toLowerCase(Locale.ROOT);
        int slash = normalized.lastIndexOf('/');
        return slash >= 0 && slash + 1 < normalized.length() ? normalized.substring(slash + 1) : normalized;
    }

    // 识别 OpenAI o1 / o3 / o4 系列（要求后面紧跟分隔符或结束，防误伤其他型号）
    private static boolean isOpenAiOSeries(String normalized) {
        if (normalized.length() < 2 || normalized.charAt(0) != 'o') {
            return false;
        }
        char gen = normalized.charAt(1);
        if (gen != '1' && gen != '3' && gen != '4') {
            return false;
        }
        return normalized.length() == 2 || isDelimiter(normalized.charAt(2));
    }

    /**
     * 判断推理力度是否处于高耗时档位（high / xhigh / max）
     */
    public static boolean isHighReasoningEffort(String effort) {
        return effort != null && HIGH_EFFORTS.contains(effort.strip().toLowerCase(Locale.ROOT));
    }

    /**
     * 计算模型在当前思考配置下的默认首字 TTFT 时限（秒）
     */
    public static long defaultFirstEventSeconds(String model, String reasoningEffort, boolean thinkingActive) {
        boolean slowModel = isSlowReasoningModel(model);
        boolean highEffort = isHighReasoningEffort(reasoningEffort);
        if (slowModel && highEffort) {
            return HIGH_EFFORT_FIRST_EVENT_SECONDS;
        }
        if (slowModel || thinkingActive || highEffort) {
            return REASONING_FIRST_EVENT_SECONDS;
        }
        return DEFAULT_FIRST_EVENT_SECONDS;
    }

    /**
     * 结合当前请求作用域的超时放宽倍率，解析两段流式超时与心跳总上限，并均封顶至总请求超时
     */
    public static StreamTimeouts resolveStreamTimeouts(String model, String reasoningEffort, boolean thinkingActive,
            Duration requestTimeout, Duration configuredIdleTimeout, Duration explicitFirstEvent,
            Duration explicitHeartbeatLimit) {
        // 1. 确定基础帧间超时和当前生效推理力度（线程作用域优先级高于客户端默认配置）
        Duration total = isPositive(requestTimeout) ? requestTimeout : configuredIdleTimeout;
        Duration interEvent = isPositive(configuredIdleTimeout) ? configuredIdleTimeout : total;
        String effectiveEffort = ModelRequestScope.current().reasoningEffort();
        if (effectiveEffort == null || effectiveEffort.isBlank()) {
            effectiveEffort = reasoningEffort;
        }

        // 2. 仅在生产级长超时（>= 120s）下抬高慢推理首字与心跳保底，避免单元测试配短超时被拉长卡死
        boolean productionScale = interEvent.compareTo(Duration.ofSeconds(PRODUCTION_IDLE_FLOOR_SECONDS)) >= 0;
        Duration firstEvent;
        if (isPositive(explicitFirstEvent)) {
            firstEvent = explicitFirstEvent;
        } else if (productionScale) {
            Duration floor = Duration.ofSeconds(defaultFirstEventSeconds(model, effectiveEffort, thinkingActive));
            firstEvent = interEvent.compareTo(floor) >= 0 ? interEvent : floor;
        } else {
            firstEvent = interEvent;
        }

        Duration heartbeat;
        if (isPositive(explicitHeartbeatLimit)) {
            heartbeat = explicitHeartbeatLimit;
        } else if (productionScale) {
            Duration floor = Duration.ofSeconds(DEFAULT_HEARTBEAT_LIMIT_SECONDS);
            heartbeat = firstEvent.compareTo(floor) >= 0 ? firstEvent : floor;
        } else {
            heartbeat = interEvent.multipliedBy(2);
        }

        // 3. 叠加重试放宽倍率，并统一封顶到单次总请求超时以内
        double scale = ModelRequestScope.currentTimeoutScale();
        return new StreamTimeouts(scaleAndCap(firstEvent, scale, total), scaleAndCap(interEvent, scale, total),
                scaleAndCap(heartbeat, scale, total));
    }

    /**
     * 按请求作用域中的自适应放宽倍率缩放单个超时，并封顶至总超时
     */
    public static Duration scaleTimeout(Duration base, Duration totalCap) {
        return scaleAndCap(base, ModelRequestScope.currentTimeoutScale(), totalCap);
    }

    // 按倍率拉长单个超时并用总超时封顶
    private static Duration scaleAndCap(Duration value, double scale, Duration cap) {
        Duration scaled = value;
        if (Double.isFinite(scale) && scale > 1.0) {
            long nanos = Math.round(value.toNanos() * scale);
            scaled = nanos > 0 ? Duration.ofNanos(nanos) : value;
        }
        if (isPositive(cap) && scaled.compareTo(cap) > 0) {
            return cap;
        }
        return scaled;
    }

    private static boolean isPositive(Duration value) {
        return value != null && !value.isNegative() && !value.isZero();
    }

    private static boolean isDelimiter(char c) {
        return c == '-' || c == '.' || c == '_';
    }

    static ModelResponse streamEventSse(HttpClient httpClient, HttpRequest request, Duration idleTimeout,
            Consumer<SseReader.Frame> onFrame, Function<String, ModelResponse> onBufferedJson,
            Supplier<ModelResponse> onEnd) {
        return streamEventSse(httpClient, request, new StreamTimeouts(idleTimeout, idleTimeout, idleTimeout), onFrame,
                onBufferedJson, onEnd);
    }

    // 打开受限 SSE 连接：拦截非 2xx 错误、HTML 代理页与整包 JSON 降级，正常 SSE 逐帧回调并刷新心跳/进度
    static ModelResponse streamEventSse(HttpClient httpClient, HttpRequest request, StreamTimeouts timeouts,
            Consumer<SseReader.Frame> onFrame, Function<String, ModelResponse> onBufferedJson,
            Supplier<ModelResponse> onEnd) {
        try (var response = BoundedHttp.openEventStream(httpClient, request, timeouts.firstEventTimeout(),
                timeouts.interEventIdleTimeout(), timeouts.heartbeatLimit(), BoundedHttp.STREAM_BYTES)) {
            // 1. 先排查非 2xx、网关 HTML 错误页和直接回了整包 JSON 的伪流响应
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                response.enableByteProgress();
                String raw = new String(response.body().readNBytes(BoundedHttp.ERROR_BYTES), StandardCharsets.UTF_8);
                ModelHttp.throwNativeHttpError(response.statusCode(), response.headers(), raw);
            }
            if (SseReader.isHtmlContentType(response.headers())) {
                response.enableByteProgress();
                String raw = new String(response.body().readNBytes(BoundedHttp.ERROR_BYTES), StandardCharsets.UTF_8);
                throw new ModelClientException(ModelFailureKind.TRANSIENT,
                        "流式模型端点返回了 HTML 代理错误页：" + ModelHttp.snippet(raw));
            }
            if (SseReader.isJsonContentType(response.headers())) {
                response.enableByteProgress();
                return onBufferedJson.apply(SseReader.readLimitedJson(response.body(), BoundedHttp.JSON_BYTES));
            }

            // 2. 正常 SSE 流：ping 算保活心跳，非空 data 算实质进展（用于区分“一直 ping 不吐字”的假活）
            return SseReader.readEventStream(response.body(), STREAM_LIMITS, frame -> {
                if ("ping".equalsIgnoreCase(frame.getEvent())) {
                    response.recordHeartbeat();
                } else if (frame.getData() != null && !frame.getData().isBlank()) {
                    response.recordProgress();
                }
                onFrame.accept(frame);
            }, response::recordHeartbeat, onBufferedJson, onEnd);
        } catch (InterruptedException e) {
            throw ModelHttp.wrapInterrupted(e);
        } catch (IOException e) {
            throw ModelHttp.wrapIo(e);
        }
    }
}
