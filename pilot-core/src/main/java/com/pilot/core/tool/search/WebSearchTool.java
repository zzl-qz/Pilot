package com.pilot.core.tool.search;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.search.WebSearchModels.ProviderOutcome;
import com.pilot.core.tool.search.WebSearchModels.SearchHit;
import com.pilot.core.tool.search.WebSearchModels.SearchRequest;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ArgsBinder;
import com.pilot.kit.tool.ArgsBindingException;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;
import lombok.Getter;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 只读联网搜索工具
 * <p>
 * 支持多提供商故障转移（博查 / Tavily / Brave / Serper / Exa / 本机或自建 SearXNG）
 * 以及免密钥官方公开只读 API 兜底（Wikipedia / GitHub / StackOverflow / HackerNews / arXiv / OpenAlex）。
 */
@ToolMeta(name = ToolNames.WEB_SEARCH, parallelSafe = true)
public class WebSearchTool extends BoundTool.ParallelReadOnly<WebSearchTool.Args> {

    public record Args(
            @Param(desc = "搜索关键词，尽量具体明确") String query,
            @Param(desc = "返回结果数量，1 到 15，默认 8", required = false) Integer count,
            @Param(desc = "搜索分类：general（综合）、news（新闻）、it（技术/代码）、science（学术）", required = false,
                    enumValues = {"general", "news", "it", "science"}) String category,
            @Param(desc = "时间范围过滤：day、week、month 或 year", required = false,
                    enumValues = {"day", "week", "month", "year"}) String time_range,
            @Param(desc = "语言偏好：zh（中文）、en（英文）或 all", required = false,
                    enumValues = {"zh", "en", "all"}) String language,
            @Param(desc = "限定站点域名，例如 docs.spring.io 或 github.com", required = false) String site,
            @Param(desc = "结果页码，1 到 5，默认 1", required = false) Integer page) {
    }

    /**
     * 结构化执行报告，供工具输出格式化与设置页实时测试接口共用
     */
    public record SearchReport(
            boolean ok,
            String sourceId,
            String sourceLabel,
            List<String> triedSources,
            List<SearchHit> hits,
            List<String> answers,
            List<String> infoboxes,
            List<String> suggestions,
            List<String> warnings,
            String error,
            String formattedText,
            long elapsedMs) {
    }

    public static final URI DEFAULT_ENDPOINT = WebSearchConfig.DEFAULT_ENDPOINT; // 默认本机 SearXNG 地址
    public static final Duration DEFAULT_TIMEOUT = WebSearchConfig.DEFAULT_TIMEOUT; // 默认单次搜索超时

    private static final Duration COOLDOWN_DURATION = Duration.ofSeconds(45); // 硬失败后的短时熔断冷却时长
    private static final int MAX_COOLDOWN_ENTRIES = 64; // 冷却表容量上限

    private final Supplier<HttpClient> clientSupplier; // 动态 HTTP 客户端提供器（支持代理热切换）
    private final ObjectMapper mapper; // JSON 编解码器
    private final Supplier<WebSearchConfig> configSupplier; // 动态搜索配置提供器
    private final ConcurrentHashMap<String, CooldownEntry> cooldowns = new ConcurrentHashMap<>(); // 提供商短时冷却表

    public WebSearchTool(HttpClient client, ObjectMapper mapper) {
        this(client, mapper, DEFAULT_ENDPOINT);
    }

    public WebSearchTool(HttpClient client, ObjectMapper mapper, URI endpoint) {
        this(client, mapper, endpoint, DEFAULT_TIMEOUT);
    }

    public WebSearchTool(HttpClient client, ObjectMapper mapper, URI endpoint, Duration timeout) {
        this(client, mapper, WebSearchConfig.searxngOnly(endpoint, Checks.isNotNull(timeout, "搜索请求超时不能为空")));
    }

    public WebSearchTool(HttpClient client, ObjectMapper mapper, WebSearchConfig config) {
        this(() -> Checks.isNotNull(client, "HTTP 客户端不能为空"), mapper,
                () -> Checks.isNotNull(config, "搜索配置不能为空"));
    }

    public WebSearchTool(HttpClient client, ObjectMapper mapper, Supplier<WebSearchConfig> configSupplier) {
        this(() -> Checks.isNotNull(client, "HTTP 客户端不能为空"), mapper, configSupplier);
    }

    public WebSearchTool(Supplier<HttpClient> clientSupplier, ObjectMapper mapper,
            Supplier<WebSearchConfig> configSupplier) {
        super(Args.class);
        this.clientSupplier = Checks.isNotNull(clientSupplier, "HTTP 客户端提供器不能为空");
        this.mapper = mapper;
        this.configSupplier = Checks.isNotNull(configSupplier, "搜索配置提供器不能为空");
    }

