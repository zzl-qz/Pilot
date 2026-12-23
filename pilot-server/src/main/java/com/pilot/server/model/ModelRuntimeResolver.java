package com.pilot.server.model;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.pilot.core.model.ModelAdapter;
import com.pilot.core.model.ModelParameterState;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.NativeCapability;
import com.pilot.core.model.ProviderStreamSupport;
import com.pilot.kit.util.Checks;
import com.pilot.server.model.ModelRuntimeSettings.Options;
import com.pilot.server.model.ModelRuntimeSettings.RequestTimeouts;
import com.pilot.server.model.ModelRuntimeSettings.StreamTimeouts;

/**
 * 模型运行时策略与协议解析协作者：负责端点协议识别、原生能力回退、档位规范化与流式超时计算。
 */
final class ModelRuntimeResolver {

    static final List<String> SUPPORTED_COMPACTION_MODES = List.of(ModelProfile.AUTO, ModelProfile.COMPACTION_LOCAL,
        ModelProfile.COMPACTION_SHORT, ModelProfile.COMPACTION_PREFIX); // 前端可选的上下文压缩策略列表

    private static final long MAX_TIMEOUT_SECONDS = 86_400L; // 单次请求与空闲超时上限（24 小时）

    private static final Set<String> ALLOWED_SEARCH_MODES =
        Set.of(ModelProtocols.AUTO, ModelProtocols.LOCAL, ModelProtocols.CHAT_COMPLETIONS,
            ModelProtocols.OPENAI_RESPONSES, ModelProtocols.ANTHROPIC_MESSAGES, ModelProtocols.GEMINI_GENERATE_CONTENT);

    private static final Set<String> DISCOVERY_PROVIDERS = Set.of(ModelProfile.PROVIDER_GENERIC,
        ModelProfile.PROVIDER_OPENAI, ModelProfile.PROVIDER_ANTHROPIC, ModelProfile.PROVIDER_ANTHROPIC_COMPATIBLE);

    private static final Set<String> REASONING_PARAMETER_KEYS = Set.of("thinking", "output_config",
        "output_config.effort", "reasoning", "reasoning.effort", "reasoning_effort", "enable_thinking");

    private static final Pattern OPENAI_RESPONSES_TOOL_MODEL =
        Pattern.compile("(?:gpt-6-sol|gpt-6[.]3-astra|gpt-5[.][23]-codex)(?:-[0-9]{4}-[0-9]{2}-[0-9]{2})?");
    private static final Pattern OPENAI_WEB_SEARCH_MODEL =
        Pattern.compile("(?:gpt-(?:4o(?:-.*)?|4\\.1(?:-.*)?|5(?:[.-].*)?)|o[134].*)");
    private static final Pattern ANTHROPIC_WEB_SEARCH_MODEL =
        Pattern.compile("claude-(?:opus-(?:5-5|5|4-[1-8])|sonnet-(?:5-5|5|4-[5-6])|haiku-4-5|3-7-sonnet)(?:-.*)?");

    private ModelRuntimeResolver() {
    }

    /** 校验搜索/协议策略与厂商端点约束，并解析最终生效的 ModelProfile */
    static ModelProfile resolveProfile(ModelSettings.Snapshot model, Options options) {
        String searchMode = options.webSearchMode() == null ? ModelProtocols.AUTO : options.webSearchMode();
        Checks.isTrue(ALLOWED_SEARCH_MODES.contains(searchMode), "不支持的原生网页搜索策略");

        URI endpoint = URI.create(model.endpoint());
        ModelProfile resolved = ModelProfile.resolve(endpoint, model.model(), options.provider(), options.cacheMode(),
            options.cacheTtl(), options.instructionMessages(), options.streamUsage(), options.compactionMode(),
            options.pricing());

        String host = endpoint.getHost();
        boolean anthropicHost = ModelProfile.HOST_ANTHROPIC.equalsIgnoreCase(host);
        boolean openaiHost = ModelProfile.HOST_OPENAI.equalsIgnoreCase(host);
        Checks.isTrue(
            !(ModelProtocols.OPENAI_RESPONSES.equals(searchMode)
                && (ModelProfile.PROVIDER_ANTHROPIC.equals(resolved.provider()) || anthropicHost)),
            "Anthropic 端点不能使用 OpenAI Responses 协议");
        Checks.isTrue(
            !(ModelProtocols.ANTHROPIC_MESSAGES.equals(searchMode)
                && (ModelProfile.PROVIDER_OPENAI.equals(resolved.provider()) || openaiHost)),
            "OpenAI 端点不能使用 Anthropic Messages 协议");
        return resolved;
    }

