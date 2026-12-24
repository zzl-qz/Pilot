package com.pilot.server.model;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.model.MeteredModelClient;
import com.pilot.core.model.ModelAdapter;
import com.pilot.core.model.ModelParameterState;
import com.pilot.core.model.ModelPricing;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.NativeCapability;
import com.pilot.core.model.ReasoningEnvelope;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.SettingsStore;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import lombok.Getter;

/**
 * 模型运行时设置：按端点和模型隔离存储计价、缓存、协议、思考档位与超时配置，避免切换网关时误沿用另一家参数。
 */
@Component
public class ModelRuntimeSettings {

    private static final long DEFAULT_TIMEOUT_SECONDS = 900L; // 单次模型请求默认总超时（秒）
    private static final long DEFAULT_IDLE_TIMEOUT_SECONDS = 150L; // 单次模型请求默认无数据空闲超时（秒）
    private static final long ROUTE_TTL_NANOS = Duration.ofMinutes(30).toNanos(); // 单路由参数拒绝状态有效期
    private static final int MAX_ROUTE_CACHE = 128; // 单路由参数状态 LRU 上限
    private static final List<String> ALL_PROTOCOLS = List.of(ModelProtocols.CHAT_COMPLETIONS,
        ModelProtocols.OPENAI_RESPONSES, ModelProtocols.ANTHROPIC_MESSAGES, ModelProtocols.GEMINI_GENERATE_CONTENT);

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

    /** 仅约束超时秒数字段，避免 JSON 小数被静默截断而改变实际等待行为 */
    public static class IntegerSeconds extends ValueDeserializer<Long> {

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

    /** 流式两段超时与心跳上限快照：首字 TTFT、首字后帧间空闲及注释心跳总上限 */
    public record StreamTimeouts(long totalSeconds, long firstEventSeconds, long interEventIdleSeconds,
        long heartbeatLimitSeconds) {
    }

    public record View(String model, String endpoint, Options options, ModelProfile effective,
        Set<String> nativeCapabilities, String webSearchSource, ModelCapabilityDiscovery.Report capabilityDiscovery,
        RequestTimeouts timeoutDefaults, RequestTimeouts timeouts, String effectiveProtocol,
        String effectiveReasoningEffort, Set<String> rejectedParameters, List<String> supportedReasoningEfforts,
        Map<String, String> providerOptions, List<String> supportedCompactionModes) {
    }

    private final Map<String, RouteParameters> routes = new LinkedHashMap<>(16, 0.75f, true); // 路由级参数拒绝缓存
    private final SettingsStore store; // 持久化设置存储
    private final ModelSettings models; // 当前生效模型配置
    private final ObjectMapper mapper; // 运行时选项 JSON 编解码器
    private final RequestTimeouts timeoutDefaults; // 服务端默认请求超时上限
    private ModelCapabilityDiscovery discovery; // 后台能力探测服务（可选注入）
    private SearchPreference searchPreference; // 搜索偏好回调（可选注入）

    public ModelRuntimeSettings(SettingsStore store, ModelSettings models, ObjectMapper mapper) {
        this(store, models, mapper, DEFAULT_TIMEOUT_SECONDS, DEFAULT_IDLE_TIMEOUT_SECONDS);
    }

    @Autowired
    public ModelRuntimeSettings(SettingsStore store, ModelSettings models, ObjectMapper mapper,
        @Value("${pilot.model.timeout-seconds:" + DEFAULT_TIMEOUT_SECONDS + "}") long timeoutSeconds,
        @Value("${pilot.model.idle-timeout-seconds:" + DEFAULT_IDLE_TIMEOUT_SECONDS + "}") long idleTimeoutSeconds) {
        this.store = Checks.isNotNull(store, "SettingsStore 不能为空");
        this.models = Checks.isNotNull(models, "ModelSettings 不能为空");
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        Checks.isTrue(timeoutSeconds > 0 && idleTimeoutSeconds >= 0, "模型总超时必须为正数，空闲超时不能为负数");
        this.timeoutDefaults = new RequestTimeouts(timeoutSeconds, idleTimeoutSeconds);
    }

    @Autowired
    public void setCapabilityDiscovery(ModelCapabilityDiscovery discovery) {
        this.discovery = discovery;
        models.onChange(ignored -> discover());
    }

