package com.pilot.core.model;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.kit.provider.GeminiGenerateContentAdapter;
import com.pilot.kit.provider.SseReader;
import com.pilot.kit.provider.WireAdapter;
import com.pilot.kit.provider.WireClient;
import com.pilot.kit.provider.WireMiddleware;
import com.pilot.kit.provider.WireRequest;
import com.pilot.kit.provider.WireResponse;

import tools.jackson.databind.ObjectMapper;

/**
 * 将 {@link WireClient} + {@link WireAdapter} 桥接为 {@link ModelClient}（P3 生产接入）：
 * 新增厂商只需实现轻量的 {@link WireAdapter}，即可直接接入 AgentLoop、重试预算、用量统计与流式输出。
 */
public final class WireModelClient implements ModelClient {
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(90);

    private final WireClient wireClient;
    private final String model;
    private final Duration requestTimeout;
    private volatile Duration idleTimeout;
    private volatile ModelProfile profile;
    private volatile ModelCapacity capacityOverride;

    public WireModelClient(WireClient wireClient, String model, Duration requestTimeout, ModelProfile profile) {
        this.wireClient = Objects.requireNonNull(wireClient, "wireClient must not be null");
        this.model = Objects.requireNonNull(model, "model must not be null");
        this.requestTimeout = requestTimeout == null ? DEFAULT_TIMEOUT : requestTimeout;
        this.idleTimeout = this.requestTimeout;
        this.profile = profile == null ? ModelProfile.generic() : profile;
    }

    /** 构造基于 {@link GeminiGenerateContentAdapter} 的 Google Gemini 原生协议客户端。 */
    public static WireModelClient gemini(HttpClient httpClient, ObjectMapper mapper, URI endpoint, String apiKey,
        String model, Duration timeout, Duration idleTimeout, ModelProfile profile) {
        WireAdapter adapter = new GeminiGenerateContentAdapter(mapper, endpoint, apiKey);
        WireClient wire = new WireClient(httpClient, adapter, List.of());
        return new WireModelClient(wire, model, timeout, profile).withIdleTimeout(idleTimeout);
    }

    public static WireModelClient of(HttpClient httpClient, WireAdapter adapter, List<WireMiddleware> middlewares,
        String model, Duration timeout, ModelProfile profile) {
        return new WireModelClient(new WireClient(httpClient, adapter, middlewares), model, timeout, profile);
    }

    public WireModelClient withIdleTimeout(Duration timeout) {
        if (timeout != null) {
            this.idleTimeout = timeout;
        }
        return this;
    }

    public WireModelClient withProfile(ModelProfile value) {
        this.profile = Objects.requireNonNull(value, "profile must not be null");
        return this;
    }

    public WireModelClient withCapacity(ModelCapacity value) {
        this.capacityOverride = value;
        return this;
    }

    @Override
    public ModelProfile profile() {
        return profile;
    }

    @Override
    public ModelCapacity capacity() {
        ModelCapacity override = capacityOverride;
        return override != null ? override : ModelCapacity.active();
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
        try {
            return toModelResponse(wireClient.call(toWireRequest(messages, tools)));
        } catch (RuntimeException e) {
            throw translateFailure(e);
        }
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
        Consumer<String> reasoningDelta) {
        try {
            WireResponse.DeltaSink sink = new WireResponse.DeltaSink(textDelta, reasoningDelta);
            return toModelResponse(wireClient.stream(toWireRequest(messages, tools), sink));
        } catch (RuntimeException e) {
            throw translateFailure(e);
        }
    }

    private WireRequest toWireRequest(List<Message> messages, List<ToolDefinition> tools) {
        List<WireRequest.WireMessage> wireMessages =
            messages == null ? List.of() : messages.stream().map(WireModelClient::toWireMessage).toList();
        List<WireRequest.WireTool> wireTools = tools == null ? List.of()
            : tools.stream().map(t -> new WireRequest.WireTool(t.name(), t.description(), t.parameters())).toList();
        return new WireRequest(model, wireMessages, wireTools, requestTimeout, idleTimeout, Map.of());
    }

    private static WireRequest.WireMessage toWireMessage(Message msg) {
        List<WireRequest.WireToolCall> calls = msg.toolCalls() == null ? List.of() : msg.toolCalls().stream()
            .map(tc -> new WireRequest.WireToolCall(tc.callId(), tc.name(), tc.args())).toList();
        return new WireRequest.WireMessage(msg.role(), msg.content(), calls, msg.toolCallId(), msg.reasoningContent());
    }

    private static ModelResponse toModelResponse(WireResponse res) {
        List<ToolCall> calls =
            res.toolCalls().stream().map(tc -> new ToolCall(tc.callId(), tc.name(), tc.args())).toList();
        WireResponse.WireUsage wu = res.usage();
        ModelUsage usage = wu != null && wu.reported() ? new ModelUsage(wu.inputTokens(), wu.outputTokens(), 0L,
            wu.cachedInputTokens(), 0L, true, wu.cachedInputTokens() > 0, false) : ModelUsage.unknown();
        ModelResponse.FinishReason finish = !calls.isEmpty() ? ModelResponse.FinishReason.TOOL_CALLS
            : ModelResponse.FinishReason.fromWire(res.finishReason());
        return new ModelResponse(res.content(), calls, usage, finish, res.reasoning());
    }

    private static ModelClientException translateFailure(RuntimeException error) {
        if (error instanceof ModelClientException existing) {
            return existing;
        }
        if (error instanceof WireAdapter.WireHttpException httpErr) {
            ModelFailureKind kind = ModelFailureSignals.statusKind(httpErr.statusCode(), httpErr.getMessage());
            return ModelClientException.httpError(kind, httpErr.statusCode(), httpErr.retryAfterMs(),
                httpErr.getMessage());
        }
        if (error.getCause() instanceof SseReader.LimitExceededException) {
            return new ModelClientException(ModelFailureKind.PERMANENT, error.getMessage(), error);
        }
        String msg = error.getMessage() == null ? "模型调用失败" : error.getMessage();
        if (msg.contains("被中断") || Thread.currentThread().isInterrupted()) {
            return new ModelClientException(ModelFailureKind.INTERRUPTED, msg, error);
        }
        return new ModelClientException(ModelFailureKind.NETWORK, msg, error);
    }
}
