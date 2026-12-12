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
import java.util.function.UnaryOperator;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** OpenAI Responses API 适配器：支持 SSE 流式输出、加密推理项回放、拒答解析与原生网页搜索。 */
public final class OpenAiResponsesModelClient implements ModelClient {
    private static final Set<String> VALID_EFFORTS = Set.of("minimal", "low", "medium", "high", "xhigh");

    private final HttpClient httpClient;
    private final ObjectMapper mapper;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final Duration timeout;
    private Duration idleTimeout;
    private final ModelProfile profile;
    private final Set<NativeCapability> capabilities;
    private volatile ModelCapacity capacityOverride;
    private volatile boolean cacheParametersDisabled;
    private volatile boolean reasoningParametersDisabled;
    private volatile String reasoningEffort = "";

    public OpenAiResponsesModelClient(HttpClient httpClient, ObjectMapper mapper, URI endpoint, String apiKey,
        String model, Duration timeout, ModelProfile profile) {
        this(httpClient, mapper, endpoint, apiKey, model, timeout, profile, Set.of(NativeCapability.WEB_SEARCH));
    }

    public OpenAiResponsesModelClient(HttpClient httpClient, ObjectMapper mapper, URI endpoint, String apiKey,
        String model, Duration timeout, ModelProfile profile, Set<NativeCapability> capabilities) {
        this.capabilities = Set.copyOf(capabilities);
        this.httpClient = httpClient;
        this.mapper = mapper;
        this.endpoint = resolveEndpoint(endpoint);
        this.apiKey = apiKey;
        this.model = model;
        this.timeout = timeout;
        this.idleTimeout = timeout;
        this.profile = profile == null ? ModelProfile.generic() : profile;
    }

    static URI resolveEndpoint(URI endpoint) {
        return ModelHttp.nativeEndpoint(endpoint, "/responses", false);
    }

    public OpenAiResponsesModelClient withIdleTimeout(Duration value) {
        this.idleTimeout = java.util.Objects.requireNonNull(value);
        return this;
    }

    public OpenAiResponsesModelClient withCapacity(ModelCapacity value) {
        this.capacityOverride = value;
        return this;
    }

    /** 可选推理强度（minimal/low/medium/high/xhigh）；留空则按模型默认，仅附带 encrypted_content 保留思维链。 */
    public OpenAiResponsesModelClient withReasoningEffort(String effort) {
        String normalized = effort == null ? "" : effort.strip().toLowerCase(Locale.ROOT);
        this.reasoningEffort = VALID_EFFORTS.contains(normalized) ? normalized : "";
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
        return p.withCacheMode(ModelProfile.CACHE_NONE).withCacheKey(false);
    }

    @Override
    public synchronized boolean disableRejectedCache(Throwable failure) {
        if (!ModelHttp.isRejectedCache400(failure)) {
            return false;
        }
        String message = failure.getMessage().toLowerCase(Locale.ROOT);
        if (!cacheParametersDisabled && message.contains("prompt_cache_key")) {
            cacheParametersDisabled = true;
            return true;
        }
        if (!reasoningParametersDisabled && (message.contains("reasoning") || message.contains("include")
            || message.contains("encrypted_content"))) {
            reasoningParametersDisabled = true;
            return true;
        }
        return false;
    }

    @Override
    public Set<NativeCapability> nativeCapabilities() {
        return capabilities;
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
        var request = responsesRequest(messages, tools, false).build();
        var response = ModelHttp.sendNative(httpClient, request, idleTimeout);
        return parseJsonResponse(ModelHttp.parseJson(mapper, response.body()), response.body());
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
        Consumer<String> reasoningDelta) {
        HttpRequest request = responsesRequest(messages, tools, true).header("Accept", "text/event-stream").build();
        StreamAccumulator accumulator = new StreamAccumulator(textDelta, reasoningDelta);
        return ProviderStreamSupport.streamEventSse(httpClient, request, idleTimeout,
            frame -> accumulator.dispatch(frame.event(), frame.data()),
            raw -> emitBufferedJson(raw, textDelta, reasoningDelta), accumulator::finish);
    }

