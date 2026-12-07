package com.pilot.server.model;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import com.pilot.core.message.Message;
import com.pilot.core.model.AnthropicMessagesModelClient;
import com.pilot.core.model.ModelCapacity;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.NativeCapability;
import com.pilot.core.model.NativeToolRejectedException;
import com.pilot.core.model.OpenAiCompatibleModelClient;
import com.pilot.core.model.OpenAiResponsesModelClient;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.model.WireModelClient;

/** 冻结账号/模型配置，但在正常请求边界读取后台验证与熔断状态。 */
final class DiscoveredModelClient implements ModelClient {
    private final ModelSettings.Snapshot target;
    private final ModelRuntimeSettings runtime;
    private final HttpClient http;
    private final tools.jackson.databind.ObjectMapper mapper;
    private final Duration timeout;
    private final Duration idleTimeout;
    private final ModelProfile profile;
    private volatile boolean rejected;
    private ModelCapabilityDiscovery.Report rejectedReport;
    private final java.util.Set<String> rejectedProtocols = new java.util.HashSet<>();
    private String fallbackProtocol = "";
    private String appliedPlan;
    private ModelClient applied;

    DiscoveredModelClient(ModelSettings.Snapshot target, ModelRuntimeSettings runtime, HttpClient http,
        tools.jackson.databind.ObjectMapper mapper, Duration timeout) {
        this(target, runtime, http, mapper, timeout, timeout);
    }

    DiscoveredModelClient(ModelSettings.Snapshot target, ModelRuntimeSettings runtime, HttpClient http,
        tools.jackson.databind.ObjectMapper mapper, Duration timeout, Duration idleTimeout) {
        this.idleTimeout = idleTimeout;
        this.target = target;
        this.runtime = runtime;
        this.http = http;
        this.mapper = mapper;
        this.timeout = timeout;
        this.profile = runtime.profile(target);
    }

    @Override
    public synchronized ModelProfile profile() {
        return applied != null ? applied.profile() : profile;
    }

    @Override
    public ModelCapacity capacity() {
        return target.capacity();
    }

    @Override
    public synchronized Set<NativeCapability> nativeCapabilities() {
        ModelCapabilityDiscovery.Report current = runtime.capabilityReport(target);
        if (rejected && current != null && current != rejectedReport
            && ModelCapabilityDiscovery.Report.VERIFIED.equals(current.state())) {
            rejected = false;
            rejectedProtocols.clear();
        }
        return rejected ? Set.of() : runtime.nativeCapabilities(target);
    }

    @Override
    public synchronized boolean disableRejectedNativeTools(Throwable failure) {
        if (!(failure instanceof NativeToolRejectedException refusal)) {
            return false;
        }
        String currentProtocol = applied instanceof AnthropicMessagesModelClient ? ModelProtocols.ANTHROPIC_MESSAGES
            : applied instanceof OpenAiResponsesModelClient ? ModelProtocols.OPENAI_RESPONSES
                : ModelProtocols.CHAT_COMPLETIONS;
        if (refusal.protocolRejected()) {
            if (!rejectedProtocols.add(currentProtocol)) {
                return false;
            }
            fallbackProtocol = List
                .of(ModelProtocols.CHAT_COMPLETIONS, ModelProtocols.ANTHROPIC_MESSAGES, ModelProtocols.OPENAI_RESPONSES)
                .stream().filter(protocol -> !rejectedProtocols.contains(protocol)).findFirst().orElse("");
            if (fallbackProtocol.isEmpty()) {
                return false;
            }
        } else {
            if (rejected) {
                return false;
            }
            fallbackProtocol = currentProtocol;
        }
        rejected = true;
        runtime.rejectNative(target, fallbackProtocol, refusal.protocolRejected());
        rejectedReport = runtime.capabilityReport(target);
        return true;
    }

    @Override
    public boolean disableRejectedCache(Throwable failure) {
        return client().disableRejectedCache(failure);
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
        return client().chat(messages, tools);
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> text,
        Consumer<String> reasoning) {
        return client().chat(messages, tools, text, reasoning);
    }

