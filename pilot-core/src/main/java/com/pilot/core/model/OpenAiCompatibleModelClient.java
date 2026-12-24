package com.pilot.core.model;

import com.pilot.core.http.BoundedHttp;
import com.pilot.core.message.Message;
import com.pilot.kit.provider.SseReader;
import com.pilot.kit.util.Checks;
import lombok.Getter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 按 Chat Completions 调模型。不同服务接受的参数不完全一样，有些要等第一次请求被拒才知道。
 */
public class OpenAiCompatibleModelClient implements ModelClient {

    static final Set<String> OUTPUT_PARAMETERS = Set.of("max_tokens", "max_completion_tokens"); // 允许的输出上限参数名
    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(90); // 默认单次请求超时
    private static final Pattern OPENAI_REASONING_MODEL = Pattern.compile("^(?:o1|o3|o4|gpt-5|gpt-6)(?:$|[\\-._].*)");

    private final HttpClient httpClient; // HTTP 传输客户端
    private final ObjectMapper objectMapper; // JSON 编解码器
    private final URI endpoint; // 归一化后的 chat completions 端点
    private final String apiKey; // Bearer 鉴权密钥
    private final String model; // 目标模型名称
    private final Duration requestTimeout; // 单次请求总超时
    private volatile ModelCapacity capacityOverride; // 显式覆盖的模型容量
    private Duration idleTimeout; // 帧间空闲超时
    private Duration firstEventTimeout; // 首字等待超时
    private Duration heartbeatLimit; // 连续心跳上限
    private ModelProfile profile; // 厂商画像配置
    private ModelParameterState parameters = new ModelParameterState(); // 动态被拒参数状态
    private String reasoningEffort = ""; // 用户配置的推理力度
    private String source; // 推理信封来源标识
    private volatile ReasoningReplay reasoningReplay = ReasoningReplay.NONE; // 思考模式历史回放档位

    /**
     * 有些服务只要当前轮的思考内容，有些还会要求带上之前几轮。
     */
    enum ReasoningReplay {
        NONE, STORED
    }

    private enum RetryAction {
        SWITCH_OUTPUT_PARAM, ESCALATE_REASONING
    }

    @Getter
    private static class AttemptState {
        private final List<Message> messages; // 当前尝试发送的消息列表
        private final ReasoningReplay replay; // 本次使用的推理回放档位
        private final String outputParam; // 本次使用的输出上限字段名
        private final boolean switchedOutputParam; // 是否已切换过输出上限字段
        private final long startedAt; // 请求启动单调时钟纳秒数

        // 出错时要知道刚才发了哪些参数，才能决定换什么再试，避免在两个字段名之间来回切换
        private AttemptState(List<Message> messages, ReasoningReplay replay, String outputParam,
                boolean switchedOutputParam, long startedAt) {
            this.messages = messages;
            this.replay = replay;
            this.outputParam = outputParam;
            this.switchedOutputParam = switchedOutputParam;
            this.startedAt = startedAt;
        }
    }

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

    // 换服务后要重新核对历史思考的来源，别把上一个服务返回的内容发错地方
    public OpenAiCompatibleModelClient withProfile(ModelProfile value) {
        this.profile = Checks.isNotNull(value, "profile 不能为空");
        this.source = ReasoningEnvelope.source(endpoint, "chat-completions", profile.provider(), model, apiKey);
        return this;
    }

    // 记住这个服务明确拒绝过的参数，下一次请求直接避开
    public OpenAiCompatibleModelClient withParameterState(ModelParameterState state) {
        this.parameters = Checks.isNotNull(state, "state 不能为空");
        return this;
    }

    public OpenAiCompatibleModelClient withIdleTimeout(Duration timeout) {
        this.idleTimeout = Checks.isNotNull(timeout, "idleTimeout 不能为空");
        return this;
    }

    public OpenAiCompatibleModelClient withFirstEventTimeout(Duration timeout) {
        this.firstEventTimeout = Checks.isNotNull(timeout, "firstEventTimeout 不能为空");
        return this;
    }

