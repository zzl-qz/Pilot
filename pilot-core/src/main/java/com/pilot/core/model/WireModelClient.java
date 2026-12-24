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
 * 将 WireClient 与 WireAdapter 桥接为 ModelClient：
 * 新增厂商只需实现轻量的 WireAdapter，即可复用循环控制、重试预算、用量统计与流式输出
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
     * 构造基于 GeminiGenerateContentAdapter 的 Google Gemini 原生协议客户端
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

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
            Consumer<String> reasoningDelta) {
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

    WireRequest toWireRequest(List<Message> messages, List<ToolDefinition> tools) {
        // 先执行上下文预算裁剪和协议轮次净化
        List<Message> guarded = messages == null || messages.isEmpty() ? List.of()
                : RequestBudget.enforce(messages, tools, capacity(), source);
        guarded = ConversationProtocolSanitizer.sanitize(guarded,
                ModelProfile.PROVIDER_GEMINI.equals(profile.provider())
                        ? ConversationProtocolSanitizer.ProviderKind.GEMINI
                        : ConversationProtocolSanitizer.ProviderKind.GENERIC);

        List<WireMessage> wireMessages = guarded.stream().map(this::toWireMessage).toList();
        List<WireTool> wireTools = tools == null ? List.of()
                : tools.stream().map(t -> new WireTool(t.name(), t.description(), t.parameters())).toList();

        // 透传输出上限、工具禁用与思考档位属性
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

    private static void appendImageAttachments(List<Attachment> sourceAttachments, StringBuilder content,
            List<WireAttachment> attachments) {
        if (sourceAttachments == null) return;
        for (Attachment att : sourceAttachments) {
            if (att == null || !att.image()) continue;
            appendImageAttachment(att, content, attachments);
        }
    }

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

    private ModelResponse toModelResponse(WireResponse res) {
        List<ToolCall> calls = res.getToolCalls().stream()
                .map(tc -> new ToolCall(tc.getCallId(), tc.getName(), tc.getArgs())).toList();
        Map<String, String> signatures = new LinkedHashMap<>();
        for (WireToolCall tc : res.getToolCalls()) {
            if (tc.getCallId() != null && !tc.getCallId().isBlank() && tc.getThoughtSignature() != null
                    && !tc.getThoughtSignature().isBlank()) {
                signatures.put(tc.getCallId(), tc.getThoughtSignature());
            }
        }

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

    private static ModelClientException translateFailure(RuntimeException error) {
        if (error instanceof ModelClientException existing) {
            return existing;
        }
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
