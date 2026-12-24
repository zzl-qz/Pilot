package com.pilot.server.model;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import com.pilot.core.message.Message;
import com.pilot.core.model.AnthropicMessagesModelClient;
import com.pilot.core.model.ModelAdapter;
import com.pilot.core.model.ModelCapacity;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelParameterState;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.NativeCapability;
import com.pilot.core.model.NativeToolRejectedException;
import com.pilot.core.model.OpenAiCompatibleModelClient;
import com.pilot.core.model.OpenAiResponsesModelClient;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.model.WireModelClient;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.ObjectMapper;

/**
 * 协议感知模型客户端代理：冻结账号与模型配置快照，在请求边界读取后台能力验证与参数熔断状态，
 * 按协议动态装配 Gemini、Anthropic Messages、OpenAI Responses 或 Chat Completions 底层客户端。
 */
class DiscoveredModelClient implements ModelClient {

    private static final List<String> FALLBACK_PROTOCOLS = List.of(ModelProtocols.CHAT_COMPLETIONS,
        ModelProtocols.ANTHROPIC_MESSAGES, ModelProtocols.OPENAI_RESPONSES); // 协议被拒时的候选回退顺序
    private static final Pattern CLAUDE_ADAPTIVE_FAMILY =
        Pattern.compile("claude-(?:opus|sonnet)-(?:4-[6-9]|5)(?:[.-].*)?"); // 默认启用自适应思考的 Claude 模型家族
    private static final Pattern CLAUDE_ENABLED_FAMILY =
        Pattern.compile("claude-(?:3-7-sonnet|(?:opus|sonnet)-4|haiku-4-5)(?:[.-].*)?"); // 默认启用固定预算思考的 Claude 模型家族
    private static final Pattern OPENAI_REASONING_FAMILY =
        Pattern.compile("(?:o[134]|gpt-[56])(?:$|[\\-._].*)"); // Responses 协议下默认开启中档推理的 OpenAI 家族

    private final ModelSettings.Snapshot target; // 冻结的端点、模型与密钥快照
    private final ModelRuntimeSettings runtime; // 运行时选项与协议判定入口
    private final HttpClient http; // 底层 HTTP 客户端
    private final ObjectMapper mapper; // JSON 编解码器
    private final Duration timeout; // 单次请求总超时
    private final Duration idleTimeout; // 流式响应帧间空闲超时
    private final ModelProfile profile; // 初始解析的模型画像
    private final Set<String> rejectedProtocols = new HashSet<>(); // 当前会话已明确被拒的协议路由
    private volatile boolean rejected; // 当前是否因运行时拒绝而临时关闭服务端原生工具
    private ModelCapabilityDiscovery.Report rejectedReport; // 触发运行时拒绝时的能力报告引用
    private String fallbackProtocol = ""; // 运行时拒绝后回退使用的协议
    private String appliedPlan; // 当前缓存客户端对应的协议与能力组合键
    private ModelParameterState appliedParameters; // 当前缓存客户端绑定的参数降级状态
    private ModelClient applied; // 当前缓存的底层协议客户端

    DiscoveredModelClient(ModelSettings.Snapshot target, ModelRuntimeSettings runtime, HttpClient http,
        ObjectMapper mapper, Duration timeout) {
        this(target, runtime, http, mapper, timeout, timeout);
    }