    private synchronized ModelClient client() {
        nativeCapabilities();
        ModelCapabilityDiscovery.Report report = runtime.capabilityReport(target);
        Set<NativeCapability> capabilities =
            rejected ? Set.of() : report == null ? runtime.nativeCapabilities(target) : report.capabilities();
        String protocol = rejected ? fallbackProtocol : report != null ? report.protocol() : "";
        if (protocol.isBlank()) {
            String mode = runtime.options(target).webSearchMode();
            if (ModelProtocols.OPENAI_RESPONSES.equals(mode) || ModelProtocols.ANTHROPIC_MESSAGES.equals(mode)
                || ModelProtocols.GEMINI_GENERATE_CONTENT.equals(mode)) {
                protocol = mode;
            } else if (runtime.geminiGenerateContent(target)) {
                protocol = ModelProtocols.GEMINI_GENERATE_CONTENT;
            } else if (URI.create(target.endpoint()).getPath().endsWith("/responses")) {
                protocol = ModelProtocols.OPENAI_RESPONSES;
            }
        }
        boolean gemini = ModelProtocols.GEMINI_GENERATE_CONTENT.equals(protocol);
        boolean messages = !gemini && (ModelProtocols.ANTHROPIC_MESSAGES.equals(protocol)
            || (protocol.isBlank() && runtime.anthropicMessages(target)));
        String plan = protocol + ":" + messages + ":" + capabilities;
        if (applied != null && plan.equals(appliedPlan)) {
            return applied;
        }
        URI endpoint = URI.create(target.endpoint());
        ModelCapacity boundCapacity = target.capacity();
        ModelRuntimeSettings.Options runtimeOptions = runtime.options(target);
        if (gemini) {
            String geminiMode = runtimeOptions.thinkingMode() == null || runtimeOptions.thinkingMode().isBlank()
                ? "auto" : runtimeOptions.thinkingMode();
            int geminiBudget =
                runtimeOptions.thinkingBudgetTokens() == null ? 0 : runtimeOptions.thinkingBudgetTokens();
            applied = WireModelClient.gemini(http, mapper, endpoint, target.apiKey(), target.model(), timeout)
                .withProfile(profile).withIdleTimeout(idleTimeout).withCapacity(boundCapacity)
                .withThinking(geminiMode, geminiBudget, runtimeOptions.reasoningEffort());
        } else if (messages) {
            endpoint = ModelCapabilityDiscovery.endpoint(target.endpoint(), ModelProtocols.ANTHROPIC_MESSAGES);
            AnthropicMessagesModelClient.ThinkingConfig thinking =
                resolveAnthropicThinking(target.model(), runtimeOptions);
            applied = new AnthropicMessagesModelClient(http, mapper, endpoint, target.apiKey(), target.model(), timeout,
                profile, capabilities).withIdleTimeout(idleTimeout).withCapacity(boundCapacity).withThinking(thinking);
        } else if (capabilities.contains(NativeCapability.WEB_SEARCH)
            || ModelProtocols.OPENAI_RESPONSES.equals(protocol)) {
            endpoint = ModelCapabilityDiscovery.endpoint(target.endpoint(), ModelProtocols.OPENAI_RESPONSES);
            applied = new OpenAiResponsesModelClient(http, mapper, endpoint, target.apiKey(), target.model(), timeout,
                profile, capabilities).withIdleTimeout(idleTimeout).withCapacity(boundCapacity)
                .withReasoningEffort(resolveOpenAiReasoningEffort(target.model(), runtimeOptions, true));
        } else {
            // 原有自定义聊天完整路径必须原样保留；只替换明确的其他协议后缀。
            if (endpoint.getPath().endsWith("/messages") || endpoint.getPath().endsWith("/responses")) {
                endpoint = ModelCapabilityDiscovery.endpoint(target.endpoint(), ModelProtocols.CHAT_COMPLETIONS);
            }
            applied = new OpenAiCompatibleModelClient(http, mapper, endpoint, target.apiKey(), target.model(), timeout)
                .withProfile(profile).withIdleTimeout(idleTimeout).withCapacity(boundCapacity)
                .withReasoningEffort(resolveOpenAiReasoningEffort(target.model(), runtimeOptions, false));
        }
        appliedPlan = plan;
        return applied;
    }

    static AnthropicMessagesModelClient.ThinkingConfig resolveAnthropicThinking(String model,
        ModelRuntimeSettings.Options options) {
        String mode = options == null || options.thinkingMode() == null ? ""
            : options.thinkingMode().strip().toLowerCase(java.util.Locale.ROOT);
        int budget = options == null || options.thinkingBudgetTokens() == null ? 0 : options.thinkingBudgetTokens();
        String effort = options == null || options.reasoningEffort() == null ? "" : options.reasoningEffort().strip();
        if ("off".equals(mode) || "none".equals(mode)) {
            return AnthropicMessagesModelClient.ThinkingConfig.OFF;
        }
        if ("enabled".equals(mode)) {
            return AnthropicMessagesModelClient.ThinkingConfig.enabled(budget >= 1024 ? budget : 4096);
        }
        if ("adaptive".equals(mode)) {
            return AnthropicMessagesModelClient.ThinkingConfig.adaptive(effort);
        }
        // 未显式配置（auto/空）时按 Anthropic 模型家族自动开启合理思考档位，网关不支持会在 400 自动降级。
        String normalized = normalizeModelName(model);
        if (normalized.matches("claude-(?:opus|sonnet)-(?:4-[6-9]|5)(?:[.-].*)?")) {
            return AnthropicMessagesModelClient.ThinkingConfig.adaptive(effort.isBlank() ? "medium" : effort);
        }
        if (normalized.matches("claude-(?:3-7-sonnet|(?:opus|sonnet)-4|haiku-4-5)(?:[.-].*)?")) {
            return AnthropicMessagesModelClient.ThinkingConfig.enabled(budget >= 1024 ? budget : 4096);
        }
        return AnthropicMessagesModelClient.ThinkingConfig.OFF;
    }

    static String resolveOpenAiReasoningEffort(String model, ModelRuntimeSettings.Options options,
        boolean responsesProtocol) {
        String raw = options == null || options.reasoningEffort() == null ? ""
            : options.reasoningEffort().strip().toLowerCase(java.util.Locale.ROOT);
        if ("off".equals(raw) || "none".equals(raw)) {
            return "";
        }
        if (!raw.isBlank() && !"auto".equals(raw)) {
            return raw;
        }
        String thinkingMode = options == null || options.thinkingMode() == null ? ""
            : options.thinkingMode().strip().toLowerCase(java.util.Locale.ROOT);
        if ("off".equals(thinkingMode) || "none".equals(thinkingMode)) {
            return "";
        }
        String normalized = normalizeModelName(model);
        boolean reasoningFamily = normalized.matches("(?:o[134]|gpt-[56])(?:$|[\\-._].*)");
        return responsesProtocol && reasoningFamily ? "medium" : "";
    }

    private static String normalizeModelName(String model) {
        String normalized = model == null ? "" : model.strip().toLowerCase(java.util.Locale.ROOT);
        int slash = normalized.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < normalized.length()) {
            return normalized.substring(slash + 1);
        }
        return normalized;
    }
}