    // 心跳只能证明连接还在，不能让一直没有内容的请求无限等下去
    public OpenAiCompatibleModelClient withHeartbeatLimit(Duration limit) {
        this.heartbeatLimit = Checks.isNotNull(limit, "heartbeatLimit 不能为空");
        return this;
    }

    public OpenAiCompatibleModelClient withCapacity(ModelCapacity value) {
        this.capacityOverride = value;
        return this;
    }

    public OpenAiCompatibleModelClient withReasoningEffort(String effort) {
        this.reasoningEffort = effort;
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

    // 配置里开了缓存，服务却拒收 cache_control 时，后面就按不支持缓存处理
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

    // 这里决定要不要限制输出长度。用哪个字段传这个限制，在下面单独选
    static boolean sendOutputLimit() {
        String value = System.getProperty("pilot.model.chat-send-output-limit",
                System.getenv("PILOT_MODEL_CHAT_SEND_OUTPUT_LIMIT"));
        return value == null || !"false".equalsIgnoreCase(value.strip());
    }

    Map<String, Object> requestBody(List<Message> messages, List<ToolDefinition> definitions, boolean streaming) {
        return requestBody(messages, definitions, streaming, reasoningReplay, resolveOutputParameter());
    }

    private Map<String, Object> requestBody(List<Message> messages, List<ToolDefinition> definitions, boolean streaming,
            ReasoningReplay replay, String outputParameter) {
        return OpenAiCompatibleRequestEncoder.encode(objectMapper, model, profile, profile(), adapter(), parameters,
                capacity(), source, messages, definitions, streaming, replay, outputParameter);
    }

    // 先避开服务明确拒绝过的字段，再看用户配置和模型的默认选择
    private String resolveOutputParameter() {
        if (parameters.disabled("max_tokens")) {
            return "max_completion_tokens";
        }
        if (parameters.disabled("max_completion_tokens")) {
            return "max_tokens";
        }
        String configured = System.getProperty("pilot.model.chat-output-parameter");
        if (configured != null && !configured.isBlank()) {
            Checks.isTrue(OUTPUT_PARAMETERS.contains(configured), "无效的输出上限参数名称");
            return configured;
        }
        return adapter().preferredChatOutputParameter(isOpenAiReasoningModel(model));
    }

    // 识别模型名时要把中转服务加在前面的厂商名去掉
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

    /**
     * 只给没写完整的地址补路径，保留用户自己的前缀，例如 /api/llm/v1。
     */
    static URI resolveEndpoint(URI endpoint) {
        Checks.isNotNull(endpoint, "模型端点地址不能为空");

        // 有些厂商的接口地址不能直接拼出来，先看有没有专门的写法
        URI routed = ModelAdapter.chatEndpoint(endpoint);
        if (!routed.equals(endpoint)) {
            return routed;
        }

        // 用户已经填到具体接口时，不要再接一遍 /chat/completions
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

    static Object contentFor(Message message) {
        return OpenAiCompatibleRequestEncoder.contentFor(message);
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
        return chatInternal(messages, tools, false);
    }

    // 服务明确说参数不合适时，可以换一种写法再发。重发时要记得上次已经换过什么
    private ModelResponse chatInternal(List<Message> messages, List<ToolDefinition> tools,
            boolean switchedOutputParam) {
        // 有的模型接着处理工具结果时，还要看到之前的思考内容
        ModelAdapter currentAdapter = adapter();
        ReasoningReplay replay = currentAdapter.preservesThinking(tools != null && !tools.isEmpty())
                ? ReasoningReplay.STORED : reasoningReplay;
        String outputParam = resolveOutputParameter();
        HttpRequest request = ModelHttp.withBearerAuth(ModelHttp.jsonPost(endpoint, requestTimeout, objectMapper,
                requestBody(messages, tools, false, replay, outputParam)), apiKey).build();

        // 普通请求要等整个回答，读取时同时限制等待时间和返回大小
        long startedAt = System.nanoTime();
        BoundedHttp.TextResponse response;
        try {
            response = BoundedHttp.text(httpClient, request,
                    ProviderStreamSupport.scaleTimeout(idleTimeout, requestTimeout), BoundedHttp.JSON_BYTES);
        } catch (InterruptedException e) {
            throw ModelHttp.wrapInterrupted(e);
        } catch (IOException e) {
            throw ModelHttp.wrapIo(e,
                    "模型请求失败（" + elapsedMs(startedAt) + " ms, model=" + model + "）：" + ModelHttp.ioDetail(e));
        }

        // 只有能换参数解决的错误才会走到重发，其余错误在分类时就抛出了
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            RetryAction retry = classifyHttpFailure(response.statusCode(), response.headers(), response.body(),
                    new AttemptState(messages, replay, outputParam, switchedOutputParam, startedAt), true);
            return chatInternal(messages, tools, retry == RetryAction.SWITCH_OUTPUT_PARAM || switchedOutputParam);
        }

        JsonNode root = ModelHttp.parseJson(objectMapper, response.body());
        return OpenAiCompatibleResponseParser.parseChatCompletion(objectMapper, currentAdapter, source, root, messages,
                response.body());
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
            Consumer<String> reasoningDelta) {
        return chatStreamInternal(messages, tools, textDelta, reasoningDelta, false);
    }

    // 收到第一段内容之前先确认回复真的是模型数据。有的代理会用成功状态码返回 HTML 错误页
    private ModelResponse chatStreamInternal(List<Message> messages, List<ToolDefinition> tools,
            Consumer<String> textDelta, Consumer<String> reasoningDelta, boolean switchedOutputParam) {
        ModelAdapter currentAdapter = adapter();
        boolean preservesThinking = currentAdapter.preservesThinking(tools != null && !tools.isEmpty());
        ReasoningReplay replay = preservesThinking ? ReasoningReplay.STORED : reasoningReplay;
        String outputParam = resolveOutputParameter();
        HttpRequest request = ModelHttp
                .withBearerAuth(ModelHttp.jsonPost(endpoint, requestTimeout, objectMapper,
                        requestBody(messages, tools, true, replay, outputParam)), apiKey)
                .header("Accept", "text/event-stream").build();

        long startedAt = System.nanoTime();
        ProviderStreamSupport.StreamTimeouts streamTimeouts = ProviderStreamSupport.resolveStreamTimeouts(model,
                reasoningEffort, preservesThinking, requestTimeout, idleTimeout, firstEventTimeout, heartbeatLimit);

        try (var response = BoundedHttp.openEventStream(httpClient, request, streamTimeouts.firstEventTimeout(),
                streamTimeouts.interEventIdleTimeout(), streamTimeouts.heartbeatLimit(), BoundedHttp.STREAM_BYTES)) {
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                response.enableByteProgress();
                RetryAction retry = classifyHttpFailure(response.statusCode(), response.headers(),
                        readErrorBody(response.body()),
                        new AttemptState(messages, replay, outputParam, switchedOutputParam, startedAt), false);
                return chatStreamInternal(messages, tools, textDelta, reasoningDelta,
                        retry == RetryAction.SWITCH_OUTPUT_PARAM || switchedOutputParam);
            }
            if (SseReader.isHtmlContentType(response.headers())) {
                response.enableByteProgress();
                String snippet = ModelHttp.snippet(
                        new String(response.body().readNBytes(BoundedHttp.ERROR_BYTES), StandardCharsets.UTF_8));
                throw new ModelClientException(ModelFailureKind.TRANSIENT, "流式模型端点返回了 HTML 页面而非 SSE 数据：" + snippet);
            }
            OpenAiCompatibleStreamDecoder decoder = new OpenAiCompatibleStreamDecoder(objectMapper, currentAdapter,
                    source, textDelta, reasoningDelta);
            return decoder.readStream(response, messages);
        } catch (InterruptedException e) {
            throw ModelHttp.wrapInterrupted(e);
        } catch (IOException e) {
            // 读到一半断开也要带上已等待的时间，方便区分连接失败和中途断流
            throw ModelHttp.wrapIo(e, "流式模型请求失败（" + elapsedMs(startedAt) + " ms）：" + ModelHttp.ioDetail(e));
        }
    }