    /** 计算后台能力探测提示词，用于在自动模式下收窄优先尝试的协议 */
    static String discoveryHint(ModelSettings.Snapshot model, Options options) {
        String mode = options.webSearchMode();
        if (mode != null && !ModelProtocols.AUTO.equals(mode)) {
            return mode;
        }
        String provider = resolveProfile(model, options).provider();
        if (!DISCOVERY_PROVIDERS.contains(provider)) {
            return ModelProtocols.LOCAL;
        }
        String protocol = endpointProtocol(model);
        if (!protocol.isBlank()) {
            return protocol;
        }
        if (ModelProfile.PROVIDER_ANTHROPIC.equals(provider)) {
            return ModelProtocols.ANTHROPIC_MESSAGES;
        }
        return ModelProtocols.AUTO;
    }

    /** 这些提示意味着无需走后台原生工具探测 */
    static boolean skipsCapabilityDiscovery(String hint) {
        return ModelProtocols.LOCAL.equals(hint) || ModelProtocols.CHAT_COMPLETIONS.equals(hint)
            || ModelProtocols.GEMINI_GENERATE_CONTENT.equals(hint);
    }

    /** 从端点路径后缀推断显式指定的接口协议 */
    static String endpointProtocol(ModelSettings.Snapshot model) {
        String path = stripTrailingSlashes(URI.create(model.endpoint()).getPath());
        if (path.endsWith("/chat/completions")) {
            return ModelProtocols.CHAT_COMPLETIONS;
        }
        if (path.endsWith("/responses")) {
            return ModelProtocols.OPENAI_RESPONSES;
        }
        if (path.endsWith("/messages") || path.endsWith("/anthropic") || path.endsWith("/anthropic/v1")) {
            return ModelProtocols.ANTHROPIC_MESSAGES;
        }
        if (path.contains(":generateContent") || path.contains(":streamGenerateContent")) {
            return ModelProtocols.GEMINI_GENERATE_CONTENT;
        }
        return "";
    }

    /** 综合显式配置、端点路径、探测报告与官方模型目录判定实际线协议 */
    static String resolveProtocol(ModelSettings.Snapshot model, Options options, ModelCapabilityDiscovery.Report report,
        Set<NativeCapability> capabilities) {
        String mode = options.webSearchMode();
        if (mode != null && !ModelProtocols.LOCAL.equals(mode) && !ModelProtocols.AUTO.equals(mode)) {
            return mode;
        }
        String route = endpointProtocol(model);
        if (!route.isBlank()) {
            return route;
        }
        if (report != null && !report.protocol().isBlank()) {
            return report.protocol();
        }
        String provider = resolveProfile(model, options).provider();
        if (ModelProfile.PROVIDER_OPENAI.equals(provider)
            && ModelProfile.HOST_OPENAI.equalsIgnoreCase(URI.create(model.endpoint()).getHost())
            && model.model() != null && OPENAI_RESPONSES_TOOL_MODEL.matcher(model.model()).matches()) {
            return ModelProtocols.OPENAI_RESPONSES;
        }
        if (ModelProfile.PROVIDER_GEMINI.equals(provider)) {
            return ModelProtocols.GEMINI_GENERATE_CONTENT;
        }
        if (ModelProfile.PROVIDER_ANTHROPIC.equals(provider)) {
            return ModelProtocols.ANTHROPIC_MESSAGES;
        }
        return capabilities.contains(NativeCapability.WEB_SEARCH) ? ModelProtocols.OPENAI_RESPONSES
            : ModelProtocols.CHAT_COMPLETIONS;
    }