    DiscoveredModelClient(ModelSettings.Snapshot target, ModelRuntimeSettings runtime, HttpClient http,
        ObjectMapper mapper, Duration timeout, Duration idleTimeout) {
        this.target = Checks.isNotNull(target, "target 不能为空");
        this.runtime = Checks.isNotNull(runtime, "runtime 不能为空");
        this.http = Checks.isNotNull(http, "http 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.timeout = Checks.isNotNull(timeout, "timeout 不能为空");
        this.idleTimeout = idleTimeout == null ? timeout : idleTimeout;
        this.profile = runtime.profile(target);
    }

    @Override
    public ModelClient snapshot() {
        return client();
    }

    @Override
    public synchronized ModelProfile profile() {
        return applied != null ? applied.profile() : profile;
    }

    @Override
    public ModelCapacity capacity() {
        return target.capacity();
    }

    /** 服务拒绝过原生工具后，要等新一轮验证通过才能重新启用。 */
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

    /** 分清被拒的是整个协议还是某项工具，前者要换协议，后者可以继续用原协议。 */
    @Override
    public synchronized boolean disableRejectedNativeTools(Throwable failure) {
        if (!(failure instanceof NativeToolRejectedException refusal)) {
            return false;
        }
        String currentProtocol = applied instanceof AnthropicMessagesModelClient ? ModelProtocols.ANTHROPIC_MESSAGES
            : applied instanceof OpenAiResponsesModelClient ? ModelProtocols.OPENAI_RESPONSES
                : ModelProtocols.CHAT_COMPLETIONS;
        // 记住已被拒绝的协议，避免下一次又切回同一个。
        if (refusal.protocolRejected()) {
            if (!rejectedProtocols.add(currentProtocol)) {
                return false;
            }
            fallbackProtocol = FALLBACK_PROTOCOLS.stream().filter(protocol -> !rejectedProtocols.contains(protocol))
                .findFirst().orElse("");
            if (fallbackProtocol.isEmpty()) {
                return false;
            }
        } else {
            if (rejected) {
                return false;
            }
            fallbackProtocol = currentProtocol;
        }
        // 留下被拒时的报告，之后才能辨认哪些结果是重新验证得来的。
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

    /** 解析 Anthropic Messages 协议下的思考配置（显式配置优先，未指定时按模型家族自动推演） */
    static AnthropicMessagesModelClient.ThinkingConfig resolveAnthropicThinking(String model,
        ModelRuntimeSettings.Options options) {
        String mode = options == null || options.thinkingMode() == null ? ""
            : options.thinkingMode().strip().toLowerCase(Locale.ROOT);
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
        // 未显式配置（auto/空）时按 Anthropic 模型家族自动开启合理思考档位，网关不支持会在 400 自动降级
        String normalized = normalizeModelName(model);
        if (CLAUDE_ADAPTIVE_FAMILY.matcher(normalized).matches()) {
            return AnthropicMessagesModelClient.ThinkingConfig.adaptive(effort.isBlank() ? "medium" : effort);
        }
        if (CLAUDE_ENABLED_FAMILY.matcher(normalized).matches()) {
            return AnthropicMessagesModelClient.ThinkingConfig.enabled(budget >= 1024 ? budget : 4096);
        }
        return AnthropicMessagesModelClient.ThinkingConfig.OFF;
    }

    /** 解析 OpenAI Responses 协议下的默认推理力度（显式关闭返回空串） */
    static String resolveOpenAiReasoningEffort(String model, ModelRuntimeSettings.Options options,
        boolean responsesProtocol) {
        String raw = options == null || options.reasoningEffort() == null ? ""
            : options.reasoningEffort().strip().toLowerCase(Locale.ROOT);
        // 明确关掉推理时就不传强度，不能再用自动值补回来。
        if ("off".equals(raw) || "none".equals(raw)) {
            return "";
        }
        if (!raw.isBlank() && !"auto".equals(raw)) {
            return raw;
        }
        String thinkingMode = options == null || options.thinkingMode() == null ? ""
            : options.thinkingMode().strip().toLowerCase(Locale.ROOT);
        if ("off".equals(thinkingMode) || "none".equals(thinkingMode)) {
            return "";
        }
        // 自动模式只给指定模型系列的 Responses 请求补默认强度。
        String normalized = normalizeModelName(model);
        boolean reasoningFamily = OPENAI_REASONING_FAMILY.matcher(normalized).matches();
        return responsesProtocol && reasoningFamily ? "medium" : "";
    }

    /** 根据最新的能力和参数决定能否复用上次的客户端。 */
    private synchronized ModelClient client() {
        Set<NativeCapability> capabilities = nativeCapabilities();
        ModelCapabilityDiscovery.Report report = runtime.capabilityReport(target);
        ModelRuntimeSettings.Options runtimeOptions = runtime.options(target);
        // 服务端明确拒绝过的能力优先按回退方案处理。
        String protocol = rejected ? fallbackProtocol : runtime.protocol(target, runtimeOptions, report, capabilities);
        ModelParameterState parameters = runtime.parameters(target, protocol);
        String plan = protocol + ":" + capabilities;
        // 协议一样也要看参数对象是否已经换过，避免沿用旧设置。
        if (applied != null && plan.equals(appliedPlan) && parameters == appliedParameters) {
            return applied;
        }
        applied = buildClient(protocol, runtimeOptions, capabilities, parameters);
        appliedParameters = parameters;
        appliedPlan = plan;
        return applied;
    }

    /** 把同一套模型设置换成各家接口实际接受的地址、思考参数和工具声明。 */
    private ModelClient buildClient(String protocol, ModelRuntimeSettings.Options runtimeOptions,
        Set<NativeCapability> capabilities, ModelParameterState parameters) {
        URI endpoint = URI.create(target.endpoint());
        ModelCapacity boundCapacity = target.capacity();
        ModelProfile resolvedProfile = runtime.profile(target);
        String requested = ModelRuntimeSettings.requestedEffort(runtimeOptions);

        if (ModelProtocols.GEMINI_GENERATE_CONTENT.equals(protocol)) {
            String geminiMode = runtimeOptions.thinkingMode() == null || runtimeOptions.thinkingMode().isBlank()
                ? "auto" : runtimeOptions.thinkingMode();
            int geminiBudget =
                runtimeOptions.thinkingBudgetTokens() == null ? 0 : runtimeOptions.thinkingBudgetTokens();
            return WireModelClient.gemini(http, mapper, endpoint, target.apiKey(), target.model(), timeout)
                .withProfile(resolvedProfile).withIdleTimeout(idleTimeout).withCapacity(boundCapacity)
                .withThinking(geminiMode, geminiBudget, runtimeOptions.reasoningEffort());
        }
        if (ModelProtocols.ANTHROPIC_MESSAGES.equals(protocol)) {
            endpoint = ModelCapabilityDiscovery.endpoint(target.endpoint(), ModelProtocols.ANTHROPIC_MESSAGES);
            AnthropicMessagesModelClient.ThinkingConfig thinking =
                ModelAdapter.usesProviderThinking(resolvedProfile.provider())
                    ? AnthropicMessagesModelClient.ThinkingConfig.OFF
                    : resolveAnthropicThinking(target.model(), runtimeOptions);
            return new AnthropicMessagesModelClient(http, mapper, endpoint, target.apiKey(), target.model(), timeout,
                resolvedProfile, capabilities).withIdleTimeout(idleTimeout).withCapacity(boundCapacity)
                .withThinking(thinking).withReasoningEffort(requested).withParameterState(parameters);
        }
        if (ModelProtocols.OPENAI_RESPONSES.equals(protocol)) {
            endpoint = ModelCapabilityDiscovery.endpoint(target.endpoint(), ModelProtocols.OPENAI_RESPONSES);
            String effort = requested.isBlank() && ModelProfile.PROVIDER_OPENAI.equals(resolvedProfile.provider())
                ? resolveOpenAiReasoningEffort(target.model(), runtimeOptions, true) : requested;
            return new OpenAiResponsesModelClient(http, mapper, endpoint, target.apiKey(), target.model(), timeout,
                resolvedProfile, capabilities).withIdleTimeout(idleTimeout).withCapacity(boundCapacity)
                .withParameterState(parameters).withReasoningEffort(effort);
        }
        // 原有自定义聊天完整路径必须原样保留，只替换明确的其他协议后缀
        String endpointPath = endpoint.getPath() == null ? "" : endpoint.getPath();
        if (endpointPath.endsWith("/messages") || endpointPath.endsWith("/responses")) {
            endpoint = ModelCapabilityDiscovery.endpoint(target.endpoint(), ModelProtocols.CHAT_COMPLETIONS);
        }
        return new OpenAiCompatibleModelClient(http, mapper, endpoint, target.apiKey(), target.model(), timeout)
            .withProfile(resolvedProfile).withIdleTimeout(idleTimeout).withCapacity(boundCapacity)
            .withParameterState(parameters).withReasoningEffort(requested);
    }

    /** 比对模型系列前去掉提供商前缀，兼容带斜杠的模型名。 */
    private static String normalizeModelName(String model) {
        String normalized = model == null ? "" : model.strip().toLowerCase(Locale.ROOT);
        int slash = normalized.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < normalized.length()) {
            return normalized.substring(slash + 1);
        }
        return normalized;
    }
}