    // 代理可能回一整页错误详情，截取开头就够定位问题了
    private static String readErrorBody(InputStream body) throws IOException {
        try (InputStream stream = body) {
            return new String(stream.readNBytes(BoundedHttp.ERROR_BYTES), StandardCharsets.UTF_8);
        }
    }

    // 正常返回代表有办法调整请求，没法处理的错误会直接抛出去
    private RetryAction classifyHttpFailure(int statusCode, HttpHeaders headers, String raw, AttemptState attempt,
            boolean includeMeta) {
        String rawError = raw == null ? "" : raw;
        String errorBody = ModelHttp.snippet(rawError);

        // 输出长度有两种字段名，只能换一次。历史思考也只在手里真有内容时才补发
        if (!attempt.isSwitchedOutputParam()
                && switchOutputParameterIfRejected(statusCode, rawError, attempt.getOutputParam())) {
            return RetryAction.SWITCH_OUTPUT_PARAM;
        }
        if (requiresEarlierReasoningReplay(statusCode, rawError)
                && escalateReasoningReplay(attempt.getMessages(), attempt.getReplay())) {
            return RetryAction.ESCALATE_REASONING;
        }

        // 服务一定要看旧的思考内容，手里却没有能发的，再试同一个请求也没用
        Checks.isTrue(!requiresEarlierReasoningReplay(statusCode, rawError),
                () -> new ModelClientException(ModelFailureKind.PERMANENT,
                        "该端点要求回传历史思考内容（reasoning_content），历史思考缺失或不兼容。请切回原模型或压缩历史后继续（"
                                + elapsedMs(attempt.getStartedAt()) + " ms, model=" + model + "）：" + errorBody));
        Checks.isTrue(
                !((statusCode == 404 || statusCode == 405) && NativeToolRejectedException.rejected(statusCode, rawError)),
                () -> new NativeToolRejectedException("端点未提供当前聊天协议路由", true));

        String suffix = includeMeta ? "（" + elapsedMs(attempt.getStartedAt()) + " ms, model=" + model + "）：" + errorBody
                : "：" + errorBody;
        throw ModelClientException.httpError(ModelFailureSignals.statusKind(statusCode, rawError), statusCode,
                ModelHttp.retryAfterMs(headers), "模型接口返回 HTTP " + statusCode + suffix);
    }

