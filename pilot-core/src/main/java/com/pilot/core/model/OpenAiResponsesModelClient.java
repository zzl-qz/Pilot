package com.pilot.core.model;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** OpenAI Responses API 适配器：支持 SSE 流式输出、加密推理项回放、拒答解析与原生网页搜索。 */
public final class OpenAiResponsesModelClient implements ModelClient {
    private static final Pattern ENCRYPTED_INDEX = Pattern.compile("input(?:\\[|\\.)(\\d+)\\]?\\.encrypted_content");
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
    private final String source;
    private final boolean deepSeek;
    private final Map<Throwable, String> rejectedFields = Collections.synchronizedMap(new WeakHashMap<>());
    private final Set<String> rejectedCiphertexts = Collections.synchronizedSet(new LinkedHashSet<>());
    private volatile ModelParameterState parameters = new ModelParameterState();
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
        this.source = ReasoningEnvelope.source(this.endpoint, "responses", this.profile.provider(), model, apiKey);
        this.deepSeek = ModelProfile.PROVIDER_DEEPSEEK.equals(this.profile.provider());
    }

    public OpenAiResponsesModelClient withParameterState(ModelParameterState state) {
        this.parameters = Objects.requireNonNull(state);
        return this;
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

    /** 保留用户原始选择，发请求时按已确定的供应商和型号转换档位。 */
    public OpenAiResponsesModelClient withReasoningEffort(String effort) {
        this.reasoningEffort = effort == null ? "" : effort.strip().toLowerCase(Locale.ROOT);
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
        if (!parameters.disabled("prompt_cache_key")) {
            return p;
        }
        return p.withCacheKey(false);
    }

    @Override
    public synchronized boolean disableRejectedCache(Throwable failure) {
        String cipher = rejectedFields.remove(failure);
        if (cipher == null) {
            return false;
        }
        if (cipher.isEmpty()) {
            return parameters.rejectSent(failure);
        }
        if (rejectedCiphertexts.size() >= 64) {
            rejectedCiphertexts.remove(rejectedCiphertexts.iterator().next());
        }
        return rejectedCiphertexts.add(cipher);
    }

    /** 只接受流输出前明确拒绝的 HTTP 请求。弱键仅将异常关联到被拒密文的摘要，不持有请求内容。 */
    private void recordRejection(ModelClientException failure, Map<String, Object> body) {
        if (failure.statusCode() != 400 && failure.statusCode() != 422) {
            return;
        }
        String detail = Objects.toString(failure.getMessage(), "").toLowerCase(Locale.ROOT);
        var index = ENCRYPTED_INDEX.matcher(detail);
        if (detail.contains("invalid_encrypted_content")
            || (index.find() && ModelHttp.rejectsParameter(failure, index.group()))) {
            String rejected = rejectedCiphertext(detail, (List<?>)body.get("input"));
            if (rejected != null) {
                rejectedFields.put(failure, rejected);
            }
            return;
        }
        rejectedFields.put(failure, "");
    }

    private static String rejectedCiphertext(String detail, List<?> input) {
        var index = ENCRYPTED_INDEX.matcher(detail);
        String target = index.find() ? index.group(1) : "";
        String selected = null;
        for (int i = 0; i < input.size(); i++) {
            if ((!target.isEmpty() && !Integer.toString(i).equals(target)) || !(input.get(i) instanceof Map<?, ?> item)
                || !(item.get("encrypted_content") instanceof String cipher)) {
                continue;
            }
            if (selected != null) {
                return null;
            }
            selected = "cipher:" + Sha256.hex(cipher);
        }
        return selected;
    }

    @Override
    public Set<NativeCapability> nativeCapabilities() {
        return capabilities;
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
        return send(messages, tools, false, null, null);
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
        Consumer<String> reasoningDelta) {
        return send(messages, tools, true, textDelta, reasoningDelta);
    }

    private ModelResponse send(List<Message> messages, List<ToolDefinition> tools, boolean stream,
        Consumer<String> textDelta, Consumer<String> reasoningDelta) {
        Map<String, Object> body = requestBody(messages, tools, stream);
        HttpRequest.Builder request =
            ModelHttp.withBearerAuth(ModelHttp.jsonPost(endpoint, timeout, mapper, body), apiKey);
        StreamAccumulator accumulator = stream ? new StreamAccumulator(textDelta, reasoningDelta) : null;
        try {
            if (!stream) {
                var response = ModelHttp.sendNative(httpClient, request.build(), idleTimeout);
                return parseJsonResponse(ModelHttp.parseJson(mapper, response.body()), response.body());
            }
            return ProviderStreamSupport.streamEventSse(httpClient,
                request.header("Accept", "text/event-stream").build(), idleTimeout,
                frame -> accumulator.dispatch(frame.event(), frame.data()),
                raw -> emitBufferedJson(raw, textDelta, reasoningDelta), accumulator::finish);
        } catch (ModelClientException failure) {
            if (!stream || !accumulator.started()) {
                recordRejection(failure, body);
            }
            throw failure;
        }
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
        ResponseOutput output = new ResponseOutput(finishReasonOf(root));
        for (JsonNode item : distinctOutput(root.path("output"))) {
            output.accept(item);
        }
        return output.result(root);
    }

    private static List<JsonNode> distinctOutput(JsonNode output) {
        List<JsonNode> items = new ArrayList<>();
        Map<String, JsonNode> ids = new HashMap<>();
        for (JsonNode item : output) {
            String id = ModelHttp.text(item.get("id"));
            JsonNode previous = id.isBlank() ? null : ids.putIfAbsent(id, item);
            if (previous == null) {
                items.add(item);
            } else if (!previous.equals(item)) {
                throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "同一输出项标识的内容冲突，未执行工具");
            }
        }
        return items;
    }

    /** 整包、伪流及 SSE 都走同一条输出装配路径，顺序取自 output 数组而非事件到达时间。 */
    private final class ResponseOutput {
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder inlineReasoning = new StringBuilder();
        private final StringBuilder refusal = new StringBuilder();
        private final List<ToolCall> calls = new ArrayList<>();
        private final LinkedHashMap<String, String> citations = new LinkedHashMap<>();
        private final List<Map<String, Object>> items = new ArrayList<>();
        private final ModelResponse.FinishReason reason;
        private boolean preserve;

        ResponseOutput(ModelResponse.FinishReason reason) {
            this.reason = reason;
        }

        void accept(JsonNode item) {
            switch (ModelHttp.text(item.get("type"))) {
                case "message" -> message(item);
                case "reasoning" -> {
                    var reasoning = deepSeek ? deepSeekReasoning(item) : extractReasoningItem(item);
                    if (reasoning != null) {
                        items.add(reasoning);
                        preserve = true;
                    }
                }
                case "function_call" -> {
                    if (reason == ModelResponse.FinishReason.STOP) {
                        requireCompletedCall(item);
                        String id = ModelHttp.text(item.get("call_id"));
                        String name = ModelHttp.text(item.get("name"));
                        Checks.isTrue(!id.isBlank() && !name.isBlank(),
                            () -> new ModelClientException(ModelFailureKind.PERMANENT,
                                "模型返回的 function_call 缺少 call_id 或 name"));
                        call(new ToolCall(id, name, ModelHttp.parseToolArgs(mapper, item.get("arguments"))),
                            ModelHttp.text(item.get("id")));
                    }
                }
                case "web_search_call" -> {
                    if (item.path("id").isString() && item.path("action").isObject()
                        && "completed".equals(ModelHttp.text(item.get("status")))) {
                        items.add(Map.of("type", "web_search_call", "id", item.path("id").asString(), "action",
                            ModelHttp.toObjectMap(mapper, item.path("action")), "status", "completed"));
                        preserve = true;
                    }
                }
                default -> {
                    // 未声明的输出类型不能作为下一轮输入透传。
                }
            }
        }

        void call(ToolCall call, String itemId) {
            int count = calls.size();
            ModelHttp.addNativeToolCall(calls, call);
            if (calls.size() != count) {
                items.add(Map.of("type", "function_call", "call_id", call.callId(), "id", itemId));
                preserve |= !itemId.isBlank();
            }
        }

        private void message(JsonNode item) {
            int start = text.length();
            for (JsonNode part : item.path("content")) {
                String partType = ModelHttp.text(part.get("type"));
                if ("output_text".equals(partType)) {
                    String raw = ModelHttp.text(part.get("text"));
                    if (InlineThoughtSplitter.containsOpeningTag(raw)) {
                        InlineThoughtSplitter split = new InlineThoughtSplitter();
                        split.accept(raw, text::append, inlineReasoning::append);
                        split.finish(text::append, inlineReasoning::append);
                    } else {
                        text.append(raw);
                    }
                    collectCitations(part.path("annotations"), citations);
                } else if ("refusal".equals(partType)) {
                    refusal.append(ModelHttp.text(part.get("refusal")));
                }
            }
            if (text.length() > start) {
                String phase = ModelHttp.text(item.get("phase"));
                boolean known = "commentary".equals(phase) || "final_answer".equals(phase);
                preserve |= known || !items.isEmpty();
                items.add(Map.of("type", "message", "size", text.length() - start, "phase", known ? phase : ""));
            }
        }

        ModelResponse result(JsonNode root) {
            if (!inlineReasoning.isEmpty()
                && items.stream().noneMatch(item -> "deepseek_reasoning".equals(item.get("type"))
                    || (item.get("summary") instanceof List<?> parts && !parts.isEmpty()))) {
                String normalized = InlineThoughtSplitter.normalizeReasoningMarkdown(inlineReasoning.toString());
                items.addFirst(deepSeek
                    ? Map.of("type", "deepseek_reasoning", "content",
                        List.of(Map.of("type", "reasoning_text", "text", normalized)))
                    : Map.of("type", "reasoning", "summary",
                        List.of(Map.of("type", "summary_text", "text", normalized))));
                preserve = true;
            }
            ModelResponse.FinishReason finish = reason;
            if (text.isEmpty() && !refusal.isEmpty()) {
                text.append(refusal);
                if (calls.isEmpty() && reason == ModelResponse.FinishReason.STOP) {
                    finish = ModelResponse.FinishReason.CONTENT_FILTER;
                }
            }
            if (finish == ModelResponse.FinishReason.STOP && calls.isEmpty() && text.toString().isBlank()) {
                throw new ModelClientException(ModelFailureKind.INCOMPLETE, "完成响应缺少有效正文或工具调用，未提交本次输出");
            }
            NativeModelCitations.append(text, citations, UnaryOperator.identity());
            String content = text.toString();
            String envelope = preserve && reason == ModelResponse.FinishReason.STOP
                ? ReasoningEnvelope.encodeOpenAiOutput(mapper, items, content, calls, source) : "";
            if (reason == ModelResponse.FinishReason.STOP && !calls.isEmpty()) {
                finish = ModelResponse.FinishReason.TOOL_CALLS;
            }
            return new ModelResponse(content, calls, ModelUsageParser.parse(root.get("usage")), finish, envelope);
        }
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
        boolean explicitRetryable =
            errorNode != null && errorNode.isObject() && errorNode.path("retryable").asBoolean(false);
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
        if (ModelFailureSignals.transientStreamError(code, type, rawDetail, explicitRetryable)) {
            int status = "rate_limit_exceeded".equals(code) || lower.contains("rate_limit") ? 429 : 503;
            return ModelClientException.httpError(ModelFailureKind.TRANSIENT, status, -1L,
                "服务端暂时无法完成模型请求（" + ModelHttp.snippet(rawDetail) + "）");
        }
        return new ModelClientException(ModelFailureKind.PERMANENT, "服务端未完成模型请求：" + ModelHttp.snippet(rawDetail));
    }

    private static Map<String, Object> deepSeekReasoning(JsonNode item) {
        List<Map<String, Object>> parts = new ArrayList<>();
        JsonNode content = item.path("content");
        if (content.isString() && !content.asString().isBlank()) {
            parts.add(Map.of("type", "reasoning_text", "text", content.asString()));
        }
        for (JsonNode part : content) {
            if (part.path("text").isString() && "reasoning_text".equals(ModelHttp.text(part.get("type")))) {
                parts.add(Map.of("type", "reasoning_text", "text", part.path("text").asString()));
            }
        }
        return parts.isEmpty() ? null : Map.of("type", "deepseek_reasoning", "content", parts);
    }

    private static Map<String, Object> extractReasoningItem(JsonNode item) {
        String encrypted = item.path("encrypted_content").isString() ? item.path("encrypted_content").asString() : "";
        List<Map<String, Object>> parts = new ArrayList<>();
        for (JsonNode part : item.path("summary")) {
            if (part.path("text").isString()
                && (!part.has("type") || "summary_text".equals(ModelHttp.text(part.get("type"))))) {
                parts.add(Map.of("type", "summary_text", "text", part.path("text").asString()));
            }
        }
        if (encrypted.isBlank() && parts.isEmpty()) {
            return null;
        }
        Map<String, Object> preserved = new LinkedHashMap<>();
        preserved.put("type", "reasoning");
        if (item.path("id").isString() && !item.path("id").asString().isBlank()) {
            preserved.put("id", item.path("id").asString());
        }
        preserved.put("summary", parts);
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
        messages = RequestBudget.enforce(messages, definitions, capacity, source);
        messages = ConversationProtocolSanitizer.sanitize(messages,
            ConversationProtocolSanitizer.ProviderKind.OPENAI_RESPONSES);
        List<Map<String, Object>> input = new ArrayList<>();
        for (Message message : messages) {
            if ("tool".equals(message.role())) {
                input.add(Map.of("type", "function_call_output", "call_id", message.toolCallId(), "output",
                    message.content()));
            } else if ("assistant".equals(message.role())) {
                appendAssistant(input, message);
            } else {
                input.add(Map.of("role", message.role(), "content", content(message)));
            }
        }
        ModelRequestScope.State scope = ModelRequestScope.current();
        boolean toolsDisabled = scope.toolsDisabled();
        Set<NativeCapability> activeNative = NativeCapability.permitted(capabilities);
        boolean hasDefinitions = definitions != null && !definitions.isEmpty();
        List<Map<String, Object>> requestTools = new ArrayList<>();
        if (hasDefinitions) {
            definitions.stream().filter(definition -> !NativeToolNames.isHidden(definition.name(), activeNative))
                .forEach(definition -> requestTools.add(Map.of("type", "function", "name", definition.name(),
                    "description", definition.description(), "parameters", definition.parameters())));
        }
        if ((!toolsDisabled || hasDefinitions) && activeNative.contains(NativeCapability.WEB_SEARCH)) {
            requestTools.add(Map.of("type", "web_search"));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("max_output_tokens", capacity.outputTokens());
        if (!deepSeek) {
            body.put("store", false);
        }
        body.put("input", input);
        addReasoningOptions(body, scope);
        ModelProfile activeProfile = profile();
        if (!deepSeek && !ModelProfile.CACHE_NONE.equals(activeProfile.cacheMode())
            && !parameters.disabled("prompt_cache_key") && !scope.cacheGroup().isBlank()
            && (activeProfile.cacheKey() || ModelProfile.supportsOpenAiCacheKey(model))) {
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
        parameters.project(body, toolsDisabled, false);
        return body;
    }

    private void addReasoningOptions(Map<String, Object> body, ModelRequestScope.State scope) {
        String selected = scope.reasoningEffort().isBlank() ? reasoningEffort : scope.reasoningEffort();
        if (deepSeek) {
            String effort = DeepSeekParameters.effectiveEffort(model, selected);
            if (!effort.isBlank()) {
                body.put("reasoning", Map.of("effort", "off".equals(effort) ? "none" : effort));
            }
            return;
        }
        boolean openAi = ModelProfile.PROVIDER_OPENAI.equals(profile.provider());
        if (!openAi && ("off".equalsIgnoreCase(selected) || "none".equalsIgnoreCase(selected))) {
            return;
        }
        String effort = openAi ? OpenAiParameters.effectiveEffort(model, selected)
            : ModelRequestScope.resolveOpenAiEffort(scope.reasoningEffort(), reasoningEffort, VALID_EFFORTS);
        if ("off".equals(effort)) {
            body.put("reasoning", Map.of("effort", "none"));
            return;
        }
        if ((openAi && isReasoningModel(model)) || !effort.isEmpty()) {
            body.put("include", List.of("reasoning.encrypted_content"));
        }
        if (!effort.isEmpty()) {
            body.put("reasoning", Map.of("effort", effort, "summary", "auto"));
        }
    }

    private void appendAssistant(List<Map<String, Object>> input, Message message) {
        JsonNode output = ReasoningEnvelope.decodeOpenAiOutput(mapper, message, source);
        if (output != null && replay(input, output, message)) {
            return;
        }
        if (!message.hasToolCalls() || !message.content().isBlank()) {
            input.add(Map.of("role", "assistant", "content", content(message)));
        }
        for (ToolCall call : message.toolCalls()) {
            input.add(functionCall(call, ""));
        }
    }

    /** 复用通过来源和消息摘要校验的输出顺序。正文和参数只从仍在历史中的消息读取。 */
    private boolean replay(List<Map<String, Object>> input, JsonNode items, Message message) {
        List<Map<String, Object>> restored = new ArrayList<>();
        int offset = 0;
        int nextCall = 0;
        for (JsonNode item : items) {
            switch (ModelHttp.text(item.get("type"))) {
                case "reasoning", "deepseek_reasoning" -> replayReasoning(restored, item);
                case "message" -> {
                    int size = item.path("size").asInt(-1);
                    if (size <= 0 || size > message.content().length() - offset) {
                        return false;
                    }
                    String text = message.content().substring(offset, offset + size);
                    String phase = ModelHttp.text(item.get("phase"));
                    restored.add(phase.isBlank() ? Map.of("role", "assistant", "content", text)
                        : Map.of("role", "assistant", "content", text, "phase", phase));
                    offset += size;
                }
                case "function_call" -> {
                    if (nextCall >= message.toolCalls().size()) {
                        return false;
                    }
                    ToolCall call = message.toolCalls().get(nextCall++);
                    if (!call.callId().equals(ModelHttp.text(item.get("call_id")))) {
                        return false;
                    }
                    restored.add(functionCall(call, ModelHttp.text(item.get("id"))));
                }
                case "web_search_call" -> restored.add(ModelHttp.toObjectMap(mapper, item));
                default -> {
                    return false;
                }
            }
        }
        if (nextCall == 0 && offset == 0) {
            input.addAll(restored);
            return false;
        }
        if (nextCall != message.toolCalls().size()) {
            return false;
        }
        if (offset < message.content().length()) {
            restored.add(Map.of("role", "assistant", "content", message.content().substring(offset)));
        }
        input.addAll(restored);
        return true;
    }

    private void replayReasoning(List<Map<String, Object>> restored, JsonNode item) {
        if (deepSeek) {
            if ("deepseek_reasoning".equals(ModelHttp.text(item.get("type")))) {
                restored.add(Map.of("type", "reasoning", "content", item.path("content")));
            }
            return;
        }
        Map<String, Object> reasoning = extractReasoningItem(item);
        if (reasoning != null && reasoning.get("encrypted_content") instanceof String cipher
            && !rejectedCiphertexts.contains("cipher:" + Sha256.hex(cipher))) {
            restored.add(reasoning);
        }
    }

    private Map<String, Object> functionCall(ToolCall call, String itemId) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "function_call");
        if (!itemId.isBlank()) {
            item.put("id", itemId);
        }
        item.put("call_id", call.callId());
        item.put("name", call.name());
        item.put("arguments",
            mapper.writeValueAsString(CanonicalJson.ordered(call.args() == null ? Map.of() : call.args())));
        return item;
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
        return lower.matches("(?:gpt-[56](?:[.-].*)?|o[134](?:[.-].*)?|codex-mini(?:[.-].*)?)");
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
        if (!item.hasNonNull("arguments")) {
            throw new ModelClientException(ModelFailureKind.INCOMPLETE, "工具项缺少参数，未执行本次调用");
        }
    }

    private final class StreamCall {
        String callId = "";
        String name = "";
        final StringBuilder arguments = new StringBuilder();
        String completeArguments = "";
        boolean completed;

        void acceptFinalArguments(JsonNode argumentsNode) {
            if (argumentsNode == null || argumentsNode.isNull()) {
                return;
            }
            String value = ModelHttp.text(argumentsNode);
            // 兼容旧中转明确返回的空白参数字符串，缺失字段则必须有实际的参数分片。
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
        private final StringBuilder summary = new StringBuilder();
        private final StringBuilder refusal = new StringBuilder();
        private final InlineThoughtSplitter thoughts = new InlineThoughtSplitter();
        private final List<StreamItem> items = new ArrayList<>();
        private final Map<Integer, StreamItem> byIndex = new HashMap<>();
        private final Map<String, StreamItem> byId = new HashMap<>();
        private final Map<Long, String> sequences = new HashMap<>();
        private final LinkedHashMap<String, String> citations = new LinkedHashMap<>();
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
                throw new ModelClientException(ModelFailureKind.NETWORK, "流式 Responses 事件 JSON 损坏");
            }
            String type = ModelHttp.text(root.get("type"));
            if (type.isBlank()) {
                type = eventName == null ? "" : eventName;
            }
            if ((type.isBlank() || "response".equals(type)) && root.path("output").isArray()) {
                // 部分中转只把完整响应包在单个 data 帧里。
                type = "response." + ModelHttp.text(root.get("status"));
                root = mapper.createObjectNode().set("response", root);
            }
            if (duplicate(root, type, payload)) {
                return;
            }
            if (completedResponse != null) {
                throw new ModelClientException(ModelFailureKind.INCOMPLETE, "完成事件后出现冲突的响应，未执行工具");
            }
            switch (type) {
                case "response.output_item.added", "response.output_item.done" ->
                    mergeItem(root.path("item"), root.path("output_index").asInt(-1), type.endsWith(".done"));
                case "response.function_call_arguments.delta", "response.function_call_arguments.done" -> {
                    StreamItem item = lookup(ModelHttp.text(root.get("item_id")), root.path("output_index").asInt(-1),
                        "function_call");
                    if (type.endsWith(".done")) {
                        item.call.acceptFinalArguments(root.get("arguments"));
                    } else {
                        ModelHttp.appendToolArguments(item.call.arguments, ModelHttp.text(root.get("delta")));
                    }
                }
                case "response.completed", "response.incomplete" -> terminal(type, root.path("response"));
                case "response.cancelled", "response.canceled" ->
                    throw new ModelClientException(ModelFailureKind.INTERRUPTED, "模型响应已取消，未执行工具");
                case "response.failed" -> throw classifyResponsesFailure(root.path("response").get("error"), "");
                case "error" -> throw classifyResponsesFailure(root.hasNonNull("error") ? root.get("error") : root, "");
                default -> acceptText(type, root);
            }
        }

        private boolean duplicate(JsonNode root, String type, String payload) {
            long sequence = root.path("sequence_number").asLong(-1);
            if (sequence >= 0) {
                String digest = Sha256.hex(type + "\n" + payload);
                String previous = sequences.putIfAbsent(sequence, digest);
                if (previous != null) {
                    if (!previous.equals(digest)) {
                        throw new ModelClientException(ModelFailureKind.INCOMPLETE, "同一序号收到多个不同的流式事件");
                    }
                    return true;
                }
            }
            return completedResponse != null
                && type.equals("response." + ModelHttp.text(completedResponse.get("status")))
                && completedResponse.equals(root.get("response"));
        }

        private void terminal(String type, JsonNode response) {
            if (response.hasNonNull("error") || "failed".equals(ModelHttp.text(response.get("status")))) {
                throw classifyResponsesFailure(response.get("error"), "");
            }
            if (!type.equals("response." + ModelHttp.text(response.get("status")))) {
                throw new ModelClientException(ModelFailureKind.INCOMPLETE, "响应终态与完成事件不一致，未执行工具");
            }
            completedResponse = response;
        }

        private void acceptText(String type, JsonNode root) {
            switch (type) {
                case "response.output_text.delta", "response.output_text.done" ->
                    textPart(root, type.endsWith(".delta"), false);
                case "response.reasoning_summary_text.delta", "response.reasoning_summary_text.done",
                    "response.reasoning_text.delta", "response.reasoning_text.done" -> {
                    if (deepSeek == type.startsWith("response.reasoning_text.")) {
                        textPart(root, type.endsWith(".delta"), true);
                    }
                }
                case "response.output_text.annotation.added" -> {
                    JsonNode annotation = root.path("annotation");
                    if ("url_citation".equals(ModelHttp.text(annotation.get("type")))) {
                        NativeModelCitations.add(ModelHttp.text(annotation.get("url")),
                            ModelHttp.text(annotation.get("title")), citations);
                    }
                }
                case "response.refusal.delta" -> refusal.append(ModelHttp.text(root.get("delta")));
                default -> {
                    // 控制事件无须累积。
                }
            }
        }

        /** done 是该段的完整快照，部分网关只发了前几个 delta，重复完成事件不能重复展示。 */
        private void textPart(JsonNode root, boolean delta, boolean reasoning) {
            String piece = ModelHttp.text(root.get(delta ? "delta" : "text"));
            if (piece.isEmpty()) {
                return;
            }
            StringBuilder visible = reasoning ? summary : text;
            StringBuilder part = visible;
            int index = root.path("output_index").asInt(-1);
            String id = ModelHttp.text(root.get("item_id"));
            if (index >= 0 || !id.isBlank()) {
                StreamItem item = lookup(id, index, reasoning ? "reasoning" : "message");
                int position = root.path(reasoning && !deepSeek ? "summary_index" : "content_index").asInt(0);
                part = item.parts.computeIfAbsent(position, ignored -> new StringBuilder());
            }
            if (!delta) {
                if (!piece.startsWith(part.toString())) {
                    throw new ModelClientException(ModelFailureKind.INCOMPLETE, "流式文本分片与完成事件不一致");
                }
                piece = piece.substring(part.length());
            }
            if (part != visible) {
                boolean separator = reasoning && !visible.isEmpty() && part.isEmpty();
                part.append(piece);
                if (separator) {
                    piece = "\n" + piece;
                }
            }
            if (reasoning) {
                String normalized = InlineThoughtSplitter.normalizeReasoningMarkdown(piece);
                summary.append(normalized);
                ModelHttp.emit(reasoningDelta, normalized);
                return;
            }
            thoughts.accept(piece, chunk -> {
                text.append(chunk);
                ModelHttp.emit(textDelta, chunk);
            }, chunk -> {
                summary.append(chunk);
                ModelHttp.emit(reasoningDelta, chunk);
            });
        }

        /** 中转可能只给 item_id 或只给 output_index。两者都存在时必须指向同一输出项。 */
        private StreamItem lookup(String id, int index, String type) {
            StreamItem item = byId.get(id);
            StreamItem indexed = byIndex.get(index);
            if (item == null) {
                item = indexed;
            }
            if (item == null) {
                item = new StreamItem(type);
                items.add(item);
            }
            if (!type.equals(item.type) || (indexed != null && indexed != item)
                || (index >= 0 && item.outputIndex >= 0 && index != item.outputIndex)
                || (!id.isBlank() && !item.itemId.isBlank() && !id.equals(item.itemId))) {
                throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "流式输出项的标识、位置或类型冲突");
            }
            if (index >= 0) {
                item.outputIndex = index;
                byIndex.put(index, item);
            }
            if (!id.isBlank()) {
                item.itemId = id;
                byId.put(id, item);
            }
            return item;
        }

        private StreamItem mergeItem(JsonNode item, int index, boolean done) {
            String type = ModelHttp.text(item.get("type"));
            String id = ModelHttp.text(item.get("id"));
            StreamItem current = lookup(id, index, type);
            if ("function_call".equals(type)) {
                current.mergeCall(item, done);
            } else if (done) {
                current.mergeOutput(item);
            } else if ("message".equals(type)) {
                current.phase = ModelHttp.text(item.get("phase"));
            }
            return current;
        }

        ModelResponse finish() {
            Checks.isTrue(completedResponse != null,
                () -> new ModelClientException(ModelFailureKind.INCOMPLETE, "模型流提前结束且未收到完成事件，未提交本次输出或执行工具"));
            ModelResponse.FinishReason reason = finishReasonOf(completedResponse);
            if (completedResponse.has("output")) {
                if (!completedResponse.path("output").isArray()) {
                    throw new ModelClientException(ModelFailureKind.INCOMPLETE, "完成响应的输出项列表无效，未执行工具");
                }
                int index = 0;
                for (JsonNode item : distinctOutput(completedResponse.path("output"))) {
                    mergeItem(item, index++, true).inSnapshot = true;
                }
            }
            thoughts.finish(chunk -> {
                text.append(chunk);
                ModelHttp.emit(textDelta, chunk);
            }, chunk -> {
                summary.append(chunk);
                ModelHttp.emit(reasoningDelta, chunk);
            });
            items.sort(Comparator.comparingInt(item -> item.outputIndex < 0 ? Integer.MAX_VALUE : item.outputIndex));
            ResponseOutput output = new ResponseOutput(reason);
            output.citations.putAll(citations);
            for (StreamItem item : items) {
                item.apply(output, completedResponse.has("output"));
            }
            if (!summary.isEmpty()
                && output.items.stream().noneMatch(item -> "deepseek_reasoning".equals(item.get("type"))
                    || (item.get("summary") instanceof List<?> parts && !parts.isEmpty()))) {
                // 没有位置标识的纯增量网关仅提供了一段可见推理，不能为它虚构密文。
                output.items.addFirst(deepSeek
                    ? Map.of("type", "deepseek_reasoning", "content",
                        List.of(Map.of("type", "reasoning_text", "text", summary.toString())))
                    : Map.of("type", "reasoning", "summary",
                        List.of(Map.of("type", "summary_text", "text", summary.toString()))));
                output.preserve = true;
            }
            if (output.text.isEmpty()) {
                output.text.append(text);
            }
            if (output.refusal.isEmpty()) {
                output.refusal.append(refusal);
            }
            ModelResponse response = output.result(completedResponse);
            if (response.content().startsWith(text.toString())) {
                ModelHttp.emit(textDelta, response.content().substring(text.length()));
            }
            String display = ReasoningEnvelope.displayText(response.reasoningContent());
            if (display.startsWith(summary.toString())) {
                ModelHttp.emit(reasoningDelta, display.substring(summary.length()));
            }
            return response;
        }
    }

    private final class StreamItem {
        private final String type;
        private final StreamCall call;
        private String itemId = "";
        private int outputIndex = -1;
        private String phase = "";
        private final Map<Integer, StringBuilder> parts = new TreeMap<>();
        private JsonNode completed;
        private boolean incompleteCall;
        private boolean inSnapshot;

        StreamItem(String type) {
            this.type = type;
            this.call = "function_call".equals(type) ? new StreamCall() : null;
        }

        void mergeCall(JsonNode item, boolean done) {
            if (done) {
                String status = ModelHttp.text(item.get("status"));
                incompleteCall |= !status.isBlank() && !"completed".equals(status);
            }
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
            if (done) {
                call.acceptFinalArguments(item.get("arguments"));
                return;
            }
            String value = ModelHttp.text(item.get("arguments"));
            if (!value.isBlank() && !value.contentEquals(call.arguments)) {
                ModelHttp.appendToolArguments(call.arguments, value);
            }
        }

        void mergeOutput(JsonNode item) {
            if ("reasoning".equals(type) && completed != null && item instanceof ObjectNode snapshot) {
                if (item.hasNonNull("encrypted_content") && completed.hasNonNull("encrypted_content")
                    && !item.get("encrypted_content").equals(completed.get("encrypted_content"))) {
                    throw new ModelClientException(ModelFailureKind.INCOMPLETE, "同一输出项的推理密文不一致");
                }
                ObjectNode merged = snapshot.deepCopy();
                for (String field : List.of("summary", "encrypted_content", "content")) {
                    if (completed.hasNonNull(field)
                        && (!item.hasNonNull(field) || (item.path(field).isArray() && item.path(field).isEmpty()))) {
                        merged.set(field, completed.get(field));
                    }
                }
                item = merged;
            }
            completed = item;
        }

        void apply(ResponseOutput output, boolean hasSnapshot) {
            if (call != null) {
                if (output.reason == ModelResponse.FinishReason.STOP) {
                    if (incompleteCall) {
                        throw new ModelClientException(ModelFailureKind.INCOMPLETE, "工具项尚未完成，未执行本次调用");
                    }
                    ToolCall resolved = call.resolved();
                    if (hasSnapshot && !inSnapshot) {
                        throw new ModelClientException(ModelFailureKind.INCOMPLETE, "工具调用未出现在完成响应中，未执行工具");
                    }
                    output.call(resolved, itemId);
                }
                return;
            }
            boolean reasoning = "reasoning".equals(type);
            String field = reasoning && !deepSeek ? "summary" : "content";
            if (!parts.isEmpty() && (completed == null || completed.path(field).isEmpty())) {
                ObjectNode item =
                    completed instanceof ObjectNode object ? object.deepCopy() : mapper.createObjectNode();
                item.put("type", type);
                if (!phase.isBlank()) {
                    item.put("phase", phase);
                }
                String partType = reasoning ? (deepSeek ? "reasoning_text" : "summary_text") : "output_text";
                item.set(field, mapper.valueToTree(
                    parts.values().stream().map(value -> Map.of("type", partType, "text", value.toString())).toList()));
                output.accept(item);
            } else if (completed != null) {
                output.accept(completed);
            }
        }
    }
}