    private HttpRequest.Builder responsesRequest(List<Message> messages, List<ToolDefinition> tools, boolean stream) {
        return ModelHttp.withBearerAuth(
            ModelHttp.jsonPost(endpoint, timeout, mapper, requestBody(messages, tools, stream)), apiKey);
    }

    private ModelResponse emitBufferedJson(String raw, Consumer<String> textDelta, Consumer<String> reasoningDelta) {
        ModelResponse parsed = parseJsonResponse(ModelHttp.parseJson(mapper, raw), raw);
        String displayReasoning = ReasoningEnvelope.displayText(parsed.reasoningContent());
        ModelHttp.emit(reasoningDelta, displayReasoning);
        ModelHttp.emit(textDelta, parsed.content());
        return parsed;
    }

    private ModelResponse parseJsonResponse(JsonNode root, String rawBody) {
        Checks.isTrue(root.path("output").isArray() || !root.path("choices").isArray(),
            () -> new NativeToolRejectedException("端点忽略了 Responses 协议，已返回聊天协议响应", true));
        Checks.isTrue(!"failed".equals(root.path("status").asString()) && !root.hasNonNull("error"),
            () -> classifyResponsesFailure(root.get("error"), rawBody));
        Checks.isTrue(root.path("output").isArray(),
            () -> new ModelClientException(ModelFailureKind.PERMANENT, "模型响应缺少 output：" + ModelHttp.snippet(rawBody)));
        ModelResponse.FinishReason reason = finishReasonOf(root);
        StringBuilder text = new StringBuilder();
        StringBuilder refusal = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        LinkedHashMap<String, String> citations = new LinkedHashMap<>();
        List<Map<String, Object>> reasoningItems = new ArrayList<>();
        for (JsonNode item : root.path("output")) {
            String type = ModelHttp.text(item.get("type"));
            if ("message".equals(type)) {
                for (JsonNode part : item.path("content")) {
                    String partType = ModelHttp.text(part.get("type"));
                    if ("output_text".equals(partType)) {
                        text.append(ModelHttp.text(part.get("text")));
                        collectCitations(part.path("annotations"), citations);
                    } else if ("refusal".equals(partType)) {
                        refusal.append(ModelHttp.text(part.get("refusal")));
                    }
                }
            } else if ("reasoning".equals(type)) {
                Map<String, Object> preserved = extractReasoningItem(item);
                if (preserved != null) {
                    reasoningItems.add(preserved);
                }
            } else if ("function_call".equals(type) && reason == ModelResponse.FinishReason.STOP) {
                String id = ModelHttp.text(item.get("call_id"));
                String name = ModelHttp.text(item.get("name"));
                Checks.isTrue(!id.isBlank() && !name.isBlank(),
                    () -> new ModelClientException(ModelFailureKind.PERMANENT,
                        "模型返回的 function_call 缺少 call_id 或 name"));
                requireCompletedCall(item);
                ModelHttp.addNativeToolCall(calls,
                    new ToolCall(id, name, ModelHttp.parseToolArgs(mapper, item.get("arguments"))));
            }
        }
        if (text.isEmpty() && !refusal.isEmpty()) {
            text.append(refusal);
            if (calls.isEmpty() && reason == ModelResponse.FinishReason.STOP) {
                reason = ModelResponse.FinishReason.CONTENT_FILTER;
            }
        }
        NativeModelCitations.append(text, citations, UnaryOperator.identity());
        ModelUsage usage = ModelUsageParser.parse(root.get("usage"));
        String encodedReasoning = ReasoningEnvelope.encodeOpenAiReasoningItems(mapper, reasoningItems);
        ModelResponse.FinishReason finalReason = reason == ModelResponse.FinishReason.STOP && !calls.isEmpty()
            ? ModelResponse.FinishReason.TOOL_CALLS : reason;
        return new ModelResponse(text.toString(), calls, usage, finalReason, encodedReasoning);
    }

