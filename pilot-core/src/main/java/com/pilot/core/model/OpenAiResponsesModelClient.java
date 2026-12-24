package com.pilot.core.model;

import com.pilot.core.message.Message;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * OpenAI Responses API 协议客户端：支持 SSE 流式输出、加密推理项回放、拒答解析与原生网页搜索
 */
public class OpenAiResponsesModelClient implements ModelClient {

    static final Set<String> VALID_EFFORTS = Set.of("minimal", "low", "medium", "high", "xhigh");
    private static final Pattern ENCRYPTED_INDEX = Pattern.compile("input(?:\\[|\\.)(\\d+)\\]?\\.encrypted_content");
    private static final int MAX_REJECTED_CIPHERTEXTS = 64; // 最多缓存的被拒推理密文摘要条数

    private final HttpClient httpClient; // HTTP 传输客户端
    private final ObjectMapper mapper; // JSON 编解码器
    private final URI endpoint; // 归一化后的 responses 端点
    private final String apiKey; // Bearer 鉴权密钥
    private final String model; // 目标模型名称
    private final Duration timeout; // 单次请求总超时
    private Duration idleTimeout; // 帧间空闲超时
    private Duration firstEventTimeout; // 首字等待超时
    private Duration heartbeatLimit; // 连续心跳上限
    private final ModelProfile profile; // 模型厂商画像
    private final Set<NativeCapability> capabilities; // 启用的原生能力集合
    private volatile ModelCapacity capacityOverride; // 显式覆盖的模型容量
    private final String source; // 推理信封来源标识
    private final boolean deepSeek; // 是否为 DeepSeek Responses 端点
    private final Map<Throwable, String> rejectedFields = Collections.synchronizedMap(new WeakHashMap<>());
    private final Set<String> rejectedCiphertexts = Collections.synchronizedSet(new LinkedHashSet<>());
    private volatile ModelParameterState parameters = new ModelParameterState(); // 动态被拒参数状态
    private volatile String reasoningEffort = ""; // 用户配置的推理力度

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

    // 同一个服务明确拒收过的参数，下次就不用再试了
    public OpenAiResponsesModelClient withParameterState(ModelParameterState state) {
        this.parameters = Checks.isNotNull(state, "state 不能为空");
        return this;
    }

    static URI resolveEndpoint(URI endpoint) {
        return ModelHttp.nativeEndpoint(endpoint, "/responses", false);
    }

    public OpenAiResponsesModelClient withIdleTimeout(Duration value) {
        this.idleTimeout = Checks.isNotNull(value, "idleTimeout 不能为空");
        return this;
    }

    public OpenAiResponsesModelClient withFirstEventTimeout(Duration value) {
        this.firstEventTimeout = Checks.isNotNull(value, "firstEventTimeout 不能为空");
        return this;
    }

    // 只收到保活消息时，单独限制等待模型给出内容的时间
    public OpenAiResponsesModelClient withHeartbeatLimit(Duration value) {
        this.heartbeatLimit = Checks.isNotNull(value, "heartbeatLimit 不能为空");
        return this;
    }

    public OpenAiResponsesModelClient withCapacity(ModelCapacity value) {
        this.capacityOverride = value;
        return this;
    }

    /**
     * 保留用户原始推理力度选择，发请求时按已确定的供应商与型号转换档位
     */
    public OpenAiResponsesModelClient withReasoningEffort(String effort) {
        this.reasoningEffort = effort == null ? "" : effort.strip().toLowerCase(Locale.ROOT);
        return this;
    }

    @Override
    public ModelCapacity capacity() {
        ModelCapacity override = capacityOverride;
        return override != null ? override : ModelCapacity.active();
    }

    // 服务拒收了 prompt_cache_key，就算原配置允许缓存，后面也不能再带这个键
    @Override
    public ModelProfile profile() {
        ModelProfile p = profile;
        return parameters.disabled("prompt_cache_key") ? p.withCacheKey(false) : p;
    }