    /** 未接入后台能力发现服务时的静态兼容能力推断 */
    static Set<NativeCapability> resolveStaticNativeCapabilities(ModelSettings.Snapshot model, Options options) {
        String mode = options.webSearchMode() == null ? ModelProtocols.AUTO : options.webSearchMode();
        if (ModelProtocols.LOCAL.equals(mode)) {
            return Set.of();
        }
        if (ModelProtocols.OPENAI_RESPONSES.equals(mode) || ModelProtocols.ANTHROPIC_MESSAGES.equals(mode)) {
            return Set.of(NativeCapability.WEB_SEARCH);
        }
        if (!ModelProtocols.AUTO.equals(mode)) {
            return Set.of();
        }
        URI endpoint = URI.create(model.endpoint());
        String host = endpoint.getHost() == null ? "" : endpoint.getHost().toLowerCase(Locale.ROOT);
        if (ModelProfile.HOST_OPENAI.equals(host)
            && ModelProfile.PROVIDER_OPENAI.equals(resolveProfile(model, options).provider())
            && model.model() != null && OPENAI_WEB_SEARCH_MODEL.matcher(model.model()).matches()) {
            return Set.of(NativeCapability.WEB_SEARCH);
        }
        if (ModelProfile.HOST_ANTHROPIC.equals(host)
            && ModelProfile.PROVIDER_ANTHROPIC.equals(resolveProfile(model, options).provider())
            && supportsAnthropicWebSearch(model.model())) {
            return Set.of(NativeCapability.WEB_SEARCH);
        }
        return Set.of();
    }

    /** 用户在搜索设置中开启优先使用 Pilot 本地搜索时，屏蔽服务端原生网页搜索能力 */
    static Set<NativeCapability> filterSearchPreference(Set<NativeCapability> resolved,
        SearchPreference searchPreference) {
        if (searchPreference != null && searchPreference.preferPilotSearch()
            && resolved.contains(NativeCapability.WEB_SEARCH)) {
            return resolved.stream().filter(cap -> cap != NativeCapability.WEB_SEARCH)
                .collect(Collectors.toUnmodifiableSet());
        }
        return resolved;
    }

    /** 判断当前端点与策略是否走 Google Gemini GenerateContent 原生协议 */
    static boolean isGeminiGenerateContent(ModelSettings.Snapshot model, Options options) {
        String mode = options.webSearchMode();
        if (ModelProtocols.GEMINI_GENERATE_CONTENT.equals(mode)) {
            return true;
        }
        if (ModelProtocols.OPENAI_RESPONSES.equals(mode) || ModelProtocols.ANTHROPIC_MESSAGES.equals(mode)) {
            return false;
        }
        URI uri = URI.create(model.endpoint());
        String host = uri.getHost();
        String path = uri.getPath() == null ? "" : uri.getPath();
        return ModelProfile.PROVIDER_GEMINI.equals(resolveProfile(model, options).provider())
            || ModelProfile.HOST_GEMINI.equalsIgnoreCase(host) || path.contains(":generateContent")
            || path.contains(":streamGenerateContent");
    }

    /** 判断当前端点与策略是否走 Anthropic Messages 原生协议 */
    static boolean isAnthropicMessages(ModelSettings.Snapshot model, Options options,
        ModelCapabilityDiscovery.Report report) {
        if (report != null && !report.protocol().isBlank()) {
            return ModelProtocols.ANTHROPIC_MESSAGES.equals(report.protocol());
        }
        String mode = options.webSearchMode();
        // 手动选定的协议优先于端点探测，避免官方 Anthropic 主机名覆盖显式选择
        if (ModelProtocols.OPENAI_RESPONSES.equals(mode)) {
            return false;
        }
        if (ModelProtocols.ANTHROPIC_MESSAGES.equals(mode)) {
            return true;
        }
        String host = URI.create(model.endpoint()).getHost();
        return ModelProfile.PROVIDER_ANTHROPIC.equals(resolveProfile(model, options).provider())
            || ModelProfile.HOST_ANTHROPIC.equalsIgnoreCase(host);
    }

