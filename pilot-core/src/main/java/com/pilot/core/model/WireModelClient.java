package com.pilot.core.model;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.kit.provider.GeminiGenerateContentAdapter;
import com.pilot.kit.provider.SseReader;
import com.pilot.kit.provider.WireAdapter;
import com.pilot.kit.provider.WireClient;
import com.pilot.kit.provider.WireMiddleware;
import com.pilot.kit.provider.WireRequest;
import com.pilot.kit.provider.WireResponse;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 将 {@link WireClient} + {@link WireAdapter} 桥接为 {@link ModelClient}（P3 生产接入）：
 * 新增厂商只需实现轻量的 {@link WireAdapter}，即可直接接入 AgentLoop、重试预算、用量统计与流式输出。
 */
public final class WireModelClient implements ModelClient {
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(90);

    private final WireClient wireClient;
    private final ObjectMapper mapper;
    private final String model;
    private final String source;
    private final Duration requestTimeout;
    private volatile Duration idleTimeout;
    private volatile ModelProfile profile;
    private volatile ModelCapacity capacityOverride;
    private volatile String thinkingMode = "";
    private volatile int thinkingBudgetTokens;
    private volatile String reasoningEffort = "";
    private volatile boolean thinkingParametersDisabled;

    public WireModelClient(WireClient wireClient, String model, Duration requestTimeout, ModelProfile profile) {
        this(wireClient, JsonMapper.builder().build(), model, requestTimeout, profile);
    }

    public WireModelClient(WireClient wireClient, ObjectMapper mapper, String model, Duration requestTimeout,
        ModelProfile profile) {
        this(wireClient, mapper, model, requestTimeout, profile, null);
    }

    private WireModelClient(WireClient wireClient, ObjectMapper mapper, String model, Duration requestTimeout,
        ModelProfile profile, String source) {
        this.wireClient = Objects.requireNonNull(wireClient, "wireClient must not be null");
        this.source = source;
        this.mapper = mapper == null ? JsonMapper.builder().build() : mapper;
        this.model = Objects.requireNonNull(model, "model must not be null");
        this.requestTimeout = requestTimeout == null ? DEFAULT_TIMEOUT : requestTimeout;
        this.idleTimeout = this.requestTimeout;
        this.profile = profile == null ? ModelProfile.generic() : profile;
    }

    /** 构造基于 {@link GeminiGenerateContentAdapter} 的 Google Gemini 原生协议客户端。 */
    public static WireModelClient gemini(HttpClient httpClient, ObjectMapper mapper, URI endpoint, String apiKey,
        String model, Duration timeout) {
        WireAdapter adapter = new GeminiGenerateContentAdapter(mapper, endpoint, apiKey);
        WireClient wire = new WireClient(httpClient, adapter, List.of(OutboundDlpGate.wireMiddleware(endpoint)));
        ModelProfile resolvedProfile = ModelProfile.resolve(endpoint, model, ModelProfile.PROVIDER_GEMINI,
            ModelProfile.AUTO, "", null, null, ModelProfile.COMPACTION_SHORT, null);
        String source =
            ReasoningEnvelope.source(endpoint, "gemini-generate-content", ModelProfile.PROVIDER_GEMINI, model, apiKey);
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
        this.profile = Objects.requireNonNull(value, "profile must not be null");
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
            WireResponse.DeltaSink sink = new WireResponse.DeltaSink(safeText, safeReasoning);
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
        List<Message> guarded = messages == null || messages.isEmpty() ? List.of()
            : RequestBudget.enforce(messages, tools, capacity(), source);
        guarded = ConversationProtocolSanitizer.sanitize(guarded,
            ModelProfile.PROVIDER_GEMINI.equals(profile.provider()) ? ConversationProtocolSanitizer.ProviderKind.GEMINI
                : ConversationProtocolSanitizer.ProviderKind.GENERIC);
        List<WireRequest.WireMessage> wireMessages = guarded.stream().map(this::toWireMessage).toList();
        List<WireRequest.WireTool> wireTools = tools == null ? List.of()
            : tools.stream().map(t -> new WireRequest.WireTool(t.name(), t.description(), t.parameters())).toList();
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

    private WireRequest.WireMessage toWireMessage(Message msg) {
        String stored = source == null && !ReasoningEnvelope.bound(msg.reasoningContent()) ? msg.reasoningContent()
            : ReasoningEnvelope.forSource(msg.reasoningContent(), source);
        Map<String, String> signatures = ReasoningEnvelope.decodeGeminiSignatures(mapper, stored);
        List<WireRequest.WireToolCall> calls = msg.toolCalls() == null ? List.of()
            : msg.toolCalls().stream().map(tc -> new WireRequest.WireToolCall(tc.callId(), tc.name(), tc.args(),
                signatures.getOrDefault(tc.callId(), ""))).toList();
        StringBuilder content = new StringBuilder(msg.content() == null ? "" : msg.content());
        List<WireRequest.WireAttachment> attachments = new java.util.ArrayList<>();
        if (msg.attachments() != null) {
            for (Attachment att : msg.attachments()) {
                if (att == null || !att.image()) {
                    continue;
                }
                ModelHttp.ContentPart part = ModelHttp.imagePart(att);
                if (part instanceof ModelHttp.ImagePart img) {
                    attachments.add(new WireRequest.WireAttachment(img.mimeType(), img.base64(), att.name()));
                } else if (part instanceof ModelHttp.TextPart fallback && !fallback.text().isBlank()) {
                    if (!content.isEmpty()) {
                        content.append('\n');
                    }
                    content.append(fallback.text());
                }
            }
        }
        return new WireRequest.WireMessage(msg.role(), content.toString(), calls, msg.toolCallId(),
            ReasoningEnvelope.displayText(stored), attachments);
    }

    private ModelResponse toModelResponse(WireResponse res) {
        List<ToolCall> calls =
            res.toolCalls().stream().map(tc -> new ToolCall(tc.callId(), tc.name(), tc.args())).toList();
        Map<String, String> signatures = new LinkedHashMap<>();
        for (WireRequest.WireToolCall tc : res.toolCalls()) {
            if (tc.callId() != null && !tc.callId().isBlank() && tc.thoughtSignature() != null
                && !tc.thoughtSignature().isBlank()) {
                signatures.put(tc.callId(), tc.thoughtSignature());
            }
        }
        WireResponse.WireUsage wu = res.usage();
        ModelUsage usage =
            wu != null && wu.reported() ? new ModelUsage(wu.inputTokens(), wu.outputTokens(), wu.reasoningTokens(),
                wu.cachedInputTokens(), 0L, true, wu.cacheReadObserved(), false) : ModelUsage.unknown();
        ModelResponse.FinishReason finish = !calls.isEmpty() ? ModelResponse.FinishReason.TOOL_CALLS
            : ModelResponse.FinishReason.fromWire(res.finishReason());
        String reasoning = ReasoningEnvelope.encodeGeminiThought(mapper, res.reasoning(), signatures);
        return new ModelResponse(res.content(), calls, usage, finish,
            source == null ? reasoning : ReasoningEnvelope.bind(reasoning, source));
    }

    private static ModelClientException translateFailure(RuntimeException error) {
        if (error instanceof ModelClientException existing) {
            return existing;
        }
        if (error instanceof WireAdapter.WireHttpException httpErr) {
            ModelFailureKind kind = ModelFailureSignals.statusKind(httpErr.statusCode(), httpErr.getMessage());
            return ModelClientException.httpError(kind, httpErr.statusCode(), httpErr.retryAfterMs(),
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
