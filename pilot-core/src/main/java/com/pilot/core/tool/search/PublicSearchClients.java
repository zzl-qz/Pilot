package com.pilot.core.tool.search;

import com.pilot.core.tool.search.WebSearchConfig.PublicSources;
import com.pilot.core.tool.search.WebSearchHttpSupport.HttpText;
import com.pilot.core.tool.search.WebSearchModels.ProviderOutcome;
import com.pilot.core.tool.search.WebSearchModels.SearchHit;
import com.pilot.core.tool.search.WebSearchModels.SearchRequest;
import lombok.Getter;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 免密钥官方公开只读 API 兜底路由与并发扇出客户端
 * <p>
 * 仅调用开放 JSON/Atom 接口，不抓取反爬 HTML，不绕过任何验证。
 */
final class PublicSearchClients {

    private static final Duration PUBLIC_SOURCE_MAX_TIMEOUT = Duration.ofSeconds(8); // 单个公开源请求最大超时上限

    private PublicSearchClients() {
    }

    /**
     * 按站点、分类与语言并发扇出查询适配的公开只读知识源并汇总重排
     */
    static ProviderOutcome search(HttpClient client, ObjectMapper mapper, WebSearchConfig config,
            SearchRequest request) throws InterruptedException {
        WebSearchProvider provider = WebSearchProvider.PUBLIC;
        PublicSources sources = config.publicSources();
        Duration subTimeout = config.timeout().compareTo(PUBLIC_SOURCE_MAX_TIMEOUT) < 0
                ? config.timeout()
                : PUBLIC_SOURCE_MAX_TIMEOUT;
        int perSource = Math.max(3, Math.min(6, request.count()));
        boolean preferZh = "zh".equals(request.language()) || (request.language().isEmpty() && request.containsCjk());

        List<Callable<SubSourceResult>> tasks = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        // 按限定站点或搜索分类编排待并发请求的公开数据源
        if (request.site().isEmpty()) {
            planCategoryTasks(client, mapper, sources, request, perSource, subTimeout, preferZh, tasks, warnings);
        } else if (!planSiteTasks(client, mapper, sources, request, perSource, subTimeout, preferZh, tasks)) {
            warnings.add("公开只读知识源仅覆盖 Wikipedia/GitHub/StackOverflow/HackerNews/arXiv/OpenAlex，不包含限定站点 "
                    + request.site());
            return new ProviderOutcome(provider.id(), provider.label(), List.of(), List.of(), List.of(), List.of(),
                    warnings, null, false, false);
        }

        // 并发扇出执行公开源请求并汇总命中与单源故障
        List<SearchHit> allHits = new ArrayList<>();
        List<String> failedSources = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<SubSourceResult>> futures = new ArrayList<>(tasks.size());
            for (Callable<SubSourceResult> task : tasks) {
                futures.add(executor.submit(task));
            }
            for (Future<SubSourceResult> future : futures) {
                collectSubSourceResult(future, allHits, failedSources);
            }
        }