    @Override
    public String execute(Args args) {
        return executeDetailed(args, false).formattedText();
    }

    public SearchReport executeDetailed(Map<String, Object> args) {
        return executeDetailed(args, false);
    }

    public SearchReport executeDetailed(Map<String, Object> args, boolean bypassCooldown) {
        try {
            return executeDetailed(ArgsBinder.bind(Args.class, args), bypassCooldown);
        } catch (ArgsBindingException e) {
            return failure(e.getMessage());
        }
    }

    private SearchReport executeDetailed(Args args, boolean bypassCooldown) {
        long startNanos = System.nanoTime();
        String query = args == null ? null : args.query();
        if (query == null || query.isBlank()) {
            return new SearchReport(false, "", "", List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                    "缺少参数 query", "ERROR: 缺少参数 query", elapsedMs(startNanos));
        }

        int count = args.count() == null ? WebSearchModels.DEFAULT_COUNT : args.count();
        int page = args.page() == null ? 1 : args.page();
        SearchRequest request = new SearchRequest(
                query, count, args.category(), args.time_range(), args.language(), args.site(), page);
        WebSearchConfig config = Checks.isNotNull(configSupplier.get(), "搜索配置不能为空");
        HttpClient client = Checks.isNotNull(clientSupplier.get(), "HTTP 客户端不能为空");

        List<WebSearchProvider> plan = buildExecutionPlan(config);
        List<String> tried = new ArrayList<>();
        List<ProviderOutcome> failedOrEmpty = new ArrayList<>();

        // 按执行计划逐个尝试搜索源，支持短时冷却跳过、主源补齐与自动回退
        try {
            SearchReport report = executePlan(
                    client, config, request, plan, bypassCooldown, tried, failedOrEmpty, startNanos);
            if (report != null) return report;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new SearchReport(false, "", "", List.copyOf(tried), List.of(), List.of(), List.of(), List.of(),
                    List.of(), "搜索请求被中断", "ERROR: 搜索请求被中断", elapsedMs(startNanos));
        }

        return WebSearchFormatter.buildNoResultReport(plan, tried, failedOrEmpty, config, elapsedMs(startNanos));
    }

    private SearchReport executePlan(HttpClient client, WebSearchConfig config, SearchRequest request,
            List<WebSearchProvider> plan, boolean bypassCooldown, List<String> tried,
            List<ProviderOutcome> failedOrEmpty, long startNanos) throws InterruptedException {
        for (int i = 0; i < plan.size(); i++) {
            WebSearchProvider current = plan.get(i);
            String fp = config.fingerprintFor(current);
            CooldownEntry cooling = !bypassCooldown && hasActiveFallback(plan, i, config) ? activeCooldown(fp) : null;
            if (cooling != null) {
                failedOrEmpty.add(ProviderOutcome.failure(current.id(), current.label(),
                        "短时冷却中（" + cooling.getReason() + "），已自动跳过", false, false));
                continue;
            }

            tried.add(current.id());
            ProviderOutcome outcome = WebSearchClients.execute(client, mapper, config, current, request);
            if (outcome.hasContent()) {
                cooldowns.remove(fp);
                return buildSuccessReport(
                        client, config, current, outcome, request, plan, i, tried, failedOrEmpty, startNanos);
            }
            if (!bypassCooldown && outcome.hardFailure() && outcome.error() != null) recordCooldown(fp, outcome.error());
            failedOrEmpty.add(outcome);
        }
        return null;
    }

    private SearchReport buildSuccessReport(HttpClient client, WebSearchConfig config, WebSearchProvider current,
            ProviderOutcome outcome, SearchRequest request, List<WebSearchProvider> plan, int index,
            List<String> tried, List<ProviderOutcome> failedOrEmpty, long startNanos) throws InterruptedException {
        ProviderOutcome merged = supplementWithPublicIfNeeded(
                client, config, current, outcome, request, plan, index, tried);
        boolean augmented = merged != outcome;
        outcome = merged;

        List<String> warnings = new ArrayList<>();
        if (!failedOrEmpty.isEmpty()) {
            warnings.add(WebSearchFormatter.buildFallbackNotice(outcome.sourceLabel(), failedOrEmpty));
        }
        warnings.addAll(outcome.warnings());
        String text = WebSearchFormatter.formatSuccess(outcome, warnings, !failedOrEmpty.isEmpty() && !augmented);
        return new SearchReport(true, outcome.sourceId(), outcome.sourceLabel(), List.copyOf(tried),
                outcome.hits(), outcome.answers(), outcome.infoboxes(), outcome.suggestions(),
                List.copyOf(warnings), null, text, elapsedMs(startNanos));
    }