    /** 校验并解析单次请求总超时与空闲等待超时 */
    static RequestTimeouts resolveTimeouts(Options options, RequestTimeouts defaults) {
        Checks.isTrue(
            options.timeoutSeconds() == null
                || (options.timeoutSeconds() >= 1 && options.timeoutSeconds() <= MAX_TIMEOUT_SECONDS),
            "单次模型请求总时限必须为 1 至 86400 秒，留空使用服务端默认值");
        Checks.isTrue(
            options.idleTimeoutSeconds() == null
                || (options.idleTimeoutSeconds() >= 0 && options.idleTimeoutSeconds() <= MAX_TIMEOUT_SECONDS),
            "模型无数据等待时限必须为 0 至 86400 秒，0 表示跟随总时限");
        long total = options.timeoutSeconds() == null ? defaults.totalSeconds() : options.timeoutSeconds();
        long idle = options.idleTimeoutSeconds() == null ? defaults.idleSeconds() : options.idleTimeoutSeconds();
        return new RequestTimeouts(total, idle == 0 ? total : Math.min(idle, total));
    }

    /** 按模型推理特性、thinking 模式与 reasoningEffort 解析流式两段超时与心跳上限 */
    static StreamTimeouts resolveStreamTimeouts(ModelSettings.Snapshot model, Options options,
        RequestTimeouts defaults) {
        RequestTimeouts base = resolveTimeouts(options, defaults);
        long total = base.totalSeconds();
        long interEvent = base.idleSeconds();
        if (options.idleTimeoutSeconds() != null) {
            long firstEvent = options.idleTimeoutSeconds() == 0 ? total : Math.min(options.idleTimeoutSeconds(), total);
            long heartbeat =
                Math.min(total, Math.max(firstEvent, ProviderStreamSupport.DEFAULT_HEARTBEAT_LIMIT_SECONDS));
            return new StreamTimeouts(total, firstEvent, interEvent, heartbeat);
        }
        if (defaults.idleSeconds() == 0) {
            return new StreamTimeouts(total, total, total, total);
        }
        String mode = options.thinkingMode() == null ? "" : options.thinkingMode().strip().toLowerCase(Locale.ROOT);
        boolean thinkingActive = "enabled".equals(mode) || "adaptive".equals(mode);
        long modelFloor = ProviderStreamSupport.defaultFirstEventSeconds(model == null ? "" : model.model(),
            requestedEffort(options), thinkingActive);
        long firstEvent = Math.min(total, Math.max(interEvent, modelFloor));
        long heartbeat = Math.min(total, Math.max(firstEvent, ProviderStreamSupport.DEFAULT_HEARTBEAT_LIMIT_SECONDS));
        return new StreamTimeouts(total, firstEvent, interEvent, heartbeat);
    }

    /** 提取显式指定的思考强度或关闭指令 */
    static String requestedEffort(Options options) {
        String raw = options.reasoningEffort();
        if (raw != null && !raw.isBlank() && !"auto".equals(raw)) {
            return raw;
        }
        return "off".equals(options.thinkingMode()) || "none".equals(options.thinkingMode()) ? "off" : "";
    }

    /** 结合实际协议与适配器能力解析展示给前端的生效思考强度 */
    static String effectiveEffort(String model, ModelAdapter adapter, Options options) {
        String wire = adapter.protocol();
        if (ModelProtocols.GEMINI_GENERATE_CONTENT.equals(wire)) {
            if ("off".equals(options.thinkingMode()) || "none".equals(options.thinkingMode())) {
                return "off";
            }
            return adapter.supportedEfforts().isEmpty() ? "auto" : adapter.effectiveEffort();
        }
        if (ModelProtocols.ANTHROPIC_MESSAGES.equals(wire) && !adapter.usesProviderThinking()) {
            var actual = DiscoveredModelClient.resolveAnthropicThinking(model, options);
            if ("enabled".equals(actual.mode())) {
                return "enabled";
            }
            if ("off".equals(actual.mode())) {
                return "off";
            }
            return actual.effort().isBlank() ? "auto" : actual.effort();
        }
        if (ModelProtocols.OPENAI_RESPONSES.equals(wire) && requestedEffort(options).isBlank()
            && ModelProfile.PROVIDER_OPENAI.equals(adapter.provider())) {
            String fallback = DiscoveredModelClient.resolveOpenAiReasoningEffort(model, options, true);
            if (!fallback.isBlank()) {
                return fallback;
            }
        }
        return adapter.effectiveEffort();
    }