    @Autowired(required = false)
    public void setSearchPreference(SearchPreference searchPreference) {
        this.searchPreference = searchPreference;
    }

    @PostConstruct
    public void discover() {
        if (discovery != null && models.snapshot().hasApiKey()) {
            capabilityReport(models.snapshot());
        }
    }

    public ModelCapabilityDiscovery.Report capabilityReport(ModelSettings.Snapshot model) {
        return capabilityReport(model, true);
    }

    String protocol(ModelSettings.Snapshot model, Options options, ModelCapabilityDiscovery.Report report,
        Set<NativeCapability> capabilities) {
        return ModelRuntimeResolver.resolveProtocol(model, options, report, capabilities);
    }

    /** 同一模型走不同协议可能接受不同参数，拒绝记录按连接分别保留一段时间。 */
    synchronized ModelParameterState parameters(ModelSettings.Snapshot model, String protocol) {
        String key =
            ReasoningEnvelope.source(URI.create(model.endpoint()), protocol, "", model.model(), model.apiKey());
        long now = System.nanoTime();
        RouteParameters entry = routes.get(key);
        if (entry != null && now - entry.getCreated() < ROUTE_TTL_NANOS) return entry.getValue();
        entry = new RouteParameters(new ModelParameterState(), now);
        routes.put(key, entry);
        if (routes.size() > MAX_ROUTE_CACHE) routes.remove(routes.keySet().iterator().next());
        return entry.getValue();
    }

    static String requestedEffort(Options options) {
        return ModelRuntimeResolver.requestedEffort(options);
    }

    /** 把真实调用遇到的拒绝记到对应的探测结果里，手动选本地工具时不用记。 */
    public boolean rejectNative(ModelSettings.Snapshot model, String protocol, boolean protocolRejected) {
        Options currentOptions = options(model);
        if (discovery == null || ModelProtocols.LOCAL.equals(currentOptions.webSearchMode())) {
            return false;
        }
        discovery.reject(model, ModelRuntimeResolver.discoveryHint(model, currentOptions), protocol, protocolRejected);
        return true;
    }

    public RequestTimeouts timeouts(ModelSettings.Snapshot model) {
        return ModelRuntimeResolver.resolveTimeouts(options(model), timeoutDefaults);
    }

    /** 按模型推理特性、thinking 模式与 reasoningEffort 解析流式两段超时与心跳上限 */
    public StreamTimeouts streamTimeouts(ModelSettings.Snapshot model) {
        return ModelRuntimeResolver.resolveStreamTimeouts(model, options(model), timeoutDefaults);
    }

    public Options options(ModelSettings.Snapshot model) {
        return store.find(key(model)).map(json -> mapper.readValue(json, Options.class)).orElseGet(Options::defaults);
    }

    public String revision() {
        return store.find(key(models.snapshot())).orElse("");
    }

    public ModelProfile profile(ModelSettings.Snapshot model) {
        return ModelRuntimeResolver.resolveProfile(model, options(model));
    }

    /** 生产模式按实际端点后台验证，未知状态回退本地工具；未接入发现服务的嵌入式调用保持静态兼容 */
    public Set<NativeCapability> nativeCapabilities(ModelSettings.Snapshot model) {
        return nativeCapabilities(model, options(model), capabilityReport(model));
    }

    public boolean geminiGenerateContent(ModelSettings.Snapshot model) {
        return ModelRuntimeResolver.isGeminiGenerateContent(model, options(model));
    }

    public boolean anthropicMessages(ModelSettings.Snapshot model) {
        return ModelRuntimeResolver.isAnthropicMessages(model, options(model), capabilityReport(model));
    }

    public boolean nativeWebSearch(ModelSettings.Snapshot model) {
        return nativeCapabilities(model).contains(NativeCapability.WEB_SEARCH);
    }

