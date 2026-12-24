package com.pilot.core.model;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.kit.provider.SseReader;
import com.pilot.kit.provider.WireAdapter;
import com.pilot.kit.provider.WireClient;
import com.pilot.kit.provider.WireDeltaSink;
import com.pilot.kit.provider.WireMiddleware;
import com.pilot.kit.provider.gemini.GeminiGenerateContentAdapter;
import com.pilot.kit.provider.model.WireAttachment;
import com.pilot.kit.provider.model.WireMessage;
import com.pilot.kit.provider.model.WireRequest;
import com.pilot.kit.provider.model.WireResponse;
import com.pilot.kit.provider.model.WireTool;
import com.pilot.kit.provider.model.WireToolCall;
import com.pilot.kit.provider.model.WireUsage;
import com.pilot.kit.util.Checks;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 让主循环用同一种方式调用不同厂商的模型。
 * 厂商特有的请求和响应格式交给 WireAdapter，重试、用量统计和流式输出逻辑可以共用。
 */
public class WireModelClient implements ModelClient {

    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(90); // 默认单次请求总超时

    private final WireClient wireClient; // 底层传输客户端
    private final ObjectMapper mapper; // JSON 编解码器
    private final String model; // 目标模型名称
    private final String source; // 推理信封来源标识
    private final Duration requestTimeout; // 单次请求总超时
    private volatile Duration idleTimeout; // 流式空闲超时
    private volatile ModelProfile profile; // 模型厂商画像
    private volatile ModelCapacity capacityOverride; // 显式覆盖的容量配置
    private volatile String thinkingMode = ""; // 思考模式配置
    private volatile int thinkingBudgetTokens; // 思考预算 token 数
    private volatile String reasoningEffort = ""; // 推理力度配置
    private volatile boolean thinkingParametersDisabled; // 服务端拒绝后是否已关闭思考参数

    public WireModelClient(WireClient wireClient, String model, Duration requestTimeout, ModelProfile profile) {
        this(wireClient, JsonMapper.builder().build(), model, requestTimeout, profile);
    }

    public WireModelClient(WireClient wireClient, ObjectMapper mapper, String model, Duration requestTimeout,
            ModelProfile profile) {
        this(wireClient, mapper, model, requestTimeout, profile, null);
    }

    private WireModelClient(WireClient wireClient, ObjectMapper mapper, String model, Duration requestTimeout,
            ModelProfile profile, String source) {
        this.wireClient = Checks.isNotNull(wireClient, "wireClient 不能为空");
        this.source = source;
        this.mapper = mapper == null ? JsonMapper.builder().build() : mapper;
        this.model = Checks.isNotNull(model, "model 不能为空");
        this.requestTimeout = requestTimeout == null ? DEFAULT_TIMEOUT : requestTimeout;
        this.idleTimeout = this.requestTimeout;
        this.profile = profile == null ? ModelProfile.generic() : profile;
    }

    /**
     * 接入 Gemini 时，把本次请求的来源也记下来，下轮带回思考签名时才能核对是否发往同一个服务。
     */
    public static WireModelClient gemini(HttpClient httpClient, ObjectMapper mapper, URI endpoint, String apiKey,
            String model, Duration timeout) {
        WireAdapter adapter = new GeminiGenerateContentAdapter(mapper, endpoint, apiKey);
        WireClient wire = new WireClient(httpClient, adapter, List.of(OutboundDlpGate.wireMiddleware(endpoint)));
        ModelProfile resolvedProfile = ModelProfile.resolve(endpoint, model, ModelProfile.PROVIDER_GEMINI,
                ModelProfile.AUTO, "", null, null, ModelProfile.COMPACTION_SHORT, null);
        String source = ReasoningEnvelope.source(endpoint, "gemini-generate-content", ModelProfile.PROVIDER_GEMINI,
                model, apiKey);
        return new WireModelClient(wire, mapper, model, timeout, resolvedProfile, source);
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
        this.profile = Checks.isNotNull(value, "profile 不能为空");
        return this;
    }

    public WireModelClient withCapacity(ModelCapacity value) {
        this.capacityOverride = value;
        return this;
    }

    public WireModelClient withThinking(String mode, int budgetTokens, String effort) {
        this.thinkingMode = mode == null ? "" : mode.strip().toLowerCase(Locale.ROOT);
        this.thinkingBudgetTokens = Math.max(0, budgetTokens);
        this.reasoningEffort = effort == null ? "" : effort.strip().toLowerCase(Locale.ROOT);
        return this;
    }

