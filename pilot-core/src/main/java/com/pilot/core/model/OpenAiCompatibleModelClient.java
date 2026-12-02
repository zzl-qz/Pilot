package com.pilot.core.model;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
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
    private static final Pattern OPENAI_REASONING_MODEL = Pattern.compile("^(?:o1|o3|o4|gpt-5)(?:$|[\\-._].*)");

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final Duration requestTimeout;
    private volatile ModelCapacity capacityOverride;
    private Duration idleTimeout;
    /** 是否给 system 提示词打显式缓存标记；默认关闭，只在端点支持 cache_control 时启用。 */
    private volatile boolean promptCaching;
    private ModelProfile profile;
    private volatile boolean cacheParametersDisabled;
    private volatile boolean streamUsageDisabled;
    /** 兼容网关拒绝 max_tokens / max_completion_tokens 后自动切换并缓存。 */
    private volatile String outputParameterOverride;
    /**
     * 端点要求 thinking 模式回传历史思考时的补齐档位。
     *
     * <p>默认只回传当前轮的思考：历史轮次的思考剥掉能省上下文、也能命中提示词缓存。
     * 有的端点（DeepSeek、Moonshot 等兼容层）要求所有 assistant 消息都带回
     * {@code reasoning_content}，拒绝后用 {@link #escalateReasoningReplay} 逐档补到被接受为止。
     */
    private volatile ReasoningReplay reasoningReplay = ReasoningReplay.NONE;
    /** 端点强制回传思考、而历史消息没有保存思考时补的占位说明；只为满足协议，不冒充真实推理。 */
    static final String MISSING_REASONING = "（该轮历史消息没有保存推理内容）";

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
    }

    /**
     * 打开后给 system 提示词加 {@code cache_control: ephemeral}，长系统提示词在多轮里只按缓存价计费。
     * 只应对支持该字段的端点开启；OpenAI 官方端点自动缓存，保持关闭即可。
     */
    public OpenAiCompatibleModelClient withPromptCaching(boolean enabled) {
        this.promptCaching = enabled && !profile.provider().equals(ModelProfile.PROVIDER_OPENAI)
            && !profile.provider().equals(ModelProfile.PROVIDER_DEEPSEEK);
        return this;
    }

    public OpenAiCompatibleModelClient withProfile(ModelProfile value) {
        this.profile = java.util.Objects.requireNonNull(value);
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

    @Override
    public ModelCapacity capacity() {
        ModelCapacity override = capacityOverride;
        return override != null ? override : ModelCapacity.active();
    }

    @Override
    public ModelProfile profile() {
        ModelProfile p = profile;
        return new ModelProfile(p.provider(), p.model(),
            cacheParametersDisabled ? ModelProfile.CACHE_NONE : p.cacheMode(), p.cacheTtl(), p.instructionMessages(),
            p.streamUsage() && !streamUsageDisabled, p.cacheKey() && !cacheParametersDisabled, p.compactionMode(),
            p.pricing());
    }

    @Override
    public synchronized boolean disableRejectedCache(Throwable failure) {
        if (!ModelHttp.isRejectedCache400(failure)) {
            return false;
        }
        String message = failure.getMessage().toLowerCase(java.util.Locale.ROOT);
        if (!cacheParametersDisabled && (message.contains("cache_control") || message.contains("prompt_cache_key"))) {
            cacheParametersDisabled = true;
            return true;
        }
        if (!streamUsageDisabled && message.contains("stream_options")) {
            streamUsageDisabled = true;
            return true;
        }
        return false;
    }

    /** 是否在聊天请求里带上输出上限；默认带上，可用系统属性或环境变量关闭以对照端点行为。 */
    static boolean sendOutputLimit() {
        String value = System.getProperty("pilot.model.chat-send-output-limit",
            System.getenv("PILOT_MODEL_CHAT_SEND_OUTPUT_LIMIT"));
        return value == null || !"false".equalsIgnoreCase(value.strip());
    }

    Map<String, Object> requestBody(List<Message> messages, List<ToolDefinition> definitions, boolean streaming) {
        return requestBody(messages, definitions, streaming, reasoningReplay, resolveOutputParameter());
    }

    private String resolveOutputParameter() {
        String override = outputParameterOverride;
        if (override != null) {
            return override;
        }
        String configured = System.getProperty("pilot.model.chat-output-parameter");
        if (configured != null && !configured.isBlank()) {
            if (!java.util.Set.of("max_tokens", "max_completion_tokens").contains(configured)) {
                throw new IllegalArgumentException("Invalid chat output parameter");
            }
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
        if (statusCode != 400 || !sendOutputLimit() || rawError == null || rawError.isBlank()) {
            return false;
        }
        String lower = rawError.toLowerCase(Locale.ROOT);
        boolean rejectedSignal = lower.contains("unsupported") || lower.contains("unrecognized")
            || lower.contains("unknown") || lower.contains("not supported") || lower.contains("use '")
            || lower.contains("extra inputs") || lower.contains("invalid") || lower.contains("不支持");
        if (!rejectedSignal) {
            return false;
        }
        if ("max_tokens".equals(attemptedParam) && lower.contains("max_tokens")
            && (lower.contains("max_completion_tokens") || lower.contains("unsupported parameter"))) {
            outputParameterOverride = "max_completion_tokens";
            return true;
        }
        if ("max_completion_tokens".equals(attemptedParam) && lower.contains("max_completion_tokens")) {
            outputParameterOverride = "max_tokens";
            return true;
        }
        return false;
    }

    private Map<String, Object> requestBody(List<Message> messages, List<ToolDefinition> definitions, boolean streaming,
        ReasoningReplay replay, String outputParameter) {
        ModelCapacity capacity = capacity();
        messages = RequestBudget.enforce(messages, definitions, capacity);
        List<Map<String, Object>> items = messageItems(messages, replay);
        List<Map<String, Object>> tools = definitions == null ? new ArrayList<>()
            : new ArrayList<>(definitions.stream().map(this::toolPayload).map(LinkedHashMap::new).toList());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        if (!java.util.Set.of("max_tokens", "max_completion_tokens").contains(outputParameter)) {
            throw new IllegalArgumentException("Invalid chat output parameter");
        }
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
        if (profile().cacheKey() && !ModelRequestScope.current().cacheGroup().isBlank()) {
            body.put("prompt_cache_key", ModelHttp.promptCacheKey(ModelRequestScope.current().cacheGroup()));
        }
        applyCacheMarkers(tools, items, messages);
        return body;
    }

    private List<Map<String, Object>> messageItems(List<Message> messages, ReasoningReplay replay) {
        int lastUser = Message.lastRealUserTurnIndex(messages);
        List<Map<String, Object>> items = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            items.add(messagePayload(messages.get(i), replay.replaysHistory() || i > lastUser,
                replay.patchesMissingReasoning()));
        }
        return items;
    }

    /** 三个边界：工具、固定 system、最近可缓存消息。不会随着对话积累无限标记。 */
    private void applyCacheMarkers(List<Map<String, Object>> tools, List<Map<String, Object>> items,
        List<Message> messages) {
        if (cacheParametersDisabled || !((promptCaching && !profile.cacheMode().equals(ModelProfile.CACHE_NONE))
            || profile.cacheMode().equals(ModelProfile.CACHE_EXPLICIT))) {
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
        int tailNonSystem = items.size() - 1;
        while (tailNonSystem > 0 && "system".equals(messages.get(tailNonSystem).role())) {
            tailNonSystem--;
        }
        int firstConversation = !messages.isEmpty() && "system".equals(messages.getFirst().role()) ? 1 : 0;
        if (tailNonSystem < firstConversation) {
            return;
        }
        int preferred = compaction && tailNonSystem > firstConversation ? tailNonSystem - 1 : tailNonSystem;
        for (int index = preferred; index >= firstConversation; index--) {
            if (!"system".equals(messages.get(index).role()) && markMessage(items.get(index), marker, false)) {
                return;
            }
        }
        for (int index = tailNonSystem; index > preferred; index--) {
            if (!"system".equals(messages.get(index).role()) && markMessage(items.get(index), marker, false)) {
                return;
            }
        }
    }

    private static boolean requiresEarlierReasoningReplay(int statusCode, String errorBody) {
        String error = errorBody.toLowerCase(java.util.Locale.ROOT);
        return statusCode == 400 && error.contains("reasoning_content") && error.contains("thinking mode")
            && error.contains("passed back");
    }

    /**
     * 端点拒绝「思考没回传」后升到下一档：先回放历史里已保存的思考，再给缺失的历史消息补占位。
     * 历史里本来就没有可回放的思考时跳过中间档，避免原样重发同一个请求。
     *
     * @return 是否还有下一档可试；已经补到最满仍被拒时返回 false，由调用方按失败处理
     */
    private boolean escalateReasoningReplay(List<Message> messages, ReasoningReplay attempted) {
        if (attempted == ReasoningReplay.PATCHED) {
            return false;
        }
        ReasoningReplay next = attempted == ReasoningReplay.STORED || !hasEarlierReasoning(messages)
            ? ReasoningReplay.PATCHED : ReasoningReplay.STORED;
        reasoningReplay = next;
        return true;
    }

    /** 当前轮之前是否存在已保存的思考；没有的话回放档补不出任何东西。 */
    private static boolean hasEarlierReasoning(List<Message> messages) {
        int lastUser = Message.lastRealUserTurnIndex(messages);
        if (lastUser < 0) {
            return false;
        }
        for (Message message : messages.subList(0, lastUser + 1)) {
            if ("assistant".equals(message.role()) && message.reasoningContent() != null
                && !message.reasoningContent().isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static boolean markMessage(Map<String, Object> payload, Map<String, Object> marker, boolean stableSystem) {
        Object content = payload.get("content");
        if (content instanceof String text && !text.isBlank()) {
            int boundary = stableSystem ? text.indexOf("\n\n[Runtime task context]") : -1;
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
        if (endpoint == null) {
            throw new IllegalArgumentException("model endpoint must not be null");
        }
        String path = endpoint.getPath();
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return ModelCatalog.appendPath(endpoint, "/v1/chat/completions");
        }
        if (path.endsWith("/v1") || path.endsWith("/v1/")) {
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
        ReasoningReplay replay = reasoningReplay;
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
            throw ModelHttp.wrapIo(e, "模型请求失败（" + elapsedMs(startedAt) + " ms, model=" + model + "）：" + e.getMessage());
        }

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String rawError = response.body() == null ? "" : response.body();
            String errorBody = ModelHttp.snippet(rawError);
            if (!switchedOutputParam && switchOutputParameterIfRejected(response.statusCode(), rawError, outputParam)) {
                return chatInternal(messages, tools, true);
            }
            if (requiresEarlierReasoningReplay(response.statusCode(), rawError)
                && escalateReasoningReplay(messages, replay)) {
                return chatInternal(messages, tools, switchedOutputParam);
            }
            if (requiresEarlierReasoningReplay(response.statusCode(), rawError)) {
                throw new ModelClientException(ModelFailureKind.PERMANENT,
                    "该端点要求回传历史思考内容（reasoning_content），已回放并补齐可用历史仍被拒绝（" + elapsedMs(startedAt) + " ms, model=" + model
                        + "）：" + errorBody);
            }
            if ((response.statusCode() == 404 || response.statusCode() == 405)
                && NativeToolRejectedException.rejected(response.statusCode(), rawError)) {
                throw new NativeToolRejectedException("端点未提供当前聊天协议路由", true);
            }
            throw ModelClientException.httpError(ModelFailureSignals.statusKind(response.statusCode(), rawError),
                response.statusCode(), ModelHttp.retryAfterMs(response.headers()), "模型接口返回 HTTP "
                    + response.statusCode() + "（" + elapsedMs(startedAt) + " ms, model=" + model + "）：" + errorBody);
        }

        JsonNode root = ModelHttp.parseJson(objectMapper, response.body());
        return parseChatCompletion(root, messages, response.body());
    }

    private ModelResponse parseChatCompletion(JsonNode root, List<Message> messages, String rawBody) {
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            throw new ModelClientException(ModelFailureKind.PERMANENT, "模型响应缺少 choices：" + ModelHttp.snippet(rawBody));
        }
        JsonNode message = choices.get(0).path("message");
        if (message.isMissingNode()) {
            throw new ModelClientException(ModelFailureKind.PERMANENT, "模型响应缺少 message：" + ModelHttp.snippet(rawBody));
        }
        String rawContent = ModelHttp.text(message.get("content"));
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
        if (finishReason == ModelResponse.FinishReason.UNKNOWN) {
            throw new ModelClientException(ModelFailureKind.INCOMPLETE, "模型响应缺少有效 finish_reason，未提交本次输出");
        }
        List<ToolCall> calls = usable(finishReason) ? toolCalls(message.get("tool_calls")) : List.of();
        return new ModelResponse(content, calls, usage(root.get("usage"), messages, content, calls), finishReason,
            reasoning);
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
        Consumer<String> reasoningDelta) {
        return chatStreamInternal(messages, tools, textDelta, reasoningDelta, false);
    }

    private ModelResponse chatStreamInternal(List<Message> messages, List<ToolDefinition> tools,
        Consumer<String> textDelta, Consumer<String> reasoningDelta, boolean switchedOutputParam) {
        ReasoningReplay replay = reasoningReplay;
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
                    String errorBody = ModelHttp.snippet(rawError);
                    if (!switchedOutputParam
                        && switchOutputParameterIfRejected(response.statusCode(), rawError, outputParam)) {
                        return chatStreamInternal(messages, tools, textDelta, reasoningDelta, true);
                    }
                    if (requiresEarlierReasoningReplay(response.statusCode(), rawError)
                        && escalateReasoningReplay(messages, replay)) {
                        return chatStreamInternal(messages, tools, textDelta, reasoningDelta, switchedOutputParam);
                    }
                    if (requiresEarlierReasoningReplay(response.statusCode(), rawError)) {
                        throw new ModelClientException(ModelFailureKind.PERMANENT,
                            "该端点要求回传历史思考内容（reasoning_content），已回放并补齐可用历史仍被拒绝（" + elapsedMs(startedAt) + " ms, model="
                                + model + "）：" + errorBody);
                    }
                    if ((response.statusCode() == 404 || response.statusCode() == 405)
                        && NativeToolRejectedException.rejected(response.statusCode(), rawError)) {
                        throw new NativeToolRejectedException("端点未提供当前聊天协议路由", true);
                    }
                    throw ModelClientException.httpError(
                        ModelFailureSignals.statusKind(response.statusCode(), rawError), response.statusCode(),
                        ModelHttp.retryAfterMs(response.headers()),
                        "模型接口返回 HTTP " + response.statusCode() + "：" + errorBody);
                }
            }
            String contentType = response.headers().firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
            if (contentType.contains("text/html")) {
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
                while ((line = BoundedHttp.readLine(reader, BoundedHttp.SSE_LINE_CHARS)) != null) {
                    if (!sawEvent) {
                        String trimmed = line.stripLeading();
                        String lower = trimmed.toLowerCase(Locale.ROOT);
                        if (lower.startsWith("<html") || lower.startsWith("<!doctype html")) {
                            throw new ModelClientException(ModelFailureKind.PERMANENT,
                                "流式模型端点返回了 HTML 页面而非 SSE 数据：" + ModelHttp.snippet(trimmed));
                        }
                        if (trimmed.startsWith("{")) {
                            StringBuilder rawJson = new StringBuilder(trimmed);
                            String extra;
                            while (rawJson.length() < BoundedHttp.JSON_BYTES
                                && (extra = BoundedHttp.readLine(reader, BoundedHttp.SSE_LINE_CHARS)) != null) {
                                rawJson.append('\n').append(extra);
                            }
                            return handleNonSseJsonResponse(rawJson.toString(), messages, textDelta, reasoningDelta);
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
                        if (sseData.length() + data.length() + 1 > BoundedHttp.SSE_LINE_CHARS) {
                            throw new ModelClientException(ModelFailureKind.PERMANENT, "流式 SSE 多行事件超过大小限制");
                        }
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
            throw ModelHttp.wrapIo(e, "流式模型请求失败（" + elapsedMs(startedAt) + " ms）：" + e.getMessage());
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
            if (error != null && !error.isNull()) {
                throw streamError(error, raw);
            }
            JsonNode choices = root.path("choices");
            if (choices.isArray() && !choices.isEmpty()) {
                ModelResponse parsed = parseChatCompletion(root, messages, raw);
                ModelHttp.emit(reasoningDelta, parsed.reasoningContent());
                ModelHttp.emit(textDelta, parsed.content());
                return parsed;
            }
        }
        throw new ModelClientException(ModelFailureKind.PERMANENT, "流式模型端点返回了非 SSE 响应：" + ModelHttp.snippet(raw));
    }

    private static boolean usable(ModelResponse.FinishReason reason) {
        return reason == ModelResponse.FinishReason.STOP || reason == ModelResponse.FinishReason.TOOL_CALLS;
    }

    private Map<String, Object> messagePayload(Message message, boolean includeReasoning,
        boolean patchMissingReasoning) {
        LinkedHashMap<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("role", message.role());
        if (message.hasToolCalls()) {
            payload.put("content", message.content().isBlank() ? null : message.content());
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
            String reasoning = ReasoningEnvelope.displayText(message.reasoningContent());
            if (!reasoning.isBlank()) {
                payload.put("reasoning_content", reasoning);
            } else if (patchMissingReasoning && "assistant".equals(message.role())) {
                // 端点要求每条 assistant 都带回思考，而这条历史消息没有保存过：补占位而不是让请求一直 400。
                payload.put("reasoning_content", MISSING_REASONING);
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
        java.util.Set<String> usedIds = new java.util.HashSet<>();
        int ordinal = 0;
        for (JsonNode item : node) {
            ordinal++;
            String callId = ModelHttp.text(item.get("id")).strip();
            JsonNode function = item.get("function");
            String name = function == null ? "" : ModelHttp.text(function.get("name")).strip();
            if (name.isBlank()) {
                throw new ModelClientException(ModelFailureKind.PERMANENT, "模型返回的 tool_call 缺少 function.name");
            }
            String resolvedId = uniqueCallId(callId, name, ordinal, usedIds);
            calls.add(new ToolCall(resolvedId, name, ModelHttp.parseToolArgs(objectMapper, function.get("arguments"))));
        }
        return List.copyOf(calls);
    }

    private static String uniqueCallId(String rawId, String name, int ordinal, java.util.Set<String> usedIds) {
        String base = rawId == null || rawId.isBlank() ? "call_" + ordinal + "_" + name : rawId;
        String candidate = base;
        int suffix = 2;
        while (!usedIds.add(candidate)) {
            candidate = base + "_" + suffix++;
        }
        return candidate;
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
        String fullText = detail.isBlank() ? (raw == null ? "" : raw) : detail;
        String summary = detail.isBlank() ? ModelHttp.snippet(raw) : ModelHttp.snippet(detail);
        String probe = (errType + " " + errCode + " " + fullText).toLowerCase(Locale.ROOT);
        ModelFailureKind kind;
        if (ModelFailureSignals.contextOverflow(400, probe)) {
            kind = ModelFailureKind.CONTEXT_OVERFLOW;
        } else if (ModelFailureSignals.billingOrQuota(probe)) {
            kind = ModelFailureKind.PERMANENT;
        } else if (probe.contains("rate_limit") || probe.contains("overloaded") || probe.contains("server_error")
            || probe.contains("temporarily")) {
            kind = ModelFailureKind.TRANSIENT;
        } else {
            kind = ModelFailureKind.PERMANENT;
        }
        return new ModelClientException(kind, "流式模型返回错误帧：" + summary);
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
            if (error != null && !error.isNull()) {
                throw streamError(error, rawData);
            }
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
            if (textNode != null && textNode.isString()) {
                thoughts.accept(textNode.asString(), piece -> {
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
                part.appendArguments(argsNode.isString() ? argsNode.asString() : argsNode.toString());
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
            if (finishReason == ModelResponse.FinishReason.UNKNOWN) {
                throw new ModelClientException(ModelFailureKind.INCOMPLETE, "模型流在有效 finish_reason 到达前结束，未提交本次输出或执行工具");
            }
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
                java.util.Set<String> usedIds = new java.util.HashSet<>();
                ArrayList<ToolCall> built = new ArrayList<>(toolParts.size());
                int ordinal = 0;
                for (StreamToolPart part : toolParts.values()) {
                    ordinal++;
                    String name = part.name.strip();
                    if (name.isBlank()) {
                        throw new ModelClientException(ModelFailureKind.PERMANENT, "流式 tool_call 缺少 function.name");
                    }
                    String resolvedId = uniqueCallId(part.id.strip(), name, ordinal, usedIds);
                    built.add(new ToolCall(resolvedId, name,
                        ModelHttp.parseToolArgs(objectMapper, part.arguments.toString())));
                }
                calls = List.copyOf(built);
            }
            ModelUsage finalUsage =
                reportedUsage != null ? reportedUsage : estimatedUsage(messages, content.toString(), calls);
            return new ModelResponse(content.toString(), calls, finalUsage, finishReason, reasoning.toString());
        }
    }

    private static final class StreamToolPart {
        private String id = "";
        private String name = "";
        private final StringBuilder arguments = new StringBuilder();

        private void mergeId(String piece) {
            id = mergeIdentifier(id, piece);
        }

        private void mergeName(String piece) {
            name = mergeIdentifier(name, piece);
        }

        private void appendArguments(String piece) {
            if (piece != null && !piece.isEmpty()) {
                arguments.append(piece);
            }
        }

        private static String mergeIdentifier(String current, String piece) {
            if (piece == null || piece.isEmpty()) {
                return current;
            }
            if (current.isEmpty()) {
                return piece;
            }
            if (current.equals(piece) || current.startsWith(piece)) {
                return current;
            }
            if (piece.startsWith(current)) {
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

    /** 兼容端点把推理放在 reasoning_content 或 reasoning 上，不进正文。 */
    private static String reasoningText(JsonNode delta) {
        if (delta == null) {
            return "";
        }
        String direct = ModelHttp.text(delta.get("reasoning_content"));
        if (!direct.isEmpty()) {
            return direct;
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
        /** 只回传当前轮的思考，历史轮次剥掉（默认）。 */
        NONE,
        /** 回放历史里已保存的思考。 */
        STORED,
        /** 回放已保存的思考，并给没保存过的历史 assistant 消息补占位说明。 */
        PATCHED;

        boolean replaysHistory() {
            return this != NONE;
        }

        boolean patchesMissingReasoning() {
            return this == PATCHED;
        }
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
