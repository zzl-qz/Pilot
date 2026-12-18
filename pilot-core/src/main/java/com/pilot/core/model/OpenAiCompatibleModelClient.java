package com.pilot.core.model;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.function.Consumer;
import java.util.regex.Pattern;

import com.pilot.core.http.BoundedHttp;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.kit.provider.SseReader;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * OpenAI 兼容的 chat completions 客户端。
 * 只负责协议转换：把 {@link Message} 序列化为请求体，把响应的 content 与 tool_calls 解析回来。
 *
 * <p>两个入口：{@link #chat(List, List)} 一次性返回完整响应；三参数重载带 {@code stream=true}，
 * 逐行读取 {@code data:} 分片，按 {@code index} 归并分散在多行里的 tool_calls，
 * 并把增量文本实时回调给调用方。AgentLoop 走的是流式路径。
 */
public final class OpenAiCompatibleModelClient implements ModelClient {
    /** 调用方没指定时，单次模型请求最多等这么久。 */
    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(90);
    private static final Pattern OPENAI_REASONING_MODEL = Pattern.compile("^(?:o1|o3|o4|gpt-5|gpt-6)(?:$|[\\-._].*)");
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final Duration requestTimeout;
    private volatile ModelCapacity capacityOverride;
    private Duration idleTimeout;
    private ModelProfile profile;
    private ModelParameterState parameters = new ModelParameterState();
    private String reasoningEffort = "";
    private String source;
    private volatile ReasoningReplay reasoningReplay = ReasoningReplay.NONE;

    public OpenAiCompatibleModelClient(HttpClient httpClient, ObjectMapper objectMapper, URI endpoint, String apiKey,
        String model) {
        this(httpClient, objectMapper, endpoint, apiKey, model, DEFAULT_REQUEST_TIMEOUT);
    }

    public OpenAiCompatibleModelClient(HttpClient httpClient, ObjectMapper objectMapper, URI endpoint, String apiKey,
        String model, Duration requestTimeout) {
        this.httpClient = httpClient;
        this.objectMapper = objectMapper;
        this.endpoint = resolveEndpoint(endpoint);
        this.apiKey = apiKey;
        this.model = model;
        this.requestTimeout = requestTimeout;
        this.idleTimeout = requestTimeout;
        this.profile = ModelProfile.resolve(this.endpoint, model, ModelProfile.AUTO, ModelProfile.AUTO, "", null, null,
            ModelProfile.COMPACTION_SHORT, null);
        withProfile(profile);
    }

    public OpenAiCompatibleModelClient withProfile(ModelProfile value) {
        this.profile = java.util.Objects.requireNonNull(value);
        source = ReasoningEnvelope.source(endpoint, "chat-completions", profile.provider(), model, apiKey);
        return this;
    }

    public OpenAiCompatibleModelClient withParameterState(ModelParameterState state) {
        parameters = java.util.Objects.requireNonNull(state);
        return this;
    }

    public OpenAiCompatibleModelClient withIdleTimeout(Duration timeout) {
        this.idleTimeout = java.util.Objects.requireNonNull(timeout);
        return this;
    }

    public OpenAiCompatibleModelClient withCapacity(ModelCapacity value) {
        this.capacityOverride = value;
        return this;
    }

    public OpenAiCompatibleModelClient withReasoningEffort(String effort) {
        reasoningEffort = effort;
        return this;
    }

    private ModelAdapter adapter() {
        return ModelAdapter.forRequest(profile, model, "chat-completions", reasoningEffort);
    }

    @Override
    public ModelCapacity capacity() {
        ModelCapacity override = capacityOverride;
        return override != null ? override : ModelCapacity.active();
    }

    @Override
    public ModelProfile profile() {
        return profile
            .withCacheMode(parameters.disabled("cache_control") ? ModelProfile.CACHE_NONE : profile.cacheMode())
            .withStreamUsage(profile.streamUsage() && !parameters.disabled("stream_options"))
            .withCacheKey(profile.cacheKey() && !parameters.disabled("prompt_cache_key"));
    }

    @Override
    public boolean disableRejectedCache(Throwable failure) {
        return parameters.rejectSent(failure);
    }

    static boolean sendOutputLimit() {
        String value = System.getProperty("pilot.model.chat-send-output-limit",
            System.getenv("PILOT_MODEL_CHAT_SEND_OUTPUT_LIMIT"));
        return value == null || !"false".equalsIgnoreCase(value.strip());
    }

    Map<String, Object> requestBody(List<Message> messages, List<ToolDefinition> definitions, boolean streaming) {
        return requestBody(messages, definitions, streaming, reasoningReplay, resolveOutputParameter());
    }

    private String resolveOutputParameter() {
        if (parameters.disabled("max_tokens")) {
            return "max_completion_tokens";
        }
        if (parameters.disabled("max_completion_tokens")) {
            return "max_tokens";
        }
        String configured = System.getProperty("pilot.model.chat-output-parameter");
        if (configured != null && !configured.isBlank()) {
            Checks.isTrue(java.util.Set.of("max_tokens", "max_completion_tokens").contains(configured),
                () -> new IllegalArgumentException("Invalid chat output parameter"));
            return configured;
        }
        return ModelProfile.PROVIDER_OPENAI.equals(profile.provider()) || isOpenAiReasoningModel(model)
            ? "max_completion_tokens" : "max_tokens";
    }

    static boolean isOpenAiReasoningModel(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return false;
        }
        String normalized = modelName.strip().toLowerCase(Locale.ROOT);
        int slash = normalized.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < normalized.length()) {
            normalized = normalized.substring(slash + 1);
        }
        return OPENAI_REASONING_MODEL.matcher(normalized).matches();
    }

    private boolean switchOutputParameterIfRejected(int statusCode, String rawError, String attemptedParam) {
        if (!sendOutputLimit() || rawError == null || parameters.disabled("max_completion_tokens")
            || parameters.disabled("max_tokens")) {
            return false;
        }
        var error = ModelClientException.httpError(ModelFailureKind.PERMANENT, statusCode, 0, rawError);
        return ModelHttp.rejectsParameter(error, attemptedParam) && parameters.reject(attemptedParam);
    }

    private Map<String, Object> requestBody(List<Message> messages, List<ToolDefinition> definitions, boolean streaming,
        ReasoningReplay replay, String outputParameter) {
        ModelCapacity capacity = capacity();
        var adapter = adapter();
        boolean preserve = adapter.preservesThinking(definitions != null && !definitions.isEmpty());
        boolean disableThinking = false;
        if (ModelProfile.PROVIDER_DEEPSEEK.equals(adapter.provider()) && hasAssistantWithoutReasoning(messages)) {
            int lastUser = Message.lastRealUserTurnIndex(messages);
            boolean missingAfterUser = false;
            for (int i = lastUser + 1; i < messages.size(); i++) {
                Message message = messages.get(i);
                if ("assistant".equals(message.role()) && !hasReplayableReasoning(message)) {
                    missingAfterUser = true;
                    break;
                }
            }
            if (missingAfterUser) {
                disableThinking = true;
            } else {
                messages = withoutUnreplayableReasoning(messages);
            }
        }
        messages = RequestBudget.enforce(messages, definitions, capacity, source,
            preserve || replay == ReasoningReplay.STORED);
        messages = ConversationProtocolSanitizer.sanitize(messages,
            ModelProfile.PROVIDER_OPENAI.equals(profile.provider())
                ? ConversationProtocolSanitizer.ProviderKind.OPENAI_CHAT
                : ConversationProtocolSanitizer.ProviderKind.GENERIC);
        List<Map<String, Object>> items = messageItems(messages, preserve ? ReasoningReplay.STORED : replay);
        List<Map<String, Object>> tools = definitions == null ? new ArrayList<>()
            : new ArrayList<>(definitions.stream().map(this::toolPayload).map(LinkedHashMap::new).toList());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        Checks.isTrue(java.util.Set.of("max_tokens", "max_completion_tokens").contains(outputParameter),
            () -> new IllegalArgumentException("Invalid chat output parameter"));
        // 个别兼容网关把 max_tokens 当成「要写满」的目标，反而诱发长文复读；可关掉这个参数对照验证。
        if (sendOutputLimit()) {
            body.put(outputParameter, capacity.outputTokens());
        }
        body.put("messages", items);
        if (streaming) {
            body.put("stream", true);
            if (profile().streamUsage()) {
                body.put("stream_options", Map.of("include_usage", true));
            }
        }
        if (!tools.isEmpty()) {
            body.put("tools", tools);
            if (ModelRequestScope.current().toolsDisabled()) {
                body.put("tool_choice", "none");
            } else if (streaming) {
                body.put("tool_choice", "auto");
            }
        }
        ModelProfile activeProfile = profile();
        if (!ModelProfile.CACHE_NONE.equals(activeProfile.cacheMode()) && !parameters.disabled("prompt_cache_key")
            && !ModelRequestScope.current().cacheGroup().isBlank()
            && (activeProfile.cacheKey() || (ModelProfile.PROVIDER_GENERIC.equals(activeProfile.provider())
                && ModelProfile.supportsOpenAiCacheKey(model)))) {
            body.put("prompt_cache_key", ModelHttp.promptCacheKey(ModelRequestScope.current().cacheGroup()));
        }
        boolean disabled = ModelRequestScope.current().toolsDisabled();
        adapter.applyChat(body, streaming, disabled);
        if (disableThinking) {
            body.put("thinking", Map.of("type", "disabled"));
            body.remove("reasoning_effort");
            body.remove("output_config");
            for (Map<String, Object> item : items) {
                item.remove("reasoning_content");
            }
        }
        applyCacheMarkers(tools, items, messages);
        parameters.project(body, disabled, ModelProfile.CACHE_EXPLICIT.equals(profile.cacheMode()),
            adapter.chatToolsRequireOff() && body.containsKey("tools"));
        return body;
    }

    private List<Map<String, Object>> messageItems(List<Message> messages, ReasoningReplay replay) {
        int lastUser = Message.lastRealUserTurnIndex(messages);
        List<Map<String, Object>> items = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            items.add(messagePayload(messages.get(i), replay == ReasoningReplay.STORED || i > lastUser));
        }
        return items;
    }

    /** 三个边界：工具、固定 system、最近可缓存消息。不会随着对话积累无限标记。 */
    private void applyCacheMarkers(List<Map<String, Object>> tools, List<Map<String, Object>> items,
        List<Message> messages) {
        if (parameters.disabled("cache_control") || !profile.cacheMode().equals(ModelProfile.CACHE_EXPLICIT)) {
            return;
        }
        Map<String, Object> marker = new LinkedHashMap<>();
        marker.put("type", "ephemeral");
        if (!profile.cacheTtl().isBlank()) {
            marker.put("ttl", profile.cacheTtl());
        }
        if (!tools.isEmpty()) {
            tools.getLast().put("cache_control", marker);
        }
        if (!items.isEmpty() && messages.getFirst().role().equals("system")) {
            markMessage(items.getFirst(), marker, true);
        }
        markConversationBreakpoint(items, messages, marker, "compaction".equals(ModelRequestScope.current().purpose()));
    }

    private static void markConversationBreakpoint(List<Map<String, Object>> items, List<Message> messages,
        Map<String, Object> marker, boolean compaction) {
        int tailStable = items.size() - 1;
        while (tailStable > 0 && isTrailingEphemeral(messages.get(tailStable))) {
            tailStable--;
        }
        int firstConversation = !messages.isEmpty() && "system".equals(messages.getFirst().role()) ? 1 : 0;
        if (tailStable < firstConversation) {
            return;
        }
        int preferred = compaction && tailStable > firstConversation ? tailStable - 1 : tailStable;
        for (int index = preferred; index >= firstConversation; index--) {
            if (!isTrailingEphemeral(messages.get(index)) && markMessage(items.get(index), marker, false)) {
                return;
            }
        }
        for (int index = tailStable; index > preferred; index--) {
            if (!isTrailingEphemeral(messages.get(index)) && markMessage(items.get(index), marker, false)) {
                return;
            }
        }
    }

    private static boolean isTrailingEphemeral(Message message) {
        return "system".equals(message.role()) || message.isEphemeralRuntimeContext();
    }

    private static boolean requiresEarlierReasoningReplay(int statusCode, String errorBody) {
        String error = errorBody.toLowerCase(java.util.Locale.ROOT);
        return statusCode == 400 && error.contains("reasoning_content") && error.contains("thinking mode")
            && error.contains("passed back");
    }

    private boolean escalateReasoningReplay(List<Message> messages, ReasoningReplay attempted) {
        if (attempted == ReasoningReplay.STORED) {
            return false;
        }
        int lastUser = Message.lastRealUserTurnIndex(messages);
        for (int index = 0; index < lastUser; index++) {
            if (hasReplayableReasoning(messages.get(index))) {
                reasoningReplay = ReasoningReplay.STORED;
                return true;
            }
        }
        return false;
    }

    private String bindReasoning(String reasoning) {
        if ((reasoning == null || reasoning.isBlank()) && ModelProfile.PROVIDER_DEEPSEEK.equals(adapter().provider())) {
            return ReasoningEnvelope.bindAttribution("", source);
        }
        return ReasoningEnvelope.bind(reasoning, source);
    }

    private boolean hasReplayableReasoning(Message message) {
        if (!"assistant".equals(message.role())) {
            return false;
        }
        String raw = message.reasoningContent();
        if (ReasoningEnvelope.bound(raw)) {
            return ReasoningEnvelope.sameSource(raw, source);
        }
        return raw != null && !raw.isBlank() && !raw.startsWith("\u001e[pilot:");
    }

    private String storedReasoning(Message message) {
        if (!"assistant".equals(message.role())) {
            return "";
        }
        String raw = message.reasoningContent();
        if (ReasoningEnvelope.bound(raw)) {
            return ReasoningEnvelope.forSource(raw, source);
        }
        // 旧版 Chat 未绑定的纯文本仍可用，其他协议的签名、摘要和密文不能当作原始推理。
        return raw == null || raw.startsWith("\u001e[pilot:") ? "" : raw;
    }

    private static boolean markMessage(Map<String, Object> payload, Map<String, Object> marker, boolean stableSystem) {
        Object content = payload.get("content");
        if (content instanceof String text && !text.isBlank()) {
            int boundary = stableSystem ? ContextComposition.dynamicBoundaryIndex(text) : -1;
            if (boundary > 0) {
                payload.put("content",
                    List.of(Map.of("type", "text", "text", text.substring(0, boundary), "cache_control", marker),
                        Map.of("type", "text", "text", text.substring(boundary))));
            } else {
                payload.put("content", List.of(Map.of("type", "text", "text", text, "cache_control", marker)));
            }
            return true;
        }
        if (content instanceof List<?> blocks) {
            List<Object> changed = new ArrayList<>(blocks);
            for (int i = changed.size() - 1; i >= 0; i--) {
                if (changed.get(i) instanceof Map<?, ?> part && "text".equals(part.get("type"))
                    && part.get("text") instanceof String text && !text.isBlank()) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    part.forEach((key, value) -> copy.put(String.valueOf(key), value));
                    copy.put("cache_control", marker);
                    changed.set(i, copy);
                    payload.put("content", changed);
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 兼容常见的配置写法：服务根地址或 {@code /v1} 结尾时补齐 chat completions 路径。
     * 完整地址原样使用，避免猜错第三方网关的自定义路径。
     *
     * <p>「/v1 结尾」不限于裸 {@code /v1}：自建网关常把兼容层挂在 {@code /api/llm/v1}
     * 这类前缀下，只认裸 {@code /v1} 会把请求 POST 到网关根，得到与密钥无关的 401。
     */
    static URI resolveEndpoint(URI endpoint) {
        Checks.isNotNull(endpoint, () -> new IllegalArgumentException("model endpoint must not be null"));
        URI routed = ModelAdapter.chatEndpoint(endpoint);
        if (!routed.equals(endpoint)) {
            return routed;
        }
        String path = endpoint.getPath();
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return ModelCatalog.appendPath(endpoint,
                ModelProfile.glmHost(endpoint) ? "/api/paas/v4/chat/completions" : "/v1/chat/completions");
        }
        if (path.endsWith("/v1") || path.endsWith("/v1/")
            || (ModelProfile.glmHost(endpoint) && path.matches("/api/(coding/)?paas/v4/?"))) {
            return ModelCatalog.appendPath(endpoint, "/chat/completions");
        }
        return endpoint;
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
        return chatInternal(messages, tools, false);
    }

    private ModelResponse chatInternal(List<Message> messages, List<ToolDefinition> tools,
        boolean switchedOutputParam) {
        ReasoningReplay replay =
            adapter().preservesThinking(tools != null && !tools.isEmpty()) ? ReasoningReplay.STORED : reasoningReplay;
        String outputParam = resolveOutputParameter();
        HttpRequest request = ModelHttp.withBearerAuth(ModelHttp.jsonPost(endpoint, requestTimeout, objectMapper,
            requestBody(messages, tools, false, replay, outputParam)), apiKey).build();

        long startedAt = System.nanoTime();
        BoundedHttp.TextResponse response;
        try {
            response = BoundedHttp.text(httpClient, request, idleTimeout, BoundedHttp.JSON_BYTES);
        } catch (InterruptedException e) {
            throw ModelHttp.wrapInterrupted(e);
        } catch (IOException e) {
            throw ModelHttp.wrapIo(e,
                "模型请求失败（" + elapsedMs(startedAt) + " ms, model=" + model + "）：" + ModelHttp.ioDetail(e));
        }

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            RetryAction retry = classifyHttpFailure(response.statusCode(), response.headers(), response.body(),
                new AttemptState(messages, replay, outputParam, switchedOutputParam, startedAt), true);
            return chatInternal(messages, tools, retry == RetryAction.SWITCH_OUTPUT_PARAM || switchedOutputParam);
        }

        JsonNode root = ModelHttp.parseJson(objectMapper, response.body());
        return parseChatCompletion(root, messages, response.body());
    }

    private enum RetryAction {
        SWITCH_OUTPUT_PARAM, ESCALATE_REASONING
    }

    private record AttemptState(List<Message> messages, ReasoningReplay replay, String outputParam,
        boolean switchedOutputParam, long startedAt) {
    }

    private RetryAction classifyHttpFailure(int statusCode, HttpHeaders headers, String raw, AttemptState attempt,
        boolean includeMeta) {
        String rawError = raw == null ? "" : raw;
        String errorBody = ModelHttp.snippet(rawError);
        if (!attempt.switchedOutputParam()
            && switchOutputParameterIfRejected(statusCode, rawError, attempt.outputParam())) {
            return RetryAction.SWITCH_OUTPUT_PARAM;
        }
        if (requiresEarlierReasoningReplay(statusCode, rawError)
            && escalateReasoningReplay(attempt.messages(), attempt.replay())) {
            return RetryAction.ESCALATE_REASONING;
        }
        Checks.isTrue(!requiresEarlierReasoningReplay(statusCode, rawError),
            () -> new ModelClientException(ModelFailureKind.PERMANENT,
                "该端点要求回传历史思考内容（reasoning_content），历史思考缺失或不兼容。请切回原模型或压缩历史后继续（" + elapsedMs(attempt.startedAt())
                    + " ms, model=" + model + "）：" + errorBody));
        Checks.isTrue(
            !((statusCode == 404 || statusCode == 405) && NativeToolRejectedException.rejected(statusCode, rawError)),
            () -> new NativeToolRejectedException("端点未提供当前聊天协议路由", true));
        String suffix = includeMeta ? "（" + elapsedMs(attempt.startedAt()) + " ms, model=" + model + "）：" + errorBody
            : "：" + errorBody;
        throw ModelClientException.httpError(ModelFailureSignals.statusKind(statusCode, rawError), statusCode,
            ModelHttp.retryAfterMs(headers), "模型接口返回 HTTP " + statusCode + suffix);
    }

    private ModelResponse parseChatCompletion(JsonNode root, List<Message> messages, String rawBody) {
        JsonNode choices = root.path("choices");
        Checks.isTrue(choices.isArray() && !choices.isEmpty(),
            () -> new ModelClientException(ModelFailureKind.PERMANENT, "模型响应缺少 choices：" + ModelHttp.snippet(rawBody)));
        JsonNode message = choices.get(0).path("message");
        Checks.isTrue(!message.isMissingNode(),
            () -> new ModelClientException(ModelFailureKind.PERMANENT, "模型响应缺少 message：" + ModelHttp.snippet(rawBody)));
        String rawContent = answerText(message.get("content"));
        String explicitReasoning = reasoningText(message);
        String content;
        String reasoning;
        if (rawContent.contains("<think>")) {
            StringBuilder cleanContent = new StringBuilder();
            StringBuilder extractedReasoning = new StringBuilder(explicitReasoning);
            ThinkSplit split = new ThinkSplit();
            split.accept(rawContent, cleanContent::append, extractedReasoning::append);
            split.finish(cleanContent::append, extractedReasoning::append);
            content = cleanContent.toString();
            reasoning = extractedReasoning.toString();
        } else {
            content = rawContent;
            reasoning = explicitReasoning;
        }
        ModelResponse.FinishReason finishReason =
            ModelResponse.FinishReason.fromWire(ModelHttp.text(choices.get(0).get("finish_reason")));
        Checks.isTrue(finishReason != ModelResponse.FinishReason.UNKNOWN,
            () -> new ModelClientException(ModelFailureKind.INCOMPLETE, "模型响应缺少有效 finish_reason，未提交本次输出"));
        List<ToolCall> calls = usable(finishReason) ? toolCalls(message.get("tool_calls")) : List.of();
        return new ModelResponse(content, calls, usage(root.get("usage"), messages, content, calls), finishReason,
            bindReasoning(reasoning)).requireOutput();
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
        Consumer<String> reasoningDelta) {
        return chatStreamInternal(messages, tools, textDelta, reasoningDelta, false);
    }

    private ModelResponse chatStreamInternal(List<Message> messages, List<ToolDefinition> tools,
        Consumer<String> textDelta, Consumer<String> reasoningDelta, boolean switchedOutputParam) {
        ReasoningReplay replay =
            adapter().preservesThinking(tools != null && !tools.isEmpty()) ? ReasoningReplay.STORED : reasoningReplay;
        String outputParam = resolveOutputParameter();
        HttpRequest request = ModelHttp
            .withBearerAuth(ModelHttp.jsonPost(endpoint, requestTimeout, objectMapper,
                requestBody(messages, tools, true, replay, outputParam)), apiKey)
            .header("Accept", "text/event-stream").build();

        long startedAt = System.nanoTime();
        try (var response = BoundedHttp.open(httpClient, request, idleTimeout, BoundedHttp.STREAM_BYTES)) {
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                try (InputStream stream = response.body()) {
                    String rawError = new String(stream.readNBytes(BoundedHttp.ERROR_BYTES), StandardCharsets.UTF_8);
                    RetryAction retry = classifyHttpFailure(response.statusCode(), response.headers(), rawError,
                        new AttemptState(messages, replay, outputParam, switchedOutputParam, startedAt), false);
                    return chatStreamInternal(messages, tools, textDelta, reasoningDelta,
                        retry == RetryAction.SWITCH_OUTPUT_PARAM || switchedOutputParam);
                }
            }
            if (SseReader.isHtmlContentType(response.headers())) {
                String snippet = ModelHttp
                    .snippet(new String(response.body().readNBytes(BoundedHttp.ERROR_BYTES), StandardCharsets.UTF_8));
                throw new ModelClientException(ModelFailureKind.PERMANENT, "流式模型端点返回了 HTML 页面而非 SSE 数据：" + snippet);
            }
            StreamAccumulator accumulator = new StreamAccumulator(textDelta, reasoningDelta);
            StringBuilder sseData = new StringBuilder();
            boolean sawEvent = false;
            try (BufferedReader reader =
                new java.io.BufferedReader(new java.io.InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = SseReader.readLine(reader, BoundedHttp.SSE_LINE_CHARS)) != null) {
                    if (!sawEvent) {
                        String trimmed = line.stripLeading();
                        String lower = trimmed.toLowerCase(Locale.ROOT);
                        Checks.isTrue(!lower.startsWith("<html") && !lower.startsWith("<!doctype html"),
                            () -> new ModelClientException(ModelFailureKind.PERMANENT,
                                "流式模型端点返回了 HTML 页面而非 SSE 数据：" + ModelHttp.snippet(trimmed)));
                        if (trimmed.startsWith("{")) {
                            String rest = SseReader.readLimitedRemaining(reader, BoundedHttp.SSE_LINE_CHARS,
                                BoundedHttp.JSON_BYTES - trimmed.length() - 1);
                            String rawJson = rest.isEmpty() ? trimmed : trimmed + "\n" + rest;
                            return handleNonSseJsonResponse(rawJson, messages, textDelta, reasoningDelta);
                        }
                    }
                    if (line.isBlank()) {
                        if (!sseData.isEmpty()) {
                            parseAndApplySseFrame(sseData.toString(), accumulator);
                            sseData.setLength(0);
                        }
                        continue;
                    }
                    if (!line.startsWith("data:")) {
                        continue;
                    }
                    sawEvent = true;
                    String data = line.substring(5).strip();
                    if (data.isEmpty()) {
                        continue;
                    }
                    if (data.equals("[DONE]")) {
                        if (!sseData.isEmpty()) {
                            parseAndApplySseFrame(sseData.toString(), accumulator);
                            sseData.setLength(0);
                        }
                        break;
                    }
                    if (sseData.isEmpty()) {
                        JsonNode singleLine = tryParseJson(data);
                        if (singleLine != null) {
                            accumulator.applyFrame(singleLine, data);
                        } else {
                            sseData.append(data);
                        }
                    } else {
                        Checks.isTrue(sseData.length() + data.length() + 1 <= BoundedHttp.SSE_LINE_CHARS,
                            () -> new ModelClientException(ModelFailureKind.PERMANENT, "流式 SSE 多行事件超过大小限制"));
                        sseData.append('\n').append(data);
                        JsonNode combined = tryParseJson(sseData.toString());
                        if (combined != null) {
                            accumulator.applyFrame(combined, sseData.toString());
                            sseData.setLength(0);
                        }
                    }
                }
                if (!sseData.isEmpty()) {
                    parseAndApplySseFrame(sseData.toString(), accumulator);
                }
            }
            return accumulator.finish(messages);
        } catch (InterruptedException e) {
            throw ModelHttp.wrapInterrupted(e);
        } catch (IOException e) {
            // 流式响应读到一半断开（服务端重启、代理断连、本地网络抖动）也归网络类：
            // 上层会退避重连，而不是把这个任务判死。
            throw ModelHttp.wrapIo(e, "流式模型请求失败（" + elapsedMs(startedAt) + " ms）：" + ModelHttp.ioDetail(e));
        }
    }

    private JsonNode tryParseJson(String payload) {
        try {
            JsonNode node = objectMapper.readTree(payload);
            return node != null && node.isObject() ? node : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private void parseAndApplySseFrame(String payload, StreamAccumulator accumulator) {
        JsonNode root;
        try {
            root = objectMapper.readTree(payload);
        } catch (RuntimeException e) {
            throw new ModelClientException(ModelFailureKind.INCOMPLETE, "流式模型返回了不完整的 JSON 帧", e);
        }
        accumulator.applyFrame(root, payload);
    }

    private ModelResponse handleNonSseJsonResponse(String raw, List<Message> messages, Consumer<String> textDelta,
        Consumer<String> reasoningDelta) {
        JsonNode root;
        try {
            root = objectMapper.readTree(raw);
        } catch (RuntimeException ignored) {
            throw new ModelClientException(ModelFailureKind.PERMANENT, "流式模型端点返回了非 SSE 响应：" + ModelHttp.snippet(raw));
        }
        if (root != null) {
            JsonNode error = root.get("error");
            Checks.isTrue(error == null || error.isNull(), () -> streamError(error, raw));
            JsonNode choices = root.path("choices");
            if (choices.isArray() && !choices.isEmpty()) {
                ModelResponse parsed = parseChatCompletion(root, messages, raw);
                ModelHttp.emit(reasoningDelta, ReasoningEnvelope.displayText(parsed.reasoningContent()));
                ModelHttp.emit(textDelta, parsed.content());
                return parsed;
            }
        }
        throw new ModelClientException(ModelFailureKind.PERMANENT, "流式模型端点返回了非 SSE 响应：" + ModelHttp.snippet(raw));
    }

    private static boolean usable(ModelResponse.FinishReason reason) {
        return reason == ModelResponse.FinishReason.STOP || reason == ModelResponse.FinishReason.TOOL_CALLS;
    }

    private boolean hasAssistantWithoutReasoning(List<Message> messages) {
        for (Message message : messages) {
            if ("assistant".equals(message.role()) && !hasReplayableReasoning(message)) {
                return true;
            }
        }
        return false;
    }

    /**
     * DeepSeek 思考模式无法回放别的来源/旧版本的 assistant 推理时，不能把这条消息发给端点。
     * 去掉这些助手消息及对应的工具结果；本轮用户消息和剩余同源工具链保留，避免 400。
     */
    private List<Message> withoutUnreplayableReasoning(List<Message> messages) {
        List<Message> kept = new ArrayList<>(messages.size());
        java.util.Set<String> droppedCalls = new java.util.HashSet<>();
        for (Message message : messages) {
            if ("assistant".equals(message.role()) && !hasReplayableReasoning(message)) {
                for (ToolCall call : message.toolCalls()) {
                    droppedCalls.add(call.callId());
                }
                continue;
            }
            if ("tool".equals(message.role()) && message.toolCallId() != null
                && droppedCalls.contains(message.toolCallId())) {
                continue;
            }
            kept.add(message);
        }
        return kept;
    }

    private Map<String, Object> messagePayload(Message message, boolean includeReasoning) {
        LinkedHashMap<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("role", message.role());
        if (message.hasToolCalls()) {
            payload.put("content",
                message.content().isBlank() ? (adapter().providerThinking() ? "" : null) : message.content());
            payload.put("tool_calls",
                message.toolCalls().stream()
                    .map(call -> Map.of("id", call.callId(), "type", "function", "function",
                        Map.of("name", call.name(), "arguments", objectMapper
                            .writeValueAsString(CanonicalJson.ordered(call.args() == null ? Map.of() : call.args())))))
                    .toList());
        } else {
            payload.put("content", contentFor(message));
        }
        if (message.toolCallId() != null && !message.toolCallId().isBlank()) {
            payload.put("tool_call_id", message.toolCallId());
        }
        if (includeReasoning) {
            String reasoning = storedReasoning(message);
            if (!reasoning.isBlank()) {
                payload.put("reasoning_content", reasoning);
            } else if ("assistant".equals(message.role()) && ModelProfile.PROVIDER_DEEPSEEK.equals(adapter().provider())
                && ReasoningEnvelope.sameSource(message.reasoningContent(), source)) {
                payload.put("reasoning_content", "");
            }
        }
        return payload;
    }

    /**
     * 带图片附件的 user 消息按多模态数组发送；其余情况保持纯文本，
     * 避免给不支持多模态的兼容端点发送数组。
     */
    static Object contentFor(Message message) {
        List<ModelHttp.ContentPart> parts = ModelHttp.contentParts(message);
        if (parts.isEmpty()) {
            return message.content();
        }
        return parts.stream().map(part -> switch (part) {
            case ModelHttp.TextPart text -> Map.<String, Object>of("type", "text", "text", text.text());
            case ModelHttp.ImagePart image ->
                Map.<String, Object>of("type", "image_url", "image_url", Map.of("url", image.dataUrl()));
        }).toList();
    }

    private Map<String, Object> toolPayload(ToolDefinition tool) {
        return Map.of("type", "function", "function",
            Map.of("name", tool.name(), "description", tool.description(), "parameters", tool.parameters()));
    }

    private List<ToolCall> toolCalls(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            return List.of();
        }
        ArrayList<ToolCall> calls = new ArrayList<ToolCall>();
        for (JsonNode item : node) {
            String callId = ModelHttp.text(item.get("id")).strip();
            JsonNode function = item.get("function");
            String name = Checks.isNotBlank(function == null ? "" : ModelHttp.text(function.get("name")),
                () -> new ModelClientException(ModelFailureKind.PERMANENT, "模型返回的 tool_call 缺少 function.name"));
            calls.add(new ToolCall(callId, name, ModelHttp.parseToolArgs(objectMapper, function.get("arguments"))));
        }
        return uniqueCalls(calls);
    }

    /** 兼容网关有时漏发 ID 或给不同操作复用 ID。相同 ID 与完整载荷的回放只保留一次，冲突时禁止执行。 */
    private static List<ToolCall> uniqueCalls(List<ToolCall> raw) {
        var usedIds = new java.util.HashSet<String>();
        var seen = new java.util.HashSet<ToolCall>();
        List<ToolCall> result = new ArrayList<>();
        for (ToolCall call : raw) {
            if (!call.callId().isBlank() && !seen.add(call)) {
                continue;
            }
            Checks.isTrue(call.callId().isBlank() || !usedIds.contains(call.callId()),
                () -> new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "相同工具 ID 对应多个不同调用，已取消执行"));
            String base = call.callId().isBlank() ? "call_" + (result.size() + 1) + "_" + call.name() : call.callId();
            String candidate = base;
            int suffix = 2;
            while (!usedIds.add(candidate)) {
                candidate = base + "_" + suffix++;
            }
            result.add(new ToolCall(candidate, call.name(), call.args()));
        }
        return List.copyOf(result);
    }

    private ModelUsage usage(JsonNode node, List<Message> messages, String content, List<ToolCall> calls) {
        ModelUsage reported = reportedUsage(node);
        return reported == null ? estimatedUsage(messages, content, calls) : reported;
    }

    private static ModelUsage reportedUsage(JsonNode node) {
        return ModelUsageParser.parse(node);
    }

    private ModelUsage estimatedUsage(List<Message> messages, String content, List<ToolCall> calls) {
        long output = TokenEstimate.of(content);
        for (ToolCall call : calls == null ? List.<ToolCall>of() : calls) {
            output += TokenEstimate.of(call.name());
            output += TokenEstimate.of(
                objectMapper.writeValueAsString(CanonicalJson.ordered(call.args() == null ? Map.of() : call.args())));
        }
        return new ModelUsage(TokenEstimate.of(messages), output, 0, false);
    }

    private static ModelClientException streamError(JsonNode error, String raw) {
        String detail = error.isObject() ? ModelHttp.text(error.get("message")) : ModelHttp.text(error);
        String errType = error.isObject() ? ModelHttp.text(error.get("type")) : "";
        String errCode = error.isObject() ? ModelHttp.text(error.get("code")) : "";
        boolean explicitRetryable = error.isObject() && error.path("retryable").asBoolean(false);
        String fullText = detail.isBlank() ? (raw == null ? "" : raw) : detail;
        String summary = detail.isBlank() ? ModelHttp.snippet(raw) : ModelHttp.snippet(detail);
        String probe = (errType + " " + errCode + " " + fullText).toLowerCase(Locale.ROOT);
        if (ModelFailureSignals.contextOverflow(400, probe)) {
            return new ModelClientException(ModelFailureKind.CONTEXT_OVERFLOW, "流式模型返回错误帧：" + summary);
        }
        if (ModelFailureSignals.invalidImage(400, probe)) {
            return new ModelClientException(ModelFailureKind.INVALID_IMAGE, "流式模型返回错误帧：" + summary);
        }
        if (ModelFailureSignals.billingOrQuota(probe)) {
            return new ModelClientException(ModelFailureKind.PERMANENT, "流式模型返回错误帧：" + summary);
        }
        if (ModelFailureSignals.transientStreamError(errCode, errType, fullText, explicitRetryable)) {
            int status = probe.contains("rate_limit") || probe.contains("too many requests") ? 429 : 503;
            return ModelClientException.httpError(ModelFailureKind.TRANSIENT, status, -1L, "流式模型返回错误帧：" + summary);
        }
        return new ModelClientException(ModelFailureKind.PERMANENT, "流式模型返回错误帧：" + summary);
    }

    private final class StreamAccumulator {
        private final Consumer<String> textDelta;
        private final Consumer<String> reasoningDelta;
        private final StringBuilder content = new StringBuilder();
        private final StringBuilder reasoning = new StringBuilder();
        private final ThinkSplit thoughts = new ThinkSplit();
        private final LinkedHashMap<Integer, StreamToolPart> toolParts = new LinkedHashMap<>();
        private int nextToolIndex;
        private ModelUsage reportedUsage;
        private ModelResponse.FinishReason finishReason = ModelResponse.FinishReason.UNKNOWN;

        private StreamAccumulator(Consumer<String> textDelta, Consumer<String> reasoningDelta) {
            this.textDelta = textDelta;
            this.reasoningDelta = reasoningDelta;
        }

        private void applyFrame(JsonNode root, String rawData) {
            JsonNode error = root.get("error");
            Checks.isTrue(error == null || error.isNull(), () -> streamError(error, rawData));
            ModelUsage chunkUsage = reportedUsage(root.get("usage"));
            if (chunkUsage != null) {
                reportedUsage = chunkUsage;
            }
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                return;
            }
            String finish = ModelHttp.text(choices.get(0).get("finish_reason"));
            if (!finish.isBlank()) {
                finishReason = ModelResponse.FinishReason.fromWire(finish);
            }
            JsonNode delta = choices.get(0).path("delta");
            String thought = reasoningText(delta);
            if (!thought.isEmpty()) {
                reasoning.append(thought);
                ModelHttp.emit(reasoningDelta, thought);
            }
            JsonNode textNode = delta.get("content");
            if (textNode != null && !textNode.isNull()) {
                thoughts.accept(answerText(textNode), piece -> {
                    content.append(piece);
                    ModelHttp.emit(textDelta, piece);
                }, piece -> {
                    reasoning.append(piece);
                    ModelHttp.emit(reasoningDelta, piece);
                });
            }
            JsonNode calls = delta.path("tool_calls");
            if (calls.isArray()) {
                for (JsonNode call : calls) {
                    accumulateToolCall(call);
                }
            }
        }

        private void accumulateToolCall(JsonNode call) {
            String idPiece = ModelHttp.text(call.get("id"));
            JsonNode function = call.path("function");
            String namePiece = ModelHttp.text(function.get("name"));
            int index = resolveToolCallIndex(call, idPiece, namePiece);
            nextToolIndex = Math.max(nextToolIndex, index + 1);
            StreamToolPart part = toolParts.computeIfAbsent(index, ignored -> new StreamToolPart());
            part.mergeId(idPiece);
            part.mergeName(namePiece);
            JsonNode argsNode = function.get("arguments");
            if (argsNode != null && !argsNode.isNull()) {
                ModelHttp.appendToolArguments(part.arguments, ModelHttp.text(argsNode));
            }
        }

        private int resolveToolCallIndex(JsonNode call, String idPiece, String namePiece) {
            int explicit = toolCallIndex(call, -1);
            if (explicit >= 0) {
                return explicit;
            }
            if (toolParts.isEmpty()) {
                return nextToolIndex;
            }
            int lastIndex = Math.max(0, nextToolIndex - 1);
            StreamToolPart last = toolParts.get(lastIndex);
            if (!idPiece.isEmpty()) {
                if (last != null && !last.id.isEmpty() && last.id.equals(idPiece)) {
                    return lastIndex;
                }
                for (Map.Entry<Integer, StreamToolPart> entry : toolParts.entrySet()) {
                    if (idPiece.equals(entry.getValue().id)) {
                        return entry.getKey();
                    }
                }
                return nextToolIndex;
            }
            if (!namePiece.isEmpty()) {
                if (last != null && (last.name.isEmpty() || last.name.equals(namePiece))) {
                    return lastIndex;
                }
                return nextToolIndex;
            }
            return lastIndex;
        }

        private ModelResponse finish(List<Message> messages) {
            Checks.isTrue(finishReason != ModelResponse.FinishReason.UNKNOWN,
                () -> new ModelClientException(ModelFailureKind.INCOMPLETE, "模型流在有效 finish_reason 到达前结束，未提交本次输出或执行工具"));
            thoughts.finish(piece -> {
                content.append(piece);
                ModelHttp.emit(textDelta, piece);
            }, piece -> {
                reasoning.append(piece);
                ModelHttp.emit(reasoningDelta, piece);
            });
            List<ToolCall> calls;
            if (!usable(finishReason)) {
                calls = List.of();
            } else {
                ArrayList<ToolCall> built = new ArrayList<>(toolParts.size());
                for (StreamToolPart part : toolParts.values()) {
                    String name = Checks.isNotBlank(part.name,
                        () -> new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL,
                            "流式 tool_call 缺少 function.name"));
                    built.add(new ToolCall(part.id.strip(), name,
                        ModelHttp.parseToolArgs(objectMapper, part.arguments.toString())));
                }
                calls = uniqueCalls(built);
            }
            ModelUsage finalUsage =
                reportedUsage != null ? reportedUsage : estimatedUsage(messages, content.toString(), calls);
            return new ModelResponse(content.toString(), calls, finalUsage, finishReason,
                bindReasoning(reasoning.toString())).requireOutput();
        }
    }

    private static final class StreamToolPart {
        private String id = "";
        private String name = "";
        private final StringBuilder arguments = new StringBuilder();

        private void mergeId(String piece) {
            if (piece == null || piece.isEmpty()) {
                return;
            }
            Checks.isTrue(id.isEmpty() || id.equals(piece),
                () -> new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "流式工具调用的 index 与 ID 冲突，已取消执行"));
            id = piece;
        }

        private void mergeName(String piece) {
            name = mergeIdentifier(name, piece);
        }

        private static String mergeIdentifier(String current, String piece) {
            if (piece == null || piece.isEmpty() || current.equals(piece)) {
                return current;
            }
            if (current.isEmpty() || piece.startsWith(current)) {
                return piece;
            }
            return current + piece;
        }
    }

    private static int toolCallIndex(JsonNode call, int fallback) {
        JsonNode node = call.get("index");
        if (node == null || node.isNull()) {
            return fallback;
        }
        if (node.isIntegralNumber()) {
            return node.intValue();
        }
        if (node.isString()) {
            try {
                return Integer.parseInt(node.asString().strip());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static long elapsedMs(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000L;
    }

    /** 兼容端点也可能发送结构化内容。只展示文本块，推理块走独立通道。 */
    private static String answerText(JsonNode content) {
        if (content == null || !content.isArray()) {
            return ModelHttp.text(content);
        }
        StringBuilder answer = new StringBuilder();
        for (JsonNode block : content) {
            String type = ModelHttp.text(block.get("type"));
            if ("text".equals(type) || "output_text".equals(type)) {
                answer.append(ModelHttp.text(block.get("text")));
            }
        }
        return answer.toString();
    }

    /** 兼容端点把推理放在 reasoning_content 或 reasoning 上，不进正文。 */
    private static String reasoningText(JsonNode delta) {
        if (delta == null) {
            return "";
        }
        String direct = ModelHttp.text(delta.get("reasoning_content"));
        if (!direct.isEmpty()) {
            return direct;
        }
        if (delta.path("content").isArray()) {
            StringBuilder thoughts = new StringBuilder();
            for (JsonNode part : delta.path("content")) {
                if ("thinking".equals(ModelHttp.text(part.get("type")))) {
                    thoughts.append(answerText(part.get("thinking")));
                }
            }
            if (!thoughts.isEmpty()) {
                return thoughts.toString();
            }
        }
        JsonNode reasoning = delta.get("reasoning");
        if (reasoning == null || reasoning.isNull()) {
            return "";
        }
        if (reasoning.isTextual()) {
            return reasoning.asString();
        }
        String nested = ModelHttp.text(reasoning.get("content"));
        return nested.isEmpty() ? ModelHttp.text(reasoning.get("text")) : nested;
    }

    /** thinking 模式下历史思考的回传档位，按端点的拒绝反馈逐档升级。 */
    private enum ReasoningReplay {
        NONE, STORED
    }

    /**
     * 正文里的 {@code <think>} 块改道到推理通道，避免和回答混在一起。
     * 标签可能被拆在相邻的流式分片里，所以要留住末尾可能的半截标签。
     */
    private static final class ThinkSplit {
        private static final String OPEN = "<think>";
        private static final String CLOSE = "</think>";
        private static final String FENCE = "```";
        private boolean inside;
        private boolean inFence;
        private String held = "";

        private void accept(String chunk, Consumer<String> answer, Consumer<String> reasoning) {
            held += chunk == null ? "" : chunk;
            while (!held.isEmpty()) {
                if (inside) {
                    int at = held.indexOf(CLOSE);
                    if (at < 0) {
                        int keep = unfinished(held, CLOSE);
                        ModelHttp.emit(reasoning, held.substring(0, held.length() - keep));
                        held = held.substring(held.length() - keep);
                        return;
                    }
                    ModelHttp.emit(reasoning, held.substring(0, at));
                    held = held.substring(at + CLOSE.length());
                    inside = false;
                    continue;
                }
                if (inFence) {
                    int fenceAt = held.indexOf(FENCE);
                    if (fenceAt < 0) {
                        int keep = unfinished(held, FENCE);
                        ModelHttp.emit(answer, held.substring(0, held.length() - keep));
                        held = held.substring(held.length() - keep);
                        return;
                    }
                    ModelHttp.emit(answer, held.substring(0, fenceAt + FENCE.length()));
                    held = held.substring(fenceAt + FENCE.length());
                    inFence = false;
                    continue;
                }
                int fenceAt = held.indexOf(FENCE);
                int openAt = held.indexOf(OPEN);
                if (fenceAt < 0 && openAt < 0) {
                    int keep = Math.max(unfinished(held, OPEN), unfinished(held, FENCE));
                    ModelHttp.emit(answer, held.substring(0, held.length() - keep));
                    held = held.substring(held.length() - keep);
                    return;
                }
                if (fenceAt >= 0 && (openAt < 0 || fenceAt < openAt)) {
                    ModelHttp.emit(answer, held.substring(0, fenceAt + FENCE.length()));
                    held = held.substring(fenceAt + FENCE.length());
                    inFence = true;
                    continue;
                }
                if (openAt > 0 && held.charAt(openAt - 1) == '`') {
                    ModelHttp.emit(answer, held.substring(0, openAt + OPEN.length()));
                    held = held.substring(openAt + OPEN.length());
                    continue;
                }
                ModelHttp.emit(answer, held.substring(0, openAt));
                held = held.substring(openAt + OPEN.length());
                inside = true;
            }
        }

        private void finish(Consumer<String> answer, Consumer<String> reasoning) {
            ModelHttp.emit(inside ? reasoning : answer, held);
            held = "";
        }

        private static int unfinished(String text, String tag) {
            int max = Math.min(text.length(), tag.length() - 1);
            for (int length = max; length > 0; length--) {
                if (tag.startsWith(text.substring(text.length() - length))) {
                    return length;
                }
            }
            return 0;
        }
    }
}
