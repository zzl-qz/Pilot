package com.pilot.core.model;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Anthropic Messages adapter with optional extended/adaptive thinking and provider-managed web tools. */
public final class AnthropicMessagesModelClient implements ModelClient {
    private static final Set<String> VALID_EFFORTS = Set.of("low", "medium", "high", "max");
    private static final int MIN_THINKING_BUDGET = 1024;

    /**
     * Anthropic 思考配置。
     *
     * @param mode         {@code off} / {@code enabled} / {@code adaptive}
     * @param budgetTokens {@code enabled} 模式下的思考预算 token（最少 1024，自动小于 {@code max_tokens}）
     * @param effort       {@code adaptive} 模式下的可选输出强度（low/medium/high/max）
     */
    public record ThinkingConfig(String mode, int budgetTokens, String effort) {
        public static final ThinkingConfig OFF = new ThinkingConfig("off", 0, "");

        public static ThinkingConfig enabled(int budgetTokens) {
            return new ThinkingConfig("enabled", budgetTokens, "");
        }

        public static ThinkingConfig adaptive(String effort) {
            return new ThinkingConfig("adaptive", 0, effort);
        }

        public ThinkingConfig {
            mode = mode == null || mode.isBlank() ? "off" : mode.strip().toLowerCase(Locale.ROOT);
            budgetTokens = Math.max(0, budgetTokens);
            effort = effort == null ? "" : effort.strip().toLowerCase(Locale.ROOT);
        }

        public boolean active() {
            return ("enabled".equals(mode) && budgetTokens >= MIN_THINKING_BUDGET) || "adaptive".equals(mode);
        }
    }