    private static ModelResponse.FinishReason finishReasonOf(JsonNode root) {
        return switch (ModelHttp.text(root.get("status"))) {
            case "completed" -> ModelResponse.FinishReason.STOP;
            case "incomplete" -> switch (ModelHttp.text(root.path("incomplete_details").get("reason"))) {
                case "max_output_tokens" -> ModelResponse.FinishReason.LENGTH;
                case "content_filter" -> ModelResponse.FinishReason.CONTENT_FILTER;
                default -> ModelResponse.FinishReason.ERROR;
            };
            case "failed", "cancelled" -> ModelResponse.FinishReason.ERROR;
            default -> throw new ModelClientException(ModelFailureKind.INCOMPLETE, "模型响应尚未完成或缺少有效 status，未提交本次输出或执行工具");
        };
    }

    private ModelClientException classifyResponsesFailure(JsonNode errorNode, String fallbackRaw) {
        String code = errorNode == null ? "" : ModelHttp.text(errorNode.get("code"));
        String type = errorNode == null ? "" : ModelHttp.text(errorNode.get("type"));
        String message = errorNode == null ? "" : ModelHttp.text(errorNode.get("message"));
        String rawDetail = (code + " " + type + " " + message).strip();
        if (rawDetail.isBlank()) {
            rawDetail = fallbackRaw == null ? "" : fallbackRaw;
        }
        Checks.isTrue(!NativeToolRejectedException.rejected(400, rawDetail),
            () -> new NativeToolRejectedException("服务端执行时拒绝原生工具"));
        String lower = rawDetail.toLowerCase(Locale.ROOT);
        if (ModelFailureSignals.billingOrQuota(rawDetail)) {
            return new ModelClientException(ModelFailureKind.PERMANENT,
                "服务端未完成模型请求（" + ModelHttp.snippet(rawDetail) + "）");
        }
        if ("context_length_exceeded".equals(code) || ModelFailureSignals.contextOverflow(400, rawDetail)) {
            return new ModelClientException(ModelFailureKind.CONTEXT_OVERFLOW,
                "模型上下文超限：" + ModelHttp.snippet(rawDetail));
        }
        if (ModelFailureSignals.invalidImage(400, rawDetail)) {
            return new ModelClientException(ModelFailureKind.INVALID_IMAGE,
                "模型请求包含损坏或无法解码的图片：" + ModelHttp.snippet(rawDetail));
        }
        if ("rate_limit_exceeded".equals(code) || "server_error".equals(code) || "internal_error".equals(code)
            || "overloaded".equals(code) || "timeout".equals(code) || lower.contains("rate_limit")
            || lower.contains("overloaded") || lower.contains("temporarily unavailable")
            || lower.contains("server_error")) {
            int status = "rate_limit_exceeded".equals(code) || lower.contains("rate_limit") ? 429 : 503;
            return ModelClientException.httpError(ModelFailureKind.TRANSIENT, status, -1L,
                "服务端暂时无法完成模型请求（" + ModelHttp.snippet(rawDetail) + "）");
        }
        return new ModelClientException(ModelFailureKind.PERMANENT, "服务端未完成模型请求：" + ModelHttp.snippet(rawDetail));
    }

    private Map<String, Object> extractReasoningItem(JsonNode item) {
        if (item == null || !item.isObject()) {
            return null;
        }
        String encrypted = ModelHttp.text(item.get("encrypted_content"));
        JsonNode summary = item.get("summary");
        boolean hasSummary = summary != null && summary.isArray() && !summary.isEmpty();
        if (encrypted.isBlank() && !hasSummary) {
            return null;
        }
        Map<String, Object> preserved = new LinkedHashMap<>();
        preserved.put("type", "reasoning");
        String id = ModelHttp.text(item.get("id"));
        if (!id.isBlank()) {
            preserved.put("id", id);
        }
        if (hasSummary) {
            List<Map<String, Object>> parts = new ArrayList<>();
            for (JsonNode part : summary) {
                if (part.isObject()) {
                    parts.add(ModelHttp.toObjectMap(mapper, part));
                }
            }
            preserved.put("summary", parts);
        } else {
            preserved.put("summary", List.of());
        }
        if (!encrypted.isBlank()) {
            preserved.put("encrypted_content", encrypted);
        }
        return preserved;
    }