        if (!failedSources.isEmpty()) {
            warnings.add("部分公开源不可用: " + String.join(", ", failedSources));
        }
        List<SearchHit> ranked = WebSearchModels.deduplicateAndRank(
                allHits, request.count(), request.query(), request.site());
        if (ranked.isEmpty() && !failedSources.isEmpty()) {
            return new ProviderOutcome(provider.id(), provider.label(), List.of(), List.of(), List.of(), List.of(),
                    warnings, "公开只读知识源均请求失败: " + String.join(", ", failedSources), false, false);
        }
        return new ProviderOutcome(provider.id(), provider.label(), ranked, List.of(), List.of(), List.of(),
                warnings, null, false, false);
    }

    // 当用户指定了 site 域名时，直接精准路由到对应的单个公开 API；不在覆盖列表里则返回 false
    private static boolean planSiteTasks(HttpClient client, ObjectMapper mapper, PublicSources sources,
            SearchRequest request, int perSource, Duration subTimeout, boolean preferZh,
            List<Callable<SubSourceResult>> tasks) {
        // 维基百科按子域前缀或语种偏好选中文站/英文站，其他站点一对一映射
        String site = request.site();
        if (site.endsWith("wikipedia.org")) {
            if (site.startsWith("zh.") || (preferZh && !site.startsWith("en."))) {
                tasks.add(() -> queryWikipedia(client, mapper, sources.wikipediaZh(), "zh", request.query(),
                        perSource, subTimeout, 0.92));
            } else {
                tasks.add(() -> queryWikipedia(client, mapper, sources.wikipediaEn(), "en", request.query(),
                        perSource, subTimeout, 0.92));
            }
            return true;
        }
        if (site.endsWith("github.com")) {
            tasks.add(() -> queryGitHub(client, mapper, sources.github(), request.query(), perSource, subTimeout, 0.95));
            return true;
        }
        if (site.endsWith("stackoverflow.com")) {
            tasks.add(() -> queryStackExchange(client, mapper, sources.stackExchange(), request.query(),
                    perSource, subTimeout, 0.95));
            return true;
        }
        if (site.endsWith("arxiv.org")) {
            tasks.add(() -> queryArxiv(client, sources.arxiv(), request.query(), perSource, subTimeout, 0.95));
            return true;
        }
        if (!site.endsWith("news.ycombinator.com")) return false;
        addHackerNewsTask(client, mapper, sources, request.query(), perSource, subTimeout, 0.95, tasks);
        return true;
    }

    // 汇总单个并发公开源的返回结果，失败只记入告警列表，不拖垮其他源
    private static void collectSubSourceResult(Future<SubSourceResult> future, List<SearchHit> allHits,
            List<String> failedSources) throws InterruptedException {
        try {
            SubSourceResult sub = future.get();
            allHits.addAll(sub.getHits());
            if (sub.getError() != null && !sub.getError().isBlank()) {
                failedSources.add(sub.getName() + "(" + sub.getError() + ")");
            }
        } catch (ExecutionException e) {
            failedSources.add(e.getCause() == null ? "未知错误" : e.getCause().getClass().getSimpleName());
        }
    }

    // 若配置了 Hacker News 端点则追加查询任务
    private static void addHackerNewsTask(HttpClient client, ObjectMapper mapper, PublicSources sources, String query,
            int limit, Duration subTimeout, double baseScore, List<Callable<SubSourceResult>> tasks) {
        if (sources.hackerNews() == null) return;
        tasks.add(() -> queryHackerNews(client, mapper, sources.hackerNews(), query, limit, subTimeout, baseScore));
    }

    // 未指定 site 时，按查询分类（学术/IT/新闻/通用）和语种挑出最匹配的 2–4 个公开源并发扇出
    private static void planCategoryTasks(HttpClient client, ObjectMapper mapper, PublicSources sources,
            SearchRequest request, int perSource, Duration subTimeout, boolean preferZh,
            List<Callable<SubSourceResult>> tasks, List<String> warnings) {
        // 1. 学术分类走 arXiv + OpenAlex + 百科
        if ("science".equals(request.category())) {
            tasks.add(() -> queryArxiv(client, sources.arxiv(), request.query(), perSource, subTimeout, 0.95));
            if (sources.openAlex() != null) {
                tasks.add(() -> queryOpenAlex(client, mapper, sources.openAlex(), request.query(),
                        perSource, subTimeout, 0.92));
            }
            tasks.add(() -> queryWikipedia(client, mapper, preferZh ? sources.wikipediaZh() : sources.wikipediaEn(),
                    preferZh ? "zh" : "en", request.query(), perSource, subTimeout, 0.85));
            return;
        }

        // 2. 技术分类走 GitHub + StackOverflow + Hacker News + 百科
        if ("it".equals(request.category())) {
            tasks.add(() -> queryGitHub(client, mapper, sources.github(), request.query(), perSource, subTimeout, 0.95));
            tasks.add(() -> queryStackExchange(client, mapper, sources.stackExchange(), request.query(),
                    perSource, subTimeout, 0.92));
            addHackerNewsTask(client, mapper, sources, request.query(), Math.min(4, perSource), subTimeout, 0.88, tasks);
            tasks.add(() -> queryWikipedia(client, mapper, preferZh ? sources.wikipediaZh() : sources.wikipediaEn(),
                    preferZh ? "zh" : "en", request.query(), Math.min(3, perSource), subTimeout, 0.82));
            return;
        }

        // 3. 新闻类加挂 Hacker News 并附注覆盖局限；其余通用查询按中英文走不同组合
        if ("news".equals(request.category())) {
            addHackerNewsTask(client, mapper, sources, request.query(), perSource, subTimeout, 0.94, tasks);
            warnings.add("公开只读知识源以百科与技术资讯为主，综合新闻依赖本机 SearXNG 的新闻引擎");
        }

        if (preferZh) {
            tasks.add(() -> queryWikipedia(client, mapper, sources.wikipediaZh(), "zh", request.query(),
                    perSource, subTimeout, 0.92));
            tasks.add(() -> queryWikipedia(client, mapper, sources.wikipediaEn(), "en", request.query(),
                    Math.min(3, perSource), subTimeout, 0.84));
            tasks.add(() -> queryGitHub(client, mapper, sources.github(), request.query(),
                    Math.min(3, perSource), subTimeout, 0.86));
            return;
        }
        planEnglishGeneralTasks(client, mapper, sources, request, perSource, subTimeout, tasks);
    }

    // 英文通用查询组合：默认查英文维基与 GitHub，词面偏技术时再补 StackOverflow 和 Hacker News
    private static void planEnglishGeneralTasks(HttpClient client, ObjectMapper mapper, PublicSources sources,
            SearchRequest request, int perSource, Duration subTimeout, List<Callable<SubSourceResult>> tasks) {
        tasks.add(() -> queryWikipedia(client, mapper, sources.wikipediaEn(), "en", request.query(),
                perSource, subTimeout, 0.92));
        tasks.add(() -> queryGitHub(client, mapper, sources.github(), request.query(),
                Math.min(4, perSource), subTimeout, 0.86));
        if (!request.looksTechnical()) return;
        tasks.add(() -> queryStackExchange(client, mapper, sources.stackExchange(), request.query(),
                Math.min(4, perSource), subTimeout, 0.84));
        addHackerNewsTask(client, mapper, sources, request.query(), Math.min(3, perSource), subTimeout, 0.83, tasks);
    }

    // 发起单个公开源 GET 请求并解析响应，单源超时或异常封装成 SubSourceResult 返回以免影响其他源
    private static SubSourceResult queryPublicSource(HttpClient client, PublicSource source, String querySuffix,
            Duration timeout, PublicResponseParser parser) throws InterruptedException {
        if (source.getEndpoint() == null) return new SubSourceResult(source.getName(), List.of(), "未配置地址");
        try {
            // StackExchange 等接口强制返回 gzip，按源配置决定是否主动带 Accept-Encoding
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(source.getEndpoint() + querySuffix))
                    .timeout(timeout)
                    .header("Accept", source.getAccept())
                    .header("User-Agent", WebSearchHttpSupport.USER_AGENT);
            if (source.isRequestGzip()) builder.header("Accept-Encoding", "gzip");

            HttpText response = WebSearchHttpSupport.sendText(client, builder.GET().build(), timeout);
            if (response.getStatusCode() != 200) return httpErrorResult(source, response);
            return new SubSourceResult(source.getName(), parser.parse(response.getBody()), null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (HttpTimeoutException e) {
            return new SubSourceResult(source.getName(), List.of(), "超时");
        } catch (Exception e) {
            return new SubSourceResult(source.getName(), List.of(), e.getClass().getSimpleName());
        }
    }

    // 识别 GitHub 匿名限流等常见 403/429 响应，转成更易懂的中文提示
    private static SubSourceResult httpErrorResult(PublicSource source, HttpText response) {
        int status = response.getStatusCode();
        boolean rateLimited = (status == 403 || status == 429)
                && ("0".equals(response.getRateLimitRemaining())
                        || response.getBody().toLowerCase(Locale.ROOT).contains("rate limit"));
        if (!rateLimited) return new SubSourceResult(source.getName(), List.of(), "HTTP " + status);
        String message = "github".equals(source.getName()) ? "匿名搜索触发每分钟限流（10 次/分）" : "触发公开接口限流";
        return new SubSourceResult(source.getName(), List.of(), message);
    }

    private static SubSourceResult queryWikipedia(HttpClient client, ObjectMapper mapper, URI endpoint, String lang,
            String query, int limit, Duration timeout, double baseScore) throws InterruptedException {
        String source = "wikipedia-" + lang;
        String suffix = "?action=query&list=search&srsearch=" + WebSearchHttpSupport.encode(query)
                + "&srlimit=" + limit + "&utf8=1&format=json";
        return queryPublicSource(client, PublicSource.json(source, endpoint), suffix, timeout,
                body -> PublicResponseParsers.parseWikipedia(mapper, body, lang, source, baseScore));
    }

    private static SubSourceResult queryGitHub(HttpClient client, ObjectMapper mapper, URI endpoint, String query,
            int limit, Duration timeout, double baseScore) throws InterruptedException {
        String source = "github";
        String suffix = "?q=" + WebSearchHttpSupport.encode(query) + "&per_page=" + limit;
        return queryPublicSource(client, new PublicSource(source, endpoint, "application/vnd.github+json", false),
                suffix, timeout, body -> PublicResponseParsers.parseGitHub(mapper, body, source, baseScore));
    }

    private static SubSourceResult queryStackExchange(HttpClient client, ObjectMapper mapper, URI endpoint,
            String query, int limit, Duration timeout, double baseScore) throws InterruptedException {
        String source = "stackoverflow";
        String suffix = "?order=desc&sort=relevance&q=" + WebSearchHttpSupport.encode(query)
                + "&site=stackoverflow&pagesize=" + limit;
        return queryPublicSource(client, new PublicSource(source, endpoint, "application/json", true), suffix, timeout,
                body -> PublicResponseParsers.parseStackExchange(mapper, body, source, baseScore));
    }

    private static SubSourceResult queryArxiv(HttpClient client, URI endpoint, String query, int limit,
            Duration timeout, double baseScore) throws InterruptedException {
        String source = "arxiv";
        String suffix = "?search_query=" + PublicResponseParsers.buildArxivQuery(query)
                + "&start=0&max_results=" + limit;
        return queryPublicSource(client,
                new PublicSource(source, endpoint, "application/atom+xml,application/xml", false),
                suffix, timeout, body -> PublicResponseParsers.parseArxiv(body, source, limit, baseScore));
    }

    private static SubSourceResult queryHackerNews(HttpClient client, ObjectMapper mapper, URI endpoint, String query,
            int limit, Duration timeout, double baseScore) throws InterruptedException {
        String source = "hackernews";
        String suffix = "?query=" + WebSearchHttpSupport.encode(query) + "&tags=story&hitsPerPage=" + limit;
        return queryPublicSource(client, PublicSource.json(source, endpoint), suffix, timeout,
                body -> PublicResponseParsers.parseHackerNews(mapper, body, source, baseScore));
    }

    private static SubSourceResult queryOpenAlex(HttpClient client, ObjectMapper mapper, URI endpoint, String query,
            int limit, Duration timeout, double baseScore) throws InterruptedException {
        String source = "openalex";
        String suffix = "?search=" + WebSearchHttpSupport.encode(query) + "&per-page=" + limit;
        return queryPublicSource(client, PublicSource.json(source, endpoint), suffix, timeout,
                body -> PublicResponseParsers.parseOpenAlex(mapper, body, source, baseScore));
    }

    @Getter
    private static class PublicSource {

        private final String name; // 公开源简称
        private final URI endpoint; // 公开接口基址
        private final String accept; // HTTP Accept 请求头
        private final boolean requestGzip; // 是否主动声明 Accept-Encoding: gzip

        PublicSource(String name, URI endpoint, String accept, boolean requestGzip) {
            this.name = name;
            this.endpoint = endpoint;
            this.accept = accept;
            this.requestGzip = requestGzip;
        }

        private static PublicSource json(String name, URI endpoint) {
            return new PublicSource(name, endpoint, "application/json", false);
        }
    }

    @Getter
    private static class SubSourceResult {

        private final String name; // 公开源简称
        private final List<SearchHit> hits; // 单个公开源返回的命中条目
        private final String error; // 单源失败原因（成功时为 null）

        SubSourceResult(String name, List<SearchHit> hits, String error) {
            this.name = name;
            this.hits = hits;
            this.error = error;
        }
    }

    @FunctionalInterface
    private interface PublicResponseParser {
        List<SearchHit> parse(String body) throws Exception;
    }
}
