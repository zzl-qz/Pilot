package com.pilot.core.model;

import com.pilot.core.message.Message;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Anthropic Messages 协议客户端：支持扩展/自适应思考、显式缓存控制与服务端托管网页工具
 */
public class AnthropicMessagesModelClient implements ModelClient {

    static final Set<String> VALID_EFFORTS = Set.of("low", "medium", "high", "max");
    static final int MIN_THINKING_BUDGET = 1024; // enabled 模式下思考预算最低 token 数

    /**
     * Anthropic 思考配置（off / enabled / adaptive）
     */
    @Getter
    @EqualsAndHashCode
    public static class ThinkingConfig {
        public static final ThinkingConfig OFF = new ThinkingConfig("off", 0, ""); // 关闭思考

        private final String mode; // 思考模式：off / enabled / adaptive
        private final int budgetTokens; // enabled 模式下的思考预算 token（最少 1024）
        private final String effort; // adaptive 模式下的输出强度（low / medium / high / max）

        public ThinkingConfig(String mode, int budgetTokens, String effort) {
            this.mode = mode == null || mode.isBlank() ? "off" : mode.strip().toLowerCase(Locale.ROOT);
            this.budgetTokens = Math.max(0, budgetTokens);
            this.effort = effort == null ? "" : effort.strip().toLowerCase(Locale.ROOT);
        }

        public static ThinkingConfig enabled(int budgetTokens) {
            return new ThinkingConfig("enabled", budgetTokens, "");
        }

        public static ThinkingConfig adaptive(String effort) {
            return new ThinkingConfig("adaptive", 0, effort);
        }

        public String mode() {
            return mode;
        }

        public int budgetTokens() {
            return budgetTokens;
        }

        public String effort() {
            return effort;
        }

        public boolean active() {
            return ("enabled".equals(mode) && budgetTokens >= MIN_THINKING_BUDGET) || "adaptive".equals(mode);
        }
    }

    private final HttpClient httpClient; // HTTP 传输客户端
    private final ObjectMapper mapper; // JSON 编解码器
    private final URI endpoint; // 归一化后的 messages 端点
    private final String apiKey; // x-api-key 鉴权密钥
    private final String model; // 目标模型名称
    private final Duration timeout; // 单次请求总超时
    private Duration idleTimeout; // 帧间空闲超时
    private Duration firstEventTimeout; // 首字等待超时
    private Duration heartbeatLimit; // 连续心跳上限
    private final Set<NativeCapability> nativeCapabilities; // 启用的原生能力集合
    private final ModelProfile profile; // 模型厂商画像
    private volatile ModelCapacity capacityOverride; // 显式覆盖的模型容量
    private ModelParameterState parameters = new ModelParameterState(); // 动态被拒参数状态
    private final String source; // 推理信封来源标识
    private String reasoningEffort = ""; // 用户配置的推理力度
    private volatile ThinkingConfig thinkingConfig = ThinkingConfig.OFF; // 扩展思考配置

    public AnthropicMessagesModelClient(HttpClient httpClient, ObjectMapper mapper, URI endpoint, String apiKey,
            String model, Duration timeout, ModelProfile profile, Set<NativeCapability> nativeCapabilities) {
        this.httpClient = httpClient;
        this.mapper = mapper;
        this.endpoint = resolveEndpoint(endpoint);
        this.apiKey = apiKey;
        this.model = model;
        this.timeout = timeout;
        this.idleTimeout = timeout;
        this.profile = profile == null ? ModelProfile.generic() : profile;
        this.nativeCapabilities = Copies.set(nativeCapabilities);
        this.source = ReasoningEnvelope.source(this.endpoint, "anthropic-messages", this.profile.provider(), model,
                apiKey);
    }

    public AnthropicMessagesModelClient withParameterState(ModelParameterState state) {
        this.parameters = Checks.isNotNull(state, "state 不能为空");
        return this;
    }

    public AnthropicMessagesModelClient withReasoningEffort(String effort) {
        this.reasoningEffort = effort;
        return this;
    }