    // 服务明确拒绝了思考参数才关掉它们，普通的 400 错误不能一概重试
    @Override
    public synchronized boolean disableRejectedCache(Throwable failure) {
        if (thinkingParametersDisabled || !ModelHttp.isRejectedCache400(failure)) {
            return false;
        }
        String message = failure.getMessage().toLowerCase(Locale.ROOT);
        if (message.contains("thinking") || message.contains("includethoughts") || message.contains("thinkingbudget")) {
            thinkingParametersDisabled = true;
            return true;
        }
        return false;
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

    // 超过预算要让调用方单独处理，不能把它当成网络失败再试一次
    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
        try {
            return toModelResponse(wireClient.call(toWireRequest(messages, tools)));
        } catch (RequestBudget.BudgetExceeded budget) {
            throw budget;
        } catch (RuntimeException e) {
            throw translateFailure(e);
        }
    }

    // 回调可能是为了阻止模型重复输出才抛异常。这里要把原来的异常交还给调用方
    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
            Consumer<String> reasoningDelta) {
        // 记下是谁主动叫停的，免得底层包装后只看到一次读取失败
        RuntimeException[] callbackFailure = new RuntimeException[1];
        Consumer<String> safeText = wrapCallback(textDelta, callbackFailure);
        Consumer<String> safeReasoning = wrapCallback(reasoningDelta, callbackFailure);

        try {
            WireDeltaSink sink = new WireDeltaSink(safeText, safeReasoning);
            return toModelResponse(wireClient.stream(toWireRequest(messages, tools), sink));
        } catch (RequestBudget.BudgetExceeded budget) {
            throw budget;
        } catch (RuntimeException e) {
            if (callbackFailure[0] != null) {
                throw callbackFailure[0];
            }
            throw translateFailure(e);
        }
    }

    // 先把回调抛出的异常记住，外层才能认出来
    private static Consumer<String> wrapCallback(Consumer<String> delegate, RuntimeException[] failure) {
        if (delegate == null) {
            return null;
        }
        return chunk -> {
            try {
                delegate.accept(chunk);
            } catch (RuntimeException e) {
                failure[0] = e;
                throw e;
            }
        };
    }

    // 准备厂商请求之前，先把历史和工具调用整理成可以发送的一轮对话
    WireRequest toWireRequest(List<Message> messages, List<ToolDefinition> tools) {
        // 先检查上下文能放下多少，整理被截断的工具调用和返回结果
        List<Message> guarded = messages == null || messages.isEmpty() ? List.of()
                : RequestBudget.enforce(messages, tools, capacity(), source);
        guarded = ConversationProtocolSanitizer.sanitize(guarded,
                ModelProfile.PROVIDER_GEMINI.equals(profile.provider())
                        ? ConversationProtocolSanitizer.ProviderKind.GEMINI
                        : ConversationProtocolSanitizer.ProviderKind.GENERIC);

        List<WireMessage> wireMessages = guarded.stream().map(this::toWireMessage).toList();
        List<WireTool> wireTools = tools == null ? List.of()
                : tools.stream().map(t -> new WireTool(t.name(), t.description(), t.parameters())).toList();

        // 输出长度、是否允许工具和思考设置都可能随这次调用改变
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("maxOutputTokens", capacity().outputTokens());
        if (ModelRequestScope.current().toolsDisabled()) {
            attrs.put("toolsDisabled", true);
        }
        String scopedEffort = ModelRequestScope.current().reasoningEffort();
        if (thinkingParametersDisabled || "off".equalsIgnoreCase(scopedEffort)
                || "none".equalsIgnoreCase(scopedEffort)) {
            attrs.put("thinkingMode", "off");
        } else {
            if (!thinkingMode.isBlank()) {
                attrs.put("thinkingMode", thinkingMode);
            }
            if (thinkingBudgetTokens > 0) {
                attrs.put("thinkingBudgetTokens", thinkingBudgetTokens);
            }
            String effectiveEffort = scopedEffort == null || scopedEffort.isBlank() ? reasoningEffort
                    : scopedEffort.strip().toLowerCase(Locale.ROOT);
            if (!effectiveEffort.isBlank()) {
                attrs.put("reasoningEffort", effectiveEffort);
            }
        }
        return new WireRequest(model, wireMessages, wireTools, requestTimeout,
                ProviderStreamSupport.scaleTimeout(idleTimeout, requestTimeout), attrs);
    }

    // 历史里的 Gemini 签名只能发回原来的服务，图片则要把文件内容带上
    private WireMessage toWireMessage(Message msg) {
        String stored = source == null && !ReasoningEnvelope.bound(msg.reasoningContent()) ? msg.reasoningContent()
                : ReasoningEnvelope.forSource(msg.reasoningContent(), source);
        Map<String, String> signatures = ReasoningEnvelope.decodeGeminiSignatures(mapper, stored);
        List<WireToolCall> calls = msg.toolCalls() == null ? List.of()
                : msg.toolCalls().stream().map(tc -> new WireToolCall(tc.callId(), tc.name(), tc.args(),
                signatures.getOrDefault(tc.callId(), ""))).toList();

        StringBuilder content = new StringBuilder(msg.content() == null ? "" : msg.content());
        List<WireAttachment> attachments = new ArrayList<>();
        appendImageAttachments(msg.attachments(), content, attachments);
        return new WireMessage(msg.role(), content.toString(), calls, msg.toolCallId(),
                ReasoningEnvelope.displayText(stored), attachments);
    }

    // 某一张图读不了时，在原消息里写明原因，其余图片照常发
    private static void appendImageAttachments(List<Attachment> sourceAttachments, StringBuilder content,
            List<WireAttachment> attachments) {
        if (sourceAttachments == null) return;
        for (Attachment att : sourceAttachments) {
            if (att == null || !att.image()) continue;
            appendImageAttachment(att, content, attachments);
        }
    }

    // 能附图就传图片，失败时把提示放在原消息里，免得模型误以为已经看到了图
    private static void appendImageAttachment(Attachment att, StringBuilder content, List<WireAttachment> attachments) {
        ModelHttp.ContentPart part = ModelHttp.imagePart(att);
        if (part instanceof ModelHttp.ImagePart img) {
            attachments.add(new WireAttachment(img.mimeType(), img.base64(), att.name()));
            return;
        }
        if (!(part instanceof ModelHttp.TextPart fallback) || fallback.text().isBlank()) return;
        if (!content.isEmpty()) content.append('\n');
        content.append(fallback.text());
    }

    // 把回答交回主循环时，也要留下下一轮调用工具所需的签名
    private ModelResponse toModelResponse(WireResponse res) {
        // 把签名和对应的工具调用配好，不能只留最后一个工具的签名
        List<ToolCall> calls = res.getToolCalls().stream()
                .map(tc -> new ToolCall(tc.getCallId(), tc.getName(), tc.getArgs())).toList();
        Map<String, String> signatures = new LinkedHashMap<>();
        for (WireToolCall tc : res.getToolCalls()) {
            if (tc.getCallId() != null && !tc.getCallId().isBlank() && tc.getThoughtSignature() != null
                    && !tc.getThoughtSignature().isBlank()) {
                signatures.put(tc.getCallId(), tc.getThoughtSignature());
            }
        }

        // 除了页面上要显示的文字，还要记住签名来自哪个服务，方便下一轮核对
        WireUsage wu = res.getUsage();
        ModelUsage usage = wu != null && wu.isReported()
                ? new ModelUsage(wu.getInputTokens(), wu.getOutputTokens(), wu.getReasoningTokens(),
                wu.getCachedInputTokens(), 0L, true, wu.isCacheReadObserved(), false)
                : ModelUsage.unknown();
        ModelResponse.FinishReason finish = !calls.isEmpty() ? ModelResponse.FinishReason.TOOL_CALLS
                : ModelResponse.FinishReason.fromWire(res.getFinishReason());
        String reasoning = ReasoningEnvelope.encodeGeminiThought(mapper, res.getReasoning(), signatures);
        return new ModelResponse(res.getContent(), calls, usage, finish,
                source == null ? reasoning : ReasoningEnvelope.bind(reasoning, source));
    }

    // 把厂商返回的失败原因换成上层可以据此决定是否重试的错误类型
    private static ModelClientException translateFailure(RuntimeException error) {
        if (error instanceof ModelClientException existing) {
            return existing;
        }

        // 消息太大、用户中断和网络中断需要分别处理，重连并不能解决前两种问题
        if (error instanceof WireAdapter.WireHttpException httpErr) {
            ModelFailureKind kind = ModelFailureSignals.statusKind(httpErr.getStatusCode(), httpErr.getMessage());
            return ModelClientException.httpError(kind, httpErr.getStatusCode(), httpErr.getRetryAfterMs(),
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