    // 只记下这次确实发过而且被点名拒绝的字段，不能看见 400 就换参数
    private boolean switchOutputParameterIfRejected(int statusCode, String rawError, String attemptedParam) {
        if (!sendOutputLimit() || rawError == null || parameters.disabled("max_completion_tokens")
                || parameters.disabled("max_tokens")) {
            return false;
        }
        ModelClientException error = ModelClientException.httpError(ModelFailureKind.PERMANENT, statusCode, 0, rawError);
        return ModelHttp.rejectsParameter(error, attemptedParam) && parameters.reject(attemptedParam);
    }

    // 只认明确要求带回 reasoning_content 的提示，别把一般参数错误当成缺历史
    private static boolean requiresEarlierReasoningReplay(int statusCode, String errorBody) {
        String error = errorBody.toLowerCase(Locale.ROOT);
        return statusCode == 400 && error.contains("reasoning_content") && error.contains("thinking mode")
                && error.contains("passed back");
    }

    // 只查最后一条用户消息之前的记录。找到来源匹配的内容才值得再发一次
    private boolean escalateReasoningReplay(List<Message> messages, ReasoningReplay attempted) {
        if (attempted == ReasoningReplay.STORED) {
            return false;
        }
        int lastUser = Message.lastRealUserTurnIndex(messages);
        for (int index = 0; index < lastUser; index++) {
            if (OpenAiCompatibleRequestEncoder.hasReplayableReasoning(messages.get(index), source)) {
                reasoningReplay = ReasoningReplay.STORED;
                return true;
            }
        }
        return false;
    }

    private static long elapsedMs(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000L;
    }
}