    /** 组装当前模型的完整运行时只读视图 */
    public View current() {
        ModelSettings.Snapshot model = models.snapshot();
        Options options = options(model);
        ModelCapabilityDiscovery.Report report = capabilityReport(model, false);
        Set<NativeCapability> capabilities = nativeCapabilities(model, options, report);
        Set<String> capabilityNames = capabilities.stream().map(Enum::name).collect(Collectors.toUnmodifiableSet());
        String source = ModelRuntimeResolver.resolveWebSearchSource(options, report, capabilities, searchPreference);
        // 先确定这次实际使用的接口，再查它曾拒绝过哪些参数。
        String wire = protocol(model, options, report, capabilities);
        ModelParameterState state = parameters(model, wire);

        ModelProfile resolved =
            ModelRuntimeResolver.applyParameterState(ModelRuntimeResolver.resolveProfile(model, options), state);
        ModelAdapter adapter = new ModelAdapter(resolved.provider(), model.model(), wire, requestedEffort(options));
        // 服务拒绝过推理参数时，不再向页面提供实际发不出去的选项。
        boolean refused = ModelRuntimeResolver.hasRejectedReasoningParameter(state);
        String effort = ModelRuntimeResolver.effectiveEffort(model.model(), adapter, options);
        return new View(model.model(), model.endpoint(), options, resolved, capabilityNames, source, report,
            timeoutDefaults, ModelRuntimeResolver.resolveTimeouts(options, timeoutDefaults), wire,
            refused ? "auto" : effort, state.rejected(), refused ? List.of() : adapter.supportedEfforts(),
            ModelAdapter.providerOptions(), ModelRuntimeResolver.SUPPORTED_COMPACTION_MODES);
    }

    /** 校验乐观锁、协议约束与超时边界后持久化运行时设置，并清空该路由的参数拒绝缓存 */
    public synchronized View update(String expectedModel, String expectedEndpoint, Options options) {
        Checks.isNotNull(options, "缓存与计价配置不能为空");
        ModelSettings.Snapshot model = models.snapshot();
        // 防止旧设置页把上一份模型的价格和缓存设置写给刚切换的新模型。
        Checks.isTrue(model.model().equals(expectedModel) && model.endpoint().equals(expectedEndpoint),
            "模型配置已变化，请刷新后再保存计价与缓存设置");

        ModelProfile selected = ModelRuntimeResolver.resolveProfile(model, options);
        ModelCapabilityDiscovery.Report report = capabilityReport(model, false);
        String protocolName = protocol(model, options, report, report == null ? Set.of() : report.capabilities());
        Options normalized =
            ModelRuntimeResolver.normalizeUnsupportedEffort(selected, model.model(), protocolName, options);
        ModelRuntimeResolver.resolveTimeouts(normalized, timeoutDefaults);

        // 保存后清掉旧参数记录，让下一次请求按新设置重新判断。
        store.save(key(model), mapper.writeValueAsString(normalized));
        invalidateRouteParameters(model);
        return current();
    }

    /** 读取设置时可以只看已有结果，需要验证时才发起网络请求。 */
    private ModelCapabilityDiscovery.Report capabilityReport(ModelSettings.Snapshot model, boolean probe) {
        if (discovery == null) {
            return null;
        }
        String hint = ModelRuntimeResolver.discoveryHint(model, options(model));
        if (ModelRuntimeResolver.skipsCapabilityDiscovery(hint)) {
            return null;
        }
        return probe ? discovery.inspect(model, hint) : discovery.cached(model, hint);
    }

    private Set<NativeCapability> nativeCapabilities(ModelSettings.Snapshot model, Options options,
        ModelCapabilityDiscovery.Report report) {
        Set<NativeCapability> resolved = report != null ? report.capabilities()
            : discovery != null ? Set.of() : ModelRuntimeResolver.resolveStaticNativeCapabilities(model, options);
        return ModelRuntimeResolver.filterSearchPreference(resolved, searchPreference);
    }

    /** 模型可能用过多种协议，重设时把各个协议记住的请求参数一起清掉。 */
    private void invalidateRouteParameters(ModelSettings.Snapshot model) {
        URI endpoint = URI.create(model.endpoint());
        for (String protocol : ALL_PROTOCOLS) {
            routes.remove(ReasoningEnvelope.source(endpoint, protocol, "", model.model(), model.apiKey()));
        }
    }

    private static String key(ModelSettings.Snapshot model) {
        return "model.runtime." + MeteredModelClient.hash(model.endpoint().strip() + "\n" + model.model());
    }

    @Getter
    private static class RouteParameters {
        private final ModelParameterState value; // 单路由参数拒绝状态
        private final long created; // 缓存建立时的单调时钟（纳秒）

        RouteParameters(ModelParameterState value, long created) {
            this.value = value;
            this.created = created;
        }
    }
}
