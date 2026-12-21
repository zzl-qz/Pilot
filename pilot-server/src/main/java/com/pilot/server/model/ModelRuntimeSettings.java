package com.pilot.server.model;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.model.MeteredModelClient;
import com.pilot.core.model.ModelAdapter;
import com.pilot.core.model.ModelParameterState;
import com.pilot.core.model.ModelPricing;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.NativeCapability;
import com.pilot.core.model.ProviderStreamSupport;
import com.pilot.core.model.ReasoningEnvelope;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.SettingsStore;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

/** 运行选项按端点和模型存储；切换网关不会沿用另一家的价格、专有参数或等待时限。 */
@Component
public final class ModelRuntimeSettings {
    private static final long DEFAULT_TIMEOUT_SECONDS = 900;
    private static final long DEFAULT_IDLE_TIMEOUT_SECONDS = 150;

    public record Options(String provider, String cacheMode, String cacheTtl, Boolean instructionMessages,
        Boolean streamUsage, String compactionMode, String webSearchMode, ModelPricing pricing,
        @JsonDeserialize(using = IntegerSeconds.class) Long timeoutSeconds,
        @JsonDeserialize(using = IntegerSeconds.class) Long idleTimeoutSeconds, String thinkingMode,
        Integer thinkingBudgetTokens, String reasoningEffort) {
        public Options(String provider, String cacheMode, String cacheTtl, Boolean instructionMessages,
            Boolean streamUsage, String compactionMode, String webSearchMode, ModelPricing pricing, Long timeoutSeconds,
            Long idleTimeoutSeconds) {
            this(provider, cacheMode, cacheTtl, instructionMessages, streamUsage, compactionMode, webSearchMode,
                pricing, timeoutSeconds, idleTimeoutSeconds, null, null, null);
        }

        public Options(String provider, String cacheMode, String cacheTtl, Boolean instructionMessages,
            Boolean streamUsage, String compactionMode, String webSearchMode, ModelPricing pricing) {
            this(provider, cacheMode, cacheTtl, instructionMessages, streamUsage, compactionMode, webSearchMode,
                pricing, null, null, null, null, null);
        }

        public Options(String provider, String cacheMode, String cacheTtl, Boolean instructionMessages,
            Boolean streamUsage, String compactionMode, ModelPricing pricing) {
            this(provider, cacheMode, cacheTtl, instructionMessages, streamUsage, compactionMode, ModelProtocols.AUTO,
                pricing);
        }

        public static Options defaults() {
            return new Options(ModelProfile.AUTO, ModelProfile.AUTO, "", null, null, ModelProfile.AUTO,
                ModelProtocols.AUTO, ModelPricing.unknown());
        }
    }