    Map<String, Object> requestBody(List<Message> messages, List<ToolDefinition> definitions) {
        return requestBody(messages, definitions, false);
    }

    Map<String, Object> requestBody(List<Message> messages, List<ToolDefinition> definitions, boolean stream) {
        ModelCapacity capacity = capacity();
        messages = RequestBudget.enforce(messages, definitions, capacity);
        messages = ConversationProtocolSanitizer.sanitize(messages,
            ConversationProtocolSanitizer.ProviderKind.OPENAI_RESPONSES);
        int lastUser = Message.lastRealUserTurnIndex(messages);
        List<Map<String, Object>> input = new ArrayList<>();
        for (int index = 0; index < messages.size(); index++) {
            Message message = messages.get(index);
            if ("tool".equals(message.role())) {
                input.add(Map.of("type", "function_call_output", "call_id", message.toolCallId(), "output",
                    message.content()));
            } else if ("assistant".equals(message.role())) {
                if (!reasoningParametersDisabled && index > lastUser) {
                    input.addAll(ReasoningEnvelope.decodeOpenAiReasoningItems(mapper, message.reasoningContent()));
                }
                if (message.hasToolCalls()) {
                    if (!message.content().isBlank()) {
                        input.add(Map.of("role", "assistant", "content", message.content()));
                    }
                    for (ToolCall call : message.toolCalls()) {
                        input.add(Map.of("type", "function_call", "call_id", call.callId(), "name", call.name(),
                            "arguments", mapper.writeValueAsString(
                                CanonicalJson.ordered(call.args() == null ? Map.of() : call.args()))));
                    }
                } else {
                    input.add(Map.of("role", "assistant", "content", content(message)));
                }
            } else {
                input.add(Map.of("role", message.role(), "content", content(message)));
            }
        }
        ModelRequestScope.State scope = ModelRequestScope.current();
        boolean toolsDisabled = scope.toolsDisabled();
        boolean hasDefinitions = definitions != null && !definitions.isEmpty();
        List<Map<String, Object>> requestTools = new ArrayList<>();
        if (hasDefinitions) {
            definitions.stream()
                .filter(definition -> !NativeToolNames.isHidden(definition.name(), nativeCapabilities()))
                .forEach(definition -> requestTools.add(Map.of("type", "function", "name", definition.name(),
                    "description", definition.description(), "parameters", definition.parameters())));
        }
        if ((!toolsDisabled || hasDefinitions) && capabilities.contains(NativeCapability.WEB_SEARCH)) {
            requestTools.add(Map.of("type", "web_search"));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("max_output_tokens", capacity.outputTokens());
        body.put("store", false);
        body.put("input", input);
        String effectiveEffort =
            ModelRequestScope.resolveOpenAiEffort(scope.reasoningEffort(), reasoningEffort, VALID_EFFORTS);
        if (!reasoningParametersDisabled && (isReasoningModel(model) || !effectiveEffort.isEmpty())) {
            body.put("include", List.of("reasoning.encrypted_content"));
            if (!effectiveEffort.isEmpty()) {
                Map<String, Object> reasoning = new LinkedHashMap<>();
                reasoning.put("effort", effectiveEffort);
                reasoning.put("summary", "auto");
                body.put("reasoning", reasoning);
            }
        }
        if (!cacheParametersDisabled && profile.cacheKey() && !scope.cacheGroup().isBlank()) {
            body.put("prompt_cache_key", ModelHttp.promptCacheKey(scope.cacheGroup()));
        }
        if (!toolsDisabled) {
            body.put("tools", requestTools);
        } else if (hasDefinitions) {
            // 带历史工具调用的压缩/收尾保留 tools 维持缓存前缀，仅用 tool_choice="none" 禁调工具。
            body.put("tools", requestTools);
            body.put("tool_choice", "none");
        } else {
            body.put("tool_choice", "none");
        }
        if (stream) {
            body.put("stream", true);
        }
        return body;
    }

    static boolean isReasoningModel(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return false;
        }
        String lower = modelName.strip().toLowerCase(Locale.ROOT);
        int slash = lower.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < lower.length()) {
            lower = lower.substring(slash + 1);
        }
        return lower.matches("(?:gpt-5(?:[.-].*)?|o[134](?:[.-].*)?|codex-mini(?:[.-].*)?)");
    }

    private static Object content(Message message) {
        List<ModelHttp.ContentPart> parts = ModelHttp.contentParts(message);
        if (parts.isEmpty()) {
            return message.content();
        }
        return parts.stream().map(part -> switch (part) {
            case ModelHttp.TextPart text -> Map.<String, Object>of("type", "input_text", "text", text.text());
            case ModelHttp.ImagePart image ->
                Map.<String, Object>of("type", "input_image", "image_url", image.dataUrl());
        }).toList();
    }

    private static void collectCitations(JsonNode annotations, Map<String, String> citations) {
        if (annotations == null || !annotations.isArray()) {
            return;
        }
        for (JsonNode annotation : annotations) {
            if (!"url_citation".equals(ModelHttp.text(annotation.get("type")))) {
                continue;
            }
            NativeModelCitations.add(ModelHttp.text(annotation.get("url")), ModelHttp.text(annotation.get("title")),
                citations);
        }
    }

    private static void requireCompletedCall(JsonNode item) {
        String status = ModelHttp.text(item.get("status"));
        if (!status.isBlank() && !"completed".equals(status)) {
            throw new ModelClientException(ModelFailureKind.INCOMPLETE, "工具项尚未完成，未执行本次调用");
        }
    }

    private final class StreamCall {
        String itemId = "";
        int outputIndex = -1;
        String callId = "";
        String name = "";
        final StringBuilder arguments = new StringBuilder();
        String completeArguments = "";
        boolean completed;

        void acceptFinalArguments(String value) {
            completed = true;
            if (value.isBlank()) {
                return;
            }
            if (!completeArguments.isEmpty() && !completeArguments.equals(value)
                && !ModelHttp.parseToolArgs(mapper, completeArguments).equals(ModelHttp.parseToolArgs(mapper, value))) {
                throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "工具调用的多个完成事件参数不一致");
            }
            completeArguments = value;
        }

        ToolCall resolved() {
            if (callId.isBlank() || name.isBlank()) {
                throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL,
                    "流式 function_call 缺少 call_id 或 name");
            }
            String delta = arguments.toString();
            if (!completed && delta.isBlank()) {
                throw new ModelClientException(ModelFailureKind.INCOMPLETE, "仅收到工具调用起始事件，未收到参数或完成项");
            }
            if (completeArguments.isEmpty()) {
                return new ToolCall(callId, name, ModelHttp.parseToolArgs(mapper, delta));
            }
            Map<String, Object> result = ModelHttp.parseToolArgs(mapper, completeArguments);
            if (!completeArguments.startsWith(delta) && !result.equals(ModelHttp.parseToolArgs(mapper, delta))) {
                throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "工具调用分片与完成事件参数不一致");
            }
            return new ToolCall(callId, name, result);
        }
    }

    private final class StreamAccumulator {
        private final Consumer<String> textDelta;
        private final Consumer<String> reasoningDelta;
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder refusal = new StringBuilder();
        private final List<StreamCall> streamCalls = new ArrayList<>();
        private final LinkedHashMap<String, String> citations = new LinkedHashMap<>();
        private final List<Map<String, Object>> reasoningItems = new ArrayList<>();
        private JsonNode completedResponse;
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
                throw new ModelClientException(ModelFailureKind.NETWORK,
                    "流式 Responses 事件 JSON 损坏：" + ModelHttp.snippet(payload), e);
            }
            String type = ModelHttp.text(root.get("type"));
            if (type.isBlank()) {
                type = eventName == null ? "" : eventName;
            }
            switch (type) {
                case "response.output_text.delta" -> {
                    String piece = ModelHttp.text(root.get("delta"));
                    text.append(piece);
                    ModelHttp.emit(textDelta, piece);
                }
                case "response.output_text.annotation.added" -> {
                    JsonNode annotation = root.get("annotation");
                    if (annotation != null && "url_citation".equals(ModelHttp.text(annotation.get("type")))) {
                        NativeModelCitations.add(ModelHttp.text(annotation.get("url")),
                            ModelHttp.text(annotation.get("title")), citations);
                    }
                }
                case "response.refusal.delta" -> refusal.append(ModelHttp.text(root.get("delta")));
                case "response.reasoning_summary_text.delta", "response.reasoning_text.delta" ->
                    ModelHttp.emit(reasoningDelta, ModelHttp.text(root.get("delta")));
                case "response.output_item.added" -> {
                    JsonNode item = root.path("item");
                    if ("function_call".equals(ModelHttp.text(item.get("type")))) {
                        mergeCall(item, root.path("output_index").asInt(-1), false);
                    }
                }
                case "response.function_call_arguments.delta", "response.function_call_arguments.done" -> {
                    StreamCall call =
                        streamCall(ModelHttp.text(root.get("item_id")), root.path("output_index").asInt(-1));
                    if (type.endsWith(".done")) {
                        call.acceptFinalArguments(ModelHttp.text(root.get("arguments")));
                    } else {
                        ModelHttp.appendToolArguments(call.arguments, ModelHttp.text(root.get("delta")));
                    }
                }
                case "response.output_item.done" -> onItemDone(root);
                case "response.completed", "response.incomplete" -> completedResponse = root.path("response");
                case "response.failed" -> {
                    JsonNode resp = root.path("response");
                    throw classifyResponsesFailure(resp.get("error"), payload);
                }
                case "error" ->
                    throw classifyResponsesFailure(root.hasNonNull("error") ? root.get("error") : root, payload);
                default -> {
                    // response.created / in_progress / content_part.* 等控制事件无需正文累积
                }
            }
        }

        /** 一些网关只在首尾事件给出 item.id，中间分片只有 output_index。两种标识须落到同一调用。 */
        private StreamCall streamCall(String id, int index) {
            for (StreamCall call : streamCalls) {
                if (!id.isBlank() && id.equals(call.itemId)) {
                    return call;
                }
                if (index >= 0 && call.outputIndex == index && (id.isBlank() || call.itemId.isBlank())) {
                    if (!id.isBlank()) {
                        call.itemId = id;
                    }
                    return call;
                }
            }
            StreamCall call = new StreamCall();
            call.itemId = id;
            call.outputIndex = index;
            streamCalls.add(call);
            return call;
        }

        private void mergeCall(JsonNode item, int index, boolean done) {
            if (done) {
                requireCompletedCall(item);
            }
            StreamCall call = streamCall(ModelHttp.text(item.get("id")), index);
            String callId = ModelHttp.text(item.get("call_id"));
            String name = ModelHttp.text(item.get("name"));
            if ((!callId.isBlank() && !call.callId.isBlank() && !callId.equals(call.callId))
                || (!name.isBlank() && !call.name.isBlank() && !name.equals(call.name))) {
                throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "工具调用标识或名称与先前分片冲突");
            }
            if (!callId.isBlank()) {
                call.callId = callId;
            }
            if (!name.isBlank()) {
                call.name = name;
            }
            String value = ModelHttp.text(item.get("arguments"));
            if (done) {
                call.acceptFinalArguments(value);
            } else if (!value.isBlank()) {
                ModelHttp.appendToolArguments(call.arguments, value);
            }
        }

        private void onItemDone(JsonNode root) {
            JsonNode item = root.path("item");
            String itemType = ModelHttp.text(item.get("type"));
            if ("reasoning".equals(itemType)) {
                Map<String, Object> preserved = extractReasoningItem(item);
                if (preserved != null) {
                    reasoningItems.add(preserved);
                }
            } else if ("function_call".equals(itemType)) {
                mergeCall(item, root.path("output_index").asInt(-1), true);
            } else if ("message".equals(itemType)) {
                for (JsonNode part : item.path("content")) {
                    if ("output_text".equals(ModelHttp.text(part.get("type")))) {
                        collectCitations(part.path("annotations"), citations);
                    }
                }
            }
        }

        ModelResponse finish() {
            Checks.isTrue(
                completedResponse != null && !completedResponse.isMissingNode() && !completedResponse.isNull(),
                () -> new ModelClientException(ModelFailureKind.INCOMPLETE, "模型流提前结束且未收到完成事件，未提交本次输出或执行工具"));
            Checks.isTrue(
                !"failed".equals(completedResponse.path("status").asString()) && !completedResponse.hasNonNull("error"),
                () -> classifyResponsesFailure(completedResponse.get("error"), completedResponse.toString()));
            ModelResponse.FinishReason reason = finishReasonOf(completedResponse);
            // 若某些代理只在 response.completed.output 中返回完整项而漏发中间 item.done，这里补收
            if (completedResponse.path("output").isArray()) {
                int outputIndex = -1;
                boolean missingText = text.isEmpty();
                boolean missingReasoning = reasoningItems.isEmpty();
                boolean missingRefusal = refusal.isEmpty();
                for (JsonNode item : completedResponse.path("output")) {
                    outputIndex++;
                    String type = ModelHttp.text(item.get("type"));
                    if ("reasoning".equals(type) && missingReasoning) {
                        Map<String, Object> preserved = extractReasoningItem(item);
                        if (preserved != null) {
                            reasoningItems.add(preserved);
                        }
                    } else if ("function_call".equals(type) && reason == ModelResponse.FinishReason.STOP) {
                        mergeCall(item, outputIndex, true);
                    } else if ("message".equals(type)) {
                        for (JsonNode part : item.path("content")) {
                            String partType = ModelHttp.text(part.get("type"));
                            if ("output_text".equals(partType)) {
                                collectCitations(part.path("annotations"), citations);
                                if (missingText) {
                                    String fallbackText = ModelHttp.text(part.get("text"));
                                    text.append(fallbackText);
                                    ModelHttp.emit(textDelta, fallbackText);
                                }
                            } else if ("refusal".equals(partType) && missingRefusal) {
                                refusal.append(ModelHttp.text(part.get("refusal")));
                            }
                        }
                    }
                }
            }
            List<ToolCall> calls = new ArrayList<>();
            if (reason == ModelResponse.FinishReason.STOP) {
                for (StreamCall call : streamCalls) {
                    ModelHttp.addNativeToolCall(calls, call.resolved());
                }
            }
            if (text.isEmpty() && !refusal.isEmpty()) {
                String refusalText = refusal.toString();
                text.append(refusalText);
                ModelHttp.emit(textDelta, refusalText);
                if (calls.isEmpty() && reason == ModelResponse.FinishReason.STOP) {
                    reason = ModelResponse.FinishReason.CONTENT_FILTER;
                }
            }
            int beforeCitations = text.length();
            NativeModelCitations.append(text, citations, UnaryOperator.identity());
            if (text.length() > beforeCitations) {
                ModelHttp.emit(textDelta, text.substring(beforeCitations));
            }
            ModelUsage usage = ModelUsageParser.parse(completedResponse.get("usage"));
            String encodedReasoning = ReasoningEnvelope.encodeOpenAiReasoningItems(mapper, reasoningItems);
            ModelResponse.FinishReason finalReason = reason == ModelResponse.FinishReason.STOP && !calls.isEmpty()
                ? ModelResponse.FinishReason.TOOL_CALLS : reason;
            return new ModelResponse(text.toString(), calls, usage, finalReason, encodedReasoning);
        }
    }
}
