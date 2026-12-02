package com.pilot.core.model;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import com.pilot.core.http.BoundedHttp;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.diagnostics.ModelRequestScope;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Anthropic Messages adapter with optional extended/adaptive thinking and provider-managed web tools. */
public final class AnthropicMessagesModelClient implements ModelClient {
    /** 思考正文和签名用这个分隔，只在当前用户轮次回传。 */
    static final String THINKING_SPLIT = ReasoningEnvelope.THINKING_SPLIT;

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
    private final Set<NativeCapability> nativeCapabilities;
    private final ModelProfile profile;
    private volatile ModelCapacity capacityOverride;
    private volatile boolean cacheParametersDisabled;
    private volatile boolean thinkingParametersDisabled;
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
        this.nativeCapabilities = nativeCapabilities == null ? Set.of() : Set.copyOf(nativeCapabilities);
    }

    static URI resolveEndpoint(URI endpoint) {
        return ModelHttp.nativeEndpoint(endpoint, "/messages", true);
    }

    public AnthropicMessagesModelClient withIdleTimeout(Duration value) {
        this.idleTimeout = java.util.Objects.requireNonNull(value);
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
        ModelProfile p = profile;
        if (!cacheParametersDisabled) {
            return p;
        }
        return new ModelProfile(p.provider(), p.model(), ModelProfile.CACHE_NONE, p.cacheTtl(), p.instructionMessages(),
            p.streamUsage(), p.cacheKey(), p.compactionMode(), p.pricing());
    }

    @Override
    public synchronized boolean disableRejectedCache(Throwable failure) {
        if (!ModelHttp.isRejectedCache400(failure)) {
            return false;
        }
        String message = failure.getMessage().toLowerCase(Locale.ROOT);
        if (!cacheParametersDisabled && (message.contains("cache_control") || message.contains("ttl"))) {
            cacheParametersDisabled = true;
            return true;
        }
        if (!thinkingParametersDisabled && thinkingConfig.active() && (message.contains("thinking")
            || message.contains("output_config") || message.contains("budget_tokens"))) {
            thinkingParametersDisabled = true;
            return true;
        }
        return false;
    }

    @Override
    public Set<NativeCapability> nativeCapabilities() {
        return nativeCapabilities;
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
        var request = messagesRequest(messages, tools, false).build();
        var response = ModelHttp.sendNative(httpClient, request, idleTimeout);
        return parseJsonResponse(ModelHttp.parseJson(mapper, response.body()));
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
        Consumer<String> reasoningDelta) {
        HttpRequest request = messagesRequest(messages, tools, true).header("Accept", "text/event-stream").build();
        try (var response = BoundedHttp.open(httpClient, request, idleTimeout, BoundedHttp.STREAM_BYTES)) {
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throwHttpError(response);
            }
            if (isJsonContentType(response.headers())) {
                return emitBufferedJson(readLimitedJson(response.body()), textDelta, reasoningDelta);
            }
            return readStream(response.body(), textDelta, reasoningDelta);
        } catch (InterruptedException e) {
            throw ModelHttp.wrapInterrupted(e);
        } catch (IOException e) {
            throw ModelHttp.wrapIo(e);
        }
    }

    private HttpRequest.Builder messagesRequest(List<Message> messages, List<ToolDefinition> tools, boolean stream) {
        return ModelHttp
            .withHeaderIfPresent(ModelHttp.jsonPost(endpoint, timeout, mapper, requestBody(messages, tools, stream)),
                "x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01");
    }

    private ModelResponse readStream(InputStream body, Consumer<String> textDelta, Consumer<String> reasoningDelta)
        throws IOException {
        StreamAccumulator accumulator = new StreamAccumulator(textDelta, reasoningDelta);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            String eventName = "";
            StringBuilder data = new StringBuilder();
            String line;
            while ((line = BoundedHttp.readLine(reader, BoundedHttp.SSE_LINE_CHARS)) != null) {
                if (data.isEmpty() && !accumulator.started() && line.stripLeading().startsWith("{")) {
                    String buffered = line + "\n" + readLimitedText(reader, BoundedHttp.JSON_BYTES - line.length() - 1);
                    return emitBufferedJson(buffered, textDelta, reasoningDelta);
                }
                if (line.isBlank()) {
                    accumulator.dispatch(eventName, data.toString());
                    eventName = "";
                    data.setLength(0);
                    continue;
                }
                if (line.startsWith(":")) {
                    continue;
                }
                if (line.startsWith("event:")) {
                    eventName = line.substring(6).strip();
                } else if (line.startsWith("data:")) {
                    if (!data.isEmpty()) {
                        data.append('\n');
                    }
                    data.append(line.substring(5).stripLeading());
                }
            }
            accumulator.dispatch(eventName, data.toString());
        }
        return accumulator.finish();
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

    private void throwHttpError(BoundedHttp.Exchange response) throws IOException {
        String raw = new String(response.body().readNBytes(BoundedHttp.ERROR_BYTES), StandardCharsets.UTF_8);
        ModelHttp.throwNativeHttpError(response.statusCode(), response.headers(), raw);
    }

    private static boolean isJsonContentType(HttpHeaders headers) {
        if (headers == null) {
            return false;
        }
        String type = headers.firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
        return type.contains("application/json") && !type.contains("text/event-stream");
    }

    private static String readLimitedJson(InputStream body) throws IOException {
        byte[] bytes = body.readNBytes(BoundedHttp.JSON_BYTES + 1);
        if (bytes.length > BoundedHttp.JSON_BYTES) {
            throw new BoundedHttp.ResponseLimitException("响应正文超过 " + BoundedHttp.JSON_BYTES + " 字节上限");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static String readLimitedText(BufferedReader reader, int remainingChars) throws IOException {
        StringBuilder out = new StringBuilder();
        int cap = Math.max(0, remainingChars);
        String line;
        while ((line = BoundedHttp.readLine(reader, BoundedHttp.SSE_LINE_CHARS)) != null) {
            if (out.length() + line.length() + 1 > cap) {
                throw new BoundedHttp.ResponseLimitException("JSON 响应超过上限");
            }
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append(line);
        }
        return out.toString();
    }

    private ModelResponse parseJsonResponse(JsonNode root) {
        if (!root.path("content").isArray()) {
            throw new ModelClientException(ModelFailureKind.PERMANENT,
                "模型响应缺少 content：" + ModelHttp.snippet(root.toString()));
        }
        if ("pause_turn".equals(root.path("stop_reason").asString())) {
            throw new NativeToolRejectedException("原生工具需要分段续传，当前自动切回 Pilot 工具");
        }
        ModelResponse.FinishReason reason = finishReason(ModelHttp.text(root.get("stop_reason")));
        StringBuilder text = new StringBuilder();
        List<Map<String, Object>> thinkingBlocks = new ArrayList<>();
        List<ToolCall> calls = new ArrayList<>();
        LinkedHashMap<String, String> citations = new LinkedHashMap<>();
        for (JsonNode block : root.path("content")) {
            String type = ModelHttp.text(block.get("type"));
            if ("thinking".equals(type)) {
                String sig = ModelHttp.text(block.get("signature"));
                if (!sig.isBlank()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("type", "thinking");
                    item.put("thinking", ModelHttp.text(block.get("thinking")));
                    item.put("signature", sig);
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
                collectCitations(block.get("citations"), citations);
            } else if ("tool_use".equals(type)
                && (reason == ModelResponse.FinishReason.STOP || reason == ModelResponse.FinishReason.TOOL_CALLS)) {
                String id = ModelHttp.text(block.get("id"));
                String name = ModelHttp.text(block.get("name"));
                if (id.isBlank() || name.isBlank()) {
                    throw new ModelClientException(ModelFailureKind.PERMANENT, "模型返回的 tool_use 缺少 id 或 name");
                }
                calls.add(new ToolCall(id, name, ModelHttp.toObjectMap(mapper, block.get("input"))));
            } else if (type.startsWith("web_search") || type.startsWith("web_fetch")) {
                handleServerToolBlock(block, text, citations);
            }
        }
        NativeModelCitations.append(text, citations, url -> url.replace("(", "%28").replace(")", "%29"));
        String reasoning = ReasoningEnvelope.encodeAnthropicBlocks(mapper, thinkingBlocks);
        return new ModelResponse(text.toString(), calls, ModelUsageParser.parse(root.get("usage")), reason, reasoning);
    }

    private static ModelResponse.FinishReason finishReason(String stopReason) {
        return switch (stopReason == null ? "" : stopReason) {
            case "max_tokens", "model_context_window_exceeded" -> ModelResponse.FinishReason.LENGTH;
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
            if (NativeToolRejectedException.rejected(400, block.toString())) {
                throw new NativeToolRejectedException("服务端执行时拒绝原生工具");
            }
            text.append("\n原生工具未成功完成：").append(code).append('\n');
        }
        collectCitations(block, citations);
    }

    Map<String, Object> requestBody(List<Message> messages, List<ToolDefinition> definitions) {
        return requestBody(messages, definitions, false);
    }

    Map<String, Object> requestBody(List<Message> messages, List<ToolDefinition> definitions, boolean stream) {
        ModelCapacity capacity = capacity();
        messages = RequestBudget.enforce(messages, definitions, capacity);
        String topSystem =
            messages.isEmpty() || !"system".equals(messages.getFirst().role()) ? "" : messages.getFirst().content();
        ModelRequestScope.State scope = ModelRequestScope.current();
        boolean toolsDisabled = scope.toolsDisabled();
        boolean hasDefinitions = definitions != null && !definitions.isEmpty();
        List<Map<String, Object>> requestTools = buildRequestTools(definitions, !toolsDisabled || hasDefinitions);
        int customToolsEnd = countCustomTools(definitions);
        boolean sendTools = !requestTools.isEmpty() && (!toolsDisabled || hasDefinitions);

        List<String> tailGuidance = new ArrayList<>();
        List<Map<String, Object>> conversation = encodeConversation(messages, tailGuidance, sendTools);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        int maxTokens = capacity.outputTokens();
        applyThinkingConfig(body, maxTokens, toolsDisabled);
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
        return body;
    }

    private void applyThinkingConfig(Map<String, Object> body, int maxTokens, boolean toolsDisabled) {
        ThinkingConfig cfg = thinkingConfig;
        if (thinkingParametersDisabled || cfg == null || !cfg.active()) {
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

    private List<Map<String, Object>> encodeConversation(List<Message> messages, List<String> tailGuidance,
        boolean allowToolBlocks) {
        List<Map<String, Object>> conversation = new ArrayList<>();
        int lastUser = Message.lastRealUserTurnIndex(messages);
        for (int index = 0; index < messages.size(); index++) {
            Message message = messages.get(index);
            if ("system".equals(message.role())) {
                // 只把主 system 写进顶层字段：尾部临时引导（phaseHint、运行时引导、路径规则）进 messages，
                // 否则它一出现/消失就会改写顶层 system 的字节，打断供应商的 prompt cache 前缀。
                if (index > 0 && !message.content().isBlank()) {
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
                    blocks.addAll(ReasoningEnvelope.decodeAnthropicBlocks(mapper, message.reasoningContent()));
                }
                Object encoded = content(message);
                if (encoded instanceof String text) {
                    if (!text.isBlank()) {
                        if (blocks.isEmpty()) {
                            appendOrMergeMessage(conversation, "assistant", text);
                            continue;
                        }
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
                appendOrMergeMessage(conversation, message.role(), content(message));
            }
        }
        return conversation;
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
            blocks.addAll(ReasoningEnvelope.decodeAnthropicBlocks(mapper, message.reasoningContent()));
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
            blocks.addAll(ReasoningEnvelope.decodeAnthropicBlocks(mapper, message.reasoningContent()));
        }
        StringBuilder out = new StringBuilder();
        if (!message.content().isBlank()) {
            out.append(message.content()).append('\n');
        }
        for (ToolCall call : message.toolCalls()) {
            out.append("[tool_use:").append(call.name()).append(" ").append(call.callId()).append("] ")
                .append(mapper.writeValueAsString(call.args() == null ? Map.of() : call.args())).append('\n');
        }
        blocks.add(textBlock(out.toString().strip()));
        return blocks;
    }

    private int countCustomTools(List<ToolDefinition> definitions) {
        if (definitions == null) {
            return 0;
        }
        return (int)definitions.stream()
            .filter(definition -> !NativeToolNames.isHidden(definition.name(), nativeCapabilities)).count();
    }

    private List<Map<String, Object>> buildRequestTools(List<ToolDefinition> definitions, boolean includeNative) {
        List<Map<String, Object>> requestTools = new ArrayList<>();
        if (definitions != null) {
            definitions.stream().filter(definition -> !NativeToolNames.isHidden(definition.name(), nativeCapabilities))
                .forEach(definition -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", definition.name());
                    item.put("description", definition.description());
                    item.put("input_schema", definition.parameters());
                    requestTools.add(item);
                });
        }
        if (includeNative && nativeCapabilities.contains(NativeCapability.WEB_SEARCH)) {
            // 与后台实际验证使用同一基础工具版本，避免新版本依赖造成假阳性。
            requestTools.add(Map.of("type", "web_search_20250305", "name", "web_search", "max_uses", 1));
        }
        if (includeNative && nativeCapabilities.contains(NativeCapability.WEB_FETCH)) {
            requestTools.add(Map.of("type", "web_fetch_20250910", "name", "web_fetch", "max_uses", 1));
        }
        return requestTools;
    }

    private Map<String, Object> explicitCacheMarker() {
        if (cacheParametersDisabled || !ModelProfile.CACHE_EXPLICIT.equals(profile.cacheMode())) {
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
        int boundary = topSystem.indexOf("\n\n[Runtime task context]");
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
            } else if ("input_json_delta".equals(deltaType) && block != null) {
                block.inputJson.append(ModelHttp.text(delta.get("partial_json")));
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
            JsonNode error = root.path("error");
            String errType = ModelHttp.text(error.get("type"));
            String message = ModelHttp.text(error.get("message"));
            String rawDetail = errType.isBlank() ? root.toString() : errType + ": " + message;
            String detail = ModelHttp.snippet(rawDetail);
            if (NativeToolRejectedException.rejected(400, rawDetail)) {
                throw new NativeToolRejectedException("服务端拒绝原生工具或协议");
            }
            if ("rate_limit_error".equals(errType)) {
                throw ModelClientException.httpError(ModelFailureKind.TRANSIENT, 429, -1L, "模型流返回限流错误：" + detail);
            }
            if ("overloaded_error".equals(errType) || "api_error".equals(errType)) {
                int status = "overloaded_error".equals(errType) ? 529 : 500;
                throw ModelClientException.httpError(ModelFailureKind.TRANSIENT, status, -1L, "模型流返回临时错误：" + detail);
            }
            if ("request_too_large".equals(errType)) {
                throw ModelClientException.httpError(ModelFailureSignals.statusKind(413, rawDetail), 413, -1L,
                    "模型流返回请求过大：" + detail);
            }
            ModelFailureKind kind = "invalid_request_error".equals(errType)
                ? ModelFailureSignals.statusKind(400, rawDetail) : (ModelFailureSignals.contextOverflow(400, rawDetail)
                    ? ModelFailureKind.CONTEXT_OVERFLOW : ModelFailureKind.PERMANENT);
            throw new ModelClientException(kind, "模型流返回错误：" + detail);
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
            if ("pause_turn".equals(stopReason)) {
                throw new NativeToolRejectedException("原生工具需要分段续传，当前自动切回 Pilot 工具");
            }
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
                    if (!sig.isBlank()) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("type", "thinking");
                        item.put("thinking", block.thinking.toString());
                        item.put("signature", sig);
                        thinkingBlocks.add(item);
                    }
                } else if ("redacted_thinking".equals(block.type) && !block.redactedData.isBlank()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("type", "redacted_thinking");
                    item.put("data", block.redactedData);
                    thinkingBlocks.add(item);
                }
            }
            String reasoning = ReasoningEnvelope.encodeAnthropicBlocks(mapper, thinkingBlocks);
            return new ModelResponse(text.toString(), calls, usage, reason, reasoning);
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
                if (block.id.isBlank() || block.name.isBlank()) {
                    throw new ModelClientException(ModelFailureKind.PERMANENT, "模型返回的 tool_use 缺少 id 或 name");
                }
                calls.add(new ToolCall(block.id, block.name, parseBlockInput(block)));
            }
            return calls;
        }

        private Map<String, Object> parseBlockInput(StreamBlock block) {
            String raw = block.inputJson.toString();
            if (raw.isBlank()) {
                return ModelHttp.toObjectMap(mapper, block.initialInput);
            }
            return ModelHttp.parseToolArgs(mapper, raw);
        }
    }

}