    private final HttpClient httpClient;
    private final ObjectMapper mapper;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final Duration timeout;
    private Duration idleTimeout;
    private Duration firstEventTimeout;
    private Duration heartbeatLimit;
    private final Set<NativeCapability> nativeCapabilities;
    private final ModelProfile profile;
    private volatile ModelCapacity capacityOverride;
    private ModelParameterState parameters = new ModelParameterState();
    private final String source;
    private String reasoningEffort = "";
    private volatile ThinkingConfig thinkingConfig = ThinkingConfig.OFF;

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
        source = ReasoningEnvelope.source(this.endpoint, "anthropic-messages", this.profile.provider(), model, apiKey);
    }

    public AnthropicMessagesModelClient withParameterState(ModelParameterState state) {
        parameters = java.util.Objects.requireNonNull(state);
        return this;
    }

    public AnthropicMessagesModelClient withReasoningEffort(String effort) {
        reasoningEffort = effort;
        return this;
    }

    private ModelAdapter adapter() {
        return ModelAdapter.forRequest(profile, model, "anthropic-messages", reasoningEffort);
    }

    static URI resolveEndpoint(URI endpoint) {
        return ModelHttp.nativeEndpoint(endpoint, "/messages", true);
    }

    public AnthropicMessagesModelClient withIdleTimeout(Duration value) {
        this.idleTimeout = java.util.Objects.requireNonNull(value);
        return this;
    }

    public AnthropicMessagesModelClient withFirstEventTimeout(Duration value) {
        this.firstEventTimeout = java.util.Objects.requireNonNull(value);
        return this;
    }

    public AnthropicMessagesModelClient withHeartbeatLimit(Duration value) {
        this.heartbeatLimit = java.util.Objects.requireNonNull(value);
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
        var request = messagesRequest(messages, tools, false).build();
        var response =
            ModelHttp.sendNative(httpClient, request, ProviderStreamSupport.scaleTimeout(idleTimeout, timeout));
        return parseJsonResponse(ModelHttp.parseJson(mapper, response.body()));
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
        Consumer<String> reasoningDelta) {
        HttpRequest request = messagesRequest(messages, tools, true).header("Accept", "text/event-stream").build();
        StreamAccumulator accumulator = new StreamAccumulator(textDelta, reasoningDelta);
        var streamTimeouts = ProviderStreamSupport.resolveStreamTimeouts(model, reasoningEffort,
            resolveEffectiveThinking().active() || adapter().providerThinking(), timeout, idleTimeout,
            firstEventTimeout, heartbeatLimit);
        return ProviderStreamSupport.streamEventSse(httpClient, request, streamTimeouts,
            frame -> accumulator.dispatch(frame.getEvent(), frame.getData()),
            raw -> emitBufferedJson(raw, textDelta, reasoningDelta), accumulator::finish);
    }

    private HttpRequest.Builder messagesRequest(List<Message> messages, List<ToolDefinition> tools, boolean stream) {
        return ModelHttp
            .withHeaderIfPresent(ModelHttp.jsonPost(endpoint, timeout, mapper, requestBody(messages, tools, stream)),
                "x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01");
    }

    private ModelResponse emitBufferedJson(String raw, Consumer<String> textDelta, Consumer<String> reasoningDelta) {
        JsonNode root = ModelHttp.parseJson(mapper, raw);
        ModelResponse parsed = parseJsonResponse(root);
        String displayReasoning = ReasoningEnvelope.displayText(parsed.reasoningContent());
        if (!displayReasoning.isEmpty()) {
            ModelHttp.emit(reasoningDelta, displayReasoning);
        } else {
            StringBuilder rawThinking = new StringBuilder();
            for (JsonNode block : root.path("content")) {
                if ("thinking".equals(ModelHttp.text(block.get("type")))) {
                    rawThinking.append(ModelHttp.text(block.get("thinking")));
                }
            }
            if (!rawThinking.isEmpty()) {
                ModelHttp.emit(reasoningDelta, rawThinking.toString());
            }
        }
        ModelHttp.emit(textDelta, parsed.content());
        return parsed;
    }

    private ModelResponse parseJsonResponse(JsonNode root) {
        if (root.hasNonNull("error")) {
            throw classifyAnthropicError(root);
        }
        Checks.isTrue(root.path("content").isArray(), () -> new ModelClientException(ModelFailureKind.INCOMPLETE,
            "模型响应缺少 content：" + ModelHttp.snippet(root.toString())));
        ModelResponse.FinishReason reason = finishReason(ModelHttp.text(root.get("stop_reason")));
        StringBuilder text = new StringBuilder();
        List<Map<String, Object>> thinkingBlocks = new ArrayList<>();
        List<ToolCall> calls = new ArrayList<>();
        LinkedHashMap<String, String> citations = new LinkedHashMap<>();
        for (JsonNode block : root.path("content")) {
            String type = ModelHttp.text(block.get("type"));
            if ("thinking".equals(type)) {
                String sig = ModelHttp.text(block.get("signature"));
                if (!sig.isBlank() || adapter().providerThinking()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("type", "thinking");
                    item.put("thinking", ModelHttp.text(block.get("thinking")));
                    if (!sig.isBlank()) {
                        item.put("signature", sig);
                    }
                    thinkingBlocks.add(item);
                }
            } else if ("redacted_thinking".equals(type)) {
                String data = ModelHttp.text(block.get("data"));
                if (!data.isBlank()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("type", "redacted_thinking");
                    item.put("data", data);
                    thinkingBlocks.add(item);
                }
            } else if ("text".equals(type)) {
                text.append(ModelHttp.text(block.get("text")));
                thinkingBlocks.add(textBlock(ModelHttp.text(block.get("text"))));
                collectCitations(block.get("citations"), citations);
            } else if ("tool_use".equals(type)
                && (reason == ModelResponse.FinishReason.STOP || reason == ModelResponse.FinishReason.TOOL_CALLS)) {
                String id = ModelHttp.text(block.get("id"));
                String name = ModelHttp.text(block.get("name"));
                Checks.isTrue(!id.isBlank() && !name.isBlank(),
                    () -> new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL,
                        "模型返回的 tool_use 缺少 id 或 name"));
                thinkingBlocks.add(Map.of("type", "tool_use", "id", id));
                ModelHttp.addNativeToolCall(calls,
                    new ToolCall(id, name, ModelHttp.parseToolArgs(mapper, block.get("input"), name)));
            } else if (type.startsWith("web_search") || type.startsWith("web_fetch")) {
                handleServerToolBlock(block, text, citations);
            }
        }
        NativeModelCitations.append(text, citations, url -> url.replace("(", "%28").replace(")", "%29"));
        String reasoning =
            ReasoningEnvelope.encodeAnthropicOutput(mapper, thinkingBlocks, text.toString(), calls, source);
        return new ModelResponse(text.toString(), calls, ModelUsageParser.parse(root.get("usage")), reason, reasoning)
            .requireOutput();
    }

    private static ModelClientException classifyAnthropicError(JsonNode root) {
        JsonNode error = root.path("error");
        String errType = ModelHttp.text(error.get("type"));
        String message = ModelHttp.text(error.get("message"));
        String rawDetail = errType.isBlank() ? root.toString() : errType + ": " + message;
        String detail = ModelHttp.snippet(rawDetail);
        Checks.isTrue(!NativeToolRejectedException.rejected(400, rawDetail),
            () -> new NativeToolRejectedException("服务端拒绝原生工具或协议"));
        if ("rate_limit_error".equals(errType)) {
            return ModelClientException.httpError(ModelFailureKind.TRANSIENT, 429, -1L, "模型流返回限流错误：" + detail);
        }
        if ("overloaded_error".equals(errType) || "api_error".equals(errType)) {
            int status = "overloaded_error".equals(errType) ? 529 : 500;
            return ModelClientException.httpError(ModelFailureKind.TRANSIENT, status, -1L, "模型流返回临时错误：" + detail);
        }
        if ("request_too_large".equals(errType)) {
            return ModelClientException.httpError(ModelFailureSignals.statusKind(413, rawDetail), 413, -1L,
                "模型流返回请求过大：" + detail);
        }
        boolean explicitRetryable = error.isObject() && error.path("retryable").asBoolean(false);
        if (ModelFailureSignals.transientStreamError(ModelHttp.text(error.get("code")), errType, rawDetail,
            explicitRetryable)) {
            return ModelClientException.httpError(ModelFailureKind.TRANSIENT, 503, -1L, "模型流返回临时错误：" + detail);
        }
        ModelFailureKind kind = "invalid_request_error".equals(errType) ? ModelFailureSignals.statusKind(400, rawDetail)
            : (ModelFailureSignals.contextOverflow(400, rawDetail) ? ModelFailureKind.CONTEXT_OVERFLOW
                : (ModelFailureSignals.invalidImage(400, rawDetail) ? ModelFailureKind.INVALID_IMAGE
                    : ModelFailureKind.PERMANENT));
        return new ModelClientException(kind, "模型流返回错误：" + detail);
    }

    private static ModelResponse.FinishReason finishReason(String stopReason) {
        return switch (stopReason == null ? "" : stopReason) {
            case "max_tokens", "model_context_window_exceeded", "pause_turn" -> ModelResponse.FinishReason.LENGTH;
            case "tool_use" -> ModelResponse.FinishReason.TOOL_CALLS;
            case "end_turn", "stop_sequence" -> ModelResponse.FinishReason.STOP;
            case "refusal" -> ModelResponse.FinishReason.CONTENT_FILTER;
            default -> throw new ModelClientException(ModelFailureKind.INCOMPLETE, "模型响应缺少有效 stop_reason，未提交本次输出或执行工具");
        };
    }

    private static void handleServerToolBlock(JsonNode block, StringBuilder text, Map<String, String> citations) {
        JsonNode result = block.path("content");
        if (result.path("type").asString().endsWith("_error")) {
            String code = result.path("error_code").asString();
            Checks.isTrue(!NativeToolRejectedException.rejected(400, block.toString()),
                () -> new NativeToolRejectedException("服务端执行时拒绝原生工具"));
            text.append("\n原生工具未成功完成：").append(code).append('\n');
        }
        collectCitations(block, citations);
    }

    Map<String, Object> requestBody(List<Message> messages, List<ToolDefinition> definitions) {
        return requestBody(messages, definitions, false);
    }

    Map<String, Object> requestBody(List<Message> messages, List<ToolDefinition> definitions, boolean stream) {
        ModelCapacity capacity = capacity();
        messages = RequestBudget.enforce(messages, definitions, capacity, source,
            adapter().preservesThinking(definitions != null && !definitions.isEmpty()));
        messages =
            ConversationProtocolSanitizer.sanitize(messages, ConversationProtocolSanitizer.ProviderKind.ANTHROPIC);
        String topSystem =
            messages.isEmpty() || !"system".equals(messages.getFirst().role()) ? "" : messages.getFirst().content();
        ModelRequestScope.State scope = ModelRequestScope.current();
        boolean toolsDisabled = scope.toolsDisabled();
        boolean hasDefinitions = definitions != null && !definitions.isEmpty();
        Set<NativeCapability> activeNative = NativeCapability.permitted(nativeCapabilities);
        List<Map<String, Object>> requestTools =
            buildRequestTools(definitions, !toolsDisabled || hasDefinitions, activeNative);
        int customToolsEnd = countCustomTools(definitions, activeNative);
        var adapter = adapter();
        boolean sendTools = !requestTools.isEmpty() && (!toolsDisabled
            || (hasDefinitions && adapter.allowsToolChoiceNoneWithTools() && !parameters.disabled("tool_choice")));

        List<String> tailGuidance = new ArrayList<>();
        List<Map<String, Object>> conversation = encodeConversation(messages, tailGuidance, sendTools);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        int maxTokens = capacity.outputTokens();
        if (!adapter.providerThinking()) {
            applyThinkingConfig(body, maxTokens, toolsDisabled);
        }
        body.put("max_tokens", body.containsKey("max_tokens") ? body.get("max_tokens") : maxTokens);
        Map<String, Object> cacheMarker = explicitCacheMarker();
        if (!topSystem.isBlank()) {
            body.put("system", systemPayload(topSystem, cacheMarker));
        }

        applyCacheMarkers(sendTools ? requestTools : List.of(), customToolsEnd, conversation, cacheMarker,
            "compaction".equals(scope.purpose()));
        // 临时引导（phaseHint、作用域规则等）跨轮易变，必须在对话尾部缓存断点确定之后再追加。
        appendTailGuidance(conversation, tailGuidance);
        body.put("messages", conversation);
        if (sendTools) {
            body.put("tools", requestTools);
            if (toolsDisabled) {
                body.put("tool_choice", Map.of("type", "none"));
            }
        }
        if (stream) {
            body.put("stream", true);
        }
        adapter.applyMessages(body, toolsDisabled);
        parameters.project(body, toolsDisabled, cacheMarker != null);
        return body;
    }

    private void applyThinkingConfig(Map<String, Object> body, int maxTokens, boolean toolsDisabled) {
        ThinkingConfig cfg = resolveEffectiveThinking();
        if (parameters.disabled("thinking") || cfg == null || !cfg.active()) {
            return;
        }
        if ("enabled".equals(cfg.mode())) {
            int budget = Math.max(MIN_THINKING_BUDGET, cfg.budgetTokens());
            int effectiveMax = maxTokens <= budget ? budget + 1024 : maxTokens;
            body.put("max_tokens", effectiveMax);
            body.put("thinking", Map.of("type", "enabled", "budget_tokens", budget));
        } else if ("adaptive".equals(cfg.mode())) {
            body.put("thinking", Map.of("type", "adaptive"));
            if (!toolsDisabled && VALID_EFFORTS.contains(cfg.effort())) {
                body.put("output_config", Map.of("effort", cfg.effort()));
            }
        }
    }

    private ThinkingConfig resolveEffectiveThinking() {
        String scoped = com.pilot.core.model.diagnostics.ModelRequestScope.current().reasoningEffort();
        if (scoped == null || scoped.isBlank()) {
            return thinkingConfig;
        }
        String normalized = scoped.strip().toLowerCase(Locale.ROOT);
        if ("off".equals(normalized) || "none".equals(normalized)) {
            return ThinkingConfig.OFF;
        }
        String mapped = "xhigh".equals(normalized) ? "max" : normalized;
        if (VALID_EFFORTS.contains(mapped)) {
            return ThinkingConfig.adaptive(mapped);
        }
        return thinkingConfig;
    }

    private List<Map<String, Object>> encodeConversation(List<Message> messages, List<String> tailGuidance,
        boolean allowToolBlocks) {
        List<Map<String, Object>> conversation = new ArrayList<>();
        var projection = adapter();
        int lastUser = projection.preservesThinking(allowToolBlocks) ? -1 : Message.lastRealUserTurnIndex(messages);
        int ephemeralTailStart = trailingEphemeralStart(messages);
        for (int index = 0; index < messages.size(); index++) {
            Message message = messages.get(index);
            if ("assistant".equals(message.role()) && index > lastUser
                && (!message.hasToolCalls() || allowToolBlocks)) {
                var ordered =
                    ReasoningEnvelope.decodeAnthropicOutput(mapper, message, source, projection.providerThinking());
                if (!ordered.isEmpty()) {
                    appendOrMergeMessage(conversation, "assistant", ordered);
                    continue;
                }
            }
            if ("system".equals(message.role())) {
                // 只把主 system 写进顶层字段：非首位 system 移至尾部 user 块，防止改写顶层 system 打断 prompt cache 前缀。
                if (index > 0 && !message.content().isBlank()) {
                    tailGuidance.add(message.content());
                }
            } else if (index >= ephemeralTailStart) {
                // 尾部瞬态运行上下文（phaseHint / runtimeGuidance / pathRules / 运行时检查点）跨轮易变，
                // 在对话缓存断点落位后再附着，绝不把 cache_control 标在瞬态文本上。
                if (!message.content().isBlank()) {
                    tailGuidance.add(message.content());
                }
            } else if ("tool".equals(message.role())) {
                List<Map<String, Object>> results = new ArrayList<>();
                while (index < messages.size() && "tool".equals(messages.get(index).role())) {
                    Message result = messages.get(index++);
                    if (allowToolBlocks) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("type", "tool_result");
                        item.put("tool_use_id", result.toolCallId());
                        item.put("content", result.content());
                        if (result.content().startsWith("ERROR:")) {
                            item.put("is_error", true);
                        }
                        results.add(item);
                    } else {
                        results.add(textBlock("[tool_result:" + result.toolCallId() + "]\n" + result.content()));
                    }
                }
                index--;
                appendOrMergeMessage(conversation, "user", results);
            } else if (message.hasToolCalls()) {
                if (allowToolBlocks) {
                    appendOrMergeMessage(conversation, "assistant", assistantToolUseBlocks(message, index > lastUser));
                } else {
                    appendOrMergeMessage(conversation, "assistant", flattenToolUseBlocks(message, index > lastUser));
                }
            } else if ("assistant".equals(message.role())) {
                List<Map<String, Object>> blocks = new ArrayList<>();
                if (index > lastUser) {
                    if (!ReasoningEnvelope.bound(message.reasoningContent()) && !adapter().providerThinking()) {
                        blocks.addAll(ReasoningEnvelope.decodeAnthropicBlocks(mapper, message.reasoningContent()));
                    }
                }
                Object encoded = content(message);
                if (encoded instanceof String text) {
                    if (!text.isBlank()) {
                        blocks.add(textBlock(text));
                    }
                } else if (encoded instanceof List<?> list) {
                    for (Object part : list) {
                        if (part instanceof Map<?, ?> map) {
                            Map<String, Object> copy = new LinkedHashMap<>();
                            map.forEach((k, v) -> copy.put(String.valueOf(k), v));
                            blocks.add(copy);
                        }
                    }
                }
                if (blocks.isEmpty()) {
                    blocks.add(textBlock(" "));
                }
                appendOrMergeMessage(conversation, "assistant", blocks);
            } else {
                appendOrMergeMessage(conversation, message.role(), userContent(message));
            }
        }
        return conversation;
    }

    private static int trailingEphemeralStart(List<Message> messages) {
        int start = messages.size();
        while (start > 0 && messages.get(start - 1).isEphemeralRuntimeContext()) {
            start--;
        }
        return start;
    }

    /** 合并连续同角色消息，满足 Anthropic 严格的 user/assistant 交替约束。 */
    private static void appendOrMergeMessage(List<Map<String, Object>> conversation, String role, Object content) {
        if (!conversation.isEmpty() && role.equals(conversation.getLast().get("role"))) {
            Map<String, Object> previous = conversation.removeLast();
            List<Object> merged = new ArrayList<>(blocksOf(previous.get("content")));
            merged.addAll(blocksOf(content));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("role", role);
            entry.put("content", merged);
            conversation.add(entry);
            return;
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("role", role);
        entry.put("content", content);
        conversation.add(entry);
    }

    private List<Map<String, Object>> assistantToolUseBlocks(Message message, boolean replayThinking) {
        List<Map<String, Object>> blocks = new ArrayList<>();
        if (replayThinking) {
            if (!ReasoningEnvelope.bound(message.reasoningContent()) && !adapter().providerThinking()) {
                blocks.addAll(ReasoningEnvelope.decodeAnthropicBlocks(mapper, message.reasoningContent()));
            }
        }
        if (!message.content().isBlank()) {
            blocks.add(textBlock(message.content()));
        }
        for (ToolCall call : message.toolCalls()) {
            Map<String, Object> block = new LinkedHashMap<>();
            block.put("type", "tool_use");
            block.put("id", call.callId());
            block.put("name", call.name());
            block.put("input", call.args() == null ? Map.of() : call.args());
            blocks.add(block);
        }
        return blocks;
    }

    private List<Map<String, Object>> flattenToolUseBlocks(Message message, boolean replayThinking) {
        List<Map<String, Object>> blocks = new ArrayList<>();
        if (replayThinking) {
            if (!ReasoningEnvelope.bound(message.reasoningContent()) && !adapter().providerThinking()) {
                blocks.addAll(ReasoningEnvelope.decodeAnthropicBlocks(mapper, message.reasoningContent()));
            }
        }
        StringBuilder out = new StringBuilder();
        if (!message.content().isBlank()) {
            out.append(message.content()).append('\n');
        }
        for (ToolCall call : message.toolCalls()) {
            out.append("[tool_use:").append(call.name()).append(" ").append(call.callId()).append("] ")
                .append(mapper.writeValueAsString(CanonicalJson.ordered(call.args() == null ? Map.of() : call.args())))
                .append('\n');
        }
        blocks.add(textBlock(out.toString().strip()));
        return blocks;
    }

    private int countCustomTools(List<ToolDefinition> definitions, Set<NativeCapability> activeNative) {
        if (definitions == null) {
            return 0;
        }
        return (int)definitions.stream()
            .filter(definition -> !NativeToolNames.isHidden(definition.name(), activeNative)).count();
    }

    private List<Map<String, Object>> buildRequestTools(List<ToolDefinition> definitions, boolean includeNative,
        Set<NativeCapability> activeNative) {
        List<Map<String, Object>> requestTools = new ArrayList<>();
        if (definitions != null) {
            definitions.stream().filter(definition -> !NativeToolNames.isHidden(definition.name(), activeNative))
                .forEach(definition -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", definition.name());
                    item.put("description", definition.description());
                    item.put("input_schema", definition.parameters());
                    requestTools.add(item);
                });
        }
        if (includeNative && activeNative.contains(NativeCapability.WEB_SEARCH)) {
            // 与后台实际验证使用同一基础工具版本，避免新版本依赖造成假阳性。
            requestTools.add(Map.of("type", "web_search_20250305", "name", "web_search", "max_uses", 1));
        }
        if (includeNative && activeNative.contains(NativeCapability.WEB_FETCH)) {
            requestTools.add(Map.of("type", "web_fetch_20250910", "name", "web_fetch", "max_uses", 1));
        }
        return requestTools;
    }

    private Map<String, Object> explicitCacheMarker() {
        if (parameters.disabled("cache_control") || !ModelProfile.CACHE_EXPLICIT.equals(profile.cacheMode())) {
            return null;
        }
        Map<String, Object> marker = new LinkedHashMap<>();
        marker.put("type", "ephemeral");
        if (profile.cacheTtl() != null && !profile.cacheTtl().isBlank()) {
            marker.put("ttl", profile.cacheTtl());
        }
        return Map.copyOf(marker);
    }

    private static Object systemPayload(String topSystem, Map<String, Object> marker) {
        if (marker == null) {
            return topSystem;
        }
        int boundary = ContextComposition.dynamicBoundaryIndex(topSystem);
        if (boundary > 0) {
            return List.of(cacheTextBlock(topSystem.substring(0, boundary), marker),
                textBlock(topSystem.substring(boundary)));
        }
        return List.of(cacheTextBlock(topSystem, marker));
    }

    private static void applyCacheMarkers(List<Map<String, Object>> requestTools, int customToolsEnd,
        List<Map<String, Object>> conversation, Map<String, Object> marker, boolean compaction) {
        if (marker == null) {
            return;
        }
        if (customToolsEnd > 0 && customToolsEnd <= requestTools.size()) {
            requestTools.get(customToolsEnd - 1).put("cache_control", marker);
        }
        if (conversation.isEmpty()) {
            return;
        }
        // 压缩请求尾部是一次性摘要指令：把对话断点留在上一条历史消息上直接命中主对话缓存，避免对临时指令计写缓存加价。
        int start = compaction && conversation.size() >= 2 ? conversation.size() - 2 : conversation.size() - 1;
        for (int index = start; index >= 0; index--) {
            if (markConversationMessage(conversation.get(index), marker)) {
                return;
            }
        }
        if (start < conversation.size() - 1) {
            markConversationMessage(conversation.getLast(), marker);
        }
    }

    private static boolean markConversationMessage(Map<String, Object> message, Map<String, Object> marker) {
        Object content = message.get("content");
        if (content instanceof String text && !text.isBlank()) {
            message.put("content", List.of(cacheTextBlock(text, marker)));
            return true;
        }
        if (content instanceof List<?> blocks) {
            List<Object> changed = new ArrayList<>(blocks);
            for (int i = changed.size() - 1; i >= 0; i--) {
                if (!(changed.get(i) instanceof Map<?, ?> part)) {
                    continue;
                }
                Object type = part.get("type");
                boolean markable = "tool_result".equals(type)
                    || ("text".equals(type) && part.get("text") instanceof String text && !text.isBlank());
                if (markable) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    part.forEach((key, value) -> copy.put(String.valueOf(key), value));
                    copy.put("cache_control", marker);
                    changed.set(i, copy);
                    message.put("content", changed);
                    return true;
                }
            }
        }
        return false;
    }

    private static Map<String, Object> textBlock(String text) {
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "text");
        block.put("text", text);
        return block;
    }

    private static Map<String, Object> cacheTextBlock(String text, Map<String, Object> marker) {
        Map<String, Object> block = textBlock(text);
        block.put("cache_control", marker);
        return block;
    }

    /**
     * 把尾部临时 system 引导并进 messages 末尾，并遵守 user/assistant 交替：
     * 上一条已经是 user（含 tool_result）时并入它，否则单独追加一条 user 消息。
     */
    private static void appendTailGuidance(List<Map<String, Object>> conversation, List<String> guidance) {
        if (guidance.isEmpty()) {
            return;
        }
        appendOrMergeMessage(conversation, "user", List.of(textBlock(String.join("\n\n", guidance))));
    }

    /** 把任意 content（纯文本或块数组）展开成可合并的块列表。 */
    private static List<Object> blocksOf(Object content) {
        if (content instanceof List<?> parts) {
            return new ArrayList<>(parts);
        }
        if (content == null || content.toString().isBlank()) {
            return new ArrayList<>();
        }
        return new ArrayList<>(List.of(textBlock(content.toString())));
    }

    /** user 消息统一使用 content 块数组，消除尾部临时引导出现/退场引起的 String ↔ Array 字节形态漂移。 */
    private static List<Map<String, Object>> userContent(Message message) {
        List<ModelHttp.ContentPart> parts = ModelHttp.contentParts(message);
        if (parts.isEmpty()) {
            return List.of(textBlock(message.content().isEmpty() ? " " : message.content()));
        }
        return parts.stream().map(part -> switch (part) {
            case ModelHttp.TextPart text -> textBlock(text.text());
            case ModelHttp.ImagePart image -> Map.<String, Object>of("type", "image", "source",
                Map.of("type", "base64", "media_type", image.mimeType(), "data", image.base64()));
        }).toList();
    }

    private static Object content(Message message) {
        List<ModelHttp.ContentPart> parts = ModelHttp.contentParts(message);
        if (parts.isEmpty()) {
            return message.content();
        }
        return parts.stream().map(part -> switch (part) {
            case ModelHttp.TextPart text -> Map.<String, Object>of("type", "text", "text", text.text());
            case ModelHttp.ImagePart image -> Map.<String, Object>of("type", "image", "source",
                Map.of("type", "base64", "media_type", image.mimeType(), "data", image.base64()));
        }).toList();
    }

    private static void collectCitations(JsonNode value, Map<String, String> citations) {
        if (value == null || value.isNull()) {
            return;
        }
        if (value.isArray()) {
            for (JsonNode item : value) {
                collectCitations(item, citations);
            }
            return;
        }
        if (!value.isObject()) {
            return;
        }
        NativeModelCitations.add(ModelHttp.text(value.get("url")), ModelHttp.text(value.get("title")), citations);
        value.properties().forEach(entry -> collectCitations(entry.getValue(), citations));
    }

    private static final class StreamBlock {
        final String type;
        final String id;
        final String name;
        final JsonNode initialInput;
        final StringBuilder inputJson = new StringBuilder();
        final StringBuilder blockText = new StringBuilder();
        final StringBuilder thinking = new StringBuilder();
        final StringBuilder signature = new StringBuilder();
        String redactedData = "";

        StreamBlock(String type, String id, String name, JsonNode initialInput) {
            this.type = type;
            this.id = id;
            this.name = name;
            this.initialInput = initialInput;
        }
    }

    private final class StreamAccumulator {
        private final Consumer<String> textDelta;
        private final Consumer<String> reasoningDelta;
        private final StringBuilder text = new StringBuilder();
        private final Map<Integer, StreamBlock> blocks = new LinkedHashMap<>();
        private final LinkedHashMap<String, String> citations = new LinkedHashMap<>();
        private final LinkedHashMap<String, Object> mergedUsage = new LinkedHashMap<>();
        private String stopReason = "";
        private boolean anyEvent;

        StreamAccumulator(Consumer<String> textDelta, Consumer<String> reasoningDelta) {
            this.textDelta = textDelta;
            this.reasoningDelta = reasoningDelta;
        }

        boolean started() {
            return anyEvent;
        }

        void dispatch(String eventName, String data) {
            String payload = data == null ? "" : data.strip();
            if (payload.isEmpty() || "[DONE]".equals(payload)) {
                return;
            }
            anyEvent = true;
            JsonNode root;
            try {
                root = mapper.readTree(payload);
            } catch (RuntimeException e) {
                throw new ModelClientException(ModelFailureKind.NETWORK, "流式事件 JSON 损坏：" + ModelHttp.snippet(payload),
                    e);
            }
            String type = ModelHttp.text(root.get("type"));
            if (type.isBlank()) {
                type = eventName == null ? "" : eventName;
            }
            switch (type) {
                case "message_start" -> onMessageStart(root);
                case "content_block_start" -> onBlockStart(root);
                case "content_block_delta" -> onBlockDelta(root);
                case "message_delta" -> onMessageDelta(root);
                case "error" -> onErrorEvent(root);
                default -> {
                    // ping、content_block_stop、message_stop 等控制事件无需正文累积
                }
            }
        }

        private void onMessageStart(JsonNode root) {
            JsonNode message = root.path("message");
            String reason = ModelHttp.text(message.get("stop_reason"));
            if (!reason.isBlank()) {
                stopReason = reason;
            }
            mergeUsage(message.get("usage"));
        }

        private void onBlockStart(JsonNode root) {
            int index = root.path("index").asInt(blocks.size());
            JsonNode block = root.path("content_block");
            String type = ModelHttp.text(block.get("type"));
            StreamBlock entry = new StreamBlock(type, ModelHttp.text(block.get("id")),
                ModelHttp.text(block.get("name")), block.get("input"));
            blocks.put(index, entry);
            if ("text".equals(type)) {
                String piece = ModelHttp.text(block.get("text"));
                entry.blockText.append(piece);
                text.append(piece);
                ModelHttp.emit(textDelta, piece);
                collectCitations(block.get("citations"), citations);
            } else if ("thinking".equals(type)) {
                String piece = ModelHttp.text(block.get("thinking"));
                entry.thinking.append(piece);
                ModelHttp.emit(reasoningDelta, piece);
                String sig = ModelHttp.text(block.get("signature"));
                if (!sig.isBlank()) {
                    entry.signature.append(sig);
                }
            } else if ("redacted_thinking".equals(type)) {
                entry.redactedData = ModelHttp.text(block.get("data"));
            } else if (type.startsWith("web_search") || type.startsWith("web_fetch")) {
                int before = text.length();
                handleServerToolBlock(block, text, citations);
                if (text.length() > before) {
                    ModelHttp.emit(textDelta, text.substring(before));
                }
            }
        }

        private void onBlockDelta(JsonNode root) {
            int index = root.path("index").asInt(-1);
            StreamBlock block = blocks.get(index);
            JsonNode delta = root.path("delta");
            String deltaType = ModelHttp.text(delta.get("type"));
            if ("text_delta".equals(deltaType) || (deltaType.isBlank() && delta.hasNonNull("text"))) {
                String piece = ModelHttp.text(delta.get("text"));
                if (block != null) {
                    block.blockText.append(piece);
                }
                text.append(piece);
                ModelHttp.emit(textDelta, piece);
            } else if ("thinking_delta".equals(deltaType)) {
                String piece = ModelHttp.text(delta.get("thinking"));
                if (block != null) {
                    block.thinking.append(piece);
                }
                ModelHttp.emit(reasoningDelta, piece);
            } else if ("signature_delta".equals(deltaType)) {
                if (block != null) {
                    block.signature.append(ModelHttp.text(delta.get("signature")));
                }
            } else if ("input_json_delta".equals(deltaType)) {
                if (block == null) {
                    throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "工具参数分片缺少对应内容块");
                }
                ModelHttp.appendToolArguments(block.inputJson, ModelHttp.text(delta.get("partial_json")));
            } else if ("citations_delta".equals(deltaType)) {
                collectCitations(delta.get("citation"), citations);
            }
        }

        private void onMessageDelta(JsonNode root) {
            String reason = ModelHttp.text(root.path("delta").get("stop_reason"));
            if (!reason.isBlank()) {
                stopReason = reason;
            }
            JsonNode usage = root.hasNonNull("usage") ? root.get("usage") : root.path("delta").get("usage");
            mergeUsage(usage);
        }

        private void onErrorEvent(JsonNode root) {
            throw classifyAnthropicError(root);
        }

        private void mergeUsage(JsonNode node) {
            if (node == null || !node.isObject()) {
                return;
            }
            node.properties().forEach(entry -> {
                JsonNode val = entry.getValue();
                if (val != null && val.isNumber() && val.asDouble() >= 0) {
                    mergedUsage.put(entry.getKey(), val.numberValue());
                }
            });
        }

        ModelResponse finish() {
            ModelResponse.FinishReason reason = finishReason(stopReason);
            List<ToolCall> calls = parseStreamToolCalls(reason);
            int beforeCitations = text.length();
            NativeModelCitations.append(text, citations, url -> url.replace("(", "%28").replace(")", "%29"));
            if (text.length() > beforeCitations) {
                ModelHttp.emit(textDelta, text.substring(beforeCitations));
            }
            ModelUsage usage = mergedUsage.isEmpty() ? null : ModelUsageParser.parse(mapper.valueToTree(mergedUsage));
            List<Map<String, Object>> thinkingBlocks = new ArrayList<>();
            for (StreamBlock block : blocks.values()) {
                if ("thinking".equals(block.type)) {
                    String sig = block.signature.toString();
                    if (!sig.isBlank() || adapter().providerThinking()) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("type", "thinking");
                        item.put("thinking", block.thinking.toString());
                        if (!sig.isBlank()) {
                            item.put("signature", sig);
                        }
                        thinkingBlocks.add(item);
                    }
                } else if ("text".equals(block.type)) {
                    thinkingBlocks.add(textBlock(block.blockText.toString()));
                } else if ("tool_use".equals(block.type)) {
                    thinkingBlocks.add(Map.of("type", "tool_use", "id", block.id));
                } else if ("redacted_thinking".equals(block.type) && !block.redactedData.isBlank()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("type", "redacted_thinking");
                    item.put("data", block.redactedData);
                    thinkingBlocks.add(item);
                }
            }
            String reasoning =
                ReasoningEnvelope.encodeAnthropicOutput(mapper, thinkingBlocks, text.toString(), calls, source);
            return new ModelResponse(text.toString(), calls, usage, reason, reasoning).requireOutput();
        }

        private List<ToolCall> parseStreamToolCalls(ModelResponse.FinishReason reason) {
            if (reason != ModelResponse.FinishReason.STOP && reason != ModelResponse.FinishReason.TOOL_CALLS) {
                return List.of();
            }
            List<ToolCall> calls = new ArrayList<>();
            for (StreamBlock block : blocks.values()) {
                if (!"tool_use".equals(block.type)) {
                    continue;
                }
                Checks.isTrue(!block.id.isBlank() && !block.name.isBlank(),
                    () -> new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL,
                        "模型返回的 tool_use 缺少 id 或 name"));
                ModelHttp.addNativeToolCall(calls, new ToolCall(block.id, block.name, parseBlockInput(block)));
            }
            return calls;
        }

        private Map<String, Object> parseBlockInput(StreamBlock block) {
            String raw = block.inputJson.toString();
            if (raw.isBlank()) {
                return ModelHttp.parseToolArgs(mapper, block.initialInput, block.name);
            }
            return ModelHttp.parseToolArgs(mapper, raw, block.name);
        }
    }

}