    /** 只约束这两个新字段，避免 JSON 小数被静默截断而改变实际等待行为。 */
    public static final class IntegerSeconds extends ValueDeserializer<Long> {
        @Override
        public Long deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.currentToken() != JsonToken.VALUE_NUMBER_INT) {
                return context.reportInputMismatch(Long.class, "请求时限必须为整数秒，留空请传 null");
            }
            return parser.getLongValue();
        }
    }

    public record RequestTimeouts(long totalSeconds, long idleSeconds) {
    }

    /** 流式两段超时与心跳上限快照：首字 TTFT、首字后帧间空闲及注释心跳总上限。 */
    public record StreamTimeouts(long totalSeconds, long firstEventSeconds, long interEventIdleSeconds,
        long heartbeatLimitSeconds) {
    }

    public record View(String model, String endpoint, Options options, ModelProfile effective,
        Set<String> nativeCapabilities, String webSearchSource, ModelCapabilityDiscovery.Report capabilityDiscovery,
        RequestTimeouts timeoutDefaults, RequestTimeouts timeouts, String effectiveProtocol,
        String effectiveReasoningEffort, Set<String> rejectedParameters, List<String> supportedReasoningEfforts,
        Map<String, String> providerOptions, List<String> supportedCompactionModes) {
    }

    private record RouteParameters(ModelParameterState value, long created) {
    }

    private final Map<String, RouteParameters> routes = new LinkedHashMap<>(16, 0.75f, true);
    private final SettingsStore store;
    private final ModelSettings models;
    private final ObjectMapper mapper;
    private final RequestTimeouts timeoutDefaults;
    private ModelCapabilityDiscovery discovery;
    private SearchPreference searchPreference;

    @org.springframework.beans.factory.annotation.Autowired
    public void setCapabilityDiscovery(ModelCapabilityDiscovery discovery) {
        this.discovery = discovery;
        models.onChange(ignored -> discover());
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSearchPreference(SearchPreference searchPreference) {
        this.searchPreference = searchPreference;
    }

    @jakarta.annotation.PostConstruct
    public void discover() {
        if (discovery != null && models.snapshot().hasApiKey()) {
            capabilityReport(models.snapshot());
        }
    }

    public ModelCapabilityDiscovery.Report capabilityReport(ModelSettings.Snapshot model) {
        return capabilityReport(model, true);
    }

    private ModelCapabilityDiscovery.Report capabilityReport(ModelSettings.Snapshot model, boolean probe) {
        if (discovery == null) {
            return null;
        }
        String hint = discoveryHint(model);
        if (ModelProtocols.LOCAL.equals(hint) || ModelProtocols.CHAT_COMPLETIONS.equals(hint)
            || ModelProtocols.GEMINI_GENERATE_CONTENT.equals(hint)) {
            return null;
        }
        return probe ? discovery.inspect(model, hint) : discovery.cached(model, hint);
    }

    private String discoveryHint(ModelSettings.Snapshot model) {
        String mode = options(model).webSearchMode();
        if (mode != null && !ModelProtocols.AUTO.equals(mode)) {
            return mode;
        }
        String provider = profile(model).provider();
        if (!Set.of(ModelProfile.PROVIDER_GENERIC, ModelProfile.PROVIDER_OPENAI, ModelProfile.PROVIDER_ANTHROPIC,
            ModelProfile.PROVIDER_ANTHROPIC_COMPATIBLE).contains(provider)) {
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

    private static String endpointProtocol(ModelSettings.Snapshot model) {
        String path = URI.create(model.endpoint()).getPath().replaceFirst("/+$", "");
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

    String protocol(ModelSettings.Snapshot model, Options options, ModelCapabilityDiscovery.Report report,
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
        String provider = profile(model, options).provider();
        if (ModelProfile.PROVIDER_OPENAI.equals(provider)
            && ModelProfile.HOST_OPENAI.equalsIgnoreCase(URI.create(model.endpoint()).getHost()) && model.model()
                .matches("(?:gpt-6-sol|gpt-6[.]3-astra|gpt-5[.][23]-codex)(?:-[0-9]{4}-[0-9]{2}-[0-9]{2})?")) {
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

    synchronized ModelParameterState parameters(ModelSettings.Snapshot model, String protocol) {
        String key =
            ReasoningEnvelope.source(URI.create(model.endpoint()), protocol, "", model.model(), model.apiKey());
        long now = System.nanoTime();
        RouteParameters entry = routes.get(key);
        if (entry == null || now - entry.created() >= Duration.ofMinutes(30).toNanos()) {
            entry = new RouteParameters(new ModelParameterState(), now);
            routes.put(key, entry);
            if (routes.size() > 128) {
                routes.remove(routes.keySet().iterator().next());
            }
        }
        return entry.value();
    }

    static String requestedEffort(Options options) {
        String raw = options.reasoningEffort();
        if (raw != null && !raw.isBlank() && !"auto".equals(raw)) {
            return raw;
        }
        return "off".equals(options.thinkingMode()) || "none".equals(options.thinkingMode()) ? "off" : "";
    }

    public boolean rejectNative(ModelSettings.Snapshot model, String protocol, boolean protocolRejected) {
        if (discovery == null || ModelProtocols.LOCAL.equals(options(model).webSearchMode())) {
            return false;
        }
        discovery.reject(model, discoveryHint(model), protocol, protocolRejected);
        return true;
    }

    public ModelRuntimeSettings(SettingsStore store, ModelSettings models, ObjectMapper mapper) {
        this(store, models, mapper, DEFAULT_TIMEOUT_SECONDS, DEFAULT_IDLE_TIMEOUT_SECONDS);
    }

    @Autowired
    public ModelRuntimeSettings(SettingsStore store, ModelSettings models, ObjectMapper mapper,
        @Value("${pilot.model.timeout-seconds:" + DEFAULT_TIMEOUT_SECONDS + "}") long timeoutSeconds,
        @Value("${pilot.model.idle-timeout-seconds:" + DEFAULT_IDLE_TIMEOUT_SECONDS + "}") long idleTimeoutSeconds) {
        Checks.isTrue(timeoutSeconds > 0 && idleTimeoutSeconds >= 0,
            () -> new IllegalArgumentException("模型总超时必须为正数，空闲超时不能为负数"));
        this.store = store;
        this.models = models;
        this.mapper = mapper;
        this.timeoutDefaults = new RequestTimeouts(timeoutSeconds, idleTimeoutSeconds);
    }

    public RequestTimeouts timeouts(ModelSettings.Snapshot model) {
        return timeouts(options(model));
    }

    /** 按模型推理特性、thinking 模式与 reasoningEffort 解析流式两段超时（首字 TTFT / 帧间空闲 / 心跳总上限）。 */
    public StreamTimeouts streamTimeouts(ModelSettings.Snapshot model) {
        Options opts = options(model);
        RequestTimeouts base = timeouts(opts);
        long total = base.totalSeconds();
        long interEvent = base.idleSeconds();
        if (opts.idleTimeoutSeconds() != null) {
            long firstEvent = opts.idleTimeoutSeconds() == 0 ? total : Math.min(opts.idleTimeoutSeconds(), total);
            long heartbeat =
                Math.min(total, Math.max(firstEvent, ProviderStreamSupport.DEFAULT_HEARTBEAT_LIMIT_SECONDS));
            return new StreamTimeouts(total, firstEvent, interEvent, heartbeat);
        }
        if (timeoutDefaults.idleSeconds() == 0) {
            return new StreamTimeouts(total, total, total, total);
        }
        String mode = opts.thinkingMode() == null ? "" : opts.thinkingMode().strip().toLowerCase(Locale.ROOT);
        boolean thinkingActive = "enabled".equals(mode) || "adaptive".equals(mode);
        long modelFloor = ProviderStreamSupport.defaultFirstEventSeconds(model == null ? "" : model.model(),
            requestedEffort(opts), thinkingActive);
        long firstEvent = Math.min(total, Math.max(interEvent, modelFloor));
        long heartbeat = Math.min(total, Math.max(firstEvent, ProviderStreamSupport.DEFAULT_HEARTBEAT_LIMIT_SECONDS));
        return new StreamTimeouts(total, firstEvent, interEvent, heartbeat);
    }

    private RequestTimeouts timeouts(Options options) {
        Checks.isTrue(
            options.timeoutSeconds() == null || (options.timeoutSeconds() >= 1 && options.timeoutSeconds() <= 86400),
            () -> new IllegalArgumentException("单次模型请求总时限必须为 1 至 86400 秒，留空使用服务端默认值"));
        Checks.isTrue(
            options.idleTimeoutSeconds() == null
                || (options.idleTimeoutSeconds() >= 0 && options.idleTimeoutSeconds() <= 86400),
            () -> new IllegalArgumentException("模型无数据等待时限必须为 0 至 86400 秒，0 表示跟随总时限"));
        long total = options.timeoutSeconds() == null ? timeoutDefaults.totalSeconds() : options.timeoutSeconds();
        long idle = options.idleTimeoutSeconds() == null ? timeoutDefaults.idleSeconds() : options.idleTimeoutSeconds();
        return new RequestTimeouts(total, idle == 0 ? total : Math.min(idle, total));
    }

    private static String key(ModelSettings.Snapshot model) {
        return "model.runtime." + MeteredModelClient.hash(model.endpoint().strip() + "\n" + model.model());
    }

    public Options options(ModelSettings.Snapshot model) {
        return store.find(key(model)).map(json -> mapper.readValue(json, Options.class)).orElseGet(Options::defaults);
    }

    public String revision() {
        return store.find(key(models.snapshot())).orElse("");
    }

    public ModelProfile profile(ModelSettings.Snapshot model) {
        return profile(model, options(model));
    }

    /**
     * 生产模式按实际端点后台验证；未知状态保留本地工具，调用不等待探测。
     * 未接入发现服务的嵌入式调用保持静态兼容逻辑。
     */
    public Set<NativeCapability> nativeCapabilities(ModelSettings.Snapshot model) {
        return nativeCapabilities(model, capabilityReport(model));
    }

    private Set<NativeCapability> nativeCapabilities(ModelSettings.Snapshot model,
        ModelCapabilityDiscovery.Report report) {
        Set<NativeCapability> resolved =
            report != null ? report.capabilities() : discovery != null ? Set.of() : resolveNativeCapabilities(model);
        if (searchPreference != null && searchPreference.preferPilotSearch()
            && resolved.contains(NativeCapability.WEB_SEARCH)) {
            return resolved.stream().filter(cap -> cap != NativeCapability.WEB_SEARCH)
                .collect(Collectors.toUnmodifiableSet());
        }
        return resolved;
    }

    private Set<NativeCapability> resolveNativeCapabilities(ModelSettings.Snapshot model) {
        Options options = options(model);
        String mode = options.webSearchMode() == null ? ModelProtocols.AUTO : options.webSearchMode();
        if (ModelProtocols.LOCAL.equals(mode)) {
            return Set.of();
        }
        if (ModelProtocols.OPENAI_RESPONSES.equals(mode)) {
            return Set.of(NativeCapability.WEB_SEARCH);
        }
        if (ModelProtocols.ANTHROPIC_MESSAGES.equals(mode)) {
            return Set.of(NativeCapability.WEB_SEARCH);
        }
        URI endpoint = URI.create(model.endpoint());
        String host = endpoint.getHost() == null ? "" : endpoint.getHost().toLowerCase(Locale.ROOT);
        if (!ModelProtocols.AUTO.equals(mode)) {
            return Set.of();
        }
        if (ModelProfile.HOST_OPENAI.equals(host) && profile(model).provider().equals(ModelProfile.PROVIDER_OPENAI)
            && model.model() != null
            && model.model().matches("(?:gpt-(?:4o(?:-.*)?|4\\.1(?:-.*)?|5(?:[.-].*)?)|o[134].*)")) {
            return Set.of(NativeCapability.WEB_SEARCH);
        }
        if (ModelProfile.HOST_ANTHROPIC.equals(host)
            && profile(model).provider().equals(ModelProfile.PROVIDER_ANTHROPIC)
            && supportsAnthropicWebSearch(model.model())) {
            return Set.of(NativeCapability.WEB_SEARCH);
        }
        return Set.of();
    }

    public boolean geminiGenerateContent(ModelSettings.Snapshot model) {
        String mode = options(model).webSearchMode();
        if (ModelProtocols.GEMINI_GENERATE_CONTENT.equals(mode)) {
            return true;
        }
        if (ModelProtocols.OPENAI_RESPONSES.equals(mode) || ModelProtocols.ANTHROPIC_MESSAGES.equals(mode)) {
            return false;
        }
        URI uri = URI.create(model.endpoint());
        String host = uri.getHost();
        String path = uri.getPath() == null ? "" : uri.getPath();
        return ModelProfile.PROVIDER_GEMINI.equals(profile(model).provider())
            || ModelProfile.HOST_GEMINI.equalsIgnoreCase(host) || path.contains(":generateContent")
            || path.contains(":streamGenerateContent");
    }

    public boolean anthropicMessages(ModelSettings.Snapshot model) {
        ModelCapabilityDiscovery.Report report = capabilityReport(model);
        if (report != null && !report.protocol().isBlank()) {
            return ModelProtocols.ANTHROPIC_MESSAGES.equals(report.protocol());
        }
        String mode = options(model).webSearchMode();
        // 手动选定的协议优先于端点探测，否则官方 Anthropic 主机名会覆盖用户选择的 Responses 协议
        if (ModelProtocols.OPENAI_RESPONSES.equals(mode)) {
            return false;
        }
        if (ModelProtocols.ANTHROPIC_MESSAGES.equals(mode)) {
            return true;
        }
        String host = URI.create(model.endpoint()).getHost();
        return ModelProfile.PROVIDER_ANTHROPIC.equals(profile(model).provider())
            || ModelProfile.HOST_ANTHROPIC.equalsIgnoreCase(host);
    }

    private static boolean supportsAnthropicWebSearch(String model) {
        return model != null
            && model.matches("claude-(?:opus-(?:5-5|5|4-[1-8])|sonnet-(?:5-5|5|4-[5-6])|haiku-4-5|3-7-sonnet)(?:-.*)?");
    }

    public boolean nativeWebSearch(ModelSettings.Snapshot model) {
        return nativeCapabilities(model).contains(NativeCapability.WEB_SEARCH);
    }

    private ModelProfile profile(ModelSettings.Snapshot model, Options options) {
        String searchMode = options.webSearchMode() == null ? ModelProtocols.AUTO : options.webSearchMode();
        Checks.isTrue(
            Set.of(ModelProtocols.AUTO, ModelProtocols.LOCAL, ModelProtocols.CHAT_COMPLETIONS,
                ModelProtocols.OPENAI_RESPONSES, ModelProtocols.ANTHROPIC_MESSAGES,
                ModelProtocols.GEMINI_GENERATE_CONTENT).contains(searchMode),
            () -> new IllegalArgumentException("不支持的原生网页搜索策略"));
        ModelProfile resolved = ModelProfile.resolve(URI.create(model.endpoint()), model.model(), options.provider(),
            options.cacheMode(), options.cacheTtl(), options.instructionMessages(), options.streamUsage(),
            options.compactionMode(), options.pricing());
        String host = URI.create(model.endpoint()).getHost();
        boolean anthropicHost = ModelProfile.HOST_ANTHROPIC.equalsIgnoreCase(host);
        boolean openaiHost = ModelProfile.HOST_OPENAI.equalsIgnoreCase(host);
        Checks.isTrue(
            !(ModelProtocols.OPENAI_RESPONSES.equals(searchMode)
                && (ModelProfile.PROVIDER_ANTHROPIC.equals(resolved.provider()) || anthropicHost)),
            () -> new IllegalArgumentException("Anthropic 端点不能使用 OpenAI Responses 协议"));
        Checks.isTrue(
            !(ModelProtocols.ANTHROPIC_MESSAGES.equals(searchMode)
                && (ModelProfile.PROVIDER_OPENAI.equals(resolved.provider()) || openaiHost)),
            () -> new IllegalArgumentException("OpenAI 端点不能使用 Anthropic Messages 协议"));
        return resolved;
    }

    public View current() {
        ModelSettings.Snapshot model = models.snapshot();
        Options options = options(model);
        ModelCapabilityDiscovery.Report report = capabilityReport(model, false);
        Set<NativeCapability> capabilities = nativeCapabilities(model, report);
        Set<String> names = capabilities.stream().map(Enum::name).collect(Collectors.toUnmodifiableSet());
        String mode = options.webSearchMode() == null ? ModelProtocols.AUTO : options.webSearchMode();
        String source = switch (mode) {
            case ModelProtocols.LOCAL -> "已手动指定 Pilot 本地搜索";
            case ModelProtocols.CHAT_COMPLETIONS -> "已手动选择 Chat Completions 协议";
            case ModelProtocols.OPENAI_RESPONSES -> "已手动选择 OpenAI Responses 协议";
            case ModelProtocols.ANTHROPIC_MESSAGES -> "已手动选择 Anthropic Messages 协议";
            case ModelProtocols.GEMINI_GENERATE_CONTENT -> "已手动选择 Gemini GenerateContent 协议";
            default ->
                capabilities.contains(NativeCapability.WEB_SEARCH) ? "按官方端点与模型能力目录自动识别" : "原生能力未知或未确认，回退 Pilot 本地搜索";
        };
        if (report != null) {
            source = report.message();
        }
        if (searchPreference != null && searchPreference.preferPilotSearch()) {
            source = "已在「设置 → 搜索」开启优先使用 Pilot 自配置搜索";
        }
        String wire = protocol(model, options, report, capabilities);
        var state = parameters(model, wire);
        var resolved = profile(model, options);
        var adapter = new ModelAdapter(resolved.provider(), model.model(), wire, requestedEffort(options));
        if (state.disabled("prompt_cache_key")) {
            resolved = resolved.withCacheKey(false);
        }
        if (state.disabled("cache_control")) {
            resolved = resolved.withCacheMode(ModelProfile.CACHE_NONE);
        }
        if (state.disabled("stream_options")) {
            resolved = resolved.withStreamUsage(false);
        }
        boolean refused = state.rejected().stream().anyMatch(Set.of("thinking", "output_config", "output_config.effort",
            "reasoning", "reasoning.effort", "reasoning_effort", "enable_thinking")::contains);
        String effort = effectiveEffort(model.model(), adapter, options);
        return new View(model.model(), model.endpoint(), options, resolved, names, source, report, timeoutDefaults,
            timeouts(options), wire, refused ? "auto" : effort, state.rejected(),
            refused ? List.of() : adapter.supportedEfforts(), ModelAdapter.providerOptions(), List.of(ModelProfile.AUTO,
                ModelProfile.COMPACTION_LOCAL, ModelProfile.COMPACTION_SHORT, ModelProfile.COMPACTION_PREFIX));
    }

    private static String effectiveEffort(String model, ModelAdapter adapter, Options options) {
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

    public synchronized View update(String expectedModel, String expectedEndpoint, Options options) {
        Checks.isNotNull(options, () -> new IllegalArgumentException("缓存与计价配置不能为空"));
        ModelSettings.Snapshot model = models.snapshot();
        Checks.isTrue(model.model().equals(expectedModel) && model.endpoint().equals(expectedEndpoint),
            () -> new IllegalArgumentException("模型配置已变化，请刷新后再保存计价与缓存设置"));
        var selected = profile(model, options);
        var report = capabilityReport(model, false);
        String protocolName = protocol(model, options, report, report == null ? Set.of() : report.capabilities());
        var adapter = new ModelAdapter(selected.provider(), model.model(), protocolName, requestedEffort(options));
        if (List.of("off").equals(adapter.supportedEfforts()) && !requestedEffort(options).isBlank()) {
            options = new Options(options.provider(), options.cacheMode(), options.cacheTtl(),
                options.instructionMessages(), options.streamUsage(), options.compactionMode(), options.webSearchMode(),
                options.pricing(), options.timeoutSeconds(), options.idleTimeoutSeconds(), "off", null, "off");
        }
        timeouts(options);
        store.save(key(model), mapper.writeValueAsString(options));
        for (String protocol : List.of(ModelProtocols.CHAT_COMPLETIONS, ModelProtocols.OPENAI_RESPONSES,
            ModelProtocols.ANTHROPIC_MESSAGES, ModelProtocols.GEMINI_GENERATE_CONTENT)) {
            routes.remove(
                ReasoningEnvelope.source(URI.create(model.endpoint()), protocol, "", model.model(), model.apiKey()));
        }
        return current();
    }
}