    private ProviderOutcome supplementWithPublicIfNeeded(HttpClient client, WebSearchConfig config,
            WebSearchProvider current, ProviderOutcome outcome, SearchRequest request, List<WebSearchProvider> plan,
            int index, List<String> tried) throws InterruptedException {
        if (!shouldSupplementWithPublic(current, config, outcome, request, plan, index)) return outcome;
        tried.add(WebSearchProvider.PUBLIC.id());
        ProviderOutcome supplement = WebSearchClients.execute(
                client, mapper, config, WebSearchProvider.PUBLIC, request);
        return supplement.hits().isEmpty() ? outcome : mergeSupplementalOutcome(outcome, supplement, request);
    }

    private static boolean shouldSupplementWithPublic(WebSearchProvider current, WebSearchConfig config,
            ProviderOutcome outcome, SearchRequest request, List<WebSearchProvider> plan, int index) {
        return current == WebSearchProvider.SEARXNG
                && config.fallbackEnabled()
                && outcome.hits().size() < Math.min(3, request.count())
                && index + 1 < plan.size()
                && plan.get(index + 1) == WebSearchProvider.PUBLIC;
    }

    private boolean hasActiveFallback(List<WebSearchProvider> plan, int index, WebSearchConfig config) {
        for (int j = index + 1; j < plan.size(); j++) {
            if (activeCooldown(config.fingerprintFor(plan.get(j))) == null) {
                return true;
            }
        }
        return false;
    }

    private CooldownEntry activeCooldown(String fingerprint) {
        CooldownEntry entry = cooldowns.get(fingerprint);
        if (entry == null) {
            return null;
        }
        if (System.nanoTime() >= entry.getExpiresAtNanos()) {
            cooldowns.remove(fingerprint, entry);
            return null;
        }
        return entry;
    }

    private void recordCooldown(String fingerprint, String reason) {
        evictCooldownsIfFull();
        cooldowns.put(fingerprint, new CooldownEntry(System.nanoTime() + COOLDOWN_DURATION.toNanos(), reason));
    }

    private void evictCooldownsIfFull() {
        if (cooldowns.size() < MAX_COOLDOWN_ENTRIES) return;
        long now = System.nanoTime();
        cooldowns.entrySet().removeIf(e -> now >= e.getValue().getExpiresAtNanos());
        if (cooldowns.size() >= MAX_COOLDOWN_ENTRIES) cooldowns.clear();
    }

    private static ProviderOutcome mergeSupplementalOutcome(ProviderOutcome primary, ProviderOutcome supplement,
            SearchRequest request) {
        List<SearchHit> combined = new ArrayList<>(primary.hits().size() + supplement.hits().size());
        combined.addAll(primary.hits());
        combined.addAll(supplement.hits());
        List<SearchHit> merged = WebSearchModels.deduplicateAndRank(
                combined, request.count(), request.query(), request.site());
        List<String> warnings = new ArrayList<>(primary.warnings());
        warnings.add("主源命中偏少，已合并公开只读知识源结果补齐");
        return new ProviderOutcome(primary.sourceId() + "+" + supplement.sourceId(),
                primary.sourceLabel() + " + " + supplement.sourceLabel() + "（自动补齐）",
                merged, primary.answers(), primary.infoboxes(), primary.suggestions(),
                warnings, null, false, false);
    }

    private static List<WebSearchProvider> buildExecutionPlan(WebSearchConfig config) {
        List<WebSearchProvider> plan = new ArrayList<>();
        WebSearchProvider selected = config.provider();
        if (selected == WebSearchProvider.AUTO) {
            plan.addAll(config.configuredApiProviders());
            plan.add(WebSearchProvider.SEARXNG);
            if (config.fallbackEnabled()) plan.add(WebSearchProvider.PUBLIC);
            return plan;
        }
        if (selected == WebSearchProvider.SEARXNG) {
            plan.add(WebSearchProvider.SEARXNG);
            if (config.fallbackEnabled()) plan.add(WebSearchProvider.PUBLIC);
            return plan;
        }
        if (selected == WebSearchProvider.PUBLIC) {
            plan.add(WebSearchProvider.PUBLIC);
            return plan;
        }
        plan.add(selected);
        if (!config.fallbackEnabled()) return plan;
        for (WebSearchProvider backup : config.configuredApiProviders()) {
            if (backup != selected) plan.add(backup);
        }
        plan.add(WebSearchProvider.SEARXNG);
        plan.add(WebSearchProvider.PUBLIC);
        return plan;
    }

    private static SearchReport failure(String message) {
        return new SearchReport(false, "", "", List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                message, "ERROR: " + message, 0L);
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    @Getter
    private static class CooldownEntry {

        private final long expiresAtNanos; // 冷却失效纳秒时间戳
        private final String reason; // 触发冷却的原始错误摘要

        CooldownEntry(long expiresAtNanos, String reason) {
            this.expiresAtNanos = expiresAtNanos;
            this.reason = reason;
        }
    }
}