    // 记下具体哪段密文出了问题，下一次只跳过这一段。普通参数错误还是按字段名处理
    @Override
    public synchronized boolean disableRejectedCache(Throwable failure) {
        String cipher = rejectedFields.remove(failure);
        if (cipher == null) {
            return false;
        }
        if (cipher.isEmpty()) {
            return parameters.rejectSent(failure);
        }
        if (rejectedCiphertexts.size() >= MAX_REJECTED_CIPHERTEXTS) {
            rejectedCiphertexts.remove(rejectedCiphertexts.iterator().next());
        }
        return rejectedCiphertexts.add(cipher);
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

    Map<String, Object> requestBody(List<Message> messages, List<ToolDefinition> definitions) {
        return requestBody(messages, definitions, false);
    }

    Map<String, Object> requestBody(List<Message> messages, List<ToolDefinition> definitions, boolean stream) {
        return OpenAiResponsesRequestEncoder.encode(mapper, model, profile, profile(), capabilities, parameters,
                capacity(), source, deepSeek, reasoningEffort, rejectedCiphertexts, messages, definitions, stream);
    }

    // 调用方会按型号决定要不要给思考过程多留些时间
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

    // 普通和流式请求都从这里发。流里已经有内容后就不能随便重发，免得用户看到两份回答
    private ModelResponse send(List<Message> messages, List<ToolDefinition> tools, boolean stream,
            Consumer<String> textDelta, Consumer<String> reasoningDelta) {
        // 留着实际发出的请求，后面才知道报错里的 input 下标对应哪一段
        Map<String, Object> body = requestBody(messages, tools, stream);
        HttpRequest.Builder request = ModelHttp.withBearerAuth(
                ModelHttp.jsonPost(endpoint, timeout, mapper, body), apiKey);
        OpenAiResponsesStreamDecoder decoder = stream
                ? new OpenAiResponsesStreamDecoder(mapper, source, deepSeek, textDelta, reasoningDelta) : null;

        // 普通请求等整份 JSON，流式请求则边收边交给外面的回调
        try {
            if (!stream) {
                var response = ModelHttp.sendNative(httpClient, request.build(),
                        ProviderStreamSupport.scaleTimeout(idleTimeout, timeout));
                return OpenAiResponsesOutputAssembler.parseJsonResponse(mapper, source, deepSeek,
                        ModelHttp.parseJson(mapper, response.body()), response.body());
            }
            ProviderStreamSupport.StreamTimeouts streamTimeouts = ProviderStreamSupport.resolveStreamTimeouts(model,
                    reasoningEffort, isReasoningModel(model), timeout, idleTimeout, firstEventTimeout, heartbeatLimit);
            return ProviderStreamSupport.streamEventSse(httpClient,
                    request.header("Accept", "text/event-stream").build(), streamTimeouts,
                    frame -> decoder.dispatch(frame.getEvent(), frame.getData()),
                    raw -> emitBufferedJson(raw, textDelta, reasoningDelta), decoder::finish);
        } catch (ModelClientException failure) {
            if (!stream || !decoder.started()) {
                recordRejection(failure, body);
            }
            throw failure;
        }
    }

    // 有些代理收到流式请求却一次回完整份 JSON，这时也要按顺序通知思考和正文两个回调
    private ModelResponse emitBufferedJson(String raw, Consumer<String> textDelta, Consumer<String> reasoningDelta) {
        ModelResponse parsed = OpenAiResponsesOutputAssembler.parseJsonResponse(mapper, source, deepSeek,
                ModelHttp.parseJson(mapper, raw), raw);
        String displayReasoning = ReasoningEnvelope.displayText(parsed.reasoningContent());
        ModelHttp.emit(reasoningDelta, displayReasoning);
        ModelHttp.emit(textDelta, parsed.content());
        return parsed;
    }

    /**
     * 这里只记下服务明确拒收的内容，用异常找到对应记录即可，不用留着整份请求。
     */
    private void recordRejection(ModelClientException failure, Map<String, Object> body) {
        if (failure.statusCode() != 400 && failure.statusCode() != 422) {
            return;
        }

        // 被拒的是之前那一段密文，还是请求里某个可选参数，处理方式不同
        String rawMessage = failure.getMessage();
        String detail = rawMessage == null ? "" : rawMessage.toLowerCase(Locale.ROOT);
        Matcher index = ENCRYPTED_INDEX.matcher(detail);
        if (detail.contains("invalid_encrypted_content")
                || (index.find() && ModelHttp.rejectsParameter(failure, index.group()))) {
            String rejected = rejectedCiphertext(detail, (List<?>) body.get("input"));
            if (rejected != null) {
                rejectedFields.put(failure, rejected);
            }
            return;
        }
        rejectedFields.put(failure, "");
    }

    // 只记录能确定出错的那一项的摘要，不把密文本身存进列表
    private static String rejectedCiphertext(String detail, List<?> input) {
        Matcher index = ENCRYPTED_INDEX.matcher(detail);
        String target = index.find() ? index.group(1) : "";

        // 优先按错误里的下标找。服务没给下标且有多条密文时，没法确定是哪条就别猜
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
}