    static URI resolveEndpoint(URI endpoint) {
        return ModelHttp.nativeEndpoint(endpoint, "/messages", true);
    }

    public AnthropicMessagesModelClient withIdleTimeout(Duration value) {
        this.idleTimeout = Checks.isNotNull(value, "idleTimeout 不能为空");
        return this;
    }

    public AnthropicMessagesModelClient withFirstEventTimeout(Duration value) {
        this.firstEventTimeout = Checks.isNotNull(value, "firstEventTimeout 不能为空");
        return this;
    }

    public AnthropicMessagesModelClient withHeartbeatLimit(Duration value) {
        this.heartbeatLimit = Checks.isNotNull(value, "heartbeatLimit 不能为空");
        return this;
    }

    public AnthropicMessagesModelClient withCapacity(ModelCapacity value) {
        this.capacityOverride = value;
        return this;
    }

    public AnthropicMessagesModelClient withThinking(ThinkingConfig value) {
        this.thinkingConfig = value == null ? ThinkingConfig.OFF : value;
        return this;
    }

    @Override
    public ModelCapacity capacity() {
        ModelCapacity override = capacityOverride;
        return override != null ? override : ModelCapacity.active();
    }

    @Override
    public ModelProfile profile() {
        return parameters.disabled("cache_control") ? profile.withCacheMode(ModelProfile.CACHE_NONE) : profile;
    }

    @Override
    public boolean disableRejectedCache(Throwable failure) {
        return parameters.rejectSent(failure);
    }

    @Override
    public Set<NativeCapability> nativeCapabilities() {
        return nativeCapabilities;
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
        HttpRequest request = messagesRequest(messages, tools, false).build();
        var response = ModelHttp.sendNative(httpClient, request,
                ProviderStreamSupport.scaleTimeout(idleTimeout, timeout));
        return AnthropicMessagesResponseParser.parseJsonResponse(mapper, adapter(), source,
                ModelHttp.parseJson(mapper, response.body()));
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
            Consumer<String> reasoningDelta) {
        ModelAdapter currentAdapter = adapter();
        HttpRequest request = messagesRequest(messages, tools, true).header("Accept", "text/event-stream").build();
        AnthropicMessagesStreamDecoder decoder = new AnthropicMessagesStreamDecoder(mapper, currentAdapter, source,
                textDelta, reasoningDelta);
        ProviderStreamSupport.StreamTimeouts streamTimeouts = ProviderStreamSupport.resolveStreamTimeouts(model,
                reasoningEffort,
                AnthropicMessagesRequestEncoder.resolveEffectiveThinking(thinkingConfig).active()
                        || currentAdapter.providerThinking(),
                timeout, idleTimeout, firstEventTimeout, heartbeatLimit);

        return ProviderStreamSupport.streamEventSse(httpClient, request, streamTimeouts,
                frame -> decoder.dispatch(frame.getEvent(), frame.getData()),
                raw -> AnthropicMessagesResponseParser.emitBufferedJson(mapper, currentAdapter, source, raw, textDelta,
                        reasoningDelta),
                decoder::finish);
    }

    Map<String, Object> requestBody(List<Message> messages, List<ToolDefinition> definitions) {
        return requestBody(messages, definitions, false);
    }

    Map<String, Object> requestBody(List<Message> messages, List<ToolDefinition> definitions, boolean stream) {
        return AnthropicMessagesRequestEncoder.encode(mapper, model, profile, nativeCapabilities, adapter(),
                parameters, capacity(), source, thinkingConfig, messages, definitions, stream);
    }

    private ModelAdapter adapter() {
        return ModelAdapter.forRequest(profile, model, "anthropic-messages", reasoningEffort);
    }

    private HttpRequest.Builder messagesRequest(List<Message> messages, List<ToolDefinition> tools, boolean stream) {
        return ModelHttp
                .withHeaderIfPresent(ModelHttp.jsonPost(endpoint, timeout, mapper, requestBody(messages, tools, stream)),
                        "x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01");
    }
}