    /** 当所选协议仅支持关闭思考时，将显式思考配置规范为 off 后再落盘 */
    static Options normalizeUnsupportedEffort(ModelProfile profile, String modelName, String protocolName,
        Options options) {
        ModelAdapter adapter = new ModelAdapter(profile.provider(), modelName, protocolName, requestedEffort(options));
        if (List.of("off").equals(adapter.supportedEfforts()) && !requestedEffort(options).isBlank()) {
            return new Options(options.provider(), options.cacheMode(), options.cacheTtl(),
                options.instructionMessages(), options.streamUsage(), options.compactionMode(), options.webSearchMode(),
                options.pricing(), options.timeoutSeconds(), options.idleTimeoutSeconds(), "off", null, "off");
        }
        return options;
    }

    /** 生成界面展示用的网页搜索与协议来源说明 */
    static String resolveWebSearchSource(Options options, ModelCapabilityDiscovery.Report report,
        Set<NativeCapability> capabilities, SearchPreference searchPreference) {
        String mode = options.webSearchMode() == null ? ModelProtocols.AUTO : options.webSearchMode();
        String source = switch (mode) {
            case ModelProtocols.LOCAL -> "已手动指定 Pilot 本地搜索";
            case ModelProtocols.CHAT_COMPLETIONS -> "已手动选择 Chat Completions 协议";
            case ModelProtocols.OPENAI_RESPONSES -> "已手动选择 OpenAI Responses 协议";
            case ModelProtocols.ANTHROPIC_MESSAGES -> "已手动选择 Anthropic Messages 协议";
            case ModelProtocols.GEMINI_GENERATE_CONTENT -> "已手动选择 Gemini GenerateContent 协议";
            default -> capabilities.contains(NativeCapability.WEB_SEARCH) ? "按官方端点与模型能力目录自动识别"
                : "原生能力未知或未确认，回退 Pilot 本地搜索";
        };
        if (report != null) {
            source = report.message();
        }
        if (searchPreference != null && searchPreference.preferPilotSearch()) {
            source = "已在「设置 → 搜索」开启优先使用 Pilot 自配置搜索";
        }
        return source;
    }

    /** 将运行期被网关拒绝的缓存/流式参数降级应用到展示视图的 ModelProfile */
    static ModelProfile applyParameterState(ModelProfile profile, ModelParameterState state) {
        ModelProfile resolved = profile;
        if (state.disabled("prompt_cache_key")) {
            resolved = resolved.withCacheKey(false);
        }
        if (state.disabled("cache_control")) {
            resolved = resolved.withCacheMode(ModelProfile.CACHE_NONE);
        }
        if (state.disabled("stream_options")) {
            resolved = resolved.withStreamUsage(false);
        }
        return resolved;
    }

    /** 判断当前路由是否已触发过思考/推理相关参数拒绝 */
    static boolean hasRejectedReasoningParameter(ModelParameterState state) {
        return state.rejected().stream().anyMatch(REASONING_PARAMETER_KEYS::contains);
    }

    private static boolean supportsAnthropicWebSearch(String model) {
        return model != null && ANTHROPIC_WEB_SEARCH_MODEL.matcher(model).matches();
    }

    private static String stripTrailingSlashes(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        int end = path.length();
        while (end > 0 && path.charAt(end - 1) == '/') {
            end--;
        }
        return path.substring(0, end);
    }
}
